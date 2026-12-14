//! Preferences business object ported from upstream d8bddc21 storage/player_data.cc:27-144
//! and storage/database.cc:88-115,186-311. SQLite owns the same STRICT schema and WAL files.
//! Java serializes operations/destruction; an Arc acquired by each JNI call protects active work.
use crate::jni_util;
use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong};
use jni::JNIEnv;
use rusqlite::{params, Connection, OpenFlags, TransactionBehavior};
use std::collections::HashMap;
use std::fs::{self, OpenOptions};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

type Result<T> = std::result::Result<T, String>;
const MAX_BYTES: usize = 1024 * 1024;
const APPLICATION: i64 = 0x59534d01;
const SCHEMA: &str = "CREATE TABLE preferences(uuid TEXT NOT NULL,kind INTEGER NOT NULL,identity TEXT NOT NULL,format INTEGER NOT NULL,value BLOB NOT NULL,updated INTEGER NOT NULL,PRIMARY KEY(uuid,kind,identity)) STRICT; CREATE TABLE storage_meta(id INTEGER PRIMARY KEY CHECK(id=1),compatibility_epoch INTEGER NOT NULL CHECK(compatibility_epoch>0)) STRICT; INSERT INTO storage_meta VALUES(1,2); PRAGMA application_id=1498631425; PRAGMA user_version=1;";

fn key(value: &str) -> Result<()> {
    if value.len() > 4096 || value.contains(char::from(0)) {
        return Err("invalid business key representation".into());
    }
    Ok(())
}
fn fact(player: &str, kind: i32, identity: &str) -> Result<()> {
    key(player)?;
    key(identity)?;
    if player.len() != 36 || !(0..=3).contains(&kind) || (kind == 2) != identity.is_empty() {
        return Err("invalid player fact key representation".into());
    }
    Ok(())
}
fn location(path: &Path) -> Result<()> {
    let parent = fs::symlink_metadata(path.parent().ok_or("storage root missing")?)
        .map_err(|error| error.to_string())?;
    if !parent.file_type().is_dir() {
        return Err("storage root is not a real directory".into());
    }
    let target = fs::symlink_metadata(path).map_err(|error| error.to_string())?;
    if !target.file_type().is_file() {
        return Err("storage target is not a regular file".into());
    }
    Ok(())
}

struct PlayerData {
    path: PathBuf,
    connection: Connection,
}
impl PlayerData {
    fn open(root: &Path) -> Result<Self> {
        // As upstream ClaimCreation, only an exclusive creator may initialize an empty file.
        let path = root.join("preferences-c2.sqlite");
        let parent = fs::symlink_metadata(root).map_err(|error| error.to_string())?;
        if !parent.file_type().is_dir() {
            return Err("storage root is not a real directory".into());
        }
        let created = match OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(_) => true,
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => false,
            Err(error) => return Err(error.to_string()),
        };
        location(&path)?;
        let mut connection = Connection::open_with_flags(
            &path,
            OpenFlags::SQLITE_OPEN_READ_WRITE
                | OpenFlags::SQLITE_OPEN_NO_MUTEX
                | OpenFlags::SQLITE_OPEN_NOFOLLOW,
        )
        .map_err(|error| error.to_string())?;
        connection
            .busy_timeout(Duration::from_millis(250))
            .map_err(|error| error.to_string())?;
        connection.set_limit(
            rusqlite::limits::Limit::SQLITE_LIMIT_LENGTH,
            (4 * MAX_BYTES) as i32,
        );
        {
            let transaction = connection
                .transaction_with_behavior(if created {
                    TransactionBehavior::Immediate
                } else {
                    TransactionBehavior::Deferred
                })
                .map_err(|error| error.to_string())?;
            let application: i64 = transaction
                .query_row("PRAGMA application_id", [], |row| row.get(0))
                .map_err(|e| e.to_string())?;
            let revision: i64 = transaction
                .query_row("PRAGMA user_version", [], |row| row.get(0))
                .map_err(|e| e.to_string())?;
            let tables: i64 = transaction
                .query_row("SELECT count(*) FROM sqlite_schema", [], |row| row.get(0))
                .map_err(|e| e.to_string())?;
            if application == 0 && revision == 0 && tables == 0 {
                if !created {
                    return Err("existing uninitialized storage database".into());
                }
                transaction
                    .execute_batch(SCHEMA)
                    .map_err(|e| e.to_string())?;
            } else {
                if application != APPLICATION || revision < 1 {
                    return Err("storage role or revision mismatch".into());
                }
                validate_table(
                    &transaction,
                    "storage_meta",
                    &[
                        ("id", "INTEGER", 0, 1),
                        ("compatibility_epoch", "INTEGER", 1, 0),
                    ],
                    true,
                )?;
                validate_table(
                    &transaction,
                    "preferences",
                    &[
                        ("uuid", "TEXT", 1, 1),
                        ("kind", "INTEGER", 1, 2),
                        ("identity", "TEXT", 1, 3),
                        ("format", "INTEGER", 1, 0),
                        ("value", "BLOB", 1, 0),
                        ("updated", "INTEGER", 1, 0),
                    ],
                    false,
                )?;
                let mut metadata = transaction
                    .prepare("SELECT id,compatibility_epoch FROM storage_meta")
                    .map_err(|e| e.to_string())?;
                let mut rows = metadata.query([]).map_err(|e| e.to_string())?;
                let row = rows
                    .next()
                    .map_err(|e| e.to_string())?
                    .ok_or("storage metadata missing")?;
                if row.get::<_, i64>(0).map_err(|e| e.to_string())? != 1
                    || row.get::<_, i64>(1).map_err(|e| e.to_string())? != 2
                {
                    return Err("storage compatibility epoch mismatch".into());
                }
                if rows.next().map_err(|e| e.to_string())?.is_some() {
                    return Err("multiple storage metadata rows".into());
                }
            }
            transaction.commit().map_err(|error| error.to_string())?;
        }
        let mode: String = connection
            .query_row("PRAGMA journal_mode=WAL", [], |row| row.get(0))
            .map_err(|e| e.to_string())?;
        if mode != "wal" {
            return Err("required WAL journal unavailable".into());
        }
        connection
            .execute_batch(
                "PRAGMA synchronous=NORMAL; PRAGMA foreign_keys=ON; PRAGMA trusted_schema=OFF;",
            )
            .map_err(|e| e.to_string())?;
        Ok(Self { path, connection })
    }

    fn read(&self, player: &str, kind: i32, identity: &str) -> Result<Option<Vec<u8>>> {
        location(&self.path)?;
        fact(player, kind, identity)?;
        read_fact(&self.connection, player, kind, identity)
    }
    fn put(
        &mut self,
        player: &str,
        kind: i32,
        identity: &str,
        value: &[u8],
        updated: i64,
        first: bool,
    ) -> Result<Option<Vec<u8>>> {
        location(&self.path)?;
        fact(player, kind, identity)?;
        if value.len() > MAX_BYTES || updated < 0 {
            return Err("invalid player fact payload or event time".into());
        }
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        // Refuse to replace an unknown format, malformed blob or invalid timestamp.
        {
            let mut check = transaction.prepare_cached("SELECT format,typeof(value),length(value),updated FROM preferences WHERE uuid=? AND kind=? AND identity=?").map_err(|e| e.to_string())?;
            let mut rows = check
                .query(params![player, kind, identity])
                .map_err(|e| e.to_string())?;
            if let Some(row) = rows.next().map_err(|e| e.to_string())? {
                let format: i64 = row.get(0).map_err(|e| e.to_string())?;
                let ty: String = row.get(1).map_err(|e| e.to_string())?;
                let length: i64 = row.get(2).map_err(|e| e.to_string())?;
                let time: i64 = row.get(3).map_err(|e| e.to_string())?;
                if format != 1
                    || ty != "blob"
                    || length < 0
                    || length as usize > MAX_BYTES
                    || time < 0
                {
                    return Err("uninterpretable player fact".into());
                }
            }
        }
        let sql = if first {
            "INSERT INTO preferences(uuid,kind,identity,format,value,updated) VALUES(?,?,?,1,?,?) ON CONFLICT(uuid,kind,identity) DO NOTHING"
        } else {
            "INSERT INTO preferences(uuid,kind,identity,format,value,updated) VALUES(?,?,?,1,?,?) ON CONFLICT(uuid,kind,identity) DO UPDATE SET value=excluded.value,updated=excluded.updated"
        };
        transaction
            .execute(sql, params![player, kind, identity, value, updated])
            .map_err(|e| e.to_string())?;
        let result = read_fact(&transaction, player, kind, identity)?;
        transaction.commit().map_err(|e| e.to_string())?;
        Ok(result)
    }
    fn page(&self, player: &str, kind: i32, after: &str) -> Result<Vec<u8>> {
        location(&self.path)?;
        key(player)?;
        key(after)?;
        if player.len() != 36 || !(kind == 0 || kind == 1) {
            return Err("invalid player fact page".into());
        }
        let mut query = self.connection.prepare_cached("SELECT identity,format,value,updated FROM preferences WHERE uuid=? AND kind=? AND identity>? ORDER BY identity LIMIT 64").map_err(|e| e.to_string())?;
        let mut rows = query
            .query(params![player, kind, after])
            .map_err(|e| e.to_string())?;
        let mut result = vec![0u8; 4];
        let mut count = 0i32;
        let mut total = 0usize;
        while let Some(row) = rows.next().map_err(|e| e.to_string())? {
            let identity: String = row.get(0).map_err(|e| e.to_string())?;
            key(&identity)?;
            let value = checked_value(row, 1, 2, 3)?;
            if total + value.len() > MAX_BYTES && count > 0 {
                break;
            }
            total += value.len();
            result.extend_from_slice(&(identity.len() as i32).to_be_bytes());
            result.extend_from_slice(identity.as_bytes());
            result.extend_from_slice(&(value.len() as i32).to_be_bytes());
            result.extend_from_slice(&value);
            count += 1;
        }
        result[..4].copy_from_slice(&count.to_be_bytes());
        Ok(result)
    }
}

fn validate_table(
    connection: &Connection,
    table: &str,
    expected: &[(&str, &str, i32, i32)],
    exact: bool,
) -> Result<()> {
    let (strict, without_rowid): (i32, i32) = connection.query_row("SELECT strict,wr FROM pragma_table_list WHERE schema='main' AND name=? AND type='table'", [table], |row| Ok((row.get(0)?, row.get(1)?))).map_err(|e| e.to_string())?;
    if strict != 1 || without_rowid != 0 {
        return Err("missing or incompatible storage table".into());
    }
    let mut fields = connection
        .prepare("SELECT name,type,[notnull],pk,dflt_value,hidden FROM pragma_table_xinfo(?)")
        .map_err(|e| e.to_string())?;
    let mut rows = fields.query([table]).map_err(|e| e.to_string())?;
    let mut found = 0;
    let mut total = 0;
    while let Some(row) = rows.next().map_err(|e| e.to_string())? {
        total += 1;
        let name: String = row.get(0).map_err(|e| e.to_string())?;
        let pk: i32 = row.get(3).map_err(|e| e.to_string())?;
        if let Some(expected) = expected.iter().find(|v| v.0 == name) {
            let ty: String = row.get(1).map_err(|e| e.to_string())?;
            let not_null: i32 = row.get(2).map_err(|e| e.to_string())?;
            let hidden: i32 = row.get(5).map_err(|e| e.to_string())?;
            if ty != expected.1
                || not_null != expected.2
                || pk != expected.3
                || hidden != 0
                || exact
                    && !matches!(
                        row.get_ref(4).map_err(|e| e.to_string())?,
                        rusqlite::types::ValueRef::Null
                    )
            {
                return Err("incompatible storage column".into());
            }
            found += 1;
        } else if exact || pk != 0 {
            return Err("unknown storage key column".into());
        }
    }
    if found != expected.len() || exact && total != expected.len() {
        return Err("incomplete storage columns".into());
    }
    Ok(())
}

fn checked_value(
    row: &rusqlite::Row,
    format: usize,
    value: usize,
    updated: usize,
) -> Result<Vec<u8>> {
    let format: i64 = row.get(format).map_err(|e| e.to_string())?;
    let updated: i64 = row.get(updated).map_err(|e| e.to_string())?;
    let value = match row.get_ref(value).map_err(|e| e.to_string())? {
        rusqlite::types::ValueRef::Blob(value) => value,
        _ => return Err("invalid storage blob".into()),
    };
    if format != 1 || value.len() > MAX_BYTES || updated < 0 {
        return Err("uninterpretable player fact".into());
    }
    Ok(value.to_vec())
}
fn read_fact(
    connection: &Connection,
    player: &str,
    kind: i32,
    identity: &str,
) -> Result<Option<Vec<u8>>> {
    let mut query = connection
        .prepare_cached(
            "SELECT format,value,updated FROM preferences WHERE uuid=? AND kind=? AND identity=?",
        )
        .map_err(|e| e.to_string())?;
    let mut rows = query
        .query(params![player, kind, identity])
        .map_err(|e| e.to_string())?;
    rows.next()
        .map_err(|e| e.to_string())?
        .map(|row| checked_value(row, 0, 1, 2))
        .transpose()
}

static NEXT: AtomicU64 = AtomicU64::new(1);
static OWNERS: OnceLock<Mutex<HashMap<u64, Arc<Mutex<PlayerData>>>>> = OnceLock::new();
fn owners() -> &'static Mutex<HashMap<u64, Arc<Mutex<PlayerData>>>> {
    OWNERS.get_or_init(Mutex::default)
}
fn owner(handle: jlong) -> Result<Arc<Mutex<PlayerData>>> {
    owners()
        .lock()
        .map_err(|_| "player data registry poisoned")?
        .get(&(handle as u64))
        .cloned()
        .ok_or_else(|| "player data owner was released".into())
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_openNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    root: JString<'a>,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let root = jni_util::strict_string(env, &root)?;
        let data = PlayerData::open(Path::new(&root))?;
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        owners()
            .lock()
            .map_err(|_| "player data registry poisoned")?
            .insert(id, Arc::new(Mutex::new(data)));
        Ok(id as jlong)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_readNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    player: JString<'a>,
    kind: jint,
    identity: JString<'a>,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let player = jni_util::strict_string(env, &player)?;
        let identity = jni_util::strict_string(env, &identity)?;
        let owner = owner(handle)?;
        let data = owner
            .lock()
            .map_err(|_| "player data connection poisoned")?;
        match data.read(&player, kind, &identity)? {
            Some(value) => Ok(jni_util::new_bytes(env, &value)?.into_raw()),
            None => Ok(std::ptr::null_mut()),
        }
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_putNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    player: JString<'a>,
    kind: jint,
    identity: JString<'a>,
    value: JByteArray<'a>,
    updated: jlong,
    first: jboolean,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let player = jni_util::strict_string(env, &player)?;
        let identity = jni_util::strict_string(env, &identity)?;
        let value = jni_util::read_bytes(env, &value)?;
        let owner = owner(handle)?;
        let mut data = owner
            .lock()
            .map_err(|_| "player data connection poisoned")?;
        match data.put(&player, kind, &identity, &value, updated, first != 0)? {
            Some(value) => Ok(jni_util::new_bytes(env, &value)?.into_raw()),
            None => Ok(std::ptr::null_mut()),
        }
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_pageNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    player: JString<'a>,
    kind: jint,
    after: JString<'a>,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let player = jni_util::strict_string(env, &player)?;
        let after = jni_util::strict_string(env, &after)?;
        let owner = owner(handle)?;
        let data = owner
            .lock()
            .map_err(|_| "player data connection poisoned")?;
        Ok(jni_util::new_bytes(env, &data.page(&player, kind, &after)?)?.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_releaseNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        owners()
            .lock()
            .map_err(|_| "player data registry poisoned")?
            .remove(&(handle as u64));
        Ok(())
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    const UUID: &str = "00000000-0000-0000-0000-000000000001";
    #[test]
    fn reopen_and_insert_if_absent_preserve_complete_facts() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        assert!(data.read(UUID, 0, "author/model").unwrap().is_none());
        assert_eq!(
            data.put(UUID, 0, "author/model", b"first", 1, true)
                .unwrap()
                .unwrap(),
            b"first"
        );
        assert_eq!(
            data.put(UUID, 0, "author/model", b"second", 2, true)
                .unwrap()
                .unwrap(),
            b"first"
        );
        drop(data);
        let data = PlayerData::open(root.path()).unwrap();
        assert_eq!(
            data.read(UUID, 0, "author/model").unwrap().unwrap(),
            b"first"
        );
    }
    #[test]
    fn unknown_fact_format_is_preserved_on_write() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        data.connection
            .execute(
                "INSERT INTO preferences VALUES(?,0,'model',9,?,1)",
                params![UUID, b"opaque".as_slice()],
            )
            .unwrap();
        assert!(data.put(UUID, 0, "model", b"new", 2, false).is_err());
        let value: Vec<u8> = data
            .connection
            .query_row("SELECT value FROM preferences", [], |r| r.get(0))
            .unwrap();
        assert_eq!(value, b"opaque");
    }
    #[test]
    fn existing_empty_and_foreign_databases_are_never_initialized() {
        let root = tempfile::tempdir().unwrap();
        fs::write(root.path().join("preferences-c2.sqlite"), []).unwrap();
        assert!(PlayerData::open(root.path()).is_err());
        let root = tempfile::tempdir().unwrap();
        Connection::open(root.path().join("preferences-c2.sqlite"))
            .unwrap()
            .execute_batch("CREATE TABLE foreign_data(value TEXT);")
            .unwrap();
        assert!(PlayerData::open(root.path()).is_err());
    }
    #[test]
    fn pages_are_ordered_bounded_and_kinds_are_validated() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        for index in (0..70).rev() {
            data.put(UUID, 1, &format!("model{index:03}"), &[1], index, false)
                .unwrap();
        }
        let page = data.page(UUID, 1, "").unwrap();
        assert_eq!(i32::from_be_bytes(page[..4].try_into().unwrap()), 64);
        assert!(data.put(UUID, 2, "not-empty", &[], 0, false).is_err());
        assert!(data.put(UUID, 3, "model", &[], -1, false).is_err());
        assert!(data.page(UUID, 3, "").is_err());
    }
}
