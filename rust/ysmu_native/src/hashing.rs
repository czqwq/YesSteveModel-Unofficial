//! Upstream util/BufferHash.java:12-25 and natives/Blake3.java:31-39,61-91 use bounded copies for
//! Java arrays. See modules/lib-jni/src/algo/blake3.cc:11-65 and modules/codec/src/codec/blake3.cc:11-23.
//! The 1.7 MXC reader already owns a heap array. Keep the hasher local to one optional ABI 3 call
//! and poll interruption between regions at the same interval as MxcContainer.fileDigest.

use crate::jni_util;
use jni::objects::{JByteArray, JClass, JObject, JObjectArray};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;
use std::ptr;

const REGION: usize = 4096;
const IO_BLOCK: jint = 64 * 1024;

fn update_regions(
    hasher: &mut blake3::Hasher,
    buffer: &mut [i8; REGION],
    size: jint,
    offset: jint,
    length: jint,
    mut read: impl FnMut(jint, &mut [i8], bool) -> Result<bool, String>,
) -> Result<bool, String> {
    if offset < 0 || length < 0 || offset > size - length {
        return Ok(false);
    }
    let mut done = 0;
    while done < length {
        let count = REGION.min((length - done) as usize);
        if !read(offset + done, &mut buffer[..count], done % IO_BLOCK == 0)? {
            return Ok(false);
        }
        // SAFETY: jbyte and u8 have identical size and alignment. The initialized prefix is
        // borrowed only for this update, before the next JNI read can overwrite it.
        let bytes = unsafe { std::slice::from_raw_parts(buffer.as_ptr().cast::<u8>(), count) };
        hasher.update(bytes);
        done += count as jint;
    }
    Ok(true)
}

fn hash_regions(
    size: jint,
    offset: jint,
    length: jint,
    read: impl FnMut(jint, &mut [i8], bool) -> Result<bool, String>,
) -> Result<Option<blake3::Hash>, String> {
    let mut hasher = blake3::Hasher::new();
    let complete = update_regions(&mut hasher, &mut [0; REGION], size, offset, length, read)?;
    Ok(complete.then(|| hasher.finalize()))
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeBlake3_hashNative<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    input: JByteArray<'local>,
    offset: jint,
    length: jint,
    owner: JObject<'local>,
) -> jbyteArray {
    jni_util::guard(&mut env, ptr::null_mut(), |env| {
        if input.is_null() {
            return Ok(ptr::null_mut());
        }
        let size = env.get_array_length(&input).map_err(|e| e.to_string())?;
        let digest = hash_regions(size, offset, length, |at, region, poll| {
            if poll
                && !owner.is_null()
                && env
                    .call_method(&owner, "isInterrupted", "()Z", &[])
                    .and_then(|value| value.z())
                    .map_err(|e| e.to_string())?
            {
                return Ok(false);
            }
            env.get_byte_array_region(&input, at, region)
                .map_err(|e| e.to_string())?;
            Ok(true)
        })?;
        match digest {
            Some(hash) => Ok(jni_util::new_bytes(env, hash.as_bytes())?.into_raw()),
            None => Ok(ptr::null_mut()),
        }
    })
}

/// Upstream format/parser/ModelHashCanonicalizer.java:37-57 hashes one ordered byte stream.
/// The Java side supplies the count, little-endian headers and file contents in that order.
/// Feed those arrays unchanged to one hasher without allocating a contiguous copy of the model.
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeBlake3_hashSegmentsNative<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    segments: JObjectArray<'local>,
) -> jbyteArray {
    jni_util::guard(&mut env, ptr::null_mut(), |env| {
        if segments.is_null() {
            return Ok(ptr::null_mut());
        }
        let count = env.get_array_length(&segments).map_err(|e| e.to_string())?;
        let mut hasher = blake3::Hasher::new();
        let mut buffer = [0i8; REGION];
        for index in 0..count {
            let element = env
                .get_object_array_element(&segments, index)
                .map_err(|e| e.to_string())?;
            if element.is_null() {
                return Ok(ptr::null_mut());
            }
            // The byte[][] signature guarantees byte[] elements. Drop the local reference at the
            // end of each iteration, including early exits, even for thousands of tiny headers.
            let segment = env.auto_local(JByteArray::from(element));
            let size = env.get_array_length(&*segment).map_err(|e| e.to_string())?;
            if !update_regions(&mut hasher, &mut buffer, size, 0, size, |at, region, _| {
                env.get_byte_array_region(&*segment, at, region)
                    .map_err(|e| e.to_string())?;
                Ok(true)
            })? {
                return Ok(ptr::null_mut());
            }
        }
        Ok(jni_util::new_bytes(env, hasher.finalize().as_bytes())?.into_raw())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn segments_form_one_ordered_stream_without_padding() {
        let mut hasher = blake3::Hasher::new();
        let mut buffer = [0i8; REGION];
        let mut expected = Vec::new();
        assert_eq!(hasher.finalize(), blake3::hash(&expected));
        for (index, size) in [0, 4, 17, 4097, 0, 3, 65537, 4096, 0]
            .into_iter()
            .enumerate()
        {
            let data: Vec<u8> = (0..size).map(|i| (i + index as jint) as u8).collect();
            let complete =
                update_regions(&mut hasher, &mut buffer, size, 0, size, |at, region, _| {
                    for (out, byte) in region.iter_mut().zip(&data[at as usize..]) {
                        *out = *byte as i8;
                    }
                    Ok(true)
                })
                .unwrap();
            assert!(complete);
            expected.extend_from_slice(&data);
            assert_eq!(hasher.finalize(), blake3::hash(&expected));
        }
    }

    #[test]
    fn accepts_empty_and_partial_regions_at_nonzero_offsets() {
        let data: Vec<u8> = (0..IO_BLOCK + 8).map(|i| i as u8).collect();
        for length in [0, 1, 4095, 4096, 4097, IO_BLOCK, IO_BLOCK + 1] {
            let result = hash_regions(data.len() as jint, 7, length, |at, region, _| {
                assert!(region.len() <= REGION);
                for (out, byte) in region.iter_mut().zip(&data[at as usize..]) {
                    *out = *byte as i8;
                }
                Ok(true)
            })
            .unwrap();
            assert_eq!(result, Some(blake3::hash(&data[7..7 + length as usize])));
        }
    }

    #[test]
    fn rejects_bad_ranges_before_reading() {
        for (start, len) in [
            (-1, 0),
            (0, -1),
            (10, 1),
            (11, 0),
            (1, jint::MAX),
            (jint::MAX, 1),
        ] {
            assert_eq!(
                hash_regions(10, start, len, |_, _, _| unreachable!()),
                Ok(None)
            );
        }
    }

    #[test]
    fn cancellation_before_second_block_discards_partial_digest() {
        let mut polls = Vec::new();
        let result = hash_regions(IO_BLOCK + 4, 3, IO_BLOCK + 1, |at, _, poll| {
            if poll {
                polls.push(at);
            }
            Ok(polls.len() < 2)
        });
        assert_eq!(polls, [3, IO_BLOCK + 3]);
        assert_eq!(result, Ok(None));
    }
}
