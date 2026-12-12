//! Native-owned historical resources. Java receives metadata and lazy resource views.
//! Ownership follows NativeLegacyImportResult.java:17-57; no JNI pointer escapes the registry.
mod bake;
mod decoder;
mod reader;
mod transfer;
mod value;
use crate::jni_util;
use jni::objects::{JByteArray, JClass, JMethodID, JObject, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jint, jlong, jobject};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use value::Value as V;
static NEXT: AtomicU64 = AtomicU64::new(1);
static MODELS: OnceLock<Mutex<HashMap<u64, Arc<V>>>> = OnceLock::new();
fn models() -> &'static Mutex<HashMap<u64, Arc<V>>> {
    MODELS.get_or_init(Mutex::default)
}
fn model(handle: jlong) -> Result<Arc<V>, String> {
    models()
        .lock()
        .map_err(|_| "model registry poisoned")?
        .get(&(handle as u64))
        .cloned()
        .ok_or_else(|| "native model owner was released".into())
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeModel_decodeNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    input: JByteArray<'a>,
    format: jint,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let bytes = jni_util::read_bytes(env, &input)?;
        let result = decoder::Decoder::decode(&bytes, format);
        match result {
            Ok(value) => {
                let id = NEXT.fetch_add(1, Ordering::Relaxed);
                models()
                    .lock()
                    .map_err(|_| "model registry poisoned")?
                    .insert(id, Arc::new(value));
                Ok(id as jlong)
            }
            Err(message) => {
                env.throw_new("java/lang/IllegalArgumentException", message)
                    .map_err(|e| e.to_string())?;
                Ok(0)
            }
        }
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeModel_freeNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        models()
            .lock()
            .map_err(|_| "model registry poisoned")?
            .remove(&(handle as u64));
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeModel_valueNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    path: JString<'a>,
    mode: jint,
) -> jobject {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let owner = model(handle)?;
        let path: String = env.get_string(&path).map_err(|e| e.to_string())?.into();
        let value = owner.at(&path);
        let object = if mode == 9 {
            project(env, &V::Bool(true), false)?
        } else if mode == 8 {
            jni_util::new_bytes(env, &transfer::animations(value)?)?.into()
        } else if mode == 7 {
            jni_util::new_bytes(env, &transfer::geometry(value))?.into()
        } else if mode == 6 {
            jni_util::new_bytes(env, &transfer::packed(value))?.into()
        } else if mode == 5 {
            project(env, &scan_texts(value), false)?
        } else if mode == 4 {
            let count: usize = value
                .get("bones")
                .items()
                .iter()
                .flat_map(|b| b.get("cubes").items())
                .map(|c| c.get("faces").items().len())
                .sum();
            project(env, &V::Int(count as i64), false)?
        } else if mode == 3 {
            project(env, &V::Int(value.items().len() as i64), false)?
        } else if mode == 2 {
            let keys: Vec<V> = value
                .entries()
                .iter()
                .map(|(k, _)| V::String(k.clone()))
                .collect();
            project(env, &V::List(keys), false)?
        } else {
            project(env, value, mode == 0)?
        };
        Ok(object.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeModel_bakeNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    path: JString<'a>,
    include: jint,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let owner = model(handle)?;
        let path: String = env.get_string(&path).map_err(|e| e.to_string())?.into();
        let baked = bake::bake(&owner, owner.at(&path), include != 0)?;
        Ok(crate::geometry::model::registry().insert(baked) as jlong)
    })
}
// RawAnimationBuilder.modScanText visits these expression fields. Numeric constants cannot contain
// any ModDependency identifier; only expression strings cross JNI, never the keyframe graph.
fn scan_texts(file: &V) -> V {
    fn append(text: &mut String, value: &V) {
        if let V::String(v) = value {
            if !v.is_empty() {
                text.push_str(v);
                text.push(char::from(10));
            }
        }
    }
    let mut result = V::object();
    for (name, clip) in file.get("animations").entries() {
        let mut text = String::new();
        for key in ["blendWeight", "animSpeed", "animTimeUpdate"] {
            append(&mut text, clip.get(key));
        }
        for bone in clip.get("boneAnimations").items() {
            for channel in ["rotation", "position", "scale"] {
                for frame in bone.get(channel).items() {
                    for key in ["preData", "postData"] {
                        for value in frame.get(key).items() {
                            append(&mut text, value);
                        }
                    }
                }
            }
        }
        for event in clip.get("timelineEvents").items() {
            for instruction in event.get("events").items() {
                append(&mut text, instruction);
            }
        }
        for effect in clip.get("soundEffects").items() {
            append(&mut text, effect.get("effectName"));
        }
        result.set(name.clone(), text);
    }
    result
}

// Resolve the Java collection contract once per projection. Upstream projector.cc:1130-1182
// projects native-owned records in batches; this port also needs Java collection views for the
// 1.7.10 legacy sync serializer. Local class references outlive all recursive child frames.
struct Projection<'a> {
    boolean: (JClass<'a>, JMethodID),
    long: (JClass<'a>, JMethodID),
    float: (JClass<'a>, JMethodID),
    list: (JClass<'a>, JMethodID),
    map: (JClass<'a>, JMethodID),
    add: JMethodID,
    put: JMethodID,
}
impl<'a> Projection<'a> {
    fn new(env: &mut JNIEnv<'a>) -> Result<Self, String> {
        fn constructor<'a>(
            env: &mut JNIEnv<'a>,
            name: &str,
            signature: &str,
        ) -> Result<(JClass<'a>, JMethodID), String> {
            let class = env.find_class(name).map_err(|e| e.to_string())?;
            let method = env
                .get_method_id(&class, "<init>", signature)
                .map_err(|e| e.to_string())?;
            Ok((class, method))
        }
        let boolean = constructor(env, "java/lang/Boolean", "(Z)V")?;
        let long = constructor(env, "java/lang/Long", "(J)V")?;
        let float = constructor(env, "java/lang/Float", "(F)V")?;
        let list = constructor(env, "java/util/ArrayList", "(I)V")?;
        let map = constructor(env, "java/util/LinkedHashMap", "()V")?;
        let add = env
            .get_method_id(&list.0, "add", "(Ljava/lang/Object;)Z")
            .map_err(|e| e.to_string())?;
        let put = env
            .get_method_id(
                &map.0,
                "put",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
            )
            .map_err(|e| e.to_string())?;
        Ok(Self {
            boolean,
            long,
            float,
            list,
            map,
            add,
            put,
        })
    }

    fn project<'b>(
        &self,
        env: &mut JNIEnv<'b>,
        value: &V,
        metadata: bool,
    ) -> Result<JObject<'b>, String> {
        // SAFETY: IDs match these exact live classes, signatures and argument layouts. Child
        // references are installed into their parent before their local frame is popped.
        let result = match value {
            V::Null => JObject::null(),
            V::Bool(v) => unsafe {
                env.new_object_unchecked(
                    &self.boolean.0,
                    self.boolean.1,
                    &[JValue::Bool(*v as u8).as_jni()],
                )
            }
            .map_err(|e| e.to_string())?,
            V::Int(v) => unsafe {
                env.new_object_unchecked(&self.long.0, self.long.1, &[JValue::Long(*v).as_jni()])
            }
            .map_err(|e| e.to_string())?,
            V::Float(v) => unsafe {
                env.new_object_unchecked(&self.float.0, self.float.1, &[JValue::Float(*v).as_jni()])
            }
            .map_err(|e| e.to_string())?,
            V::String(v) => env.new_string(v).map_err(|e| e.to_string())?.into(),
            V::Bytes(v) => jni_util::new_bytes(env, v)?.into(),
            V::Floats(v) => {
                let array = env
                    .new_float_array(v.len() as i32)
                    .map_err(|e| e.to_string())?;
                env.set_float_array_region(&array, 0, v)
                    .map_err(|e| e.to_string())?;
                array.into()
            }
            V::List(values) => {
                let list = unsafe {
                    env.new_object_unchecked(
                        &self.list.0,
                        self.list.1,
                        &[JValue::Int(values.len() as i32).as_jni()],
                    )
                }
                .map_err(|e| e.to_string())?;
                for value in values {
                    local_frame(env, |env| -> Result<(), String> {
                        let child = self.project(env, value, metadata)?;
                        unsafe {
                            env.call_method_unchecked(
                                &list,
                                self.add,
                                ReturnType::Primitive(Primitive::Boolean),
                                &[JValue::Object(&child).as_jni()],
                            )
                        }
                        .map_err(|e| e.to_string())?;
                        Ok(())
                    })?;
                }
                list
            }
            V::Object(values) => {
                let map = unsafe { env.new_object_unchecked(&self.map.0, self.map.1, &[]) }
                    .map_err(|e| e.to_string())?;
                for (key, value) in values {
                    if metadata && native_payload(values, key, value) {
                        continue;
                    }
                    local_frame(env, |env| -> Result<(), String> {
                        let key = env.new_string(key).map_err(|e| e.to_string())?;
                        let child = self.project(env, value, metadata)?;
                        unsafe {
                            env.call_method_unchecked(
                                &map,
                                self.put,
                                ReturnType::Object,
                                &[
                                    JValue::Object(&key).as_jni(),
                                    JValue::Object(&child).as_jni(),
                                ],
                            )
                        }
                        .map_err(|e| e.to_string())?;
                        Ok(())
                    })?;
                }
                map
            }
        };
        Ok(result)
    }
}
fn project<'a>(env: &mut JNIEnv<'a>, value: &V, metadata: bool) -> Result<JObject<'a>, String> {
    Projection::new(env)?.project(env, value, metadata)
}

fn local_frame<T>(
    env: &mut JNIEnv<'_>,
    body: impl FnOnce(&mut JNIEnv<'_>) -> Result<T, String>,
) -> Result<T, String> {
    env.push_local_frame(32).map_err(|e| e.to_string())?;
    let result = body(env);
    // The closure only returns Rust values; all child Java references were installed into a parent.
    unsafe { env.pop_local_frame(&JObject::null()) }.map_err(|e| e.to_string())?;
    result
}

// Match resource structure as well as its field name: user maps can contain names such as "bones".
fn native_payload(fields: &[(String, V)], key: &str, value: &V) -> bool {
    match (key, value) {
        ("bones", V::List(_)) => fields
            .iter()
            .any(|(k, v)| k == "textureWidth" && matches!(v, V::Float(_))),
        ("animations", V::Object(_)) => fields
            .iter()
            .any(|(k, _)| k == "animType" || k == "fileHash"),
        _ => false,
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn projection_only_defers_geometry_and_animation_payloads() {
        let fields = vec![("textureWidth".into(), V::Float(64.0))];
        assert!(native_payload(&fields, "bones", &V::list()));
        assert!(!native_payload(&[], "bones", &V::object()));
        assert!(!native_payload(
            &[],
            "bones",
            &V::String("translation".into())
        ));
        let fields = vec![("fileHash".into(), V::String("hash".into()))];
        assert!(native_payload(&fields, "animations", &V::object()));
        assert!(!native_payload(
            &fields,
            "animations",
            &V::String("translation".into())
        ));
    }
}
