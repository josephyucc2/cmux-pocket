//! In-app update support: `latest.json` metadata and chunked APK download.
//!
//! The phone never names a path: the APK is whatever `latest.json`'s `file`
//! says, and that must be a plain file inside the updates directory. Errors
//! carry a fixed message so nothing about the file system leaks.

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use serde_json::{json, Value};
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

/// Largest chunk returned by one `update.download`.
pub const MAX_CHUNK: u64 = 1 << 20;

pub const DENIED: &str = "update not accessible";

fn denied() -> String {
    DENIED.to_string()
}

/// Reads `latest.json`; `Ok(None)` when it does not exist. Invalid JSON, or a
/// `file` that is not a plain name, is an error (not `None`) so a broken
/// release is noticed instead of silently looking like "no update".
pub fn check(dir: &Path) -> Result<Option<Value>, String> {
    let raw = match fs::read(dir.join("latest.json")) {
        Ok(raw) => raw,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(denied()),
    };
    let meta: Value = serde_json::from_slice(&raw).map_err(|_| denied())?;
    plain_name(&meta).ok_or_else(denied)?;
    Ok(Some(meta))
}

fn plain_name(meta: &Value) -> Option<&str> {
    let name = meta.get("file")?.as_str()?;
    let bad = name.is_empty()
        || name.starts_with('.')
        || name.contains(['/', '\\', '\0'])
        || name.contains("..");
    (!bad).then_some(name)
}

/// Reads a chunk of the APK named by `latest.json`.
pub fn download(dir: &Path, offset: Option<u64>, length: Option<u64>) -> Result<Value, String> {
    let meta = check(dir)?.ok_or_else(denied)?;
    let name = plain_name(&meta).ok_or_else(denied)?;
    let canon_dir = fs::canonicalize(dir).map_err(|_| denied())?;
    let canonical = fs::canonicalize(dir.join(name)).map_err(|_| denied())?;
    if !canonical.starts_with(&canon_dir) || !canonical.is_file() {
        return Err(denied());
    }
    let mut file = File::open(&canonical).map_err(|_| denied())?;
    let size = file.metadata().map_err(|_| denied())?.len();
    let start = offset.unwrap_or(0).min(size);
    let want = length.unwrap_or(MAX_CHUNK).min(MAX_CHUNK).min(size - start);
    file.seek(SeekFrom::Start(start)).map_err(|_| denied())?;
    let mut buf = Vec::new();
    file.take(want).read_to_end(&mut buf).map_err(|_| denied())?;
    Ok(json!({"file": name, "size": size, "offset": start, "data_base64": B64.encode(&buf)}))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    use std::path::PathBuf;

    fn scratch(tag: &str) -> PathBuf {
        let dir = fs::canonicalize(std::env::temp_dir())
            .unwrap()
            .join(format!("cmux-pocket-updates-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn release(dir: &Path, file: &str, apk: &[u8]) {
        fs::write(dir.join("a.apk"), apk).unwrap();
        fs::write(
            dir.join("latest.json"),
            json!({"versionCode": 2, "versionName": "0.2", "sha256": "x", "size": apk.len(), "notes": "n", "file": file})
                .to_string(),
        )
        .unwrap();
    }

    fn data(v: &Value) -> Vec<u8> {
        B64.decode(v["data_base64"].as_str().unwrap()).unwrap()
    }

    #[test]
    fn check_returns_contents_or_none() {
        let dir = scratch("check");
        assert_eq!(check(&dir), Ok(None));
        release(&dir, "a.apk", b"abc");
        let meta = check(&dir).unwrap().unwrap();
        assert_eq!(meta["versionCode"], 2);
        assert_eq!(meta["file"], "a.apk");
        fs::write(dir.join("latest.json"), "not json").unwrap();
        assert_eq!(check(&dir), Err(DENIED.to_string()));
    }

    #[test]
    fn download_chunks_and_clamps() {
        let dir = scratch("chunks");
        let apk: Vec<u8> = (0..(MAX_CHUNK + 100)).map(|i| i as u8).collect();
        release(&dir, "a.apk", &apk);
        let v = download(&dir, Some(2), Some(3)).unwrap();
        assert_eq!((v["size"].as_u64(), v["offset"].as_u64()), (Some(MAX_CHUNK + 100), Some(2)));
        assert_eq!(v["file"], "a.apk");
        assert_eq!(data(&v), apk[2..5]);
        assert_eq!(data(&download(&dir, None, Some(u64::MAX)).unwrap()).len() as u64, MAX_CHUNK);
        assert_eq!(data(&download(&dir, Some(MAX_CHUNK), None).unwrap()), apk[MAX_CHUNK as usize..]);
        assert!(data(&download(&dir, Some(u64::MAX), Some(10)).unwrap()).is_empty());
    }

    #[test]
    fn download_blocks_traversal() {
        let dir = scratch("trav");
        let outside = scratch("trav-outside");
        fs::write(outside.join("x.apk"), b"secret").unwrap();
        symlink(outside.join("x.apk"), dir.join("link.apk")).unwrap();
        for bad in ["../x.apk", "/etc/passwd", "a/b.apk", ".hidden.apk", "link.apk", "", "dir"] {
            release(&dir, bad, b"abc");
            assert_eq!(download(&dir, None, None), Err(DENIED.to_string()), "{bad}");
        }
        assert_eq!(download(&scratch("empty"), None, None), Err(DENIED.to_string()));
    }
}
