//! Native-owned material bake and vertex transforms for every host rendering entry.
//! Authority: gfx/src/bake/baked_model.cc:275-300,390-515,685-734 and
//! gfx/src/renderer/render_state_impl.inc:35-62. Host keeps segment ordering and GL state.
use crate::geometry::model::{registry, BakedCube};
use crate::jni_util;
use jni::objects::{JByteBuffer, JClass, JFloatArray, JIntArray, JObject};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

pub const STRIDE: usize = 25;
struct Texture {
    width: usize,
    height: usize,
    alpha: Vec<u8>,
}
#[derive(Clone)]
struct Face {
    index: usize,
    uv: [[f32; 2]; 4],
    kind: u8,
    cull: bool,
    plane: f32,
    winding: f32,
}
type Key = (u64, u64, usize, bool);
#[derive(Default)]
struct Materials {
    textures: HashMap<u64, Arc<Texture>>,
    faces: HashMap<Key, Arc<Vec<Face>>>,
}
static MATERIALS: OnceLock<Mutex<Materials>> = OnceLock::new();
static NEXT: AtomicU64 = AtomicU64::new(1);
fn materials() -> &'static Mutex<Materials> {
    MATERIALS.get_or_init(Mutex::default)
}
pub fn release_geometry(handle: u64) {
    materials()
        .lock()
        .unwrap()
        .faces
        .retain(|k, _| k.0 != handle);
}

fn positions(cube: &BakedCube, index: usize) -> [[f32; 3]; 4] {
    if cube.mesh {
        std::array::from_fn(|v| cube.mesh_positions[index * 4 + v])
    } else {
        std::array::from_fn(|v| cube.positions[cube.quads[index].vertex_indices[v] as usize])
    }
}
fn dot(a: [f32; 3], b: [f32; 3]) -> f32 {
    a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}
fn sub(a: [f32; 3], b: [f32; 3]) -> [f32; 3] {
    std::array::from_fn(|i| a[i] - b[i])
}
fn center(p: &[[f32; 3]; 4]) -> [f32; 3] {
    std::array::from_fn(|i| (p[0][i] + p[1][i] + p[2][i] + p[3][i]) * 0.25)
}
fn face(cube: &BakedCube, index: usize, uv: [[f32; 2]; 4], kind: u8, cull: bool) -> Face {
    let p = positions(cube, index);
    let n = cube.quads[index].normal;
    let a = sub(p[1], p[0]);
    let b = sub(p[2], p[0]);
    let cross = [
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    ];
    let orientation = dot(n, cross);
    Face {
        index,
        uv,
        kind,
        cull,
        plane: -dot(n, p[0]),
        winding: if orientation < 0.0 {
            -1.0
        } else if orientation > 0.0 {
            1.0
        } else {
            0.0
        },
    }
}
fn quantize(v: f32, extent: usize, threshold: f32) -> Result<usize, String> {
    if !v.is_finite() {
        return Err("nonfinite material UV".into());
    }
    let scaled = v.clamp(0.0, 1.0) * extent as f32;
    let mut base = scaled as usize;
    if base < extent && scaled - base as f32 >= threshold {
        base += 1;
    }
    Ok(base.min(extent))
}
// All host geometry uses CURRENT_RAW_UV_VERSION=29, identical to MaterialBake.
fn inspect(uv: &mut [[f32; 2]; 4], texture: &Texture) -> Result<u8, String> {
    let w = texture.width;
    let h = texture.height;
    let mut lo = [w, h];
    let mut hi = [0, 0];
    for v in uv.iter_mut() {
        for axis in 0..2 {
            let extent = if axis == 0 { w } else { h };
            let pixel = quantize(v[axis], extent, if axis == 0 { 0.6 } else { 0.4 })?;
            v[axis] = pixel as f32 / extent as f32;
            lo[axis] = lo[axis].min(pixel);
            hi[axis] = hi[axis].max(pixel);
        }
    }
    let mut offset = [0.0, 0.0];
    if lo[0] == hi[0] {
        if hi[0] < w {
            hi[0] += 1;
        } else if lo[0] > 0 {
            lo[0] -= 1;
            offset[0] = -1.0 / w as f32;
        }
    }
    if lo[1] == hi[1] {
        if lo[1] > 0 {
            lo[1] -= 1;
            offset[1] = -1.0 / h as f32;
        } else if hi[1] < h {
            hi[1] += 1;
        }
    }
    uv[0][0] += offset[0];
    uv[3][0] += offset[0];
    uv[2][1] += offset[1];
    uv[3][1] += offset[1];
    let mut empty = true;
    let mut transparent = false;
    for y in lo[1]..hi[1] {
        for x in lo[0]..hi[0] {
            let a = texture.alpha[y * w + x];
            if a != 0 {
                empty = false;
                if a != 255 {
                    return Ok(3);
                }
            } else {
                transparent = true;
            }
        }
    }
    Ok(if empty {
        0
    } else if transparent {
        2
    } else {
        1
    })
}
fn bake(cube: &BakedCube, texture: &Texture, force: bool) -> Result<Vec<Face>, String> {
    let mut inverted = false;
    if cube.quads.len() == 6 {
        let centers: Vec<_> = (0..6).map(|i| center(&positions(cube, i))).collect();
        let mut middle = [0.0; 3];
        for c in &centers {
            for a in 0..3 {
                middle[a] += c[a] / 6.0;
            }
        }
        for (i, c) in centers.iter().enumerate() {
            let d = sub(*c, middle);
            if dot(d, d) > 1e-12 && dot(cube.quads[i].normal, d) < 0.0 {
                inverted = true;
                break;
            }
        }
    }
    let cull = force && cube.quads.len() == 6 || inverted;
    let mut output = Vec::with_capacity(cube.quads.len());
    let mut solids = 0;
    for (i, q) in cube.quads.iter().enumerate() {
        let mut uv = q.uvs;
        let kind = inspect(&mut uv, texture)?;
        if kind == 1 {
            solids += 1;
        }
        if kind != 0 {
            output.push(face(cube, i, uv, kind, cull));
        }
    }
    if solids == 6 {
        for f in &mut output {
            if f.kind == 1 {
                f.cull = true;
            }
        }
    }
    Ok(output)
}
fn cached(
    handle: u64,
    texture: u64,
    index: usize,
    force: bool,
    cube: &BakedCube,
) -> Result<Arc<Vec<Face>>, String> {
    let key = (handle, texture, index, force);
    let pixels = {
        let m = materials()
            .lock()
            .map_err(|_| "material registry poisoned")?;
        if let Some(v) = m.faces.get(&key) {
            return Ok(v.clone());
        }
        m.textures
            .get(&texture)
            .cloned()
            .ok_or("released material texture")?
    };
    let faces = Arc::new(bake(cube, &pixels, force)?);
    let mut m = materials()
        .lock()
        .map_err(|_| "material registry poisoned")?;
    // A release racing the bake must not resurrect either owner's cache.
    if m.textures.contains_key(&texture) && registry().get(handle).is_some() {
        m.faces.insert(key, faces.clone());
    }
    Ok(faces)
}

fn transform(
    cube: &BakedCube,
    f: &Face,
    m: &[f32],
    classified: bool,
    mirrored: bool,
    out: &mut [f32],
) -> bool {
    let n = cube.quads[f.index].normal;
    let coef = &m[41..45];
    let back =
        !mirrored && (dot(n, [coef[0], coef[1], coef[2]]) + f.plane * coef[3]) * f.winding <= 0.0;
    if classified && f.cull && back {
        return false;
    }
    let p = positions(cube, f.index);
    for (v, p) in p.iter().enumerate() {
        for axis in 0..3 {
            let a = axis * 4;
            out[v * 3 + axis] = m[a] * p[0] + m[a + 1] * p[1] + m[a + 2] * p[2] + m[a + 3];
        }
        out[12 + v * 2] = f.uv[v][0];
        out[13 + v * 2] = f.uv[v][1];
    }
    let mut normal = [0.0; 3];
    for axis in 0..3 {
        let a = 16 + axis * 3;
        normal[axis] = m[a] * n[0] + m[a + 1] * n[1] + m[a + 2] * n[2];
    }
    if classified {
        let length = dot(normal, normal);
        if length > 0.0 && length.is_finite() {
            let inv = 1.0 / (length as f64).sqrt() as f32;
            for n in &mut normal {
                *n *= inv;
            }
        } else {
            normal = [0.0; 3];
        }
        if back {
            for n in &mut normal {
                *n = -*n;
            }
        }
    } else if !cube.mesh {
        for axis in 0..3 {
            if (cube.size[(axis + 1) % 3] == 0.0 || cube.size[(axis + 2) % 3] == 0.0)
                && normal[axis] < 0.0
            {
                normal[axis] = -normal[axis];
            }
        }
    }
    out[20..23].copy_from_slice(&normal);
    let c = center(&p);
    let clip = &m[25..41];
    out[23] = (clip[8] * c[0] + clip[9] * c[1] + clip[10] * c[2] + clip[11])
        / (clip[12] * c[0] + clip[13] * c[1] + clip[14] * c[2] + clip[15]);
    out[24] = if classified && f.kind != 1 { 1.0 } else { 0.0 };
    true
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeFaces_textureNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    width: jint,
    height: jint,
    pixels: JIntArray<'a>,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        if width <= 0 || height <= 0 {
            return Err("invalid material dimensions".into());
        }
        let len = width as usize * height as usize;
        if env.get_array_length(&pixels).map_err(|e| e.to_string())? as usize != len {
            return Err("material pixel count".into());
        }
        let mut argb = vec![0; len];
        env.get_int_array_region(&pixels, 0, &mut argb)
            .map_err(|e| e.to_string())?;
        let alpha = argb.iter().map(|v| (*v as u32 >> 24) as u8).collect();
        let handle = NEXT.fetch_add(1, Ordering::Relaxed);
        materials()
            .lock()
            .map_err(|_| "material registry poisoned")?
            .textures
            .insert(
                handle,
                Arc::new(Texture {
                    width: width as usize,
                    height: height as usize,
                    alpha,
                }),
            );
        Ok(handle as jlong)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeFaces_freeTextureNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        let mut m = materials()
            .lock()
            .map_err(|_| "material registry poisoned")?;
        m.faces.retain(|k, _| k.1 != handle as u64);
        m.textures.remove(&(handle as u64));
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeFaces_emitNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
    index: jint,
    texture: jlong,
    force: jboolean,
    mirrored: jboolean,
    matrices: JFloatArray<'a>,
    output: JByteBuffer<'a>,
    _owner: JObject<'a>,
) -> jint {
    emit_range(
        &mut env, handle, index, 1, texture, force, mirrored, matrices, output,
    )
}

// render_impl.inc:29-87. Only contiguous, same-transform cube groups use the optional
// entry. The existing per-face stream and the original JNI entry are unchanged.
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeFaces_emitGroupNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
    first: jint,
    length: jint,
    texture: jlong,
    force: jboolean,
    mirrored: jboolean,
    matrices: JFloatArray<'a>,
    output: JByteBuffer<'a>,
    _owner: JObject<'a>,
) -> jint {
    emit_range(
        &mut env, handle, first, length, texture, force, mirrored, matrices, output,
    )
}

const MAX_GROUP: usize = 64;

#[allow(clippy::too_many_arguments)]
fn emit_range<'a>(
    env: &mut JNIEnv<'a>,
    handle: jlong,
    first: jint,
    length: jint,
    texture: jlong,
    force: jboolean,
    mirrored: jboolean,
    matrices: JFloatArray<'a>,
    output: JByteBuffer<'a>,
) -> jint {
    jni_util::guard(env, -1, |env| {
        if first < 0 || !(1..=MAX_GROUP as jint).contains(&length) {
            return Err("invalid cube group".into());
        }
        let geometry = registry()
            .get(handle as u64)
            .ok_or("released face geometry")?;
        let first = first as usize;
        let cubes = geometry
            .cubes
            .get(first..first + length as usize)
            .ok_or("invalid cube index")?;
        if env.get_array_length(&matrices).map_err(|e| e.to_string())? != 45 {
            return Err("invalid face matrices".into());
        }
        let mut m = [0.0; 45];
        env.get_float_array_region(&matrices, 0, &mut m)
            .map_err(|e| e.to_string())?;
        let capacity = env
            .get_direct_buffer_capacity(&output)
            .map_err(|e| e.to_string())?;
        if cubes.iter().map(|c| c.quads.len()).sum::<usize>() > capacity / (STRIDE * 4) {
            return Err("face buffer too small".into());
        }
        let ptr = env
            .get_direct_buffer_address(&output)
            .map_err(|e| e.to_string())?;
        let bytes = unsafe { std::slice::from_raw_parts_mut(ptr, capacity) };
        let classified = texture != 0;
        let mut count = 0;
        // Acquire all hot cache entries together. Drop the lock before transforming or
        // baking any misses. Arc ownership keeps a concurrent release safe.
        let mut hot: [Option<Arc<Vec<Face>>>; MAX_GROUP] = std::array::from_fn(|_| None);
        if classified && length > 1 {
            let cache = materials()
                .lock()
                .map_err(|_| "material registry poisoned")?;
            for (offset, slot) in hot[..cubes.len()].iter_mut().enumerate() {
                let key = (handle as u64, texture as u64, first + offset, force != 0);
                *slot = cache.faces.get(&key).cloned();
            }
        }
        for (offset, cube) in cubes.iter().enumerate() {
            let mut emit = |f: &Face| {
                let mut out = [0.0; STRIDE];
                if transform(cube, f, &m, classified, mirrored != 0, &mut out) {
                    for (i, v) in out.iter().enumerate() {
                        let start = (count * STRIDE + i) * 4;
                        bytes[start..start + 4].copy_from_slice(&v.to_ne_bytes());
                    }
                    count += 1;
                }
            };
            if classified {
                let faces = match hot[offset].take() {
                    Some(faces) => faces,
                    None => cached(
                        handle as u64,
                        texture as u64,
                        first + offset,
                        force != 0,
                        cube,
                    )?,
                };
                for f in faces.iter() {
                    emit(f);
                }
            } else {
                for (i, q) in cube.quads.iter().enumerate() {
                    emit(&face(cube, i, q.uvs, 1, false));
                }
            }
        }
        Ok(count as jint)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeFaces_samplesNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
    texture: jlong,
    _owner: JObject<'a>,
) -> jboolean {
    jni_util::guard(&mut env, 0, |_| {
        let g = registry().get(handle as u64).ok_or("released geometry")?;
        let t = materials()
            .lock()
            .map_err(|_| "material registry poisoned")?
            .textures
            .get(&(texture as u64))
            .cloned()
            .ok_or("released texture")?;
        for c in &g.cubes {
            for q in &c.quads {
                for uv in q.uvs {
                    let x = (uv[0] * t.width as f32) as i32;
                    let y = (uv[1] * t.height as f32) as i32;
                    if x >= 0
                        && y >= 0
                        && (x as usize) < t.width
                        && (y as usize) < t.height
                        && t.alpha[y as usize * t.width + x as usize] < 255
                    {
                        return Ok(1);
                    }
                }
            }
        }
        Ok(0)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::geometry::model::{BakedBone, BakedGeometry, BakedQuad};
    fn mesh(count: usize) -> BakedCube {
        let mut cube = BakedCube {
            mesh: true,
            ..Default::default()
        };
        for i in 0..count {
            let base = (i * 4) as u32;
            cube.mesh_positions.extend([
                [i as f32, 0.0, 0.0],
                [i as f32 + 1.0, 0.0, 0.0],
                [i as f32 + 1.0, 1.0, 0.0],
                [i as f32, 1.0, 0.0],
            ]);
            cube.quads.push(BakedQuad {
                vertex_indices: [base, base + 1, base + 2, base + 3],
                uvs: [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]],
                normal: [0.0, 0.0, 1.0],
            });
        }
        cube
    }
    #[test]
    fn alpha_partitions_and_large_mesh_streams() {
        let cube = mesh(80);
        assert!(cube.quads[79].vertex_indices[3] > 255);
        let opaque = Texture {
            width: 2,
            height: 2,
            alpha: vec![255; 4],
        };
        let faces = bake(&cube, &opaque, false).unwrap();
        assert_eq!(faces.len(), 80);
        assert!(faces.iter().all(|f| f.kind == 1 && !f.cull));
        assert_eq!(
            bake(
                &cube,
                &Texture {
                    alpha: vec![0; 4],
                    ..opaque
                },
                false
            )
            .unwrap()
            .len(),
            0
        );
        let translucent = Texture {
            width: 2,
            height: 2,
            alpha: vec![128; 4],
        };
        assert!(bake(&cube, &translucent, true)
            .unwrap()
            .iter()
            .all(|f| f.kind == 3 && !f.cull));
        let mut matrices = [0.0; 45];
        for i in [0, 5, 10, 15, 16, 20, 24, 25, 30, 35, 40] {
            matrices[i] = 1.0;
        }
        matrices[3] = 2.0;
        let mut out = [0.0; STRIDE];
        assert!(transform(
            &cube, &faces[79], &matrices, false, false, &mut out
        ));
        assert_eq!(out[0], 81.0);
        // Same mesh also enters the grouped production emitter, whose indices used to wrap after 64 quads.
        let geometry = BakedGeometry {
            bones: vec![BakedBone {
                cube_count: 1,
                ..Default::default()
            }],
            cubes: vec![cube],
            ..Default::default()
        };
        let mut vertices = vec![0; 80 * 4 * 8];
        let model = [
            1.0, 0.0, 0.0, 2.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0,
        ];
        let normal = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
        assert_eq!(
            crate::render::emit_group(&geometry, 0, &model, &normal, 0xffffffff, 0, &mut vertices),
            320
        );
        assert_eq!(f32::from_bits(vertices[79 * 4 * 8] as u32), 81.0);
    }
    #[test]
    fn release_clears_cache_and_late_bake_cannot_resurrect_it() {
        let cube = mesh(1);
        let handle = registry().insert(BakedGeometry {
            cubes: vec![cube.clone()],
            ..Default::default()
        });
        let texture = NEXT.fetch_add(1, Ordering::Relaxed);
        materials().lock().unwrap().textures.insert(
            texture,
            Arc::new(Texture {
                width: 1,
                height: 1,
                alpha: vec![255],
            }),
        );
        cached(handle, texture, 0, false, &cube).unwrap();
        assert!(materials()
            .lock()
            .unwrap()
            .faces
            .contains_key(&(handle, texture, 0, false)));
        assert!(registry().remove(handle));
        cached(handle, texture, 0, false, &cube).unwrap();
        let mut m = materials().lock().unwrap();
        assert!(!m.faces.contains_key(&(handle, texture, 0, false)));
        m.textures.remove(&texture);
    }
}
