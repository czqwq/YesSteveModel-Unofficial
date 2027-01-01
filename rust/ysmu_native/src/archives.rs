//! ZIP metadata-only open and lazy payload reads. Port of upstream d8bddc21
//! codec/zip.cc:27-129,266-302,337-403. The 1.7.10 host keeps its archive VFS/root folding.
//! Native owns an open file plus central directory; opening never decompresses members.
use crate::jni_util;
use flate2::read::DeflateDecoder;
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jbyteArray, jlong};
use jni::JNIEnv;
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

type Result<T> = std::result::Result<T, String>;
fn integer(bytes: &[u8], start: usize, size: usize) -> Result<u64> {
    let data = bytes
        .get(start..start.checked_add(size).ok_or("ZIP offset overflow")?)
        .ok_or("truncated ZIP record")?;
    Ok(data.iter().enumerate().fold(0, |result, (index, byte)| {
        result | ((*byte as u64) << (index * 8))
    }))
}
fn read_at(file: &mut File, position: u64, count: usize) -> Result<Vec<u8>> {
    file.seek(SeekFrom::Start(position))
        .map_err(|e| e.to_string())?;
    let mut bytes = Vec::new();
    bytes.try_reserve_exact(count).map_err(|e| e.to_string())?;
    bytes.resize(count, 0);
    file.read_exact(&mut bytes).map_err(|e| e.to_string())?;
    Ok(bytes)
}
struct Directory {
    offset: u64,
    end: u64,
    bias: u64,
    count: u64,
}
fn locate(file: &mut File) -> Result<Directory> {
    let size = file.metadata().map_err(|e| e.to_string())?.len();
    if size < 22 {
        return Err("ZIP end record missing".into());
    }
    let tail_size = (size.min(22 + u16::MAX as u64)) as usize;
    let tail_start = size - tail_size as u64;
    let tail = read_at(file, tail_start, tail_size)?;
    let position = (0..=tail.len() - 22)
        .rev()
        .find(|&p| {
            tail[p..p + 4] == [80, 75, 5, 6]
                && integer(&tail, p + 20, 2).ok() == Some((tail.len() - p - 22) as u64)
        })
        .ok_or("invalid ZIP end record")?;
    let end = &tail[position..position + 22];
    if integer(end, 4, 2)? != 0
        || integer(end, 6, 2)? != 0
        || integer(end, 8, 2)? != integer(end, 10, 2)?
    {
        return Err("split ZIP archives are unsupported".into());
    }
    let mut count = integer(end, 10, 2)?;
    let mut directory_size = integer(end, 12, 4)?;
    let mut declared = integer(end, 16, 4)?;
    let mut directory_end = tail_start + position as u64;
    if count == u16::MAX as u64 || directory_size == u32::MAX as u64 || declared == u32::MAX as u64
    {
        let locator_pos = directory_end
            .checked_sub(20)
            .ok_or("ZIP64 locator missing")?;
        let locator = read_at(file, locator_pos, 20)?;
        if integer(&locator, 0, 4)? != 0x07064b50
            || integer(&locator, 4, 4)? != 0
            || integer(&locator, 16, 4)? != 1
        {
            return Err("invalid ZIP64 locator".into());
        }
        let zip64_position = integer(&locator, 8, 8)?;
        if zip64_position > locator_pos.saturating_sub(56) {
            return Err("invalid ZIP64 location".into());
        }
        let zip64 = read_at(file, zip64_position, 56)?;
        if integer(&zip64, 0, 4)? != 0x06064b50
            || integer(&zip64, 4, 8)? != locator_pos - zip64_position - 12
            || integer(&zip64, 16, 4)? != 0
            || integer(&zip64, 20, 4)? != 0
            || integer(&zip64, 24, 8)? != integer(&zip64, 32, 8)?
        {
            return Err("invalid ZIP64 end record".into());
        }
        count = integer(&zip64, 32, 8)?;
        directory_size = integer(&zip64, 40, 8)?;
        declared = integer(&zip64, 48, 8)?;
        directory_end = zip64_position;
    }
    let offset = directory_end
        .checked_sub(directory_size)
        .ok_or("invalid ZIP directory size")?;
    let bias = offset
        .checked_sub(declared)
        .ok_or("invalid ZIP directory offset")?;
    if directory_size > i32::MAX as u64 - 98 {
        return Err("ZIP directory too large".into());
    }
    Ok(Directory {
        offset,
        end: directory_end,
        bias,
        count,
    })
}
#[derive(Clone)]
struct Entry {
    name: String,
    size: u64,
    compressed: u64,
    crc: u32,
    method: u16,
    flags: u16,
    offset: u64,
}
struct Zip {
    file: File,
    entries: Vec<Entry>,
    archive_count: u64,
    length: u64,
}
impl Zip {
    fn open(path: &Path) -> Result<Self> {
        let mut file = File::open(path).map_err(|e| e.to_string())?;
        let length = file.metadata().map_err(|e| e.to_string())?.len();
        let directory = locate(&mut file)?;
        let bytes = read_at(
            &mut file,
            directory.offset,
            (directory.end - directory.offset) as usize,
        )?;
        let mut entries = Vec::new();
        let mut names = HashSet::new();
        let mut directories = HashSet::new();
        let mut position = 0usize;
        for _ in 0..directory.count {
            if integer(&bytes, position, 4)? != 0x02014b50 {
                return Err("invalid ZIP member directory".into());
            }
            let header = bytes
                .get(position..position + 46)
                .ok_or("truncated ZIP member")?;
            let flags = integer(header, 8, 2)? as u16;
            let method = integer(header, 10, 2)? as u16;
            let crc = integer(header, 16, 4)? as u32;
            let mut compressed = integer(header, 20, 4)?;
            let mut size = integer(header, 24, 4)?;
            let name_len = integer(header, 28, 2)? as usize;
            let extra_len = integer(header, 30, 2)? as usize;
            let comment_len = integer(header, 32, 2)? as usize;
            let mut disk = integer(header, 34, 2)?;
            let external = integer(header, 38, 4)? as u32;
            let mut offset = integer(header, 42, 4)?;
            position = position
                .checked_add(46)
                .ok_or("ZIP member offset overflow")?;
            let name_bytes = bytes
                .get(position..position + name_len)
                .ok_or("truncated ZIP name")?;
            // UTF-8 is the archive boundary used by the upstream VFS. Legacy non-UTF8 archives
            // are declined here and continue through the host's existing archive decoder.
            let name = std::str::from_utf8(name_bytes)
                .map_err(|_| "ZIP name is not UTF-8")?
                .to_owned();
            position += name_len;
            let extra = bytes
                .get(position..position + extra_len)
                .ok_or("truncated ZIP extra fields")?;
            let mut extra_pos = 0usize;
            while extra_pos < extra.len() {
                let kind = integer(extra, extra_pos, 2)?;
                let size_extra = integer(extra, extra_pos + 2, 2)? as usize;
                extra_pos += 4;
                let field = extra
                    .get(extra_pos..extra_pos + size_extra)
                    .ok_or("truncated ZIP extra field")?;
                if kind == 1 {
                    let mut p = 0;
                    if size == u32::MAX as u64 {
                        size = integer(field, p, 8)?;
                        p += 8;
                    }
                    if compressed == u32::MAX as u64 {
                        compressed = integer(field, p, 8)?;
                        p += 8;
                    }
                    if offset == u32::MAX as u64 {
                        offset = integer(field, p, 8)?;
                        p += 8;
                    }
                    if disk == u16::MAX as u64 {
                        disk = integer(field, p, 4)?;
                    }
                }
                extra_pos += size_extra;
            }
            position = position
                .checked_add(extra_len + comment_len)
                .ok_or("ZIP member offset overflow")?;
            if position > bytes.len() || disk != 0 {
                return Err("invalid ZIP member bounds".into());
            }
            if (external >> 16) & 0xf000 == 0xa000 {
                return Err("archive links are unsupported".into());
            }
            let offset = offset
                .checked_add(directory.bias)
                .ok_or("ZIP member offset overflow")?;
            if name.ends_with('/') {
                continue;
            }
            validate_name(&name)?;
            if !names.insert(name.clone()) || directories.contains(&name) {
                return Err("ambiguous archive member".into());
            }
            for (index, _) in name.match_indices('/') {
                let parent = &name[..index];
                if names.contains(parent) {
                    return Err("ambiguous archive member".into());
                }
                directories.insert(parent.to_owned());
            }
            entries.push(Entry {
                name,
                size,
                compressed,
                crc,
                method,
                flags,
                offset,
            });
        }
        if position != bytes.len() {
            let rest = &bytes[position..];
            if integer(rest, 0, 4)? != 0x05054b50 || integer(rest, 4, 2)? as usize != rest.len() - 6
            {
                return Err("invalid ZIP directory trailer".into());
            }
        }
        Ok(Self {
            file,
            entries,
            archive_count: directory.count,
            length,
        })
    }
    fn metadata(&self) -> Result<Vec<u8>> {
        let count = i32::try_from(self.entries.len()).map_err(|_| "too many ZIP entries")?;
        let mut out = count.to_be_bytes().to_vec();
        let archive_count = i32::try_from(self.archive_count).map_err(|_| "too many ZIP entries")?;
        out.extend_from_slice(&archive_count.to_be_bytes());
        for entry in &self.entries {
            out.extend_from_slice(&(entry.name.len() as i32).to_be_bytes());
            out.extend_from_slice(entry.name.as_bytes());
            out.extend_from_slice(&entry.size.to_be_bytes());
            out.extend_from_slice(&entry.crc.to_be_bytes());
            out.extend_from_slice(&entry.method.to_be_bytes());
            out.extend_from_slice(&entry.flags.to_be_bytes());
        }
        Ok(out)
    }
    fn extract(&mut self, name: &str) -> Result<Vec<u8>> {
        let entry = self
            .entries
            .iter()
            .find(|v| v.name == name)
            .ok_or("ZIP member not found")?
            .clone();
        if entry.flags & 1 != 0 {
            return Err("encrypted ZIP member unsupported".into());
        }
        if entry.size > i32::MAX as u64 || entry.compressed > i32::MAX as u64 {
            return Err("ZIP member exceeds host buffer size".into());
        }
        let local = read_at(&mut self.file, entry.offset, 30)?;
        if integer(&local, 0, 4)? != 0x04034b50 || integer(&local, 8, 2)? != entry.method as u64 {
            return Err("invalid ZIP local member".into());
        }
        let start = entry
            .offset
            .checked_add(30 + integer(&local, 26, 2)? + integer(&local, 28, 2)?)
            .ok_or("ZIP member range overflow")?;
        if start
            .checked_add(entry.compressed)
            .ok_or("ZIP member range overflow")?
            > self.length
        {
            return Err("truncated ZIP payload".into());
        }
        self.file
            .seek(SeekFrom::Start(start))
            .map_err(|e| e.to_string())?;
        let input = (&mut self.file).take(entry.compressed);
        let mut output = Vec::new();
        output
            .try_reserve_exact(entry.size as usize)
            .map_err(|e| e.to_string())?;
        match entry.method {
            0 => {
                input
                    .take(entry.size + 1)
                    .read_to_end(&mut output)
                    .map_err(|e| e.to_string())?;
            }
            8 => {
                DeflateDecoder::new(input)
                    .take(entry.size + 1)
                    .read_to_end(&mut output)
                    .map_err(|e| e.to_string())?;
            }
            _ => return Err("unsupported ZIP compression method".into()),
        }
        if output.len() != entry.size as usize || crc32fast::hash(&output) != entry.crc {
            return Err("invalid ZIP member size or checksum".into());
        }
        Ok(output)
    }
}
fn validate_name(name: &str) -> Result<()> {
    if name.is_empty()
        || name.contains(char::from(0))
        || name.contains(char::from(92))
        || name.contains(':')
        || name.starts_with('/')
        || name
            .split('/')
            .any(|p| p.is_empty() || p == "." || p == "..")
    {
        return Err("invalid archive member path".into());
    }
    Ok(())
}

static NEXT: AtomicU64 = AtomicU64::new(1);
static ARCHIVES: OnceLock<Mutex<HashMap<u64, Arc<Mutex<Zip>>>>> = OnceLock::new();
fn archives() -> &'static Mutex<HashMap<u64, Arc<Mutex<Zip>>>> {
    ARCHIVES.get_or_init(Mutex::default)
}
fn archive(handle: jlong) -> Result<Arc<Mutex<Zip>>> {
    archives()
        .lock()
        .map_err(|_| "ZIP registry poisoned")?
        .get(&(handle as u64))
        .cloned()
        .ok_or_else(|| "ZIP owner was released".into())
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeArchives_openZipNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    path: JString<'a>,
) -> jlong {
    jni_util::guard(&mut env, 0, |env| {
        let path = jni_util::strict_string(env, &path)?;
        let value = Zip::open(Path::new(&path))?;
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        archives()
            .lock()
            .map_err(|_| "ZIP registry poisoned")?
            .insert(id, Arc::new(Mutex::new(value)));
        Ok(id as jlong)
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeArchives_entriesNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let archive = archive(handle)?;
        let zip = archive.lock().map_err(|_| "ZIP owner poisoned")?;
        Ok(jni_util::new_bytes(env, &zip.metadata()?)?.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeArchives_extractNative<'a>(
    mut env: JNIEnv<'a>,
    _owner: JObject<'a>,
    handle: jlong,
    name: JString<'a>,
) -> jbyteArray {
    jni_util::guard(&mut env, std::ptr::null_mut(), |env| {
        let name = jni_util::strict_string(env, &name)?;
        let archive = archive(handle)?;
        let mut zip = archive.lock().map_err(|_| "ZIP owner poisoned")?;
        Ok(jni_util::new_bytes(env, &zip.extract(&name)?)?.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_com_fox_ysmu_nativebridge_NativeArchives_closeNative<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    jni_util::guard(&mut env, (), |_| {
        archives()
            .lock()
            .map_err(|_| "ZIP registry poisoned")?
            .remove(&(handle as u64));
        Ok(())
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn put(bytes: &mut Vec<u8>, value: u64, count: usize) {
        bytes.extend((0..count).map(|index| (value >> (index * 8)) as u8));
    }

    fn fixture(zip64: bool, prefix: bool, comment: bool, deflate: bool) -> Vec<u8> {
        let name = b"bundle/model/ysm.json";
        let payload = b"{\"textures\":{\"default\":\"main.png\"}}";
        let encoded = if deflate {
            let mut encoder =
                flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::default());
            encoder.write_all(payload).unwrap();
            encoder.finish().unwrap()
        } else {
            payload.to_vec()
        };
        let mut bytes = if prefix {
            b"self-extracting-prefix".to_vec()
        } else {
            Vec::new()
        };
        let bias = bytes.len() as u64;
        put(&mut bytes, 0x04034b50, 4);
        put(&mut bytes, 20, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, if deflate { 8 } else { 0 }, 2);
        put(&mut bytes, 0, 4);
        put(&mut bytes, crc32fast::hash(payload) as u64, 4);
        put(&mut bytes, encoded.len() as u64, 4);
        put(&mut bytes, payload.len() as u64, 4);
        put(&mut bytes, name.len() as u64, 2);
        put(&mut bytes, 0, 2);
        bytes.extend_from_slice(name);
        bytes.extend_from_slice(&encoded);
        let directory = bytes.len() as u64;
        put(&mut bytes, 0x02014b50, 4);
        put(&mut bytes, 20, 2);
        put(&mut bytes, 20, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, if deflate { 8 } else { 0 }, 2);
        put(&mut bytes, 0, 4);
        put(&mut bytes, crc32fast::hash(payload) as u64, 4);
        put(&mut bytes, encoded.len() as u64, 4);
        put(&mut bytes, payload.len() as u64, 4);
        put(&mut bytes, name.len() as u64, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, 0, 4);
        put(&mut bytes, 0, 4);
        bytes.extend_from_slice(name);
        let directory_size = bytes.len() as u64 - directory;
        if zip64 {
            let record = bytes.len() as u64;
            put(&mut bytes, 0x06064b50, 4);
            put(&mut bytes, 44, 8);
            put(&mut bytes, 45, 2);
            put(&mut bytes, 45, 2);
            put(&mut bytes, 0, 4);
            put(&mut bytes, 0, 4);
            put(&mut bytes, 1, 8);
            put(&mut bytes, 1, 8);
            put(&mut bytes, directory_size, 8);
            put(&mut bytes, directory - bias, 8);
            put(&mut bytes, 0x07064b50, 4);
            put(&mut bytes, 0, 4);
            put(&mut bytes, record, 8);
            put(&mut bytes, 1, 4);
        }
        put(&mut bytes, 0x06054b50, 4);
        put(&mut bytes, 0, 2);
        put(&mut bytes, 0, 2);
        put(&mut bytes, if zip64 { u16::MAX as u64 } else { 1 }, 2);
        put(&mut bytes, if zip64 { u16::MAX as u64 } else { 1 }, 2);
        put(
            &mut bytes,
            if zip64 {
                u32::MAX as u64
            } else {
                directory_size
            },
            4,
        );
        put(
            &mut bytes,
            if zip64 {
                u32::MAX as u64
            } else {
                directory - bias
            },
            4,
        );
        let comment = if comment {
            b"comment with misleading PK signature".as_slice()
        } else {
            b""
        };
        put(&mut bytes, comment.len() as u64, 2);
        bytes.extend_from_slice(comment);
        bytes
    }

    #[test]
    fn directory_comment_prefix_zip64_and_compression_variants_extract() {
        let root = tempfile::tempdir().unwrap();
        let mut canonical = None;
        for flags in 0..16 {
            let path = root.path().join(format!("variant-{flags}.zip"));
            std::fs::write(
                &path,
                fixture(
                    flags & 1 != 0,
                    flags & 2 != 0,
                    flags & 4 != 0,
                    flags & 8 != 0,
                ),
            )
            .unwrap();
            let mut archive = Zip::open(&path).unwrap_or_else(|e| panic!("variant {flags}: {e}"));
            let mut metadata = archive.metadata().unwrap();
            // NativeArchives.java:99-102 reads the method and flags separately. Only the
            // method differs for DEFLATE vs STORE. Assert it before comparing the rest.
            let method = metadata.len() - 4;
            let expected_method: u16 = if flags & 8 != 0 { 8 } else { 0 };
            assert_eq!(&metadata[method..method + 2], &expected_method.to_be_bytes());
            metadata[method..method + 2].fill(0);
            if let Some(expected) = &canonical {
                assert_eq!(&metadata, expected, "variant {flags}");
            } else {
                canonical = Some(metadata);
            }
            assert_eq!(
                archive.extract("bundle/model/ysm.json").unwrap(),
                b"{\"textures\":{\"default\":\"main.png\"}}"
            );
        }
    }

    #[test]
    fn payload_damage_does_not_decode_during_metadata_open_but_fails_extract() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().join("damaged.zip");
        let mut bytes = fixture(false, false, false, false);
        bytes[30 + b"bundle/model/ysm.json".len()] ^= 1;
        std::fs::write(&path, bytes).unwrap();
        let mut archive = Zip::open(&path).unwrap();
        assert_eq!(archive.entries.len(), 1);
        assert!(archive.extract("bundle/model/ysm.json").is_err());
    }
    #[test]
    fn archive_paths_reject_escape_and_ambiguous_components() {
        for name in [
            "/absolute",
            "../escape",
            "a/../b",
            "a//b",
            "a/./b",
            "C:/root",
        ] {
            assert!(validate_name(name).is_err(), "{name}");
        }
        assert!(validate_name("模型/textures/main.png").is_ok());
    }
}
