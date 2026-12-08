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
pub const MAX_UPLOAD_BYTES: u64 = 20 << 20;
const MAX_NAME_BYTES: usize = 120;

pub const DENIED: &str = "file not accessible";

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
/// `raw_path` is tried against each in order.
pub fn read_file(
    roots: &[PathBuf],
    home: Option<&Path>,
    raw_path: &str,
    offset: Option<u64>,
    length: Option<u64>,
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
    let (mime, limit) = mime_and_limit(&canonical).ok_or_else(denied)?;

    // Checked before opening too: opening a FIFO would block forever.
    if !canonical.is_file() {
        return Err(denied());
    }
    let mut file = File::open(&canonical).map_err(|_| denied())?;
    let meta = file.metadata().map_err(|_| denied())?;
    if !meta.is_file() || meta.len() > limit {
        return Err(denied());
    }
    let size = meta.len();
    let start = offset.unwrap_or(0).min(size);
    let want = length.unwrap_or(size).min(size - start);
    file.seek(SeekFrom::Start(start)).map_err(|_| denied())?;
    let mut buf = Vec::new();
    file.take(want).read_to_end(&mut buf).map_err(|_| denied())?;
    Ok(json!({
        "path": canonical.to_string_lossy(),
        "mime": mime,
        "size": size,
        "data_base64": B64.encode(&buf),
    }))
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
    fn reads_relative_absolute_and_chunks() {
        let cwd = scratch("read");
        let launch = scratch("read-launch");
        fs::write(cwd.join("a.md"), "# hello world").unwrap();
        fs::write(launch.join("b.PNG"), [1u8, 2, 3]).unwrap();
        let roots = vec![cwd.clone(), launch.clone()];

        let v = read_file(&roots, None, "a.md", None, None).unwrap();
        assert_eq!(data_of(&v), b"# hello world");
        assert_eq!(v["mime"], "text/markdown");
        assert_eq!(v["size"], 13);
        assert_eq!(v["path"], cwd.join("a.md").to_string_lossy().as_ref());

        let v = read_file(&roots, None, "b.PNG", None, None).unwrap();
        assert_eq!(v["mime"], "image/png");

        let abs = cwd.join("a.md");
        let v = read_file(&roots, None, abs.to_str().unwrap(), Some(2), Some(5)).unwrap();
        assert_eq!(data_of(&v), b"hello");
        assert_eq!(v["size"], 13);
        let v = read_file(&roots, None, "a.md", Some(100), Some(5)).unwrap();
        assert!(data_of(&v).is_empty());

        let v = read_file(&roots, Some(&cwd), "~/a.md", None, None).unwrap();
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
        let read = |p: &str| read_file(&roots, None, p, None, None);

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
        assert!(read_file(&[], None, "ok.md", None, None).is_err());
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
    fn upload_limits_and_continuation_bounds() {
        let base = scratch("uplimit");
        let root = base.join("uploads");
        let (p, _) = upload(&root, "a.bin", &vec![0u8; MAX_UPLOAD_BYTES as usize], None).unwrap();
        assert!(upload(&root, "a", b"1", Some(p.to_str().unwrap())).is_err());
        assert_eq!(fs::metadata(&p).unwrap().len(), MAX_UPLOAD_BYTES);
        // a first chunk over the limit leaves nothing behind
        let dir = p.parent().unwrap().to_path_buf();
        let before = fs::read_dir(&dir).unwrap().count();
        assert!(upload(&root, "b.bin", &vec![0u8; MAX_UPLOAD_BYTES as usize + 1], None).is_err());
        assert_eq!(fs::read_dir(&dir).unwrap().count(), before);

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

    trait ModeBits {
        fn mode_bits(&self) -> u32;
    }
    impl ModeBits for fs::Permissions {
        fn mode_bits(&self) -> u32 {
            std::os::unix::fs::PermissionsExt::mode(self) & 0o777
        }
    }
}
