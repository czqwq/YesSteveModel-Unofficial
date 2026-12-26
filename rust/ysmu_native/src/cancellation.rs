//! Shared one-way cooperative cancellation, following upstream d8bddc21
//! modules/core/src/cancellation.h:6-16 and lib-jni/src/handle/cancellation.cc:8-26.
//! The registry owns handles; native consumers clone an Arc while their JNI owner is borrowed.
//! Releasing the handle does not invalidate an independently retained consumer.
use crate::jni_util;
use jni::objects::{JClass, JObject};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

#[derive(Default)]
pub struct CancellationState(AtomicBool);

impl CancellationState {
    pub fn request(&self) {
        self.0.store(true, Ordering::Release);
    }

    pub fn is_requested(&self) -> bool {
        self.0.load(Ordering::Acquire)
    }
}

static NEXT: AtomicU64 = AtomicU64::new(1);
static TOKENS: OnceLock<Mutex<HashMap<u64, Arc<CancellationState>>>> = OnceLock::new();

fn tokens() -> &'static Mutex<HashMap<u64, Arc<CancellationState>>> {
    TOKENS.get_or_init(Mutex::default)
}

pub fn acquire(handle: jlong) -> Result<Arc<CancellationState>, String> {
    tokens()
        .lock()
        .map_err(|_| "cancellation registry poisoned")?
        .get(&(handle as u64))
        .cloned()
        .ok_or_else(|| "cancellation owner was released".into())
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCancellation_createNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
) -> jlong {
    jni_util::guard(&mut env, 0, |_| {
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        tokens()
            .lock()
            .map_err(|_| "cancellation registry poisoned")?
            .insert(id, Arc::new(CancellationState::default()));
        Ok(id as jlong)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCancellation_requestNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
) -> jboolean {
    jni_util::guard(&mut env, 0, |_| {
        acquire(handle)?.request();
        Ok(1)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCancellation_queryNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
) -> jint {
    jni_util::guard(&mut env, -1, |_| {
        Ok(i32::from(acquire(handle)?.is_requested()))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCancellation_releaseNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        tokens()
            .lock()
            .map_err(|_| "cancellation registry poisoned")?
            .remove(&(handle as u64));
        Ok(())
    });
}

#[cfg(test)]
mod tests {
    use super::CancellationState;
    use std::sync::{Arc, Barrier};

    #[test]
    fn requests_are_one_way_and_visible_across_threads() {
        let state = Arc::new(CancellationState::default());
        assert!(!state.is_requested());
        let barrier = Arc::new(Barrier::new(2));
        let consumer = Arc::clone(&state);
        let reader = Arc::clone(&barrier);
        let worker = std::thread::spawn(move || {
            reader.wait();
            assert!(consumer.is_requested());
        });
        state.request();
        state.request();
        barrier.wait();
        worker.join().unwrap();
    }

    #[test]
    fn consumers_retain_state_and_independent_tokens_do_not_interfere() {
        let owner = Arc::new(CancellationState::default());
        let consumer = Arc::clone(&owner);
        let last = Arc::downgrade(&owner);
        let other = CancellationState::default();
        owner.request();
        drop(owner);
        assert!(consumer.is_requested());
        assert!(!other.is_requested());
        drop(consumer);
        assert!(last.upgrade().is_none());
    }
}
