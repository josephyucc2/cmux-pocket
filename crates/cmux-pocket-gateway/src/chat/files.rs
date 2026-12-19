//! Restricted file read (for the chat view) and chunked upload (for attachments).
//!
//! Errors carry a fixed message on purpose: callers must not learn anything
//! about the file system beyond "allowed" or "not allowed".

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use serde_json::{json, Value};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};

pub const MAX_IMAGE_BYTES: u64 = 10 << 20;
pub const MAX_MARKDOWN_BYTES: u64 = 1 << 20;
/// Ceiling for `download: true` reads (any file type); the phone fetches it in chunks.
pub const MAX_DOWNLOAD_BYTES: u64 = 100 << 20;
const DOWNLOAD_CHUNK: u64 = 1 << 20;
pub const MAX_UPLOAD_BYTES: u64 = 200 << 20;
/// Largest raw chunk one `file.upload` call may carry (the phone and the web client send 1 MiB).
pub const MAX_UPLOAD_CHUNK: usize = 1 << 20;
/// Uploads older than this are swept.
pub const UPLOAD_MAX_AGE: std::time::Duration = std::time::Duration::from_secs(7 * 86400);
const MAX_NAME_BYTES: usize = 120;

pub const DENIED: &str = "file not accessible";
/// Only for `download` reads: the phone shows a separate message for it.
pub const TOO_LARGE: &str = "file too large";
/// Only for `download` reads, and only after every check passed, so it leaks nothing about the file system.
pub const CHANGED: &str = "file changed";

fn denied() -> String {
    DENIED.to_string()
}

fn mime_and_limit(path: &Path) -> Option<(&'static str, u64)> {
    let ext = path.extension()?.to_str()?.to_ascii_lowercase();
    Some(match ext.as_str() {
        "png" => ("image/png", MAX_IMAGE_BYTES),
        "jpg" | "jpeg" => ("image/jpeg", MAX_IMAGE_BYTES),
        "gif" => ("image/gif", MAX_IMAGE_BYTES),
        "webp" => ("image/webp", MAX_IMAGE_BYTES),
        "md" => ("text/markdown", MAX_MARKDOWN_BYTES),
        _ => return None,
    })
}

/// Mime for download mode; unknown extensions are plain bytes.
fn download_mime(path: &Path) -> &'static str {
    let ext = path.extension().and_then(|e| e.to_str()).map(str::to_ascii_lowercase);
    match ext.as_deref() {
        Some("png") => "image/png",
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        Some("md") => "text/markdown",
        Some("pdf") => "application/pdf",
        Some("zip") => "application/zip",
        Some("txt" | "log") => "text/plain",
        Some("json") => "application/json",
        Some("html") => "text/html",
        Some("csv") => "text/csv",
        Some("apk") => "application/vnd.android.package-archive",
        Some("mp4") => "video/mp4",
        Some("mp3") => "audio/mpeg",
        Some("wav") => "audio/wav",
        _ => "application/octet-stream",
    }
}

fn has_hidden_component(path: &Path) -> bool {
    path.components().any(|c| match c {
        Component::Normal(n) => n.to_string_lossy().starts_with('.'),
        _ => false,
    })
}

fn expand(raw: &str, home: Option<&Path>) -> Option<PathBuf> {
    match raw.strip_prefix("~/") {
        Some(rest) => home.map(|h| h.join(rest)),
        None => Some(PathBuf::from(raw)),
    }
}

/// Reads (a chunk of) a file under the session's working directories.
///
/// `roots` are the session's `cwd` / `launch_working_directory`; a relative
/// `raw_path` is tried against each in order. `download` lifts the extension
/// allow-list (all other checks stay), skips thumbnails and caps a reply at 1 MB.
pub fn read_file(
    roots: &[PathBuf],
    home: Option<&Path>,
    raw_path: &str,
    offset: Option<u64>,
    length: Option<u64>,
    max_px: Option<u32>,
    download: bool,
) -> Result<Value, String> {
    let canon_roots: Vec<PathBuf> = roots.iter().filter_map(|r| fs::canonicalize(r).ok()).collect();
    if canon_roots.is_empty() || raw_path.is_empty() || raw_path.contains('\0') {
        return Err(denied());
    }
    let requested = expand(raw_path, home).ok_or_else(denied)?;
    let candidates: Vec<PathBuf> = if requested.is_absolute() {
        vec![requested]
    } else {
        roots.iter().map(|r| r.join(&requested)).collect()
    };
    let canonical = candidates
        .iter()
        .filter_map(|c| fs::canonicalize(c).ok())
        .find(|c| canon_roots.iter().any(|r| c.starts_with(r)))
        .ok_or_else(denied)?;
    if has_hidden_component(&canonical) {
        return Err(denied());
    }
    // The extension is checked on the canonical path so a symlink cannot
    // present a disallowed file under an allowed name.
    let (mime, limit) = if download {
        (download_mime(&canonical), MAX_DOWNLOAD_BYTES)
    } else {
        mime_and_limit(&canonical).ok_or_else(denied)?
    };

    // Checked before opening too: opening a FIFO would block forever.
    if !canonical.is_file() {
        return Err(denied());
    }
    let mut file = File::open(&canonical).map_err(|_| denied())?;
    let meta = file.metadata().map_err(|_| denied())?;
    if !meta.is_file() {
        return Err(denied());
    }
    if meta.len() > limit {
        return Err(if download { TOO_LARGE.to_string() } else { denied() });
    }
    let orig_size = meta.len();
    let mut mime = mime;
    let mut thumbnail = false;
    if let (Some(px), true) = (max_px.filter(|_| !download), mime.starts_with("image/")) {
        if let Some((tf, tlen)) = thumbnail_for(&canonical, &meta, px.clamp(64, 2048)) {
            if let Ok(f) = File::open(&tf) {
                file = f;
                mime = "image/jpeg";
                thumbnail = true;
                let _ = tlen;
            }
        }
    }
    let size = if thumbnail { file.metadata().map_err(|_| denied())?.len() } else { orig_size };
    let start = offset.unwrap_or(0).min(size);
    let cap = if download { DOWNLOAD_CHUNK } else { u64::MAX };
    let want = length.unwrap_or(size).min(cap).min(size - start);
    let buf = read_chunk(&mut file, start, want, download.then_some(&meta))?;
    let mut out = json!({
        "path": canonical.to_string_lossy(),
        "mime": mime,
        "size": size,
        "data_base64": B64.encode(&buf),
    });
    // The phone compares it across the pieces: a rewrite to the same size between two requests shows only here.
    // shortcut: a rewrite that keeps both size and mtime (cp -p, same tick) passes; send a content hash if that ever matters.
    if let Some(ns) = mtime_ns(&meta).filter(|_| download) {
        out["mtime_ns"] = json!(ns);
    }
    if thumbnail {
        out["thumbnail"] = json!(true);
        out["original_size"] = json!(orig_size);
    }
    Ok(out)
}

/// Nanoseconds since 1970; None when the file system gives no usable modification time.
fn mtime_ns(meta: &fs::Metadata) -> Option<u64> {
    let since = meta.modified().ok()?.duration_since(std::time::UNIX_EPOCH).ok()?;
    u64::try_from(since.as_nanos()).ok()
}

/// Reads `want` bytes at `start`; with `expect` (the handle's metadata from before the read), fails if the
/// same handle now reports another size or modification time.
fn read_chunk(file: &mut File, start: u64, want: u64, expect: Option<&fs::Metadata>) -> Result<Vec<u8>, String> {
    file.seek(SeekFrom::Start(start)).map_err(|_| denied())?;
    let mut buf = Vec::new();
    (&*file).take(want).read_to_end(&mut buf).map_err(|_| denied())?;
    // Re-checked after the read: a file that grew meanwhile would make the phone think it is complete.
    if let Some(expect) = expect {
        let now = file.metadata().map_err(|_| denied())?;
        if now.len() != expect.len() || now.modified().ok() != expect.modified().ok() {
            return Err(CHANGED.to_string());
        }
    }
    Ok(buf)
}

/// Cached JPEG thumbnail via macOS `sips`; None = serve the original.
fn thumbnail_for(src: &Path, meta: &fs::Metadata, px: u32) -> Option<(PathBuf, u64)> {
    use std::hash::{Hash, Hasher};
    let dir = thumb_dir()?;
    private_dir(&dir).ok()?;
    let mtime = meta.modified().ok()?.duration_since(std::time::UNIX_EPOCH).ok()?.as_nanos();
    let mut h = std::collections::hash_map::DefaultHasher::new();
    (src, meta.len(), mtime, px).hash(&mut h);
    let dest = dir.join(format!("{:016x}.jpg", h.finish()));
    if let Ok(m) = fs::metadata(&dest) {
        let _ = File::options().write(true).open(&dest).and_then(|f| f.set_modified(std::time::SystemTime::now())); // LRU touch
        return (m.len() < meta.len()).then_some((dest, m.len()));
    }
    static SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp = dir.join(format!("{:016x}.{}.{seq}.tmp.jpg", h.finish(), std::process::id()));
    let mut child = std::process::Command::new("/usr/bin/sips")
        .args(["-Z", &px.to_string(), "-s", "format", "jpeg"])
        .arg(src)
        .arg("--out")
        .arg(&tmp)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn()
        .ok()?;
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    let success = loop {
        match child.try_wait() {
            Ok(Some(st)) => break st.success(),
            Ok(None) if std::time::Instant::now() < deadline => {
                std::thread::sleep(std::time::Duration::from_millis(20))
            }
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                break false;
            }
        }
    };
    let len = fs::metadata(&tmp).map(|m| m.len()).unwrap_or(u64::MAX);
    if !success || len >= meta.len() || fs::rename(&tmp, &dest).is_err() {
        let _ = fs::remove_file(&tmp);
        return None;
    }
    Some((dest, len))
}

/// Thumbnail cache dir (None without $HOME).
pub fn thumb_dir() -> Option<PathBuf> {
    Some(PathBuf::from(std::env::var_os("HOME")?).join("Library/Caches/cmux-pocket-chat/thumbs"))
}

/// Deletes least-recently-modified files in `dir` until the total is at most `low` bytes,
/// but only when it exceeds `high`.
pub fn prune_dir(dir: &Path, high: u64, low: u64) {
    let Ok(rd) = fs::read_dir(dir) else { return };
    let mut files: Vec<_> = rd
        .flatten()
        .filter_map(|e| {
            let m = e.metadata().ok()?;
            m.is_file().then_some(())?;
            Some((m.modified().ok()?, m.len(), e.path()))
        })
        .collect();
    let mut total: u64 = files.iter().map(|f| f.1).sum();
    if total <= high {
        return;
    }
    files.sort();
    for (_, len, p) in files {
        if total <= low {
            break;
        }
        if fs::remove_file(&p).is_ok() {
            total -= len;
        }
    }
}

/// Prune at startup and hourly.
pub async fn run_thumb_pruner() {
    let mut tick = tokio::time::interval(std::time::Duration::from_secs(3600));
    loop {
        tick.tick().await;
        if let Some(dir) = thumb_dir() {
            let _ = tokio::task::spawn_blocking(move || prune_dir(&dir, 200 << 20, 150 << 20)).await;
        }
    }
}

/// Deletes regular files older than `max_age` in the `YYYYMMDD` subfolders of `root`, then those folders if empty.
/// Symlinks are never followed or removed through: `DirEntry::file_type` does not resolve them.
pub fn sweep_uploads(root: &Path, max_age: std::time::Duration) {
    let today = today(); // never removed: an upload may be about to create a file in it
    let Some(cutoff) = std::time::SystemTime::now().checked_sub(max_age) else { return };
    let Ok(days) = fs::read_dir(root) else { return };
    for day in days.flatten() {
        let name = day.file_name();
        let is_day = name.len() == 8 && name.as_encoded_bytes().iter().all(u8::is_ascii_digit);
        if !is_day || !day.file_type().is_ok_and(|t| t.is_dir()) {
            continue;
        }
        let Ok(files) = fs::read_dir(day.path()) else { continue };
        for f in files.flatten() {
            let old = f.metadata().ok().filter(|m| m.is_file()).and_then(|m| m.modified().ok()).is_some_and(|t| t < cutoff);
            // metadata() on a DirEntry does not follow symlinks, so a link is never "is_file".
            if old {
                if let Err(e) = fs::remove_file(f.path()) {
                    tracing::warn!(path = %f.path().display(), "upload sweep: remove file failed: {e}");
                }
            }
        }
        if name == today.as_str() {
            continue;
        }
        match fs::remove_dir(day.path()) {
            // not empty: files are still young
            Err(e) if e.kind() != io::ErrorKind::DirectoryNotEmpty => {
                tracing::warn!(path = %day.path().display(), "upload sweep: remove dir failed: {e}");
            }
            _ => {}
        }
    }
}

/// Sweep at startup and hourly.
pub async fn run_upload_sweeper(root: PathBuf) {
    let mut tick = tokio::time::interval(std::time::Duration::from_secs(3600));
    loop {
        tick.tick().await;
        let root = root.clone();
        if let Err(e) = tokio::task::spawn_blocking(move || sweep_uploads(&root, UPLOAD_MAX_AGE)).await {
            tracing::warn!("upload sweep task failed: {e}");
        }
    }
}

/// Splits an uploaded name into a safe (stem, extension) pair.
pub fn sanitize_name(name: &str) -> (String, String) {
    let last = name.rsplit(['/', '\\']).next().unwrap_or("");
    let cleaned: String = last
        .chars()
        .filter(|c| !c.is_control())
        .map(|c| {
            if c.is_alphanumeric() || matches!(c, '.' | '_' | '-') {
                c
            } else {
                '_'
            }
        })
        .collect();
    let cleaned = cleaned.trim_start_matches('.');
    let (stem, ext) = match cleaned.rfind('.') {
        Some(i) if i > 0 => (&cleaned[..i], &cleaned[i + 1..]),
        _ => (cleaned, ""),
    };
    let stem = if stem.is_empty() { "file" } else { stem };
    // An absurd extension would eat the whole budget; keep only a short one.
    let ext = if ext.len() > 16 { "" } else { ext };
    (stem.to_string(), ext.to_string())
}

/// Joins stem / collision suffix / extension within the byte budget.
fn compose_name(stem: &str, n: u32, ext: &str) -> String {
    let suffix = if n == 0 { String::new() } else { format!("-{n}") };
    let ext = if ext.is_empty() { String::new() } else { format!(".{ext}") };
    let budget = MAX_NAME_BYTES - suffix.len() - ext.len();
    let mut end = stem.len().min(budget);
    while !stem.is_char_boundary(end) {
        end -= 1;
    }
    format!("{}{suffix}{ext}", &stem[..end])
}

/// Local date as YYYYMMDD (no date crate in the workspace).
fn today() -> String {
    std::process::Command::new("/bin/date")
        .arg("+%Y%m%d")
        .output()
        .ok()
        .and_then(|o| String::from_utf8(o.stdout).ok())
        .map(|s| s.trim().to_string())
        .filter(|s| s.len() == 8 && s.bytes().all(|b| b.is_ascii_digit()))
        .unwrap_or_else(|| "undated".to_string())
}

fn private_dir(path: &Path) -> io::Result<()> {
    fs::DirBuilder::new().recursive(true).mode(0o700).create(path)
}

/// Stores one upload chunk. Without `continue_path` it creates a new file and
/// returns its path; with it, the chunk is appended to that earlier file.
pub fn upload(
    root: &Path,
    name: &str,
    data: &[u8],
    continue_path: Option<&str>,
) -> Result<(PathBuf, u64), String> {
    private_dir(root).map_err(|_| denied())?;
    let root = fs::canonicalize(root).map_err(|_| denied())?;

    let (path, mut file) = match continue_path {
        Some(p) => {
            let path = fs::canonicalize(p).map_err(|_| denied())?;
            if !path.starts_with(&root) {
                return Err(denied());
            }
            let file = OpenOptions::new().append(true).open(&path).map_err(|_| denied())?;
            (path, file)
        }
        None => {
            let dir = root.join(today());
            private_dir(&dir).map_err(|_| denied())?;
            let (stem, ext) = sanitize_name(name);
            let mut created = None;
            for n in 0..1000 {
                let path = dir.join(compose_name(&stem, n, &ext));
                match OpenOptions::new().write(true).create_new(true).mode(0o600).open(&path) {
                    Ok(f) => {
                        created = Some((path, f));
                        break;
                    }
                    Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                    Err(_) => return Err(denied()),
                }
            }
            created.ok_or_else(denied)?
        }
    };
    let meta = file.metadata().map_err(|_| denied())?;
    if !meta.is_file() {
        return Err(denied());
    }
    let total = meta.len() + data.len() as u64;
    if total > MAX_UPLOAD_BYTES {
        // A rejected first chunk must not leave an empty file behind.
        if continue_path.is_none() {
            let _ = fs::remove_file(&path);
        }
        return Err("upload too large".to_string());
    }
    file.write_all(data).map_err(|_| denied())?;
    Ok((path, total))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    /// A non-hidden scratch dir (tempdir names start with `.tmp` and would hit the hidden rule).
    fn scratch(tag: &str) -> PathBuf {
        let dir = fs::canonicalize(std::env::temp_dir())
            .unwrap()
            .join(format!("cmux-pocket-files-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn data_of(v: &Value) -> Vec<u8> {
        B64.decode(v["data_base64"].as_str().unwrap()).unwrap()
    }

    #[test]
    fn download_fails_when_the_file_grows_during_the_last_chunk() {
        let cwd = scratch("grow");
        let p = cwd.join("g.bin");
        fs::write(&p, b"0123456789").unwrap();
        let mut f = File::open(&p).unwrap();
        let meta = f.metadata().unwrap();
        assert_eq!(read_chunk(&mut f, 6, 4, Some(&meta)).unwrap(), b"6789");
        OpenOptions::new().append(true).open(&p).unwrap().write_all(b"more").unwrap();
        assert_eq!(read_chunk(&mut f, 6, 4, Some(&meta)), Err(CHANGED.to_string()));
        assert_eq!(read_chunk(&mut f, 6, 4, None).unwrap(), b"6789");

        let roots = vec![cwd.clone()];
        let v = read_file(&roots, None, "g.bin", Some(6), None, None, true).unwrap();
        assert_eq!((data_of(&v), v["size"].as_u64()), (b"6789more".to_vec(), Some(14)));
        let v = read_file(&roots, None, "g.bin", Some(14), None, None, true).unwrap();
        assert!(data_of(&v).is_empty());
        assert_eq!(v["size"], 14);
    }

    #[test]
    fn download_fails_when_the_file_is_rewritten_to_the_same_size() {
        let cwd = scratch("rewrite");
        let p = cwd.join("r.bin");
        fs::write(&p, b"AAAABBBB").unwrap();
        let t0 = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000);
        File::options().write(true).open(&p).unwrap().set_modified(t0).unwrap();
        let roots = vec![cwd.clone()];
        let first = read_file(&roots, None, "r.bin", Some(0), Some(4), None, true).unwrap();
        assert_eq!((data_of(&first), first["mtime_ns"].as_u64()), (b"AAAA".to_vec(), Some(1_700_000_000_000_000_000)));

        let mut f = File::open(&p).unwrap();
        let meta = f.metadata().unwrap();
        assert_eq!(read_chunk(&mut f, 4, 4, Some(&meta)).unwrap(), b"BBBB");
        // Rewritten in place (the open handle sees it): same size, other content, another mtime.
        let mut w = File::options().write(true).open(&p).unwrap();
        w.write_all(b"CCCCDDDD").unwrap();
        w.set_modified(t0 + std::time::Duration::from_secs(1)).unwrap();
        assert_eq!(read_chunk(&mut f, 4, 4, Some(&meta)), Err(CHANGED.to_string()));
        assert_eq!(read_chunk(&mut f, 4, 4, None).unwrap(), b"DDDD");

        // The next request reads the new content, and its mtime tells the phone it is not the file it started.
        let second = read_file(&roots, None, "r.bin", Some(4), Some(4), None, true).unwrap();
        assert_eq!((data_of(&second), second["size"].as_u64()), (b"DDDD".to_vec(), Some(8)));
        assert_eq!(second["mtime_ns"].as_u64(), Some(1_700_000_001_000_000_000));
        // Only download replies carry it.
        fs::write(cwd.join("a.md"), "x").unwrap();
        assert!(read_file(&roots, None, "a.md", None, None, None, false).unwrap().get("mtime_ns").is_none());
    }

    #[test]
    fn prune_drops_oldest_first() {
        let dir = scratch("prune");
        for (i, name) in ["a", "b", "c"].iter().enumerate() {
            let f = File::create(dir.join(name)).unwrap();
            f.set_len(10).unwrap();
            f.set_modified(std::time::UNIX_EPOCH + std::time::Duration::from_secs(1000 + i as u64)).unwrap();
        }
        prune_dir(&dir, 30, 10); // not over the high mark
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 3);
        prune_dir(&dir, 25, 10);
        assert!(!dir.join("a").exists() && !dir.join("b").exists() && dir.join("c").exists());
    }

    #[test]
    fn reads_relative_absolute_and_chunks() {
        let cwd = scratch("read");
        let launch = scratch("read-launch");
        fs::write(cwd.join("a.md"), "# hello world").unwrap();
        fs::write(launch.join("b.PNG"), [1u8, 2, 3]).unwrap();
        let roots = vec![cwd.clone(), launch.clone()];

        let v = read_file(&roots, None, "a.md", None, None, None, false).unwrap();
        assert_eq!(data_of(&v), b"# hello world");
        assert_eq!(v["mime"], "text/markdown");
        assert_eq!(v["size"], 13);
        assert_eq!(v["path"], cwd.join("a.md").to_string_lossy().as_ref());

        let v = read_file(&roots, None, "b.PNG", None, None, None, false).unwrap();
        assert_eq!(v["mime"], "image/png");

        let abs = cwd.join("a.md");
        let v = read_file(&roots, None, abs.to_str().unwrap(), Some(2), Some(5), None, false).unwrap();
        assert_eq!(data_of(&v), b"hello");
        assert_eq!(v["size"], 13);
        let v = read_file(&roots, None, "a.md", Some(100), Some(5), None, false).unwrap();
        assert!(data_of(&v).is_empty());

        let v = read_file(&roots, Some(&cwd), "~/a.md", None, None, None, false).unwrap();
        assert_eq!(data_of(&v), b"# hello world");
    }

    #[test]
    fn rejects_escapes_hidden_extensions_and_sizes() {
        let base = scratch("deny");
        let cwd = base.join("proj");
        fs::create_dir_all(cwd.join(".git")).unwrap();
        fs::create_dir_all(cwd.join("sub")).unwrap();
        fs::write(base.join("outside.md"), "secret").unwrap();
        fs::write(cwd.join("ok.md"), "ok").unwrap();
        fs::write(cwd.join(".git/hidden.md"), "h").unwrap();
        fs::write(cwd.join(".dot.md"), "h").unwrap();
        fs::write(cwd.join("note.txt"), "t").unwrap();
        fs::write(cwd.join("secret.txt"), "t").unwrap();
        symlink(base.join("outside.md"), cwd.join("link.md")).unwrap();
        symlink(cwd.join("secret.txt"), cwd.join("fake.png")).unwrap();
        symlink(cwd.join("ok.md"), cwd.join("inside.md")).unwrap();
        fs::write(cwd.join("big.md"), vec![b'x'; (MAX_MARKDOWN_BYTES + 1) as usize]).unwrap();
        let roots = vec![cwd.clone()];
        let read = |p: &str| read_file(&roots, None, p, None, None, None, false);

        assert!(read("ok.md").is_ok());
        assert!(read("inside.md").is_ok(), "symlink inside the root is fine");
        for bad in [
            "../outside.md",
            "link.md",
            "fake.png",
            ".git/hidden.md",
            ".dot.md",
            "note.txt",
            "big.md",
            "sub",
            "missing.md",
            "",
        ] {
            assert_eq!(read(bad), Err(DENIED.to_string()), "{bad}");
        }
        let outside = base.join("outside.md");
        assert!(read(outside.to_str().unwrap()).is_err());
        assert!(read_file(&[], None, "ok.md", None, None, None, false).is_err());
        // exactly at the limit is allowed
        fs::write(cwd.join("edge.md"), vec![b'x'; MAX_MARKDOWN_BYTES as usize]).unwrap();
        assert!(read("edge.md").is_ok());
    }

    #[test]
    fn sanitizes_names() {
        let s = |n: &str| {
            let (stem, ext) = sanitize_name(n);
            compose_name(&stem, 0, &ext)
        };
        assert_eq!(s("../../etc/pass wd.png"), "pass_wd.png");
        assert_eq!(s("C:\\dir\\a:b.PNG"), "a_b.PNG");
        assert_eq!(s(".hidden"), "hidden");
        assert_eq!(s("...."), "file");
        assert_eq!(s(""), "file");
        assert_eq!(s("截圖 2026.png"), "截圖_2026.png");
        assert_eq!(s("a$(rm)`x`;&b.md"), "a__rm__x___b.md");
        assert_eq!(s("a\u{7}b.png"), "ab.png");
        let long = format!("{}.png", "字".repeat(100));
        let n = s(&long);
        assert!(n.len() <= MAX_NAME_BYTES && n.ends_with(".png"));
        assert!(compose_name(&"a".repeat(200), 12, "png").len() <= MAX_NAME_BYTES);
    }

    #[test]
    fn upload_creates_private_unique_files_and_appends() {
        let root = scratch("up").join("uploads");
        let (p1, size) = upload(&root, "pic.png", b"abc", None).unwrap();
        assert_eq!(size, 3);
        assert!(p1.starts_with(fs::canonicalize(&root).unwrap()));
        assert_eq!(fs::metadata(&p1).unwrap().permissions().mode_bits(), 0o600);
        assert_eq!(fs::metadata(p1.parent().unwrap()).unwrap().permissions().mode_bits(), 0o700);
        assert_eq!(fs::metadata(&root).unwrap().permissions().mode_bits(), 0o700);

        let (p2, _) = upload(&root, "pic.png", b"x", None).unwrap();
        let (p3, _) = upload(&root, "pic.png", b"y", None).unwrap();
        assert_eq!(p2.file_name().unwrap(), "pic-1.png");
        assert_eq!(p3.file_name().unwrap(), "pic-2.png");

        let (p, size) = upload(&root, "ignored", b"def", Some(p1.to_str().unwrap())).unwrap();
        assert_eq!((p, size), (p1.clone(), 6));
        assert_eq!(fs::read(&p1).unwrap(), b"abcdef");
    }

    #[test]
    fn sweep_removes_only_old_regular_files_inside_day_folders() {
        use std::time::{Duration, SystemTime};
        let base = scratch("sweep");
        let root = base.join("uploads");
        let (old, _) = upload(&root, "old.png", b"o", None).unwrap();
        let (new, _) = upload(&root, "new.png", b"n", None).unwrap();
        let day = old.parent().unwrap().to_path_buf();
        let age = |p: &Path, secs: u64| {
            File::options().write(true).open(p).unwrap().set_modified(SystemTime::now() - Duration::from_secs(secs)).unwrap();
        };
        age(&old, 3600);
        let outside = base.join("outside.txt");
        fs::write(&outside, "keep").unwrap();
        age(&outside, 3600);
        symlink(&outside, day.join("link.png")).unwrap();
        // an old non-day dir and a symlinked day dir are left alone
        let other = root.join("prompts");
        fs::create_dir_all(&other).unwrap();
        fs::write(other.join("p.txt"), "p").unwrap();
        age(&other.join("p.txt"), 3600);
        let real = base.join("realdir");
        fs::create_dir_all(&real).unwrap();
        fs::write(real.join("f.txt"), "f").unwrap();
        age(&real.join("f.txt"), 3600);
        symlink(&real, root.join("20200101")).unwrap();

        sweep_uploads(&root, Duration::from_secs(600));
        assert!(!old.exists());
        assert!(new.exists());
        assert!(day.join("link.png").symlink_metadata().is_ok());
        assert_eq!(fs::read(&outside).unwrap(), b"keep");
        assert!(other.join("p.txt").exists());
        assert!(real.join("f.txt").exists());

        age(&new, 3600);
        fs::remove_file(day.join("link.png")).unwrap();
        sweep_uploads(&root, Duration::from_secs(600));
        assert!(day.exists(), "today's folder stays even when empty");
        assert!(day.read_dir().unwrap().next().is_none());
        let stale = root.join("20200102");
        fs::create_dir_all(&stale).unwrap();
        sweep_uploads(&root, Duration::from_secs(600));
        assert!(!stale.exists(), "an empty older day folder goes");
        assert!(root.exists());
    }

    #[test]
    fn upload_limits_and_continuation_bounds() {
        let base = scratch("uplimit");
        let root = base.join("uploads");
        let (p, _) = upload(&root, "a.bin", b"x", None).unwrap();
        // sparse: grow the file to the limit without writing 200 MB
        OpenOptions::new().write(true).open(&p).unwrap().set_len(MAX_UPLOAD_BYTES).unwrap();
        assert!(upload(&root, "a", b"1", Some(p.to_str().unwrap())).is_err());
        assert_eq!(fs::metadata(&p).unwrap().len(), MAX_UPLOAD_BYTES);
        // a first chunk over the limit leaves nothing behind
        let dir = p.parent().unwrap().to_path_buf();
        let before = fs::read_dir(&dir).unwrap().count();
        assert!(upload(&root, "b.bin", &vec![0u8; MAX_UPLOAD_BYTES as usize + 1], None).is_err());
        assert_eq!(fs::read_dir(&dir).unwrap().count(), before);
        assert_eq!(MAX_UPLOAD_BYTES, 200 << 20);

        // continuation outside the root, via .. or a directory, is refused
        fs::write(base.join("victim.txt"), "v").unwrap();
        let victim = base.join("victim.txt");
        assert!(upload(&root, "a", b"x", Some(victim.to_str().unwrap())).is_err());
        let dotdot = format!("{}/../victim.txt", root.display());
        assert!(upload(&root, "a", b"x", Some(&dotdot)).is_err());
        assert!(upload(&root, "a", b"x", Some(dir.to_str().unwrap())).is_err());
        assert_eq!(fs::read(&victim).unwrap(), b"v");
        symlink(&victim, dir.join("escape")).unwrap();
        let esc = dir.join("escape");
        assert!(upload(&root, "a", b"x", Some(esc.to_str().unwrap())).is_err());
        assert_eq!(fs::read(&victim).unwrap(), b"v");
    }

    #[test]
    fn thumbnails_are_smaller_jpeg_cached_and_optional() {
        if !Path::new("/usr/bin/sips").exists() {
            return;
        }
        let cwd = scratch("thumb");
        // 600x600 BMP (uncompressed, big) converted to PNG with sips
        let (w, h) = (600u32, 600u32);
        let mut bmp = b"BM".to_vec();
        let img = w * h * 3;
        bmp.extend_from_slice(&(54 + img).to_le_bytes());
        bmp.extend_from_slice(&[0, 0, 0, 0, 54, 0, 0, 0, 40, 0, 0, 0]);
        bmp.extend_from_slice(&w.to_le_bytes());
        bmp.extend_from_slice(&h.to_le_bytes());
        bmp.extend_from_slice(&[1, 0, 24, 0, 0, 0, 0, 0]);
        bmp.extend_from_slice(&img.to_le_bytes());
        bmp.extend_from_slice(&[0; 16]);
        bmp.extend((0..img).map(|i| (i.wrapping_mul(2654435761) >> 13) as u8));
        fs::write(cwd.join("s.bmp"), &bmp).unwrap();
        let st = std::process::Command::new("/usr/bin/sips")
            .args(["-s", "format", "png"])
            .arg(cwd.join("s.bmp"))
            .arg("--out")
            .arg(cwd.join("big.png"))
            .output()
            .unwrap();
        assert!(st.status.success());
        let roots = vec![cwd.clone()];
        let home = scratch("thumb-home");
        // thumbnail_for reads $HOME; point it at scratch (tests in this module share the env)
        std::env::set_var("HOME", &home);
        let orig = read_file(&roots, None, "big.png", None, None, None, false).unwrap();
        assert_eq!(orig["mime"], "image/png");
        assert!(orig.get("thumbnail").is_none());
        let t = read_file(&roots, None, "big.png", None, None, Some(64), false).unwrap();
        assert_eq!(t["mime"], "image/jpeg");
        assert_eq!(t["thumbnail"], true);
        assert_eq!(t["original_size"], orig["size"]);
        assert!(t["size"].as_u64().unwrap() < orig["size"].as_u64().unwrap());
        assert_eq!(data_of(&t).len() as u64, t["size"].as_u64().unwrap());
        let dir = home.join("Library/Caches/cmux-pocket-chat/thumbs");
        let n = fs::read_dir(&dir).unwrap().count();
        assert_eq!(n, 1);
        let t2 = read_file(&roots, None, "big.png", Some(1), Some(10), Some(64), false).unwrap();
        assert_eq!(data_of(&t2).len(), 10);
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 1, "cache hit");
        // non-images ignore max_px
        fs::write(cwd.join("a.md"), "x").unwrap();
        assert!(read_file(&roots, None, "a.md", None, None, Some(64), false).unwrap().get("thumbnail").is_none());
    }

    #[test]
    fn download_reads_any_type_in_chunks_and_keeps_the_checks() {
        let base = scratch("dl");
        let cwd = base.join("proj");
        fs::create_dir_all(cwd.join(".git")).unwrap();
        fs::create_dir_all(cwd.join("sub")).unwrap();
        fs::write(base.join("outside.zip"), "secret").unwrap();
        fs::write(cwd.join("a.zip"), "PKzip").unwrap();
        fs::write(cwd.join("Main.kt"), "fun main() {}").unwrap();
        fs::write(cwd.join("Makefile"), "all:").unwrap();
        fs::write(cwd.join(".env"), "K=v").unwrap();
        fs::write(cwd.join(".git/config"), "c").unwrap();
        symlink(base.join("outside.zip"), cwd.join("link.zip")).unwrap();
        fs::write(cwd.join("big.bin"), vec![7u8; (DOWNLOAD_CHUNK + 5) as usize]).unwrap();
        fs::write(cwd.join("note.zip"), "x").unwrap();
        let roots = vec![cwd.clone()];
        let dl = |p: &str, o, l| read_file(&roots, None, p, o, l, Some(64), true);

        let v = dl("a.zip", None, None).unwrap();
        assert_eq!((data_of(&v), v["mime"].as_str().unwrap()), (b"PKzip".to_vec(), "application/zip"));
        assert_eq!(data_of(&dl("Main.kt", None, None).unwrap()), b"fun main() {}");
        let v = dl("Makefile", None, None).unwrap();
        assert_eq!((data_of(&v), v["mime"].as_str().unwrap()), (b"all:".to_vec(), "application/octet-stream"));
        let v = dl("Main.kt", Some(4), Some(4)).unwrap();
        assert_eq!((data_of(&v), v["size"].as_u64().unwrap()), (b"main".to_vec(), 13));

        let v = dl("big.bin", None, None).unwrap();
        assert_eq!((data_of(&v).len() as u64, v["size"].as_u64().unwrap()), (DOWNLOAD_CHUNK, DOWNLOAD_CHUNK + 5));
        let v = dl("big.bin", None, Some(u64::MAX)).unwrap();
        assert_eq!(data_of(&v).len() as u64, DOWNLOAD_CHUNK);
        let v = dl("big.bin", Some(DOWNLOAD_CHUNK), None).unwrap();
        assert_eq!(data_of(&v).len(), 5);

        let outside = base.join("outside.zip");
        for bad in [".env", ".git/config", "../outside.zip", outside.to_str().unwrap(), "link.zip", "sub", "missing.bin"] {
            assert_eq!(dl(bad, None, None), Err(DENIED.to_string()), "{bad}");
        }

        let f = File::create(cwd.join("huge.bin")).unwrap();
        f.set_len(MAX_DOWNLOAD_BYTES + 1).unwrap();
        assert_eq!(dl("huge.bin", None, None), Err(TOO_LARGE.to_string()));
        f.set_len(MAX_DOWNLOAD_BYTES).unwrap();
        assert!(dl("huge.bin", None, Some(10)).is_ok());

        // without download nothing changes: .zip denied, oversized .md denied (not TOO_LARGE)
        fs::write(cwd.join("big.md"), vec![b'x'; (MAX_MARKDOWN_BYTES + 1) as usize]).unwrap();
        for p in ["a.zip", "big.md"] {
            assert_eq!(read_file(&roots, None, p, None, None, None, false), Err(DENIED.to_string()), "{p}");
        }
    }

    trait ModeBits {
        fn mode_bits(&self) -> u32;
    }
    impl ModeBits for fs::Permissions {
        fn mode_bits(&self) -> u32 {
            std::os::unix::fs::PermissionsExt::mode(self) & 0o777
        }
    }
}
