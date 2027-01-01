//! modules/lib-jni/src/runtime/mac_user_directories.mm:14-47. Read the user-domain Foundation
//! locations without guessing a home directory or writing any files. This is a macOS-only JNI export.
use crate::jni_util;
use jni::objects::{JClass, JObject};
use jni::sys::jobjectArray;
use jni::JNIEnv;
use std::ffi::c_void;
use std::ptr;

// Foundation/NSPathUtilities.h. Both desktop targets use NSUInteger for directory and domain.
const NS_APPLICATION_SUPPORT_DIRECTORY: usize = 14;
const NS_CACHES_DIRECTORY: usize = 13;
const NS_USER_DOMAIN_MASK: usize = 1;

#[repr(C)]
struct CFRange {
    location: isize,
    length: isize,
}

#[link(name = "Foundation", kind = "framework")]
extern "C" {
    fn NSSearchPathForDirectoriesInDomains(
        directory: usize,
        domain: usize,
        expand_tilde: u8,
    ) -> *const c_void;
}

#[link(name = "CoreFoundation", kind = "framework")]
extern "C" {
    fn CFArrayGetCount(array: *const c_void) -> isize;
    fn CFArrayGetValueAtIndex(array: *const c_void, index: isize) -> *const c_void;
    fn CFStringGetLength(string: *const c_void) -> isize;
    fn CFStringGetCharacters(string: *const c_void, range: CFRange, buffer: *mut u16);
}

#[link(name = "objc")]
extern "C" {
    fn objc_autoreleasePoolPush() -> *mut c_void;
    fn objc_autoreleasePoolPop(pool: *mut c_void);
}

struct Pool(*mut c_void);

impl Drop for Pool {
    fn drop(&mut self) {
        // The token is consumed exactly once, on the querying thread.
        unsafe { objc_autoreleasePoolPop(self.0) };
    }
}

fn directory(kind: usize) -> Result<Option<String>, String> {
    // Foundation returns an autoreleased NSArray<NSString *>. The pool keeps both toll-free
    // bridged CoreFoundation objects alive until we have copied the selected path's UTF-16 units.
    unsafe {
        let _pool = Pool(objc_autoreleasePoolPush());
        let paths = NSSearchPathForDirectoriesInDomains(kind, NS_USER_DOMAIN_MASK, 1);
        if paths.is_null() || CFArrayGetCount(paths) == 0 {
            return Ok(None);
        }
        let path = CFArrayGetValueAtIndex(paths, 0);
        if path.is_null() {
            return Ok(None);
        }
        let length = CFStringGetLength(path);
        if !(1..=i32::MAX as isize).contains(&length) {
            return Err("invalid Foundation directory length".into());
        }
        let mut units = vec![0; length as usize];
        let range = CFRange {
            location: 0,
            length,
        };
        CFStringGetCharacters(path, range, units.as_mut_ptr());
        String::from_utf16(&units)
            .map(Some)
            .map_err(|_| "invalid Foundation directory UTF-16".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;

    #[test]
    fn foundation_returns_absolute_user_directories_when_available() {
        for kind in [NS_APPLICATION_SUPPORT_DIRECTORY, NS_CACHES_DIRECTORY] {
            if let Some(path) = directory(kind).unwrap() {
                assert!(Path::new(&path).is_absolute());
            }
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_AssetDirectoryPlatform_macUserDirectoriesNative<
    'a,
>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
) -> jobjectArray {
    jni_util::guard(&mut env, ptr::null_mut(), |env| {
        let report = env
            .new_object_array(2, "java/lang/String", JObject::null())
            .map_err(|e| e.to_string())?;
        for (i, kind) in [NS_APPLICATION_SUPPORT_DIRECTORY, NS_CACHES_DIRECTORY]
            .into_iter()
            .enumerate()
        {
            if let Some(path) = directory(kind)? {
                // jni-rs encodes Java modified UTF-8, including supplementary characters.
                let path = env.new_string(path).map_err(|e| e.to_string())?;
                env.set_object_array_element(&report, i as i32, path)
                    .map_err(|e| e.to_string())?;
            }
        }
        Ok(report.into_raw())
    })
}
