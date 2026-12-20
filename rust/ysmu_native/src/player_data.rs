//! Preferences business object ported from upstream d8bddc21 storage/player_data.cc:27-144
//! and storage/database.cc:88-115,186-311. SQLite owns the same STRICT schema and WAL files.
//! Java serializes operations/destruction; an Arc acquired by each JNI call protects active work.
use crate::cache_index::{
    begin_layout, check_path, claim_storage, open_storage, same_file, set_journal,
};
use crate::jni_util;
use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong};
use jni::JNIEnv;
use rusqlite::{params, Connection, TransactionBehavior};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

type Result<T> = std::result::Result<T, String>;
const MAX_BYTES: usize = 1024 * 1024;
// player_data.cc:27,110-121,362-389. The deployed blob envelope must fit the entire local
// layout or the entire 1 MiB address, including its length prefixes, identity and texture.
fn maximum_bytes(kind: i32) -> usize {
    match kind {
        0 => 3 + 32768 * (1 + 32 + 4),
        2 => 9 + u16::MAX as usize + 256 + MAX_BYTES,
        _ => MAX_BYTES,
    }
}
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
struct PlayerData {
    path: PathBuf,
    identity: fs::Metadata,
    connection: Connection,
}
impl PlayerData {
    fn open(root: &Path) -> Result<Self> {
        // database.cc:90-108,135-143,283-356. Only the exclusive creator initializes an empty
        // file. Peers must drop empty snapshots so the creator can commit within the busy budget.
        let path = root.join("preferences-c2.sqlite");
        let (created, identity) = claim_storage(&path)?;
        let mut connection = open_storage(&path)?;
        let current = fs::symlink_metadata(&path).map_err(|error| error.to_string())?;
        if !same_file(&identity, &current) {
            return Err("preference database changed before initialization".into());
        }
        {
            let (transaction, initialize) = begin_layout(&mut connection, created)?;
            if initialize {
                transaction
                    .execute_batch(SCHEMA)
                    .map_err(|e| e.to_string())?;
            } else {
                let application: i64 = transaction
                    .query_row("PRAGMA application_id", [], |row| row.get(0))
                    .map_err(|e| e.to_string())?;
                let revision: i64 = transaction
                    .query_row("PRAGMA user_version", [], |row| row.get(0))
                    .map_err(|e| e.to_string())?;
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
        set_journal(&connection, true)?;
        let owner = Self {
            path,
            identity,
            connection,
        };
        owner.verify()?;
        Ok(owner)
    }

    fn verify(&self) -> Result<()> {
        check_path(&self.path)?;
        let current = fs::symlink_metadata(&self.path).map_err(|error| error.to_string())?;
        if !same_file(&self.identity, &current) {
            return Err("preference database changed".into());
        }
        Ok(())
    }

    fn read(&self, player: &str, kind: i32, identity: &str) -> Result<Option<Vec<u8>>> {
        self.verify()?;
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
        self.verify()?;
        fact(player, kind, identity)?;
        if value.len() > maximum_bytes(kind) || updated < 0 {
            return Err("invalid player fact payload or event time".into());
        }
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        // player_data.cc:136-168. Re-check the stored representation under the writer lock.
        // The second read below also validates the new representation before commit.
        let previous = read_fact(&transaction, player, kind, identity)?;
        // player_data.cc:336-354,500-518. Recheck REPLACE under the writer lock. A peer can
        // change a row after the Java preflight. Only an explicit empty v1/v2 CLEAR discards
        // unreadable fields. FILL leaves an existing row untouched.
        if kind == 0 && !first && !matches!(value, [1, 0] | [2, 0, 0]) {
            if let Some(fields) = previous.as_deref() {
                roaming_fields(fields)?;
            }
        }
        let sql = if first {
            "INSERT INTO preferences(uuid,kind,identity,format,value,updated) VALUES(?,?,?,1,?,?) ON CONFLICT(uuid,kind,identity) DO NOTHING"
        } else {
            "INSERT INTO preferences(uuid,kind,identity,format,value,updated) VALUES(?,?,?,1,?,?) ON CONFLICT(uuid,kind,identity) DO UPDATE SET value=excluded.value,updated=excluded.updated"
        };
        // database.cc:246-250, player_data.cc:500-513. Only FILL may observe a competing winner.
        let written = transaction
            .execute(sql, params![player, kind, identity, value, updated])
            .map_err(|e| e.to_string())?;
        if !first && written != 1 {
            return Err("incomplete preference write".into());
        }
        let result = read_fact(&transaction, player, kind, identity)?;
        if result.is_none() {
            return Err("missing preference after write".into());
        }
        transaction.commit().map_err(|e| e.to_string())?;
        Ok(result)
    }
    // Upstream modules/storage/src/player_data.cc:490-523 reads and merges PATCH under the write
    // transaction. YSMU stores the fields in one v1/v2 blob instead of per-field rows.
    fn patch(&mut self, player: &str, identity: &str, patch: &[u8], updated: i64) -> Result<()> {
        self.verify()?;
        fact(player, 0, identity)?;
        if updated < 0 || patch.len() > maximum_bytes(0) {
            return Err("invalid roaming patch".into());
        }
        let mut changes = roaming_fields(patch)?;
        let transaction = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| error.to_string())?;
        let previous = read_fact(&transaction, player, 0, identity)?;
        let mut fields = match previous.as_deref() {
            Some(bytes) => roaming_fields(bytes)?,
            None => BTreeMap::new(),
        };
        fields.append(&mut changes);
        if fields.len() > 32768 {
            return Err("too many roaming fields".into());
        }
        let mut value = if fields.len() > 128 {
            let [hi, lo] = (fields.len() as u16).to_be_bytes();
            vec![2, hi, lo]
        } else {
            vec![1, fields.len() as u8]
        };
        for (name, number) in fields {
            value.push(name.len() as u8);
            value.extend_from_slice(name.as_bytes());
            value.extend_from_slice(&number.to_be_bytes());
        }
        if value.len() > maximum_bytes(0) {
            return Err("roaming patch exceeds storage limit".into());
        }
        let written = transaction
            .execute(
                "INSERT INTO preferences(uuid,kind,identity,format,value,updated) VALUES(?,0,?,1,?,?) \
                 ON CONFLICT(uuid,kind,identity) DO UPDATE SET value=excluded.value,updated=excluded.updated",
                params![player, identity, value, updated],
            )
            .map_err(|error| error.to_string())?;
        if written != 1 {
            return Err("incomplete roaming patch".into());
        }
        transaction.commit().map_err(|error| error.to_string())
    }
    fn page(&self, player: &str, kind: i32, after: &str) -> Result<Vec<u8>> {
        self.verify()?;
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
            let value = checked_value(row, kind, 1, 2, 3)?;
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

    // player_data.cc:476-486. Scan only identity keys in the requested family, never the payloads
    // of unrelated scopes. Java fetches the selected donor once after comparing semantic versions.
    fn page_roaming(&self, player: &str, after: &str, before: &str) -> Result<Vec<u8>> {
        self.verify()?;
        key(player)?;
        key(after)?;
        key(before)?;
        if player.len() != 36 {
            return Err("invalid roaming player".into());
        }
        let mut query = self
            .connection
            .prepare_cached(
                "SELECT identity FROM preferences WHERE uuid=? AND kind=0 \
                 AND identity>? AND identity<? ORDER BY identity LIMIT 64",
            )
            .map_err(|e| e.to_string())?;
        let mut rows = query
            .query(params![player, after, before])
            .map_err(|e| e.to_string())?;
        let mut result = vec![0u8; 4];
        let mut count = 0i32;
        while let Some(row) = rows.next().map_err(|e| e.to_string())? {
            let identity: String = row.get(0).map_err(|e| e.to_string())?;
            key(&identity)?;
            result.extend_from_slice(&(identity.len() as i32).to_be_bytes());
            result.extend_from_slice(identity.as_bytes());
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

// Keep the same bounds as PlayerPreferences.decodeRoaming; bad rows must survive a failed PATCH.
fn roaming_fields(bytes: &[u8]) -> Result<BTreeMap<&str, f32>> {
    let (count, mut bytes) = match bytes {
        [1, count, tail @ ..] if *count <= 128 => (*count as usize, tail),
        [2, hi, lo, tail @ ..] => (u16::from_be_bytes([*hi, *lo]) as usize, tail),
        _ => return Err("invalid roaming header".into()),
    };
    if count > 32768 {
        return Err("too many roaming fields".into());
    }
    let mut fields = BTreeMap::new();
    for _ in 0..count {
        let (&len, rest) = bytes.split_first().ok_or("missing roaming name")?;
        if !(1..=32).contains(&len) || rest.len() < len as usize + 4 {
            return Err("invalid roaming name length".into());
        }
        let (name, rest) = rest.split_at(len as usize);
        let name = std::str::from_utf8(name).map_err(|_| "invalid roaming name")?;
        let (number, rest) = rest
            .split_first_chunk::<4>()
            .ok_or("missing roaming value")?;
        let value = f32::from_be_bytes(*number);
        if name.contains('\0') || !value.is_finite() || fields.insert(name, value).is_some() {
            return Err("invalid roaming field".into());
        }
        bytes = rest;
    }
    if !bytes.is_empty() {
        return Err("trailing roaming bytes".into());
    }
    Ok(fields)
}

// player_data.cc:82-122. The 1.7 selection blob has two length-prefixed UTF-8 fields,
// then an optional address. Older v1 records end immediately after the texture.
fn selection_part(bytes: &[u8]) -> Result<(&str, &[u8])> {
    let (length, rest) = bytes.split_first_chunk::<2>().ok_or("short selection")?;
    let (text, rest) = rest
        .split_at_checked(u16::from_be_bytes(*length) as usize)
        .ok_or("short selection field")?;
    let text = std::str::from_utf8(text).map_err(|_| "invalid selection text")?;
    if text.contains('\0') {
        return Err("invalid selection field".into());
    }
    Ok((text, rest))
}

fn check_selection(value: &[u8]) -> Result<()> {
    let bytes = value
        .strip_prefix(&[1])
        .ok_or("invalid selection version")?;
    let (identity, bytes) = selection_part(bytes)?;
    let (texture, bytes) = selection_part(bytes)?;
    if identity.is_empty() || texture.len() > 256 {
        return Err("invalid local selection".into());
    }
    if !bytes.is_empty() {
        let (length, address) = bytes
            .split_first_chunk::<4>()
            .ok_or("short selection address")?;
        if address.len() != u32::from_be_bytes(*length) as usize
            || address.len() > MAX_BYTES
            || address.contains(&0)
            || std::str::from_utf8(address).is_err()
        {
            return Err("invalid selection address".into());
        }
    }
    Ok(())
}

fn checked_value(
    row: &rusqlite::Row,
    kind: i32,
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
    if format != 1 || value.len() > maximum_bytes(kind) || updated < 0 {
        return Err("uninterpretable player fact".into());
    }
    match kind {
        1 if !matches!(value, [0] | [1]) => return Err("invalid favourite".into()),
        2 => check_selection(value)?,
        3 if value.is_empty()
            || value.len() > 256
            || value.contains(&0)
            || std::str::from_utf8(value).is_err() =>
        {
            return Err("invalid texture".into());
        }
        _ => (),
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
        .map(|row| checked_value(row, kind, 0, 1, 2))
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
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_patchNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    player: JString<'a>,
    identity: JString<'a>,
    patch: JByteArray<'a>,
    updated: jlong,
) {
    jni_util::guard(&mut env, (), |env| {
        let player = jni_util::strict_string(env, &player)?;
        let identity = jni_util::strict_string(env, &identity)?;
        let patch = jni_util::read_bytes(env, &patch)?;
        let owner = owner(handle)?;
        let mut data = owner
            .lock()
            .map_err(|_| "player data connection poisoned")?;
        data.patch(&player, &identity, &patch, updated)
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
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativePlayerData_pageRoamingNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    player: JString<'a>,
    after: JString<'a>,
    before: JString<'a>,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let player = jni_util::strict_string(env, &player)?;
        let after = jni_util::strict_string(env, &after)?;
        let before = jni_util::strict_string(env, &before)?;
        let owner = owner(handle)?;
        let data = owner
            .lock()
            .map_err(|_| "player data connection poisoned")?;
        let page = data.page_roaming(&player, &after, &before)?;
        Ok(jni_util::new_bytes(env, &page)?.into_raw())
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

    fn patch_for(name: &str, value: f32) -> Vec<u8> {
        let mut field = vec![1, 1, name.len() as u8];
        field.extend_from_slice(name.as_bytes());
        field.extend_from_slice(&value.to_be_bytes());
        field
    }

    #[test]
    fn peer_waits_for_exclusive_creator_to_commit() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().join("preferences-c2.sqlite");
        let mut creator = Connection::open(path).unwrap();
        let tx = creator
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .unwrap();
        tx.execute_batch(SCHEMA).unwrap();
        tx.execute(
            "INSERT INTO preferences VALUES(?,1,'test',1,x'01',1)",
            [UUID],
        )
        .unwrap();
        std::thread::scope(|scope| {
            let peer = scope.spawn(|| PlayerData::open(root.path()));
            std::thread::sleep(std::time::Duration::from_millis(20));
            tx.commit().unwrap();
            let data = peer.join().unwrap().unwrap();
            assert_eq!(data.read(UUID, 1, "test").unwrap().unwrap(), [1]);
        });
    }

    #[test]
    fn future_compatible_revisions_preserve_data_but_wrong_epochs_are_rejected() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        data.put(UUID, 1, "test", &[1], 1, false).unwrap();
        data.connection
            .execute_batch(
                "ALTER TABLE preferences ADD COLUMN future TEXT DEFAULT 'kept';
                 PRAGMA user_version=9;",
            )
            .unwrap();
        drop(data);
        let mut data = PlayerData::open(root.path()).unwrap();
        assert_eq!(data.read(UUID, 1, "test").unwrap().unwrap(), [1]);
        data.put(UUID, 1, "test", &[0], 2, false).unwrap();
        let future: String = data
            .connection
            .query_row("SELECT future FROM preferences", [], |row| row.get(0))
            .unwrap();
        assert_eq!(future, "kept");
        data.connection
            .execute_batch("UPDATE storage_meta SET compatibility_epoch=4;")
            .unwrap();
        drop(data);
        assert!(PlayerData::open(root.path()).is_err());
        let original = Connection::open(root.path().join("preferences-c2.sqlite")).unwrap();
        let value: Vec<u8> = original
            .query_row("SELECT value FROM preferences", [], |row| row.get(0))
            .unwrap();
        assert_eq!(value, [0]);
    }

    #[test]
    fn invalid_sidecar_rejected_without_overwriting_existing_data() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        data.put(UUID, 1, "test", &[1], 1, false).unwrap();
        drop(data);
        let sidecar = root.path().join("preferences-c2.sqlite-wal");
        fs::create_dir(&sidecar).unwrap();
        assert!(PlayerData::open(root.path()).is_err());
        fs::remove_dir(&sidecar).unwrap();
        let data = PlayerData::open(root.path()).unwrap();
        assert_eq!(data.read(UUID, 1, "test").unwrap().unwrap(), [1]);
    }

    #[test]
    fn ignored_writes_never_report_success() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        let row = patch_for("x", 1.0);
        data.put(UUID, 0, "test", &row, 1, false).unwrap();
        data.connection
            .execute_batch(
                "CREATE TRIGGER ignore_write BEFORE INSERT ON preferences
                 BEGIN SELECT RAISE(IGNORE); END;",
            )
            .unwrap();
        assert!(data.put(UUID, 0, "new", &row, 1, true).is_err());
        assert!(data.put(UUID, 0, "test", &[1, 0], 2, false).is_err());
        assert!(data.patch(UUID, "test", &patch_for("x", 2.0), 2).is_err());
        assert_eq!(data.read(UUID, 0, "test").unwrap().unwrap(), row);
    }

    #[test]
    fn damaged_facts_are_not_overwritten_and_legacy_selections_stay_readable() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        let legacy = b"\x01\0\x03a/b\0\0";
        data.put(UUID, 2, "", legacy, 1, false).unwrap();
        assert_eq!(data.read(UUID, 2, "").unwrap().unwrap(), legacy);
        for (kind, id, damaged, valid) in [
            (1, "a/b", &[2u8][..], &[1u8][..]),
            (2, "", &[1, 0, 3, 0][..], &legacy[..]),
            (3, "a/b", &[0xff][..], &b"day"[..]),
        ] {
            data.connection
                .execute(
                    "INSERT OR REPLACE INTO preferences VALUES(?,?,?,1,?,1)",
                    params![UUID, kind, id, damaged],
                )
                .unwrap();
            assert!(data.read(UUID, kind, id).is_err());
            assert!(data.put(UUID, kind, id, valid, 2, false).is_err());
            let bytes: Vec<u8> = data
                .connection
                .query_row(
                    "SELECT value FROM preferences WHERE kind=?",
                    [kind],
                    |row| row.get(0),
                )
                .unwrap();
            assert_eq!(bytes, damaged);
        }
    }

    #[test]
    fn full_local_roaming_layout_fits_and_failed_growth_keeps_the_row() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        let mut snapshot = vec![2, 128, 0];
        for i in 0..32768 {
            snapshot.push(32);
            snapshot.extend_from_slice(format!("{i:032}").as_bytes());
            snapshot.extend_from_slice(&(i as f32).to_be_bytes());
        }
        assert_eq!(snapshot.len(), maximum_bytes(0));
        data.patch(UUID, "wide", &snapshot, 1).unwrap();
        assert!(data.patch(UUID, "wide", &patch_for("new", 1.0), 2).is_err());
        assert_eq!(data.read(UUID, 0, "wide").unwrap().unwrap(), snapshot);
    }

    #[test]
    fn concurrent_patches_preserve_independent_fields_and_widen_rows() {
        let root = tempfile::tempdir().unwrap();
        let mut first = PlayerData::open(root.path()).unwrap();
        let mut second = PlayerData::open(root.path()).unwrap();
        std::thread::scope(|scope| {
            for (index, owner) in [&mut first, &mut second].into_iter().enumerate() {
                scope.spawn(move || {
                    for n in (index..150).step_by(2) {
                        owner
                            .patch(UUID, "model", &patch_for(&n.to_string(), n as f32), 1)
                            .unwrap();
                    }
                });
            }
        });
        first
            .patch(UUID, "model", &patch_for("0", 123.0), 2)
            .unwrap();
        let bytes = second.read(UUID, 0, "model").unwrap().unwrap();
        assert_eq!(&bytes[..3], &[2, 0, 150]);
        let fields = roaming_fields(&bytes).unwrap();
        assert_eq!(fields.len(), 150);
        assert_eq!(fields["0"], 123.0);
        for n in 1..150 {
            assert_eq!(fields[n.to_string().as_str()], n as f32);
        }
    }

    #[test]
    fn patch_preserves_malformed_existing_row_and_rejects_invalid_changes() {
        let root = tempfile::tempdir().unwrap();
        let mut data = PlayerData::open(root.path()).unwrap();
        let valid = patch_for("x", 1.0);
        for invalid in [
            vec![1, 1],
            vec![2, 0, 0, 0],
            patch_for("x", f32::NAN),
            patch_for("", 1.0),
        ] {
            assert!(data.patch(UUID, "model", &invalid, 1).is_err());
            data.put(UUID, 0, "model", &invalid, 1, false).unwrap();
            assert!(data.patch(UUID, "model", &valid, 2).is_err());
            assert!(data.put(UUID, 0, "model", &valid, 2, false).is_err());
            assert_eq!(data.read(UUID, 0, "model").unwrap().unwrap(), invalid);
            data.put(UUID, 0, "model", &[1, 0], 3, false).unwrap();
        }
    }

    #[test]
    fn roaming_replacement_rechecks_a_peer_write_after_preflight() {
        let root = tempfile::tempdir().unwrap();
        let mut writer = PlayerData::open(root.path()).unwrap();
        let mut peer = PlayerData::open(root.path()).unwrap();
        let valid = patch_for("arm", 1.0);
        writer.put(UUID, 0, "a/b", &valid, 1, false).unwrap();
        assert_eq!(writer.read(UUID, 0, "a/b").unwrap().unwrap(), valid);
        let damaged = patch_for("arm", f32::NAN);
        peer.put(UUID, 0, "a/b", &damaged, 2, false).unwrap();
        assert!(writer.put(UUID, 0, "a/b", &valid, 3, false).is_err());
        assert!(writer.put(UUID, 0, "a/b", &[1, 0, 0], 3, false).is_err());
        assert_eq!(peer.read(UUID, 0, "a/b").unwrap().unwrap(), damaged);
        writer.put(UUID, 0, "a/b", &[2, 0, 0], 4, false).unwrap();
        assert_eq!(peer.read(UUID, 0, "a/b").unwrap().unwrap(), [2, 0, 0]);
    }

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

    #[test]
    fn donor_pages_use_exclusive_bounds_and_do_not_decode_payloads() {
        let root = tempfile::tempdir().unwrap();
        let data = PlayerData::open(root.path()).unwrap();
        for id in ["a/b", "a/b@", "a/b@1.2.3", "a/b@3.0.0", "a/bA", "other"] {
            data.connection
                .execute(
                    "INSERT INTO preferences VALUES(?,0,?,99,x'ff',1)",
                    params![UUID, id],
                )
                .unwrap();
        }
        let page = data.page_roaming(UUID, "a/b@1.2.3", "a/bA").unwrap();
        assert_eq!(page, b"\0\0\0\x01\0\0\0\x09a/b@3.0.0");
        assert!(data.read(UUID, 0, "a/b@3.0.0").is_err());
    }
}
