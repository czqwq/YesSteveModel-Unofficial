//! Optional ABI 3 extension. Upstream modules/storage/src/{cache_catalog.cc:68-94,
//! cache_remote.cc:33-39,bake_index.cc:46-54,cache_queries.cc:206-237}.
//! YSMU's encrypted whole files and Java bake formats have their own database names and roles.
//! No path from a catalog, an index row or a peer is passed to SQLite.
use crate::jni_util;
use jni::objects::{JClass, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jobjectArray, jstring};
use jni::JNIEnv;
use rusqlite::{
    params, params_from_iter, types::ValueRef, Connection, OpenFlags, OptionalExtension,
    Transaction, TransactionBehavior,
};
use std::collections::{HashMap, HashSet};
use std::fmt::Write;
use std::fs::{self, OpenOptions};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

type Result<T> = std::result::Result<T, String>;
type Location<'a> = (&'a str, i64, &'a str);
const ROLES: [&str; 3] = ["catalog", "remote", "bake"];
const CATALOG: usize = 0;
const REMOTE: usize = 1;
const BAKE: usize = 2;
const MAXIMUM_ROWS: usize = 64;
const BUSY_BUDGET: Duration = Duration::from_millis(250);
const OBJECTS: &str = "CREATE TABLE objects(
 instance TEXT PRIMARY KEY CHECK(length(instance)=32),
 scope TEXT NOT NULL, key TEXT NOT NULL, version TEXT NOT NULL,
 size INTEGER NOT NULL CHECK(size>0), digest TEXT NOT NULL CHECK(length(digest)=64),
 live INTEGER NOT NULL CHECK(live IN (0,1)), container TEXT NOT NULL) STRICT";
const EXACT: &str = "CREATE UNIQUE INDEX exact ON objects(scope,key) WHERE live=1";
// bake_index.cc:46-52,177-180. The same key may coexist across bake versions until a full prune.
const BAKE_EXACT: &str = "CREATE UNIQUE INDEX exact ON objects(scope,key,version) WHERE live=1";
const RETIRED: &str = "CREATE INDEX retired ON objects(live,instance)";
// cache_catalog.cc:70-90,284-296 and cache_remote.cc:33-39,138-145. A source's container
// outlives its replaceable file. The 1.7 adapter groups identical converted files under
// their content key within one scope. Only a complete observation can remove a source.
const SCOPES: &str = "CREATE TABLE scopes(scope TEXT PRIMARY KEY,complete INTEGER NOT NULL CHECK(complete IN (0,1))) STRICT";
const SOURCES: &str = "CREATE TABLE sources(scope TEXT NOT NULL REFERENCES scopes(scope),
 key TEXT NOT NULL,container TEXT NOT NULL CHECK(length(container)>0),PRIMARY KEY(scope,key)) STRICT";
const REMOTE_REFS: &str = "CREATE TABLE sources(scope TEXT NOT NULL,
 key TEXT NOT NULL,container TEXT NOT NULL CHECK(length(container)>0),PRIMARY KEY(scope,key)) STRICT";
const CONTENT_SOURCES: &str = "CREATE INDEX content_sources ON sources(container)";
const COVERAGE: &str = "CREATE TABLE coverage(id INTEGER PRIMARY KEY CHECK(id=1),complete INTEGER NOT NULL CHECK(complete IN (0,1))) STRICT";
const UNKNOWN: u8 = 0;
const REFERENCED: u8 = 1;
const UNREFERENCED: u8 = 2;
const MAINTENANCE: &str = "CREATE TABLE maintenance(id INTEGER PRIMARY KEY CHECK(id=1),revision INTEGER NOT NULL CHECK(revision>=0),
 last_success INTEGER NOT NULL CHECK(last_success>=-1),remove_other INTEGER NOT NULL CHECK(remove_other IN (0,1))) STRICT";
const USAGE: &str =
    "CREATE TABLE usage(container TEXT PRIMARY KEY,seconds INTEGER NOT NULL) STRICT";

struct Index {
    path: PathBuf,
    identity: fs::Metadata,
    role: usize,
    db: Connection,
}

fn valid_hex(s: &str, length: usize) -> bool {
    s.len() == length && s.bytes().all(|c| matches!(c, b'0'..=b'9'|b'a'..=b'f'))
}

// database.cc:90-109,200-214. symlink_metadata alone can classify a Windows junction as a directory.
#[cfg(windows)]
fn reparse_point(attr: &fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    attr.file_attributes() & 0x400 != 0
}

#[cfg(not(windows))]
fn reparse_point(_: &fs::Metadata) -> bool {
    false
}

pub(crate) fn check_root(root: &Path) -> Result<()> {
    let attr = fs::symlink_metadata(root).map_err(|e| e.to_string())?;
    if !attr.is_dir() || reparse_point(&attr) {
        return Err("Invalid storage directory".into());
    }
    Ok(())
}

// database.cc:134-144. Exclusive creation is the only initialization authority. Capture
// the creator's own file identity before closing the handle and opening it through SQLite.
pub(crate) fn claim_storage(path: &Path) -> Result<(bool, fs::Metadata)> {
    check_root(path.parent().ok_or("Missing storage directory")?)?;
    let existing = || {
        let attr = fs::symlink_metadata(path)?;
        if !attr.is_file() || reparse_point(&attr) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "Invalid storage file",
            ));
        }
        Ok((false, attr))
    };
    match existing() {
        Ok(file) => return Ok(file),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
        Err(e) => return Err(e.to_string()),
    }
    // A missing main file cannot grant ownership of leftover journals. If a peer just
    // created the database, re-observe its primary file before deciding it is unavailable.
    for suffix in ["-wal", "-shm", "-journal"] {
        let mut name = path.as_os_str().to_owned();
        name.push(suffix);
        match fs::symlink_metadata(name) {
            Ok(_) => return existing().map_err(|e| e.to_string()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
            Err(error) => return Err(error.to_string()),
        }
    }
    match OpenOptions::new().write(true).create_new(true).open(path) {
        Ok(file) => Ok((true, file.metadata().map_err(|e| e.to_string())?)),
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
            existing().map_err(|e| e.to_string())
        }
        Err(e) => Err(e.to_string()),
    }
}

pub(crate) fn check_path(path: &Path) -> Result<()> {
    check_root(path.parent().ok_or("Missing storage directory")?)?;
    for suffix in ["", "-wal", "-shm", "-journal"] {
        let mut name = path.as_os_str().to_owned();
        name.push(suffix);
        match fs::symlink_metadata(name) {
            Ok(attr) if attr.is_file() && !reparse_point(&attr) => (),
            Err(e) if !suffix.is_empty() && e.kind() == std::io::ErrorKind::NotFound => (),
            _ => return Err("Invalid storage file or sidecar".into()),
        }
    }
    Ok(())
}

// Never open and close a second file descriptor to check identity on Unix. Doing so releases
// the process's POSIX locks. Windows SQLite opens without FILE_SHARE_DELETE.
pub(crate) fn same_file(original: &fs::Metadata, current: &fs::Metadata) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        original.dev() == current.dev() && original.ino() == current.ino()
    }
    #[cfg(not(unix))]
    {
        original.created().ok() == current.created().ok()
    }
}

// coordinator.cc:66-90. Registration distinguishes SQLite contention anywhere in Open from
// an invalid layout or an I/O failure. Other JNI owners still report the original error text.
#[derive(Debug)]
pub(crate) enum OpenError {
    Sql(rusqlite::Error),
    Other(String),
}

pub(crate) type OpenResult<T> = std::result::Result<T, OpenError>;

impl From<rusqlite::Error> for OpenError {
    fn from(error: rusqlite::Error) -> Self {
        Self::Sql(error)
    }
}

impl From<String> for OpenError {
    fn from(error: String) -> Self {
        Self::Other(error)
    }
}

impl From<&str> for OpenError {
    fn from(error: &str) -> Self {
        Self::Other(error.to_owned())
    }
}

impl From<OpenError> for String {
    fn from(error: OpenError) -> Self {
        match error {
            OpenError::Sql(error) => error.to_string(),
            OpenError::Other(message) => message,
        }
    }
}

// database.cc:28-42,68-73,283-293. Use the bundled SQLite VFS only for the current connection.
pub(crate) fn open_storage(path: &Path) -> OpenResult<Connection> {
    check_path(path)?;
    let flags = OpenFlags::SQLITE_OPEN_READ_WRITE
        | OpenFlags::SQLITE_OPEN_NOFOLLOW
        | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    #[cfg(windows)]
    let connection = {
        let absolute = std::path::absolute(path).map_err(|e| e.to_string())?;
        let name = absolute.to_str().ok_or("Invalid storage path")?;
        let native = if name.starts_with(r"\\?\") {
            name.to_owned()
        } else if let Some(unc) = name.strip_prefix(r"\\") {
            format!(r"\\?\UNC\{unc}")
        } else {
            format!(r"\\?\{name}")
        };
        Connection::open_with_flags_and_vfs(native, flags, "win32-longpath")
    };
    #[cfg(not(windows))]
    let connection = Connection::open_with_flags(path, flags);
    let db = connection?;
    db.busy_timeout(BUSY_BUDGET)?;
    db.set_limit(
        rusqlite::limits::Limit::SQLITE_LIMIT_LENGTH,
        4 * 1024 * 1024,
    )?;
    db.execute_batch("PRAGMA trusted_schema=OFF; PRAGMA foreign_keys=ON;")?;
    Ok(db)
}

fn number(db: &Connection, sql: &str) -> Result<i64> {
    db.query_row(sql, [], |row| row.get(0))
        .map_err(|e| e.to_string())
}

// database.cc:294-319. A peer can observe our CREATE_NEW before SQLite takes its first lock.
// Drop the empty snapshot before waiting. A timeout never confers initialization rights.
pub(crate) fn begin_layout(
    db: &mut Connection,
    created: bool,
) -> OpenResult<(Transaction<'_>, bool)> {
    let start = Instant::now();
    let behavior = if created {
        TransactionBehavior::Immediate
    } else {
        TransactionBehavior::Deferred
    };
    loop {
        let tx = Transaction::new_unchecked(db, behavior)?;
        let value = |sql| tx.query_row(sql, [], |row| row.get::<_, i64>(0));
        let empty = value("PRAGMA application_id")? == 0
            && value("PRAGMA user_version")? == 0
            && value("SELECT count(*) FROM sqlite_schema")? == 0;
        if !empty || created {
            return Ok((tx, empty));
        }
        tx.rollback()?;
        if start.elapsed() >= BUSY_BUDGET {
            return Err("Existing uninitialized storage database".into());
        }
        std::thread::sleep(Duration::from_millis(2));
    }
}

// database.cc:349-356, cache_catalog.cc:67, cache_remote.cc:32, bake_index.cc:45.
pub(crate) fn set_journal(db: &Connection, wal: bool) -> OpenResult<()> {
    let expected = if wal { "wal" } else { "delete" };
    let start = Instant::now();
    let read = |sql| db.query_row(sql, [], |row| row.get::<_, String>(0));
    loop {
        // SQLite can report BUSY without calling its busy handler if two openers both try
        // to upgrade a SHARED lock. Re-read the peer's committed mode before retrying.
        let mode = read("PRAGMA journal_mode").and_then(|mode| {
            if mode == expected {
                Ok(mode)
            } else if wal {
                read("PRAGMA journal_mode=WAL")
            } else {
                read("PRAGMA journal_mode=DELETE")
            }
        });
        match mode {
            Ok(value) if value == expected => break,
            Ok(_) => return Err("Required storage journal unavailable".into()),
            Err(error)
                if error.sqlite_error_code() == Some(rusqlite::ErrorCode::DatabaseBusy)
                    && start.elapsed() < BUSY_BUDGET =>
            {
                std::thread::sleep(Duration::from_millis(2))
            }
            Err(error) => return Err(error.into()),
        }
    }
    db.execute_batch("PRAGMA synchronous=NORMAL")?;
    Ok(())
}

// database.cc:200-203, cache_queries.cc:22-34. The port uses compact UUIDs for filenames,
// plus a byte count and a digest because the file contains the entire Java payload.
fn check_keys(keys: &[&str]) -> Result<()> {
    if keys
        .iter()
        .any(|key| key.len() > 4096 || key.contains('\0'))
    {
        return Err("Invalid cache key".into());
    }
    Ok(())
}

fn valid_location(instance: &str, size: i64, digest: &str) -> bool {
    valid_hex(instance, 32) && valid_hex(digest, 64) && (1..=i32::MAX as i64).contains(&size)
}

// NativeCacheIndex.Location.parse uses a positive decimal size without signs or leading zeroes.
fn chunk_location(wire: &str) -> Result<Location<'_>> {
    let (instance, rest) = wire.split_once(':').ok_or("Missing chunk instance")?;
    let (length, digest) = rest.split_once(':').ok_or("Missing chunk digest")?;
    if length.len() > 10 || !matches!(length.bytes().next(), Some(b'1'..=b'9')) {
        return Err("Invalid chunk size".into());
    }
    let size = length.parse::<i64>().map_err(|_| "Invalid chunk size")?;
    if !valid_location(instance, size, digest) {
        return Err("Bad shared file descriptor".into());
    }
    Ok((instance, size, digest))
}

fn descriptor(r: &rusqlite::Row) -> rusqlite::Result<String> {
    let instance: String = r.get(0)?;
    let size: i64 = r.get(1)?;
    let digest: String = r.get(2)?;
    // Reject malformed data before joining rows. In particular a newline must never create
    // another descriptor in the JNI retirement batch.
    if !valid_location(&instance, size, &digest) {
        let (column, field) = if !valid_hex(&instance, 32) {
            (0, rusqlite::types::Type::Text)
        } else if !(1..=i32::MAX as i64).contains(&size) {
            (1, rusqlite::types::Type::Integer)
        } else {
            (2, rusqlite::types::Type::Text)
        };
        return Err(rusqlite::Error::FromSqlConversionFailure(
            column,
            field,
            "Invalid shared file descriptor".into(),
        ));
    }
    Ok(format!("{instance}:{size}:{digest}"))
}

fn read_maintenance(db: &Connection) -> Result<String> {
    let (revision, last, pending): (i64, i64, i64) = db
        .query_row(
            "SELECT revision,last_success,remove_other FROM maintenance WHERE id=1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .map_err(|e| e.to_string())?;
    if revision < 0 || last < -1 || !(0..=1).contains(&pending) {
        return Err("Invalid maintenance state".into());
    }
    Ok(format!("{revision}:{last}:{pending}"))
}

fn read_coverage(db: &Connection) -> Result<bool> {
    match number(db, "SELECT complete FROM coverage WHERE id=1")? {
        0 => Ok(false),
        1 => Ok(true),
        _ => Err("Invalid reference coverage".into()),
    }
}

// database.cc:111-132,255-281 and cache_catalog.cc:38-61. The private 1.7 schema has one
// exact revision. Compare its own DDL, including partial-index predicates and CHECK constraints.
fn layout(db: &Connection, role: usize, initialize: bool) -> Result<()> {
    let application_id = 0x59554d10_i64 + role as i64;
    let exact = if role == BAKE { BAKE_EXACT } else { EXACT };
    let schema = [OBJECTS, exact, RETIRED]
        .into_iter()
        .chain((role != BAKE).then_some(COVERAGE))
        .chain((role == CATALOG).then_some(SCOPES))
        .chain((role == CATALOG).then_some(SOURCES))
        .chain((role == REMOTE).then_some(REMOTE_REFS))
        .chain((role != BAKE).then_some(CONTENT_SOURCES))
        .chain((role == CATALOG).then_some(MAINTENANCE))
        .chain((role == REMOTE).then_some(USAGE));
    if initialize {
        for definition in schema {
            db.execute_batch(definition).map_err(|e| e.to_string())?;
        }
        if role != BAKE {
            db.execute("INSERT INTO coverage VALUES(1,0)", [])
                .map_err(|e| e.to_string())?;
        }
        if role == CATALOG {
            db.execute("INSERT INTO maintenance VALUES(1,0,-1,0)", [])
                .map_err(|e| e.to_string())?;
        }
        db.pragma_update(None, "application_id", application_id)
            .map_err(|e| e.to_string())?;
        db.pragma_update(None, "user_version", 1)
            .map_err(|e| e.to_string())?;
        return Ok(());
    }

    if number(db, "PRAGMA application_id")? != application_id
        || number(db, "PRAGMA user_version")? != 1
        || number(
            db,
            "SELECT count(*) FROM sqlite_schema WHERE name NOT GLOB 'sqlite_*'",
        )? != schema.clone().count() as i64
    {
        return Err("Cache storage role or schema mismatch".into());
    }
    let mut check = db
        .prepare("SELECT count(*) FROM sqlite_schema WHERE sql=?")
        .map_err(|e| e.to_string())?;
    for definition in schema {
        let count: i64 = check
            .query_row([definition], |row| row.get(0))
            .map_err(|e| e.to_string())?;
        if count != 1 {
            return Err("Invalid cache storage schema".into());
        }
    }
    if role != BAKE {
        if number(db, "SELECT count(*) FROM coverage")? != 1 {
            return Err("Missing or duplicate reference coverage".into());
        }
        read_coverage(db)?;
    }
    if role == CATALOG {
        if number(db, "SELECT count(*) FROM maintenance")? != 1 {
            return Err("Missing or duplicate maintenance state".into());
        }
        read_maintenance(db)?;
    }
    Ok(())
}

impl Index {
    // database.cc:134-144. Only the handle that exclusively created the file can initialize it.
    fn open(root: &Path, role: usize) -> Result<Self> {
        Self::open_path(root, role, true)
    }

    fn open_path(root: &Path, role: usize, create: bool) -> Result<Self> {
        let name = ROLES.get(role).ok_or("Invalid cache role")?;
        let path = root.join(format!("{name}-c1.sqlite"));
        // CachePruner.java:56-61,97-101,249-253. Observing a required authority must not
        // manufacture an empty one. open_storage also omits SQLITE_OPEN_CREATE.
        let (created, identity) = if create {
            claim_storage(&path)?
        } else {
            check_path(&path)?;
            (
                false,
                fs::symlink_metadata(&path).map_err(|e| e.to_string())?,
            )
        };
        let mut db = open_storage(&path)?;
        if !same_file(
            &identity,
            &fs::symlink_metadata(&path).map_err(|e| e.to_string())?,
        ) {
            return Err("Cache database replaced during open".into());
        }
        let (tx, initialize) = begin_layout(&mut db, created)?;
        layout(&tx, role, initialize)?;
        tx.commit().map_err(|e| e.to_string())?;
        set_journal(&db, role != BAKE)?;
        let index = Self {
            path,
            identity,
            role,
            db,
        };
        index.verify()?;
        Ok(index)
    }

    fn verify(&self) -> Result<()> {
        check_path(&self.path)?;
        let now = fs::symlink_metadata(&self.path).map_err(|e| e.to_string())?;
        if !same_file(&self.identity, &now) {
            return Err("Cache database replaced".into());
        }
        Ok(())
    }

    fn lookup(&self, scope: &str, key: &str, version: &str) -> Result<Option<String>> {
        check_keys(&[scope, key, version])?;
        self.db
            .query_row(
                "SELECT instance,size,digest FROM objects
                 WHERE live=1 AND scope=? AND key=? AND version=?",
                params![scope, key, version],
                descriptor,
            )
            .optional()
            .map_err(|e| e.to_string())
    }

    fn check_chunk_page(&self, version: &str, keys: &[String]) -> Result<()> {
        if self.role != REMOTE || version.is_empty() || !(1..=MAXIMUM_ROWS).contains(&keys.len()) {
            return Err("Invalid remote chunk batch".into());
        }
        check_keys(&[version])?;
        for key in keys {
            check_keys(&[key])?;
            if key.is_empty() {
                return Err("Empty chunk key".into());
            }
        }
        Ok(())
    }

    // RemoteModelStore.java:575-607, cache_remote.cc:99-110, cache_queries.cc:180-213.
    // Only the bounded ordinals enter the SQL. A left join keeps duplicate keys and misses
    // at their input positions, all in one snapshot of the port's versioned objects.
    fn lookup_chunks(&mut self, version: &str, keys: &[String]) -> Result<Vec<String>> {
        self.check_chunk_page(version, keys)?;
        let mut sql = String::from("WITH keys(idx,key) AS (VALUES ");
        for ordinal in 0..keys.len() {
            if ordinal != 0 {
                sql.push(',');
            }
            write!(sql, "({ordinal},?)").map_err(|e| e.to_string())?;
        }
        sql.push_str(
            ") SELECT o.instance,o.size,o.digest FROM keys LEFT JOIN objects o
             ON o.scope='chunk' AND o.key=keys.key AND o.live=1 AND o.version=? ORDER BY keys.idx",
        );
        let tx = self.db.transaction().map_err(|e| e.to_string())?;
        let page = tx
            .prepare_cached(&sql)
            .map_err(|e| e.to_string())?
            .query_map(
                params_from_iter(keys.iter().map(String::as_str).chain([version])),
                |row| match row.get_ref(0)? {
                    ValueRef::Null => Ok(String::new()),
                    _ => descriptor(row),
                },
            )
            .map_err(|e| e.to_string())?
            .collect::<rusqlite::Result<Vec<_>>>()
            .map_err(|e| e.to_string())?;
        if page.len() != keys.len() {
            return Err("Incomplete remote chunk lookup".into());
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(page)
    }

    // RemoteChunkWrites.java:100-148, cache_remote.cc:112-125, cache_queries.cc:215-236.
    // The upstream map owns one staged file per key. On 1.7 each immutable replacement
    // must retire the previous instance in that same transaction for later cleanup.
    fn publish_chunks(
        &mut self,
        version: &str,
        keys: &[String],
        locations: &[String],
    ) -> Result<()> {
        self.check_chunk_page(version, keys)?;
        if keys.len() != locations.len() {
            return Err("Mismatched remote chunk batch".into());
        }
        let mut seen_keys = HashSet::with_capacity(keys.len());
        let mut instances = HashSet::with_capacity(keys.len());
        let mut rows = Vec::with_capacity(keys.len());
        for (key, wire) in keys.iter().zip(locations) {
            let location = chunk_location(wire)?;
            if !seen_keys.insert(key) || !instances.insert(location.0) {
                return Err("Duplicate remote chunk publication".into());
            }
            rows.push((key.as_str(), location));
        }
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        Self::replace_objects(&tx, REMOTE, "chunk", version, "", rows)?;
        tx.commit().map_err(|e| e.to_string())
    }

    fn publish(
        &mut self,
        scope: &str,
        key: &str,
        version: &str,
        instance: &str,
        size: i64,
        digest: &str,
    ) -> Result<()> {
        self.publish_with_container(scope, key, version, (instance, size, digest), "")
    }

    // cache_remote.cc:142-145, bake_index.cc:165-205. A failed replacement must preserve
    // the previous production and its reference together.
    fn publish_with_container(
        &mut self,
        scope: &str,
        key: &str,
        version: &str,
        (instance, size, digest): (&str, i64, &str),
        container: &str,
    ) -> Result<()> {
        check_keys(&[scope, key, version, container])?;
        if !valid_location(instance, size, digest) {
            return Err("Bad shared file descriptor".into());
        }
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        Self::replace_objects(
            &tx,
            self.role,
            scope,
            version,
            container,
            [(key, (instance, size, digest))],
        )?;
        if self.role != BAKE && !container.is_empty() {
            if self.role == CATALOG {
                tx.execute(
                    "INSERT INTO scopes(scope,complete) VALUES(?,0) ON CONFLICT(scope) DO NOTHING",
                    [scope],
                )
                .map_err(|e| e.to_string())?;
            }
            tx.execute(
                "INSERT INTO sources(scope,key,container) VALUES(?,?,?)
                 ON CONFLICT(scope,key) DO UPDATE SET container=excluded.container",
                params![scope, key, container],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())
    }

    fn replace_objects<'a>(
        tx: &Transaction<'_>,
        role: usize,
        scope: &str,
        version: &str,
        container: &str,
        rows: impl IntoIterator<Item = (&'a str, Location<'a>)>,
    ) -> Result<()> {
        let mut retire = tx
            .prepare_cached(if role == BAKE {
                "UPDATE objects SET live=0 WHERE live=1 AND scope=? AND key=? AND version=?"
            } else {
                "UPDATE objects SET live=0 WHERE live=1 AND scope=? AND key=?"
            })
            .map_err(|e| e.to_string())?;
        let mut insert = tx
            .prepare_cached(
                "INSERT INTO objects(instance,scope,key,version,size,digest,live,container)
                 VALUES(?,?,?,?,?,?,1,?)",
            )
            .map_err(|e| e.to_string())?;
        for (key, (instance, size, digest)) in rows {
            if role == BAKE {
                retire.execute(params![scope, key, version])
            } else {
                retire.execute(params![scope, key])
            }
            .map_err(|e| e.to_string())?;
            if insert
                .execute(params![
                    instance, scope, key, version, size, digest, container
                ])
                .map_err(|e| e.to_string())?
                != 1
            {
                return Err("Incomplete cache publication".into());
            }
        }
        Ok(())
    }

    // CachePruner.java:65-79. Neither the existence of an index nor an empty table proves
    // coverage. Only the startup owner holding the cleanup window can supply this fact.
    fn set_references_complete(&self, complete: bool) -> Result<()> {
        if self.role == BAKE {
            return Err("Bake indexes do not own source references".into());
        }
        let changed = self
            .db
            .execute(
                "UPDATE coverage SET complete=? WHERE id=1 AND complete IN (0,1)",
                [complete],
            )
            .map_err(|e| e.to_string())?;
        if changed != 1 {
            return Err("Missing or corrupt reference coverage".into());
        }
        Ok(())
    }

    // cache_queries.cc:238-272, cache_catalog.cc:476-483, cache_remote.cc:172-177. All
    // answers, including repeated keys, use the same snapshot as the coverage read. 1.7
    // commits each source as a whole file, preserving references from unobserved scopes.
    fn references_many(&mut self, containers: &[String]) -> Result<Vec<u8>> {
        if self.role == BAKE || !(1..=MAXIMUM_ROWS).contains(&containers.len()) {
            return Err("Invalid reference batch".into());
        }
        let tx = self.db.transaction().map_err(|e| e.to_string())?;
        let complete = read_coverage(&tx)?
            && (self.role != CATALOG
                || number(&tx, "SELECT count(*) FROM scopes WHERE complete<>1")? == 0);
        let absent = if complete { UNREFERENCED } else { UNKNOWN };
        let mut results = Vec::with_capacity(containers.len());
        {
            let mut query = tx
                .prepare("SELECT EXISTS(SELECT 1 FROM sources WHERE container=?)")
                .map_err(|e| e.to_string())?;
            for container in containers {
                check_keys(&[container])?;
                if container.is_empty() {
                    return Err("Empty reference key".into());
                }
                let present: bool = query
                    .query_row([container], |row| row.get(0))
                    .map_err(|e| e.to_string())?;
                results.push(if present { REFERENCED } else { absent });
            }
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(results)
    }

    // bake_index.cc:209-218 and CachePruner.java:153-162,213-224. Return every
    // production, even those with no known container. The cleanup owner must check retention
    // before applying a version rule. Retired entries use the separate queue.
    fn page_bakes(&self, after: &str) -> Result<Vec<[String; 4]>> {
        if self.role != BAKE || (!after.is_empty() && !valid_hex(after, 32)) {
            return Err("Invalid bake page cursor".into());
        }
        let mut query = self
            .db
            .prepare(
                "SELECT instance,size,digest,container,scope,version FROM objects
                 WHERE instance>? ORDER BY instance LIMIT ?",
            )
            .map_err(|e| e.to_string())?;
        let mut rows = query
            .query(params![after, MAXIMUM_ROWS as i64])
            .map_err(|e| e.to_string())?;
        let mut page = Vec::new();
        while let Some(row) = rows.next().map_err(|e| e.to_string())? {
            let container: String = row.get(3).map_err(|e| e.to_string())?;
            let scope: String = row.get(4).map_err(|e| e.to_string())?;
            let version: String = row.get(5).map_err(|e| e.to_string())?;
            check_keys(&[&container, &scope, &version])?;
            page.push([
                descriptor(row).map_err(|e| e.to_string())?,
                container,
                scope,
                version,
            ]);
        }
        Ok(page)
    }

    // cache_queries.cc:125-149. A non-reusable object remains owned until forgotten.
    // A missing, mismatched or duplicate location rejects the entire page.
    fn revoke_page(&mut self, page: &[String]) -> Result<()> {
        if self.role != BAKE || !(1..=MAXIMUM_ROWS).contains(&page.len()) {
            return Err("Invalid bake revocation batch".into());
        }
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        {
            let mut seen = HashSet::with_capacity(page.len());
            let mut revoke = tx
                .prepare(
                    "UPDATE objects SET live=0
                     WHERE instance=? AND size=? AND digest=?",
                )
                .map_err(|e| e.to_string())?;
            for entry in page {
                let mut fields = entry.splitn(3, ':');
                let instance = fields.next().ok_or("Missing instance")?;
                let size = fields
                    .next()
                    .and_then(|v| v.parse::<i64>().ok())
                    .ok_or("Invalid size")?;
                let digest = fields.next().ok_or("Missing digest")?;
                if !valid_location(instance, size, digest) || !seen.insert(instance) {
                    return Err("Invalid bake descriptor".into());
                }
                if revoke
                    .execute(params![instance, size, digest])
                    .map_err(|e| e.to_string())?
                    != 1
                {
                    return Err("Bake page no longer current".into());
                }
            }
        }
        tx.commit().map_err(|e| e.to_string())
    }

    // cache_queries.cc:125-149. A failing read may have raced a replacement for the same key.
    fn retire_exact(&self, instance: &str, size: i64, digest: &str) -> Result<bool> {
        if !valid_location(instance, size, digest) {
            return Err("Bad shared file descriptor".into());
        }
        self.db
            .execute(
                "UPDATE objects SET live=0 WHERE live=1 AND instance=? AND size=? AND digest=?",
                params![instance, size, digest],
            )
            .map(|changed| changed == 1)
            .map_err(|e| e.to_string())
    }

    fn observed_names(
        &mut self,
        scope: &str,
        live: &str,
        snapshot: bool,
    ) -> Result<Transaction<'_>> {
        if self.role != CATALOG {
            return Err("Not a conversion catalog".into());
        }
        check_keys(&[scope])?;
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        tx.execute_batch(
            "CREATE TEMP TABLE IF NOT EXISTS observed(key TEXT PRIMARY KEY,expected TEXT,
             instance TEXT,size INTEGER,digest TEXT,container TEXT) STRICT;
             DELETE FROM temp.observed;",
        )
        .map_err(|e| e.to_string())?;
        {
            let mut insert = tx
                .prepare("INSERT INTO temp.observed VALUES(?,?,?,?,?,?)")
                .map_err(|e| e.to_string())?;
            for record in live.lines() {
                let mut fields = record.splitn(6, ':');
                let key = fields.next().unwrap_or_default();
                if key.len() != 32 || !key.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return Err("Invalid converted cache name".into());
                }
                if !snapshot && key != record {
                    return Err("Invalid converted cache name".into());
                }
                let expected = fields.next().unwrap_or_default();
                let instance = fields.next().unwrap_or_default();
                let size = fields.next().and_then(|n| n.parse().ok()).unwrap_or(0);
                let digest = fields.next().unwrap_or_default();
                let container = fields.next().unwrap_or_default();
                if snapshot {
                    if !valid_location(instance, size, digest)
                        || (!expected.is_empty() && !valid_hex(expected, 32))
                        || container.is_empty()
                    {
                        return Err("Invalid conversion observation".into());
                    }
                    check_keys(&[container])?;
                }
                insert
                    .execute(params![key, expected, instance, size, digest, container])
                    .map_err(|e| e.to_string())?;
            }
        }
        Ok(tx)
    }

    // ReloadableModelCatalog.java:485-511, cache_catalog.cc:284-328,375-411. Replace the
    // observed scope on every full publication, including a reload of identical bytes. On 1.7
    // the snapshot is a separate immutable object. Its instance and all verified conversions
    // must still match in this transaction before any previous source may be detached.
    fn publish_snapshot(
        &mut self,
        scope: &str,
        version: &str,
        expected: &str,
        (instance, size, digest): (&str, i64, &str),
        live: &str,
    ) -> Result<bool> {
        check_keys(&[version])?;
        if !valid_hex(scope, 64)
            || version.is_empty()
            || (!expected.is_empty() && !valid_hex(expected, 32))
            || !valid_location(instance, size, digest)
        {
            return Err("Invalid snapshot descriptor".into());
        }
        let tx = self.observed_names(scope, live, true)?;
        let current: Option<(String, i64, String)> = tx
            .query_row(
                "SELECT instance,size,digest FROM objects
                 WHERE scope='sources' AND key=? AND version=? AND live=1",
                params![scope, version],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if current.as_ref().map_or("", |row| row.0.as_str()) != expected {
            return Ok(false);
        }
        let changed: bool = tx
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM temp.observed r LEFT JOIN objects o
                 ON o.scope=? AND o.key=r.key AND o.version=? AND o.live=1
                 WHERE coalesce(o.instance,'')<>r.expected OR (r.instance=r.expected AND
                 (o.size<>r.size OR o.digest<>r.digest OR o.container NOT IN ('',r.container))))",
                params![scope, version],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?;
        if changed {
            return Ok(false);
        }
        if expected == instance {
            if !matches!(current, Some((_, n, hash)) if n == size && hash == digest) {
                return Ok(false);
            }
        } else {
            tx.execute(
                "UPDATE objects SET live=0 WHERE live=1 AND scope='sources' AND key=?",
                [scope],
            )
            .map_err(|e| e.to_string())?;
            if tx
                .execute(
                    "INSERT INTO objects(instance,scope,key,version,size,digest,live,container)
                     VALUES(?,'sources',?,?,?,?,1,'')",
                    params![instance, scope, version, size, digest],
                )
                .map_err(|e| e.to_string())?
                != 1
            {
                return Err("Incomplete catalog publication".into());
            }
        }
        // cache_catalog.cc:286-328. Publish the entire set of staged conversions with their
        // references. An old scope still sees its previous files if any one production fails.
        tx.execute(
            "UPDATE objects SET live=0 WHERE live=1 AND scope=? AND key IN
             (SELECT key FROM temp.observed WHERE instance<>expected)",
            [scope],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "INSERT INTO objects(instance,scope,key,version,size,digest,live,container)
             SELECT instance,?,key,?,size,digest,1,container FROM temp.observed WHERE instance<>expected",
            params![scope, version],
        )
        .map_err(|e| e.to_string())?;
        // A verified hit in a catalog made through the older publish ABI may have no container.
        // Attach it with this snapshot so a later finish_scan can also recover the reference.
        tx.execute(
            "UPDATE objects SET container=(SELECT r.container FROM temp.observed r WHERE r.key=objects.key)
             WHERE scope=? AND live=1 AND container='' AND key IN (SELECT key FROM temp.observed)",
            [scope],
        )
        .map_err(|e| e.to_string())?;
        Self::reconcile_sources(&tx, scope, false)?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(true)
    }

    fn reconcile_sources(tx: &Transaction<'_>, scope: &str, complete: bool) -> Result<()> {
        tx.execute(
            "INSERT INTO scopes(scope,complete) VALUES(?,?)
             ON CONFLICT(scope) DO UPDATE SET complete=1 WHERE excluded.complete=1",
            params![scope, complete],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM sources WHERE scope=? AND key NOT IN (SELECT key FROM temp.observed)",
            [scope],
        )
        .map_err(|e| e.to_string())?;
        // A previous scan may have finished its source reconciliation and then failed before
        // revocation. A verified hit in this scan re-attaches that production without a rewrite.
        tx.execute(
            "INSERT INTO sources(scope,key,container)
             SELECT scope,key,container FROM objects WHERE scope=? AND live=1 AND container<>''
             AND key IN (SELECT key FROM temp.observed)
             ON CONFLICT(scope,key) DO UPDATE SET container=excluded.container
             WHERE sources.container<>excluded.container",
            [scope],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // ConvertedSourceIndexStore.java:155-193, CachePruner.java:97-123. Only the cleanup owner
    // can establish coverage. This operation never revokes files.
    fn finish_scan(&mut self, scope: &str, live: &str) -> Result<()> {
        let tx = self.observed_names(scope, live, false)?;
        Self::reconcile_sources(&tx, scope, true)?;
        tx.commit().map_err(|e| e.to_string())
    }

    // CachePruner.java:119-196. Only an observed conversion scope may revoke absent productions.
    fn retire_missing(&mut self, scope: &str, live: &str) -> Result<()> {
        let tx = self.observed_names(scope, live, false)?;
        tx.execute(
            "UPDATE objects SET live=0 WHERE live=1 AND scope=? AND length(key)=32
             AND length(CAST(key AS BLOB))=32 AND key NOT GLOB '*[^0-9a-fA-F]*'
             AND key NOT IN (SELECT key FROM temp.observed)",
            [scope],
        )
        .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())
    }

    fn retire_versions(&self, scope: &str, version: &str) -> Result<()> {
        if self.role == CATALOG {
            return self.retire_converted_versions(Some(scope), version);
        }
        if self.role != BAKE {
            return Err("Not a bake index".into());
        }
        check_keys(&[scope, version])?;
        self.db
            .execute(
                "UPDATE objects SET live=0 WHERE scope=? AND version<>? AND live=1",
                params![scope, version],
            )
            .map(|_| ())
            .map_err(|e| e.to_string())
    }

    // CachePruner.java:146-152. Only the 1.7 converted pool uses a hex scope plus a 32-digit
    // hexadecimal cache filename. Catalog snapshots and previews share the database.
    fn retire_converted_versions(&self, scope: Option<&str>, version: &str) -> Result<()> {
        if self.role != CATALOG {
            return Err("Not a conversion catalog".into());
        }
        check_keys(&[scope.unwrap_or_default(), version])?;
        self.db.execute(
            "UPDATE objects SET live=0 WHERE live=1 AND version<>?1 AND (?2 IS NULL OR scope=?2)
             AND length(CAST(scope AS BLOB))=64 AND length(scope)=64 AND scope NOT GLOB '*[^0-9a-f]*'
             AND length(CAST(key AS BLOB))=32 AND length(key)=32 AND key NOT GLOB '*[^0-9a-fA-F]*'",
            params![version, scope],
        )
        .map(|_| ())
        .map_err(|e| e.to_string())
    }

    fn retired(&self) -> Result<String> {
        let mut stmt = self
            .db
            .prepare(
                "SELECT instance,size,digest FROM objects WHERE live=0 ORDER BY instance LIMIT ?",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([MAXIMUM_ROWS as i64], descriptor)
            .map_err(|e| e.to_string())?
            .collect::<rusqlite::Result<Vec<_>>>()
            .map_err(|e| e.to_string())?;
        Ok(rows.join("\n"))
    }

    // cache_queries.cc:152-164. Forget only an owned, previously retired production.
    fn forget_page(&mut self, instances: &str) -> Result<()> {
        if instances.is_empty() || instances.len() >= 33 * MAXIMUM_ROWS {
            return Err("Invalid retirement batch size".into());
        }
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        {
            let mut delete = tx
                .prepare("DELETE FROM objects WHERE live=0 AND instance=?")
                .map_err(|e| e.to_string())?;
            for instance in instances.split('\n') {
                if !valid_hex(instance, 32) {
                    return Err("Invalid production token".into());
                }
                if delete.execute([instance]).map_err(|e| e.to_string())? != 1 {
                    return Err("Cache retirement no longer current".into());
                }
            }
        }
        tx.commit().map_err(|e| e.to_string())
    }

    // cache_remote.cc:72-77,179-204. Usage never moves backwards, even across processes.
    fn max_usage(&mut self, rows: &[(String, i64)]) -> Result<()> {
        if self.role != REMOTE || !(1..=MAXIMUM_ROWS).contains(&rows.len()) {
            return Err("Invalid remote usage batch".into());
        }
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        {
            let mut write = tx
                .prepare(
                    "INSERT INTO usage(container,seconds) VALUES (?,?)
                 ON CONFLICT(container) DO UPDATE SET seconds=max(seconds,excluded.seconds)",
                )
                .map_err(|e| e.to_string())?;
            for (container, seconds) in rows {
                check_keys(&[container])?;
                if *seconds < 0 {
                    return Err("Negative remote usage time".into());
                }
                if write
                    .execute(params![container, seconds])
                    .map_err(|e| e.to_string())?
                    != 1
                {
                    return Err("Incomplete remote usage publication".into());
                }
            }
        }
        tx.commit().map_err(|e| e.to_string())
    }

    fn read_usage(&self, container: &str) -> Result<i64> {
        if self.role != REMOTE {
            return Err("Not a remote index".into());
        }
        check_keys(&[container])?;
        let seconds = self
            .db
            .query_row(
                "SELECT seconds FROM usage WHERE container=?",
                [container],
                |r| r.get::<_, i64>(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        match seconds {
            Some(time) if time < 0 => Err("Invalid remote usage time".into()),
            Some(time) => Ok(time),
            None => Ok(-1),
        }
    }

    // cache_catalog.cc:535-554. A reset observes its own increment and never clears an earlier
    // 'all' request. A completion with an outdated revision cannot clear a subsequent reset.
    fn maintenance(&mut self, expected: i64, completed: i64, all: bool) -> Result<String> {
        if self.role != CATALOG {
            return Err("Not a conversion catalog".into());
        }
        match expected {
            -2 => read_maintenance(&self.db),
            -1 => {
                let tx = self.db.transaction_with_behavior(TransactionBehavior::Immediate)
                    .map_err(|e|e.to_string())?;
                let changed = tx.execute(
                    "UPDATE maintenance SET revision=revision+1,last_success=-1,remove_other=max(remove_other,?)
                     WHERE id=1 AND revision BETWEEN 0 AND 9223372036854775806
                     AND last_success>=-1 AND remove_other IN (0,1)",
                    [all]
                ).map_err(|e|e.to_string())?;
                if changed != 1 {
                    return Err("Missing or exhausted maintenance state".into());
                }
                let state = read_maintenance(&tx)?;
                tx.commit().map_err(|e|e.to_string())?;
                Ok(state)
            }
            0.. if completed >= 0 => self.db.execute(
                "UPDATE maintenance SET last_success=?,remove_other=0 WHERE id=1 AND revision=?",
                params![completed,expected]
            ).map(|changed| changed.to_string()).map_err(|e|e.to_string()),
            _ => Err("Invalid maintenance request".into()),
        }
    }
}

type Owners = Mutex<HashMap<jlong, Arc<Mutex<Option<Index>>>>>;
static NEXT: AtomicU64 = AtomicU64::new(1);
fn owners() -> &'static Owners {
    static HANDLES: OnceLock<Owners> = OnceLock::new();
    HANDLES.get_or_init(Mutex::default)
}
fn access<T>(id: jlong, call: impl FnOnce(&mut Index) -> Result<T>) -> Result<T> {
    let owner = owners()
        .lock()
        .map_err(|_| "Index registry poisoned")?
        .get(&id)
        .cloned()
        .ok_or("Index closed")?;
    let mut guard = owner.lock().map_err(|_| "Cache index poisoned")?;
    let index = guard.as_mut().ok_or("Index closed")?;
    // database.h:126-152, database.cc:441-485. Never reuse a displaced database or a
    // connection with an outstanding transaction after the transaction guard rolled back.
    if let Err(error) = index.verify() {
        *guard = None;
        return Err(error);
    }
    let result = call(index);
    if !index.db.is_autocommit() {
        *guard = None;
        return Err("Cache transaction failed to close".into());
    }
    result
}

fn string_batch(env: &mut JNIEnv, input: &JObjectArray) -> Result<Vec<String>> {
    let count = env.get_array_length(input).map_err(|e| e.to_string())?;
    if !(1..=MAXIMUM_ROWS as i32).contains(&count) {
        return Err("Invalid cache index batch size".into());
    }
    let mut keys = Vec::with_capacity(count as usize);
    for i in 0..count {
        let key = JString::from(
            env.get_object_array_element(input, i)
                .map_err(|e| e.to_string())?,
        );
        let text = jni_util::strict_string(env, &key)?;
        env.delete_local_ref(key).map_err(|e| e.to_string())?;
        check_keys(&[&text])?;
        keys.push(text);
    }
    Ok(keys)
}

fn string_array(
    env: &mut JNIEnv,
    size: usize,
    fields: impl IntoIterator<Item = String>,
) -> Result<jobjectArray> {
    let result = env
        .new_object_array(size as jint, "java/lang/String", JObject::null())
        .map_err(|e| e.to_string())?;
    for (i, field) in fields.into_iter().enumerate() {
        let value = env.new_string(field).map_err(|e| e.to_string())?;
        env.set_object_array_element(&result, i as jint, &value)
            .map_err(|e| e.to_string())?;
        env.delete_local_ref(value).map_err(|e| e.to_string())?;
    }
    Ok(result.into_raw())
}

fn register_index(index: Index) -> Result<jlong> {
    let id = NEXT.fetch_add(1, Ordering::Relaxed) as jlong;
    owners()
        .lock()
        .map_err(|_| "Index registry poisoned")?
        .insert(id, Arc::new(Mutex::new(Some(index))));
    Ok(id)
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_openNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    root: JString<'a>,
    role: jint,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let root = jni_util::strict_string(env, &root)?;
        register_index(Index::open(Path::new(&root), role as usize)?)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_openExistingNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    root: JString<'a>,
    role: jint,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let root = jni_util::strict_string(env, &root)?;
        register_index(Index::open_path(Path::new(&root), role as usize, false)?)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_closeNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        let closed = owners()
            .lock()
            .map_err(|_| "Index registry poisoned")?
            .remove(&id);
        drop(closed);
        Ok(())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_lookupNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    key: JString<'a>,
    version: JString<'a>,
) -> jstring {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let key = jni_util::strict_string(env, &key)?;
        let version = jni_util::strict_string(env, &version)?;
        let row = access(id, |index| index.lookup(&scope, &key, &version))?;
        row.map(|r| {
            env.new_string(r)
                .map(|s| s.into_raw())
                .map_err(|e| e.to_string())
        })
        .unwrap_or(Ok(std::ptr::null_mut()))
    })
}
// Optional ABI 3 extensions. The Java facade can still call the original single-row symbols.
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_lookupChunksNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    version: JString<'a>,
    keys: JObjectArray<'a>,
) -> jobjectArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let version = jni_util::strict_string(env, &version)?;
        let keys = string_batch(env, &keys)?;
        let page = access(id, |index| index.lookup_chunks(&version, &keys))?;
        string_array(env, page.len(), page)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_publishChunksNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    version: JString<'a>,
    keys: JObjectArray<'a>,
    locations: JObjectArray<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let version = jni_util::strict_string(env, &version)?;
        let keys = string_batch(env, &keys)?;
        let locations = string_batch(env, &locations)?;
        access(id, |index| {
            index.publish_chunks(&version, &keys, &locations)
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_publishNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    key: JString<'a>,
    version: JString<'a>,
    instance: JString<'a>,
    size: jlong,
    digest: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let key = jni_util::strict_string(env, &key)?;
        let version = jni_util::strict_string(env, &version)?;
        let instance = jni_util::strict_string(env, &instance)?;
        let digest = jni_util::strict_string(env, &digest)?;
        access(id, |index| {
            index.publish(&scope, &key, &version, &instance, size, &digest)
        })
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_publishWithContainerNative<
    'a,
>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    key: JString<'a>,
    version: JString<'a>,
    instance: JString<'a>,
    size: jlong,
    digest: JString<'a>,
    container: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let key = jni_util::strict_string(env, &key)?;
        let version = jni_util::strict_string(env, &version)?;
        let instance = jni_util::strict_string(env, &instance)?;
        let digest = jni_util::strict_string(env, &digest)?;
        let container = jni_util::strict_string(env, &container)?;
        access(id, |index| {
            index.publish_with_container(
                &scope,
                &key,
                &version,
                (&instance, size, &digest),
                &container,
            )
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_publishSnapshotNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    version: JString<'a>,
    expected: JString<'a>,
    instance: JString<'a>,
    size: jlong,
    digest: JString<'a>,
    live: JString<'a>,
) -> jboolean {
    jni_util::guard(&mut env, 0, |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let version = jni_util::strict_string(env, &version)?;
        let expected = jni_util::strict_string(env, &expected)?;
        let instance = jni_util::strict_string(env, &instance)?;
        let digest = jni_util::strict_string(env, &digest)?;
        let live = jni_util::strict_string(env, &live)?;
        access(id, |index| {
            index.publish_snapshot(
                &scope,
                &version,
                &expected,
                (&instance, size, &digest),
                &live,
            )
        })
        .map(u8::from)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_setReferencesCompleteNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
    complete: jboolean,
) {
    jni_util::guard(&mut env, (), |_| {
        access(id, |index| index.set_references_complete(complete != 0))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_referencesManyNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    containers: JObjectArray<'a>,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let keys = string_batch(env, &containers)?;
        let rows = access(id, |index| index.references_many(&keys))?;
        Ok(jni_util::new_bytes(env, &rows)?.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_pageBakesNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    after: JString<'a>,
) -> jobjectArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let after = jni_util::strict_string(env, &after)?;
        let page = access(id, |index| index.page_bakes(&after))?;
        // Keep the descriptor, container, scope and version in separate fields. Business
        // keys can contain colons and arbitrary Unicode characters.
        string_array(env, page.len() * 4, page.into_iter().flatten())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_revokePageNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    locations: JObjectArray<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let page = string_batch(env, &locations)?;
        access(id, |index| index.revoke_page(&page))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_retireExactNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    instance: JString<'a>,
    size: jlong,
    digest: JString<'a>,
) -> jboolean {
    jni_util::guard(&mut env, 0, |env| {
        let instance = jni_util::strict_string(env, &instance)?;
        let digest = jni_util::strict_string(env, &digest)?;
        access(id, |index| index.retire_exact(&instance, size, &digest)).map(jboolean::from)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_maintenanceNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
    expected: jlong,
    completed: jlong,
    all: jboolean,
) -> jstring {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let state = access(id, |index| index.maintenance(expected, completed, all != 0))?;
        Ok(env.new_string(state).map_err(|e| e.to_string())?.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_finishScanNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    live: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let live = jni_util::strict_string(env, &live)?;
        access(id, |index| index.finish_scan(&scope, &live))
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_retireMissingNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    live: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let live = jni_util::strict_string(env, &live)?;
        access(id, |index| index.retire_missing(&scope, &live))
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_retireVersionNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    scope: JString<'a>,
    version: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let scope = jni_util::strict_string(env, &scope)?;
        let version = jni_util::strict_string(env, &version)?;
        access(id, |index| index.retire_versions(&scope, &version))
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_retireConvertedVersionsNative<
    'a,
>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    version: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let version = jni_util::strict_string(env, &version)?;
        access(id, |index| index.retire_converted_versions(None, &version))
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_retiredNative(
    mut env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jstring {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let rows = access(id, |index| index.retired())?;
        Ok(env.new_string(rows).map_err(|e| e.to_string())?.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_forgetNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    instance: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let instance = jni_util::strict_string(env, &instance)?;
        if !valid_hex(&instance, 32) {
            return Err("Invalid production token".into());
        }
        access(id, |index| index.forget_page(&instance))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_forgetPageNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    instances: JString<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let instances = jni_util::strict_string(env, &instances)?;
        access(id, |index| index.forget_page(&instances))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_maxUsageNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    containers: JObjectArray<'a>,
    times: JLongArray<'a>,
) {
    jni_util::guard(&mut env, (), |env| {
        let keys = string_batch(env, &containers)?;
        if env.get_array_length(&times).map_err(|e| e.to_string())? != keys.len() as jint {
            return Err("Invalid remote usage batch size".into());
        }
        let mut seconds = vec![0; keys.len()];
        env.get_long_array_region(&times, 0, &mut seconds)
            .map_err(|e| e.to_string())?;
        let rows = keys.into_iter().zip(seconds).collect::<Vec<_>>();
        access(id, |index| index.max_usage(&rows))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeCacheIndex_readUsageNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    id: jlong,
    container: JString<'a>,
) -> jlong {
    jni_util::guard(&mut env, -1, |env| {
        let container = jni_util::strict_string(env, &container)?;
        access(id, |index| index.read_usage(&container))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn publish(index: &mut Index, scope: &str, key: &str, version: &str, id: u32) -> String {
        let instance = format!("{id:032x}");
        index
            .publish(scope, key, version, &instance, 2, &"a".repeat(64))
            .unwrap();
        instance
    }

    fn chunk_wire(id: usize) -> String {
        format!("{id:032x}:2:{}", "a".repeat(64))
    }

    #[test]
    fn chunk_pages_keep_duplicates_misses_and_retired_versions_in_their_scopes() {
        let tmp = tempfile::tempdir().unwrap();
        let mut writer = Index::open(tmp.path(), REMOTE).unwrap();
        let mut reader = Index::open(tmp.path(), REMOTE).unwrap();
        let keys = ["chunk-v1:one/2".to_owned(), "two".to_owned()];
        publish(&mut writer, "metadata", &keys[0], "1", 1);
        assert_eq!(reader.lookup_chunks("1", &keys).unwrap(), ["", ""]);
        writer
            .publish_chunks("1", &keys, &[chunk_wire(2), chunk_wire(3)])
            .unwrap();
        let requested = [
            keys[1].clone(),
            "absent".into(),
            keys[0].clone(),
            keys[1].clone(),
            "absent".into(),
        ];
        assert_eq!(
            reader.lookup_chunks("1", &requested).unwrap(),
            [
                chunk_wire(3),
                String::new(),
                chunk_wire(2),
                chunk_wire(3),
                String::new()
            ]
        );
        assert_eq!(reader.lookup_chunks("2", &keys).unwrap(), ["", ""]);
        writer
            .publish_chunks("1", &keys[..1], &[chunk_wire(4)])
            .unwrap();
        assert_eq!(
            reader.lookup_chunks("1", &keys).unwrap(),
            [chunk_wire(4), chunk_wire(3)]
        );
        writer
            .publish_chunks("2", &keys[..1], &[chunk_wire(5)])
            .unwrap();
        assert_eq!(
            reader.lookup_chunks("1", &keys).unwrap(),
            [String::new(), chunk_wire(3)]
        );
        assert_eq!(
            reader.lookup("chunk", &keys[0], "2").unwrap(),
            Some(chunk_wire(5))
        );
        assert_eq!(
            reader.lookup("metadata", &keys[0], "1").unwrap(),
            Some(chunk_wire(1))
        );
        assert_eq!(
            reader.retired().unwrap(),
            [chunk_wire(2), chunk_wire(4)].join("\n")
        );
        assert_eq!(
            number(&reader.db, "SELECT count(*) FROM sources").unwrap(),
            0
        );
    }

    #[test]
    fn chunk_pages_validate_bounds_keys_and_unique_publications() {
        let tmp = tempfile::tempdir().unwrap();
        let mut index = Index::open(tmp.path(), REMOTE).unwrap();
        let keys: Vec<_> = (0..=MAXIMUM_ROWS).map(|i| format!("k{i}")).collect();
        let locations: Vec<_> = (0..=MAXIMUM_ROWS).map(chunk_wire).collect();
        for n in [0, MAXIMUM_ROWS + 1] {
            assert!(index.lookup_chunks("1", &keys[..n]).is_err());
            assert!(index
                .publish_chunks("1", &keys[..n], &locations[..n])
                .is_err());
        }
        for bad in [String::new(), "a\0b".into(), "字".repeat(1366)] {
            let bad_keys = [keys[0].clone(), bad.clone()];
            assert!(index.lookup_chunks("1", &bad_keys).is_err());
            assert!(index
                .publish_chunks("1", &bad_keys, &locations[..2])
                .is_err());
            assert!(index.lookup_chunks(&bad, &keys[..1]).is_err());
            assert!(index
                .publish_chunks(&bad, &keys[..1], &locations[..1])
                .is_err());
        }
        assert!(index
            .publish_chunks("1", &keys[..2], &locations[..1])
            .is_err());
        assert!(index
            .publish_chunks("1", &keys[..1], &locations[..2])
            .is_err());
        assert!(index
            .publish_chunks("1", &[keys[0].clone(), keys[0].clone()], &locations[..2])
            .is_err());
        assert!(index
            .publish_chunks("1", &keys[..2], &[chunk_wire(1), chunk_wire(1)])
            .is_err());
        for invalid in [
            String::new(),
            chunk_wire(1).replace(":2:", ":0:"),
            chunk_wire(1).replace(":2:", ":+2:"),
            chunk_wire(1).replace(":2:", ":02:"),
            chunk_wire(1).replace(":2:", ":2147483648:"),
            chunk_wire(1).to_uppercase(),
            format!("{}:extra", chunk_wire(1)),
        ] {
            assert!(index
                .publish_chunks("1", &keys[..2], &[chunk_wire(0), invalid])
                .is_err());
        }
        assert_eq!(
            number(&index.db, "SELECT count(*) FROM objects").unwrap(),
            0
        );
        let keys = &keys[..MAXIMUM_ROWS];
        let locations = &locations[..MAXIMUM_ROWS];
        index.publish_chunks("1", keys, locations).unwrap();
        assert_eq!(index.lookup_chunks("1", keys).unwrap(), locations);
    }

    #[test]
    fn chunk_pages_reject_non_remote_indexes_and_corrupt_rows() {
        let tmp = tempfile::tempdir().unwrap();
        let keys = ["key".to_owned()];
        for role in [CATALOG, BAKE] {
            let mut index = Index::open(tmp.path(), role).unwrap();
            assert!(index.lookup_chunks("1", &keys).is_err());
            assert!(index.publish_chunks("1", &keys, &[chunk_wire(1)]).is_err());
        }
        let mut remote = Index::open(tmp.path(), REMOTE).unwrap();
        publish(&mut remote, "chunk", &keys[0], "1", 1);
        assert_eq!(remote.lookup_chunks("1", &keys).unwrap(), [chunk_wire(1)]);
        remote
            .db
            .execute("UPDATE objects SET size=2147483648", [])
            .unwrap();
        assert!(remote.lookup_chunks("1", &keys).is_err());
        assert!(remote.db.is_autocommit());
    }

    #[test]
    fn failed_chunk_page_rolls_back_every_insert_and_retirement() {
        let tmp = tempfile::tempdir().unwrap();
        let mut index = Index::open(tmp.path(), REMOTE).unwrap();
        let mut peer = Index::open(tmp.path(), REMOTE).unwrap();
        let keys = ["first".to_owned(), "second".to_owned()];
        let original = [chunk_wire(1), chunk_wire(2)];
        index.publish_chunks("1", &keys, &original).unwrap();
        // The second instance still belongs to the old production, even after its retirement.
        assert!(index
            .publish_chunks("2", &keys, &[chunk_wire(3), chunk_wire(2)])
            .is_err());
        assert!(index.db.is_autocommit());
        assert_eq!(peer.lookup_chunks("1", &keys).unwrap(), original);
        assert_eq!(peer.lookup_chunks("2", &keys).unwrap(), ["", ""]);
        assert!(peer.retired().unwrap().is_empty());
        index
            .db
            .execute_batch(
                "CREATE TEMP TRIGGER skip_chunk BEFORE INSERT ON objects WHEN NEW.key='second'
                 BEGIN SELECT RAISE(IGNORE); END",
            )
            .unwrap();
        assert!(index
            .publish_chunks("2", &keys, &[chunk_wire(3), chunk_wire(4)])
            .is_err());
        assert!(index.db.is_autocommit());
        assert_eq!(peer.lookup_chunks("1", &keys).unwrap(), original);
        assert_eq!(peer.lookup_chunks("2", &keys).unwrap(), ["", ""]);
        assert!(peer.retired().unwrap().is_empty());
        // After rollback the same handle can retry. A stale file read cannot evict its successor.
        index.db.execute_batch("DROP TRIGGER skip_chunk").unwrap();
        let replacements = [chunk_wire(3), chunk_wire(4)];
        index.publish_chunks("2", &keys, &replacements).unwrap();
        let (instance, size, digest) = chunk_location(&original[0]).unwrap();
        assert!(!peer.retire_exact(instance, size, digest).unwrap());
        assert_eq!(peer.lookup_chunks("2", &keys).unwrap(), replacements);
        assert_eq!(peer.retired().unwrap(), original.join("\n"));
    }

    #[test]
    fn cleanup_requires_existing_authorities() {
        for role in [CATALOG, REMOTE] {
            let tmp = tempfile::tempdir().unwrap();
            assert!(Index::open_path(tmp.path(), role, false).is_err());
            assert_eq!(tmp.path().read_dir().unwrap().count(), 0);
            let mut writer = Index::open(tmp.path(), role).unwrap();
            let key = "a".repeat(32);
            let id = publish(&mut writer, "test", &key, "1", 1);
            drop(writer);
            let reader = Index::open_path(tmp.path(), role, false).unwrap();
            assert!(reader
                .lookup("test", &key, "1")
                .unwrap()
                .unwrap()
                .starts_with(&id));
            let path = reader.path.clone();
            drop(reader);
            fs::remove_file(&path).unwrap();
            assert!(Index::open_path(tmp.path(), role, false).is_err());
            assert!(!path.exists());
        }
    }

    #[test]
    fn scoped_publication_replacement_and_reset() {
        let tmp = tempfile::tempdir().unwrap();
        let mut a = Index::open(tmp.path(), 0).unwrap();
        let mut b = Index::open(tmp.path(), 0).unwrap();
        let name = "a".repeat(32);
        let digest = "e".repeat(64);
        a.publish("one", &name, "v1", &"b".repeat(32), 30, &digest)
            .unwrap();
        assert!(b.lookup("one", &name, "v1").unwrap().is_some());
        assert!(a
            .publish("one", &name, "v1", &"b".repeat(32), 40, &digest)
            .is_err());
        assert!(b
            .lookup("one", &name, "v1")
            .unwrap()
            .unwrap()
            .contains(":30:"));
        a.retire_missing("one", "bad").unwrap_err();
        a.retire_missing("two", "").unwrap();
        assert!(b.lookup("one", &name, "v1").unwrap().is_some());
        a.retire_missing("one", "").unwrap();
        assert!(b.lookup("one", &name, "v1").unwrap().is_none());
        assert_eq!(a.maintenance(-1, -1, true).unwrap(), "1:-1:1");
        assert_eq!(b.maintenance(-1, -1, false).unwrap(), "2:-1:1");
        assert_eq!(a.maintenance(1, 55, false).unwrap(), "0");
        assert_eq!(a.maintenance(2, 56, false).unwrap(), "1");
        assert_eq!(b.maintenance(-2, -1, false).unwrap(), "2:56:0");
    }
    #[test]
    fn refuses_empty_or_wrong_role() {
        let tmp = tempfile::tempdir().unwrap();
        let catalog = tmp.path().join("catalog-c1.sqlite");
        fs::write(&catalog, []).unwrap();
        assert!(Index::open(tmp.path(), 0).is_err());
        fs::remove_file(&catalog).unwrap();
        drop(Index::open(tmp.path(), 1).unwrap());
        fs::copy(tmp.path().join("remote-c1.sqlite"), catalog).unwrap();
        assert!(Index::open(tmp.path(), 0).is_err());
    }

    #[test]
    fn existing_reader_waits_for_exclusive_creator() {
        let tmp = tempfile::tempdir().unwrap();
        let file = tmp.path().join("catalog-c1.sqlite");
        drop(
            OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&file)
                .unwrap(),
        );
        let mut creator = open_storage(&file).unwrap();
        std::thread::scope(|threads| {
            let (opened, ready) = std::sync::mpsc::channel();
            let root = tmp.path();
            let reader = threads.spawn(move || {
                opened.send(()).unwrap();
                Index::open(root, CATALOG)
            });
            ready.recv().unwrap();
            std::thread::sleep(Duration::from_millis(10));
            let (tx, initialize) = begin_layout(&mut creator, true).unwrap();
            assert!(initialize);
            layout(&tx, CATALOG, true).unwrap();
            tx.commit().unwrap();
            set_journal(&creator, true).unwrap();
            let mut reader = reader.join().unwrap().unwrap();
            assert_eq!(reader.maintenance(-2, -1, false).unwrap(), "0:-1:0");
        });
    }

    #[test]
    fn role_journals_and_versioned_bakes() {
        let tmp = tempfile::tempdir().unwrap();
        for (role, expected) in [(CATALOG, "wal"), (REMOTE, "wal"), (BAKE, "delete")] {
            let index = Index::open(tmp.path(), role).unwrap();
            let mode: String = index
                .db
                .query_row("PRAGMA journal_mode", [], |row| row.get(0))
                .unwrap();
            assert_eq!(mode, expected);
        }
        let mut bake = Index::open(tmp.path(), BAKE).unwrap();
        publish(&mut bake, "geometry", "same", "v1", 1);
        publish(&mut bake, "geometry", "same", "v2", 2);
        publish(&mut bake, "animation", "same", "v1", 3);
        assert!(bake.retired().unwrap().is_empty());
        assert!(bake.lookup("geometry", "same", "v1").unwrap().is_some());
        bake.retire_versions("geometry", "v2").unwrap();
        assert!(bake.lookup("geometry", "same", "v1").unwrap().is_none());
        assert!(bake.lookup("geometry", "same", "v2").unwrap().is_some());
        assert!(bake.lookup("animation", "same", "v1").unwrap().is_some());
        assert!(bake.retire_missing("geometry", "").is_err());
        assert!(bake.max_usage(&[("a".into(), 1)]).is_err());
        assert!(bake.maintenance(-2, -1, false).is_err());
    }

    #[test]
    fn conversion_prune_keeps_catalog_metadata_and_other_scopes() {
        let tmp = tempfile::tempdir().unwrap();
        let mut catalog = Index::open(tmp.path(), CATALOG).unwrap();
        let (one, two, key) = ("a".repeat(64), "b".repeat(64), "F".repeat(32));
        publish(&mut catalog, &one, &key, "old", 1);
        publish(&mut catalog, &two, &key, "old", 2);
        publish(&mut catalog, "sources", &one, "old", 3);
        publish(&mut catalog, "preview", &key, "old", 4);
        publish(&mut catalog, &two, &"c".repeat(32), "new", 5);
        publish(&mut catalog, &one, "metadata", "old", 6);
        catalog.retire_versions(&one, "new").unwrap();
        assert!(catalog.lookup(&one, &key, "old").unwrap().is_none());
        assert!(catalog.lookup(&two, &key, "old").unwrap().is_some());
        catalog.retire_converted_versions(None, "new").unwrap();
        assert!(catalog.lookup(&two, &key, "old").unwrap().is_none());
        assert_eq!(catalog.retired().unwrap().lines().count(), 2);
        assert!(catalog.lookup("sources", &one, "old").unwrap().is_some());
        assert!(catalog.lookup("preview", &key, "old").unwrap().is_some());
        assert!(catalog.lookup(&one, "metadata", "old").unwrap().is_some());
    }

    #[test]
    fn stale_read_and_partial_forget_never_remove_newer_files() {
        let tmp = tempfile::tempdir().unwrap();
        let mut a = Index::open(tmp.path(), REMOTE).unwrap();
        let mut b = Index::open(tmp.path(), REMOTE).unwrap();
        let old = publish(&mut a, "preview", "item", "v1", 1);
        let new = publish(&mut b, "preview", "item", "v1", 2);
        let digest = "a".repeat(64);
        assert!(!a.retire_exact(&old, 2, &digest).unwrap());
        assert!(!a.retire_exact(&new, 1, &digest).unwrap());
        assert!(!a.retire_exact(&new, 2, &"b".repeat(64)).unwrap());
        assert!(a.lookup("preview", "item", "v1").unwrap().is_some());
        let page = format!("{old}\n{new}");
        assert!(a.forget_page(&page).is_err());
        assert!(a.forget_page(&format!("{old}\n{old}")).is_err());
        assert!(a.forget_page(&format!("{old}\nbad")).is_err());
        assert!(a.db.is_autocommit());
        assert!(b.retired().unwrap().starts_with(&old));
        assert!(a.retire_exact(&new, 2, &digest).unwrap());
        assert_eq!(b.retired().unwrap().lines().count(), 2);
        b.forget_page(&page).unwrap();
        assert!(a.retired().unwrap().is_empty());
        assert!(a.forget_page(&page).is_err());
    }

    #[test]
    fn remote_usage_is_monotonic_and_atomic() {
        let tmp = tempfile::tempdir().unwrap();
        let mut a = Index::open(tmp.path(), REMOTE).unwrap();
        let mut b = Index::open(tmp.path(), REMOTE).unwrap();
        assert_eq!(a.read_usage("one").unwrap(), -1);
        a.max_usage(&[("one".into(), 11), ("two".into(), 0)])
            .unwrap();
        b.max_usage(&[("one".into(), 9), ("two".into(), 12)])
            .unwrap();
        assert!(a
            .max_usage(&[("one".into(), 30), ("bad".into(), -1)])
            .is_err());
        assert!(a.max_usage(&[]).is_err());
        assert!(a
            .max_usage(&vec![("one".into(), 42); MAXIMUM_ROWS + 1])
            .is_err());
        assert_eq!(b.read_usage("one").unwrap(), 11);
        assert_eq!(a.read_usage("two").unwrap(), 12);
        assert_eq!(b.read_usage("bad").unwrap(), -1);
        a.db.execute("UPDATE usage SET seconds=-1", []).unwrap();
        assert!(b.read_usage("one").is_err());
    }

    #[test]
    fn rejects_damaged_schema_and_missing_state() {
        for sql in [
            "DROP INDEX exact; CREATE UNIQUE INDEX exact ON objects(scope,key) WHERE live=0",
            "DROP INDEX content_sources",
            "DROP TABLE sources",
            "DROP TABLE scopes",
            "DROP TABLE coverage",
            "DELETE FROM coverage",
            "DROP TABLE maintenance",
            "DELETE FROM maintenance",
            "ALTER TABLE objects RENAME COLUMN digest TO other",
            "CREATE TRIGGER skip BEFORE INSERT ON objects BEGIN SELECT RAISE(IGNORE); END",
        ] {
            let tmp = tempfile::tempdir().unwrap();
            let db = Index::open(tmp.path(), CATALOG).unwrap();
            db.db.execute_batch(sql).unwrap();
            drop(db);
            assert!(Index::open(tmp.path(), CATALOG).is_err(), "{sql}");
        }
    }

    #[test]
    fn coverage_preserves_order_duplicates_and_unknowns_across_connections() {
        let tmp = tempfile::tempdir().unwrap();
        let keys = vec!["o:1:2".to_owned(), "other".to_owned(), "o:1:2".to_owned()];
        let instance = "a".repeat(32);
        let source = "e".repeat(32);
        let digest = "f".repeat(64);
        for role in [CATALOG, REMOTE] {
            let mut writer = Index::open(tmp.path(), role).unwrap();
            let mut reader = Index::open(tmp.path(), role).unwrap();
            assert_eq!(reader.references_many(&keys).unwrap(), [UNKNOWN; 3]);
            writer
                .publish_with_container("global", &source, "1", (&instance, 5, &digest), &keys[0])
                .unwrap();
            assert_eq!(
                reader.references_many(&keys).unwrap(),
                [REFERENCED, UNKNOWN, REFERENCED]
            );
            writer.set_references_complete(true).unwrap();
            if role == CATALOG {
                assert_eq!(
                    reader.references_many(&keys).unwrap(),
                    [REFERENCED, UNKNOWN, REFERENCED]
                );
                writer.finish_scan("global", &source).unwrap();
            }
            assert_eq!(
                reader.references_many(&keys).unwrap(),
                [REFERENCED, UNREFERENCED, REFERENCED]
            );
            // A duplicate production cannot detach the reference during a rolled-back replacement.
            assert!(writer
                .publish_with_container("global", &source, "1", (&instance, 5, &digest), "other")
                .is_err());
            assert_eq!(
                reader.references_many(&keys).unwrap(),
                [REFERENCED, UNREFERENCED, REFERENCED]
            );
            writer
                .publish_with_container(
                    "global",
                    &source,
                    "1",
                    (&"b".repeat(32), 5, &digest),
                    "other",
                )
                .unwrap();
            drop(reader);
            let mut reader = Index::open(tmp.path(), role).unwrap();
            assert_eq!(
                reader.references_many(&keys).unwrap(),
                [UNREFERENCED, REFERENCED, UNREFERENCED]
            );
            writer.set_references_complete(false).unwrap();
            assert_eq!(
                reader.references_many(&keys).unwrap(),
                [UNKNOWN, REFERENCED, UNKNOWN]
            );
            assert!(writer.retire_exact(&"b".repeat(32), 5, &digest).unwrap());
            writer.forget_page(&"b".repeat(32)).unwrap();
            assert_eq!(
                reader.references_many(&keys).unwrap(),
                [UNKNOWN, REFERENCED, UNKNOWN]
            );
            if role == CATALOG {
                writer.finish_scan("global", "").unwrap();
                assert_eq!(reader.references_many(&keys).unwrap(), [UNKNOWN; 3]);
            } else {
                assert!(writer.finish_scan("global", "").is_err());
            }
        }
    }

    #[test]
    fn interrupted_reconciliation_repairs_an_unchanged_source_on_reload() {
        let tmp = tempfile::tempdir().unwrap();
        let mut catalog = Index::open(tmp.path(), CATALOG).unwrap();
        let scope = "1".repeat(64);
        let key = "a".repeat(32);
        let digest = "b".repeat(64);
        let snapshot = "c".repeat(32);
        let location = (snapshot.as_str(), 2, digest.as_str());
        let observed = format!("{key}:{key}:{key}:1:{digest}:o:1:2");
        let keys = ["o:1:2".to_owned(), "other".to_owned()];
        catalog.set_references_complete(true).unwrap();
        catalog
            .publish(&scope, &key, "1", &key, 1, &digest)
            .unwrap();
        assert_eq!(catalog.references_many(&keys).unwrap(), [UNREFERENCED; 2]);
        assert!(catalog
            .publish_snapshot(&scope, "1", "", location, &observed)
            .unwrap());
        assert!(catalog.finish_scan(&scope, "bad").is_err());
        assert_eq!(
            catalog.references_many(&keys).unwrap(),
            [REFERENCED, UNKNOWN]
        );
        catalog.finish_scan(&scope, "").unwrap();
        assert_eq!(catalog.references_many(&keys).unwrap(), [UNREFERENCED; 2]);
        catalog.finish_scan(&scope, &key).unwrap();
        assert_eq!(
            catalog.references_many(&keys).unwrap(),
            [REFERENCED, UNREFERENCED]
        );
        catalog.finish_scan(&scope, "").unwrap();
        drop(catalog);
        let mut catalog = Index::open(tmp.path(), CATALOG).unwrap();
        assert!(catalog.lookup(&scope, &key, "1").unwrap().is_some());
        assert!(catalog
            .publish_snapshot(&scope, "1", &snapshot, location, &observed)
            .unwrap());
        catalog.finish_scan("two", "").unwrap();
        assert_eq!(
            catalog.references_many(&keys).unwrap(),
            [REFERENCED, UNREFERENCED]
        );
    }

    #[test]
    fn rejected_snapshot_never_detaches_a_peers_sources() {
        let tmp = tempfile::tempdir().unwrap();
        let mut a = Index::open(tmp.path(), CATALOG).unwrap();
        let mut b = Index::open(tmp.path(), CATALOG).unwrap();
        let scope = "1".repeat(64);
        let key = "a".repeat(32);
        let digest = "b".repeat(64);
        let initial = "c".repeat(32);
        let next = "d".repeat(32);
        let stale = "e".repeat(32);
        let observed = format!("{key}:{key}:{key}:1:{digest}:o:1:2");
        let keys = ["o:1:2".to_owned()];
        a.set_references_complete(true).unwrap();
        a.publish_with_container(&scope, &key, "1", (&key, 1, &digest), &keys[0])
            .unwrap();
        let initial_row = (initial.as_str(), 2, digest.as_str());
        let replacement = (next.as_str(), 3, digest.as_str());
        let candidate = (stale.as_str(), 4, digest.as_str());
        assert!(a
            .publish_snapshot(&scope, "1", "", initial_row, &observed)
            .unwrap());
        a.finish_scan(&scope, &key).unwrap();
        assert!(b
            .publish_snapshot(&scope, "1", &initial, replacement, &observed)
            .unwrap());
        // Both a stale replacement and a late reconciliation of a formerly identical hit lose.
        for row in [candidate, initial_row] {
            assert!(!a.publish_snapshot(&scope, "1", &initial, row, "").unwrap());
        }
        assert!(!a
            .publish_snapshot(&scope, "1", &next, (&next, 4, &digest), "")
            .unwrap());
        assert!(a
            .publish_snapshot(&scope, "1", &next, candidate, "bad")
            .is_err());
        assert!(a
            .publish_snapshot(
                &scope,
                "1",
                &next,
                candidate,
                &format!("{observed}\n{observed}")
            )
            .is_err());
        b.publish_with_container(&scope, &key, "1", (&"f".repeat(32), 1, &digest), &keys[0])
            .unwrap();
        assert!(!a
            .publish_snapshot(&scope, "1", &next, candidate, &observed)
            .unwrap());
        // A collision rolls back the initial retirement of the current production.
        assert!(a
            .publish_snapshot(&scope, "1", &next, initial_row, "")
            .is_err());
        assert_eq!(b.references_many(&keys).unwrap(), [REFERENCED]);
        assert_eq!(
            b.lookup("sources", &scope, "1").unwrap(),
            Some(format!("{next}:3:{digest}"))
        );
        assert!(b
            .publish_snapshot(&scope, "1", &next, candidate, "")
            .unwrap());
        assert_eq!(a.references_many(&keys).unwrap(), [UNREFERENCED]);
        assert!(a.lookup(&scope, &key, "1").unwrap().is_some());
    }

    #[test]
    fn snapshot_and_prepared_conversions_commit_or_roll_back_together() {
        let tmp = tempfile::tempdir().unwrap();
        let mut a = Index::open(tmp.path(), CATALOG).unwrap();
        let mut b = Index::open(tmp.path(), CATALOG).unwrap();
        let scope = "1".repeat(64);
        let key = "a".repeat(32);
        let other = "b".repeat(32);
        let digest = "d".repeat(64);
        let first = "1".repeat(32);
        let second = "2".repeat(32);
        let old = "3".repeat(32);
        let new = "4".repeat(32);
        let initial = format!("{key}::{old}:1:{digest}:o:1:2");
        let replacement = format!("{key}:{old}:{new}:2:{digest}:o:1:2");
        let keys = ["o:1:2".to_owned(), "other".to_owned()];
        a.set_references_complete(true).unwrap();
        assert!(a
            .publish_snapshot(&scope, "1", "", (&first, 1, &digest), &initial)
            .unwrap());
        assert_eq!(b.references_many(&keys).unwrap(), [REFERENCED, UNKNOWN]);
        a.finish_scan(&scope, &key).unwrap();
        let candidate = (second.as_str(), 2, digest.as_str());
        // A peer saw the key missing earlier. It cannot replace the production we just published.
        let absent = format!("{key}::{new}:2:{digest}:o:1:2");
        assert!(!b
            .publish_snapshot(&scope, "1", &first, candidate, &absent)
            .unwrap());
        // Reject after retiring the old row and writing the snapshot. No part can escape rollback.
        let collision = format!("{replacement}\n{other}::{new}:2:{digest}:other");
        assert!(a
            .publish_snapshot(&scope, "1", &first, candidate, &collision)
            .is_err());
        assert_eq!(
            b.lookup("sources", &scope, "1").unwrap(),
            Some(format!("{first}:1:{digest}"))
        );
        assert_eq!(
            b.lookup(&scope, &key, "1").unwrap(),
            Some(format!("{old}:1:{digest}"))
        );
        assert_eq!(
            b.references_many(&keys).unwrap(),
            [REFERENCED, UNREFERENCED]
        );
        assert!(a
            .publish_snapshot(&scope, "1", &first, candidate, &replacement)
            .unwrap());
        assert_eq!(
            b.lookup(&scope, &key, "1").unwrap(),
            Some(format!("{new}:2:{digest}"))
        );
        b.finish_scan(&scope, "").unwrap();
        b.finish_scan(&scope, &key).unwrap();
        assert_eq!(
            a.references_many(&keys).unwrap(),
            [REFERENCED, UNREFERENCED]
        );
    }

    #[test]
    fn reference_coverage_requires_readable_authority() {
        let tmp = tempfile::tempdir().unwrap();
        let mut catalog = Index::open(tmp.path(), CATALOG).unwrap();
        assert!(catalog.references_many(&[]).is_err());
        assert!(catalog.references_many(&[String::new()]).is_err());
        assert!(catalog.references_many(&["bad\0key".to_string()]).is_err());
        assert!(catalog
            .references_many(&vec!["one".to_owned(); MAXIMUM_ROWS + 1])
            .is_err());
        assert!(catalog.page_bakes("").is_err());
        assert!(catalog.revoke_page(&["a".to_owned()]).is_err());
        catalog.db.execute("DELETE FROM coverage", []).unwrap();
        assert!(catalog.references_many(&["missing".to_owned()]).is_err());
        assert!(catalog.set_references_complete(true).is_err());
        let mut bake = Index::open(tmp.path(), BAKE).unwrap();
        assert!(bake.references_many(&["container".to_owned()]).is_err());
        assert!(bake.set_references_complete(true).is_err());
        assert!(bake.page_bakes("invalid").is_err());
    }

    #[test]
    fn bake_pages_cover_retired_and_unclassified_files_until_forget() {
        let tmp = tempfile::tempdir().unwrap();
        let mut index = Index::open(tmp.path(), BAKE).unwrap();
        let digest = "1".repeat(64);
        publish(&mut index, "geometry", "legacy", "v1", 0);
        let retired = publish(&mut index, "geometry", "gone", "v1", 1);
        assert!(index.retire_exact(&retired, 2, &"a".repeat(64)).unwrap());
        // Fill two pages in one commit so the test is independent of per-file fsync latency.
        let tx = index.db.transaction().unwrap();
        for id in (2..=MAXIMUM_ROWS + 1).rev() {
            tx.execute(
                "INSERT INTO objects(instance,scope,key,version,size,digest,live,container)
                 VALUES(?1,'geometry',?1,'v1',1,?2,1,?3)",
                params![format!("{id:032x}"), digest, format!("o:雪:{id}")],
            )
            .unwrap();
        }
        tx.commit().unwrap();
        let first = index.page_bakes("").unwrap();
        assert_eq!(first.len(), MAXIMUM_ROWS);
        assert_eq!(first[0][1], "");
        assert_eq!(first[0][2], "geometry");
        assert_eq!(first[0][3], "v1");
        assert!(first[1][0].starts_with(&retired));
        assert_eq!(first[2][1], "o:雪:2");
        let cursor = first.last().unwrap()[0].split(':').next().unwrap();
        let last = index.page_bakes(cursor).unwrap();
        assert_eq!(last.len(), 2);
        assert_eq!(last[1][1], format!("o:雪:{}", MAXIMUM_ROWS + 1));
        assert!(index
            .page_bakes(last[1][0].split(':').next().unwrap())
            .unwrap()
            .is_empty());
        let mut page: Vec<_> = first.into_iter().map(|[entry, ..]| entry).collect();
        page.push(last[0][0].clone());
        assert!(index.revoke_page(&page).is_err());
        page.pop();
        index.revoke_page(&page).unwrap();
        assert_eq!(index.page_bakes("").unwrap().len(), MAXIMUM_ROWS);
        assert!(index.lookup("geometry", "legacy", "v1").unwrap().is_none());
        assert_eq!(index.retired().unwrap().lines().count(), MAXIMUM_ROWS);
        index
            .forget_page(
                &page
                    .iter()
                    .map(|row| &row[..32])
                    .collect::<Vec<_>>()
                    .join("\n"),
            )
            .unwrap();
        assert_eq!(index.page_bakes("").unwrap(), last);
    }

    #[test]
    fn stale_bake_revocation_cannot_retire_a_successor_or_part_of_a_page() {
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = Index::open(tmp.path(), BAKE).unwrap();
        let mut writer = Index::open(tmp.path(), BAKE).unwrap();
        let digest = "b".repeat(64);
        for (id, key) in [(1, "one"), (2, "two")] {
            writer
                .publish_with_container(
                    "animation",
                    key,
                    "a1",
                    (&format!("{id:032x}"), 4, &digest),
                    "o:1:2",
                )
                .unwrap();
        }
        let page: Vec<String> = reader
            .page_bakes("")
            .unwrap()
            .into_iter()
            .map(|[entry, ..]| entry)
            .collect();
        assert!(reader
            .revoke_page(&[page[0].clone(), page[0].clone()])
            .is_err());
        assert!(reader
            .revoke_page(&[page[0].clone(), page[1].replace(":4:", ":9:")])
            .is_err());
        assert!(reader
            .revoke_page(&[page[0].clone(), "invalid".to_owned()])
            .is_err());
        writer
            .publish_with_container(
                "animation",
                "two",
                "a1",
                (&"c".repeat(32), 4, &digest),
                "replacement",
            )
            .unwrap();
        // The superseded object is still owned and can be re-revoked, but a forgotten
        // instance rejects the whole page. Neither path touches the newer production.
        reader.revoke_page(&page[1..]).unwrap();
        writer.forget_page(&page[1][..32]).unwrap();
        assert!(reader.revoke_page(&page).is_err());
        assert!(reader.db.is_autocommit());
        assert!(reader.lookup("animation", "one", "a1").unwrap().is_some());
        assert!(reader.lookup("animation", "two", "a1").unwrap().is_some());
        let current = reader.page_bakes("").unwrap();
        assert_eq!(current.len(), 2);
        assert_eq!(current[0][0], page[0]);
        assert_eq!(current[1][1], "replacement");
    }

    #[test]
    fn malformed_descriptors_and_keys_never_cross_jni() {
        let tmp = tempfile::tempdir().unwrap();
        let mut db = Index::open(tmp.path(), REMOTE).unwrap();
        assert!(db.lookup("scope\0", "key", "v1").is_err());
        assert!(db.lookup("scope", &"x".repeat(4097), "v1").is_err());
        publish(&mut db, "remote", "key", "v1", 1);
        db.db
            .execute("UPDATE objects SET size=2147483648", [])
            .unwrap();
        assert!(db.lookup("remote", "key", "v1").is_err());
        db.db
            .execute(
                "UPDATE objects SET size=1,live=0,digest=?",
                [format!("{}\n", "a".repeat(63))],
            )
            .unwrap();
        assert!(db.retired().is_err());
    }

    #[test]
    fn ignored_insert_rolls_back_replacement() {
        let tmp = tempfile::tempdir().unwrap();
        let mut db = Index::open(tmp.path(), REMOTE).unwrap();
        let first = publish(&mut db, "remote", "k", "v", 1);
        db.db
            .execute_batch(
                "CREATE TEMP TRIGGER skip BEFORE INSERT ON objects BEGIN SELECT RAISE(IGNORE); END",
            )
            .unwrap();
        assert!(db
            .publish("remote", "k", "v", &"b".repeat(32), 1, &"f".repeat(64))
            .is_err());
        assert!(db.db.is_autocommit());
        assert!(db
            .lookup("remote", "k", "v")
            .unwrap()
            .unwrap()
            .starts_with(&first));
        assert!(db.retired().unwrap().is_empty());
    }

    #[test]
    fn refuses_sidecar_directories_and_exhausted_maintenance_revision() {
        let tmp = tempfile::tempdir().unwrap();
        let orphan = tmp.path().join("remote-c1.sqlite-wal");
        fs::write(&orphan, b"unclaimed").unwrap();
        assert!(Index::open(tmp.path(), REMOTE).is_err());
        assert!(!tmp.path().join("remote-c1.sqlite").exists());
        assert_eq!(fs::read(orphan).unwrap(), b"unclaimed");
        let mut index = Index::open(tmp.path(), CATALOG).unwrap();
        assert!(index.maintenance(0, -1, false).is_err());
        index
            .db
            .execute("UPDATE maintenance SET revision=?", [i64::MAX])
            .unwrap();
        assert!(index.maintenance(-1, -1, true).is_err());
        assert_eq!(
            index.maintenance(-2, -1, false).unwrap(),
            format!("{}:-1:0", i64::MAX)
        );
        drop(index);
        fs::create_dir(tmp.path().join("catalog-c1.sqlite-journal")).unwrap();
        assert!(Index::open(tmp.path(), CATALOG).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn regular_database_replacement_invalidates_handle() {
        let tmp = tempfile::tempdir().unwrap();
        let db = Index::open(tmp.path(), BAKE).unwrap();
        fs::rename(&db.path, tmp.path().join("old.sqlite")).unwrap();
        fs::write(&db.path, []).unwrap();
        assert!(db.verify().is_err());
    }
}
