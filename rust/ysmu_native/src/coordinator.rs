//! Consumer registration and the exclusive startup window. See modules/storage/src/coordinator.cc:23-149.
//! A real read transaction on the marker is required: BEGIN alone does not acquire a shared lock.
use crate::cache_index::{
    begin_layout, check_path, claim_storage, open_storage, same_file, set_journal, OpenError,
    OpenResult,
};
use crate::jni_util;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jlong};
use jni::JNIEnv;
use rusqlite::{params, Connection, Error, ErrorCode};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

type Result<T> = std::result::Result<T, String>;

// storage.proto:61-69 and database_file.h:25-37. Both use the unscoped, exact revision 1 schema.
const ADMISSION: (&str, i64) = ("admission.sqlite", 0x59534d06);
const CONSUMERS: (&str, i64) = ("consumers.sqlite", 0x59534d07);
const MARKER: &str = "CREATE TABLE marker(value INTEGER PRIMARY KEY CHECK(value=1)) STRICT";

fn busy(error: &Error) -> bool {
    matches!(
        error.sqlite_error_code(),
        Some(ErrorCode::DatabaseBusy | ErrorCode::DatabaseLocked)
    )
}

struct Marker {
    path: PathBuf,
    identity: fs::Metadata,
    db: Connection,
}

impl Marker {
    // database.cc:134-144,283-356. Only the name creator may initialize an empty file.
    fn open(root: &Path, (name, role): (&str, i64)) -> OpenResult<Self> {
        let path = root.join(name);
        let (created, identity) = claim_storage(&path)?;
        let mut marker = Self {
            db: open_storage(&path)?,
            path,
            identity,
        };
        marker.verify()?;
        let (tx, initialize) = begin_layout(&mut marker.db, created)?;
        if initialize {
            tx.execute_batch(MARKER)?;
            tx.execute("INSERT INTO marker VALUES(1)", [])?;
            tx.pragma_update(None, "application_id", role)?;
            tx.pragma_update(None, "user_version", 1)?;
        } else {
            let valid: bool = tx.query_row(
                "SELECT (SELECT application_id FROM pragma_application_id)=?1
                 AND (SELECT user_version FROM pragma_user_version)=1
                 AND (SELECT count(*) FROM sqlite_schema WHERE name NOT GLOB 'sqlite_*')=1
                 AND EXISTS(SELECT 1 FROM sqlite_schema WHERE name='marker' AND sql=?2)",
                params![role, MARKER],
                |row| row.get(0),
            )?;
            if !valid
                || tx.query_row("SELECT value FROM marker", [], |row| row.get::<_, i64>(0))? != 1
            {
                return Err("Invalid cache coordination database".into());
            }
        }
        tx.commit()?;
        // A WAL reader would not exclude BEGIN EXCLUSIVE.
        set_journal(&marker.db, false)?;
        marker.verify()?;
        Ok(marker)
    }

    fn verify(&self) -> Result<()> {
        check_path(&self.path)?;
        let now = fs::symlink_metadata(&self.path).map_err(|e| e.to_string())?;
        if !same_file(&self.identity, &now) {
            return Err("Cache coordination database replaced".into());
        }
        Ok(())
    }

    fn acquire_shared(&self) -> OpenResult<()> {
        self.db.execute_batch("BEGIN")?;
        match self
            .db
            .query_row("SELECT value FROM marker", [], |row| row.get::<_, i64>(0))
        {
            Ok(1) => Ok(()),
            other => {
                let _ = self.db.execute_batch("ROLLBACK");
                Err(other
                    .err()
                    .map_or_else(|| "Invalid consumer marker".into(), OpenError::from))
            }
        }
    }

    fn release(&self) -> OpenResult<()> {
        self.db.execute_batch("ROLLBACK")?;
        Ok(())
    }
}

#[derive(PartialEq)]
enum State {
    Shared,
    Exclusive,
    Broken,
}

struct Coordinator {
    // Drop consumers first, including on an unsuccessful restoration while admission is still held.
    consumers: Marker,
    admission: Marker,
    state: State,
}

impl Coordinator {
    // coordinator.cc:66-90 and CacheRootCoordinator.java:400-410. Both marker opens and the
    // registration transactions can contend. Java rechecks cancellation between bounded attempts.
    fn open(root: &Path) -> Result<Option<Self>> {
        match Self::register(root) {
            Ok(owner) => Ok(Some(owner)),
            Err(OpenError::Sql(error)) if busy(&error) => Ok(None),
            Err(error) => Err(error.into()),
        }
    }

    fn register(root: &Path) -> OpenResult<Self> {
        let admission = Marker::open(root, ADMISSION)?;
        admission.db.execute_batch("BEGIN IMMEDIATE")?;
        let consumers = Marker::open(root, CONSUMERS)?;
        consumers.acquire_shared()?;
        admission.release()?;
        Ok(Self {
            consumers,
            admission,
            state: State::Shared,
        })
    }

    // coordinator.cc:92-123. Admission contention leaves the existing SHARED reader intact.
    fn begin_cleanup(&mut self) -> Result<bool> {
        if self.state != State::Shared {
            return Err("Coordination unavailable".into());
        }
        self.state = State::Broken;
        self.admission.verify()?;
        self.consumers.verify()?;
        if let Err(error) = self.admission.db.execute_batch("BEGIN IMMEDIATE") {
            if busy(&error) {
                self.state = State::Shared;
                return Ok(false);
            }
            return Err(error.to_string());
        }
        self.consumers.release()?;
        // A peer will keep its registration for the lifetime of the process. Do not wait for it.
        self.consumers
            .db
            .busy_timeout(Duration::ZERO)
            .map_err(|e| e.to_string())?;
        if let Err(error) = self.consumers.db.execute_batch("BEGIN EXCLUSIVE") {
            self.restore()?;
            return if busy(&error) {
                Ok(false)
            } else {
                Err(error.to_string())
            };
        }
        self.state = State::Exclusive;
        Ok(true)
    }

    fn end_cleanup(&mut self) -> Result<()> {
        if self.state != State::Exclusive {
            return Err("No cleanup admission held".into());
        }
        self.restore()
    }

    // coordinator.cc:125-149. Restore first, then admit peers. A failed restoration keeps
    // admission held until the Java owner has sealed new work, drained existing users and closed us.
    fn restore(&mut self) -> Result<()> {
        self.state = State::Broken;
        self.admission.verify()?;
        self.consumers.verify()?;
        self.consumers
            .db
            .busy_timeout(Duration::from_millis(250))
            .map_err(|e| e.to_string())?;
        if !self.consumers.db.is_autocommit() {
            self.consumers.release()?;
        }
        self.consumers.acquire_shared()?;
        self.admission.release()?;
        self.state = State::Shared;
        Ok(())
    }
}

type Owners = Mutex<HashMap<jlong, Arc<Mutex<Coordinator>>>>;
static NEXT: AtomicU64 = AtomicU64::new(1);
fn owners() -> &'static Owners {
    static HANDLES: OnceLock<Owners> = OnceLock::new();
    HANDLES.get_or_init(Mutex::default)
}

fn access<T>(id: jlong, op: impl FnOnce(&mut Coordinator) -> Result<T>) -> Result<T> {
    let owner = owners()
        .lock()
        .map_err(|_| "Coordinator registry poisoned")?
        .get(&id)
        .cloned()
        .ok_or("Coordinator closed")?;
    let mut guard = owner.lock().map_err(|_| "Coordinator poisoned")?;
    op(&mut guard)
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheCoordinator_openNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    root: JString<'a>,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let root = jni_util::strict_string(env, &root)?;
        let Some(owner) = Coordinator::open(Path::new(&root))? else {
            return Ok(0);
        };
        let id = NEXT.fetch_add(1, Ordering::Relaxed) as jlong;
        owners()
            .lock()
            .map_err(|_| "Coordinator registry poisoned")?
            .insert(id, Arc::new(Mutex::new(owner)));
        Ok(id)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheCoordinator_beginNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jboolean {
    jni_util::guard(&mut env, 0, |_| {
        access(id, Coordinator::begin_cleanup).map(jboolean::from)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheCoordinator_endNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
) {
    jni_util::guard(&mut env, (), |_| access(id, Coordinator::end_cleanup))
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheCoordinator_closeNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        let closed = owners()
            .lock()
            .map_err(|_| "Coordinator registry poisoned")?
            .remove(&id);
        drop(closed);
        Ok(())
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn register(root: &Path) -> Coordinator {
        Coordinator::open(root)
            .unwrap()
            .expect("expected admission")
    }

    #[test]
    fn peer_rejection_preserves_both_read_transactions() {
        let dir = tempdir().unwrap();
        let mut first = register(dir.path());
        let mut peer = register(dir.path());
        for _ in 0..2 {
            assert!(!first.begin_cleanup().unwrap());
            assert!(!peer.begin_cleanup().unwrap());
            assert!(!first.consumers.db.is_autocommit());
            assert!(!peer.consumers.db.is_autocommit());
        }
        drop(peer);
        assert!(first.begin_cleanup().unwrap());
        assert!(Coordinator::open(dir.path()).unwrap().is_none());
        first.end_cleanup().unwrap();
        let mut next = register(dir.path());
        assert!(!next.begin_cleanup().unwrap());
        drop(first);
        assert!(next.begin_cleanup().unwrap());
        next.end_cleanup().unwrap();
    }

    #[test]
    fn marker_layout_contention_retries_and_releases_admission() {
        let dir = tempdir().unwrap();
        drop(register(dir.path()));
        for marker in [ADMISSION, CONSUMERS] {
            let blocker = Marker::open(dir.path(), marker).unwrap();
            blocker.db.execute_batch("BEGIN EXCLUSIVE").unwrap();
            assert!(Coordinator::open(dir.path()).unwrap().is_none());
            if marker == CONSUMERS {
                // A failed consumer read must drop the earlier admission transaction before retry.
                let probe = Marker::open(dir.path(), ADMISSION).unwrap();
                probe.db.execute_batch("BEGIN IMMEDIATE").unwrap();
                probe.release().unwrap();
            }
            blocker.release().unwrap();
            drop(register(dir.path()));
        }
    }

    #[test]
    fn empty_or_corrupt_marker_never_signals_contention() {
        for (name, _) in [ADMISSION, CONSUMERS] {
            let dir = tempdir().unwrap();
            let path = dir.path().join(name);
            for bytes in [b"".as_slice(), b"invalid marker data".as_slice()] {
                fs::write(&path, bytes).unwrap();
                assert!(Coordinator::open(dir.path()).is_err());
                assert_eq!(fs::read(&path).unwrap(), bytes);
            }
        }
    }

    #[test]
    fn competing_admission_does_not_drop_the_consumer() {
        let dir = tempdir().unwrap();
        let mut first = register(dir.path());
        let mut second = register(dir.path());
        let other = Marker::open(dir.path(), ADMISSION).unwrap();
        other.db.execute_batch("BEGIN IMMEDIATE").unwrap();
        assert!(!first.begin_cleanup().unwrap());
        assert!(!first.consumers.db.is_autocommit());
        other.release().unwrap();
        assert!(!second.begin_cleanup().unwrap());
    }

    #[test]
    fn failure_to_restore_seals_until_close() {
        let dir = tempdir().unwrap();
        let mut owner = register(dir.path());
        assert!(owner.begin_cleanup().unwrap());
        let invalid = dir.path().join("consumers.sqlite-journal");
        fs::create_dir(&invalid).unwrap();
        assert!(owner.end_cleanup().is_err());
        fs::remove_dir(invalid).unwrap();
        assert!(owner.begin_cleanup().is_err());
        assert!(owner.end_cleanup().is_err());
        assert!(Coordinator::open(dir.path()).unwrap().is_none());
        drop(owner);
        let mut replacement = register(dir.path());
        assert!(replacement.begin_cleanup().unwrap());
        replacement.end_cleanup().unwrap();
    }

    #[test]
    fn role_revision_and_marker_are_required() {
        let dir = tempdir().unwrap();
        drop(register(dir.path()));
        for (name, role) in [ADMISSION, CONSUMERS] {
            let db = open_storage(&dir.path().join(name)).unwrap();
            let mode: String = db
                .query_row("PRAGMA journal_mode", [], |row| row.get(0))
                .unwrap();
            assert_eq!(mode, "delete");
            db.pragma_update(None, "application_id", role + 1).unwrap();
            assert!(Coordinator::open(dir.path()).is_err());
            db.pragma_update(None, "application_id", role).unwrap();
            db.pragma_update(None, "user_version", 2).unwrap();
            assert!(Coordinator::open(dir.path()).is_err());
            db.pragma_update(None, "user_version", 1).unwrap();
            db.execute("DELETE FROM marker", []).unwrap();
            assert!(Coordinator::open(dir.path()).is_err());
            db.execute("INSERT INTO marker VALUES(1)", []).unwrap();
            drop(register(dir.path()));
        }
    }
}
