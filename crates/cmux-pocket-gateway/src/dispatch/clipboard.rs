//! `host.clipboard.set`: puts text or an uploaded image on the Mac's clipboard.
//!
//! Errors carry fixed messages so a caller learns nothing about the file system.

use cmux_pocket_protocol::rpc::CODE_INVALID_PARAMS;
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;
use tokio::io::AsyncWriteExt;
use tokio::process::Command;

use crate::dispatch::DispatchContext;
use crate::error::GatewayError;

const MAX_TEXT_BYTES: usize = 1 << 20;
const MAX_IMAGE_BYTES: u64 = 50 << 20;
const TIMEOUT: Duration = Duration::from_secs(10);

/// The binaries behind the RPC; tests and the dev mock point them at fakes.
#[derive(Clone, Debug)]
pub struct ClipboardCommands {
    pub pbcopy: PathBuf,
    pub osascript: PathBuf,
}

impl Default for ClipboardCommands {
    fn default() -> Self {
        Self { pbcopy: "/usr/bin/pbcopy".into(), osascript: "/usr/bin/osascript".into() }
    }
}

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    match set(ctx.clipboard, ctx.uploads_root, params).await {
        Ok(()) => ctx.session.send_json(json!({"id": id_val, "result": {"ok": true}})).await,
        Err(message) => {
            let err = json!({"code": CODE_INVALID_PARAMS, "message": message});
            ctx.session.send_json(json!({"id": id_val, "error": err})).await
        }
    }
}

async fn set(cmds: &ClipboardCommands, uploads_root: &Path, params: &Value) -> Result<(), &'static str> {
    match (params.get("text"), params.get("path")) {
        (Some(Value::String(text)), None) => {
            if text.len() > MAX_TEXT_BYTES {
                return Err("text too large");
            }
            run(&cmds.pbcopy, &[], Some(text.as_bytes())).await
        }
        (None, Some(Value::String(path))) => {
            let (path, jpeg) = image_in_uploads(uploads_root, path).ok_or("path not allowed")?;
            // The script is fixed; the path only ever travels as an argument.
            let class = if jpeg { "JPEG picture" } else { "«class PNGf»" };
            let script = format!("set the clipboard to (read (POSIX file (item 1 of argv)) as {class})");
            let args = ["-e", "on run argv", "-e", script.as_str(), "-e", "end run"];
            run(&cmds.osascript, &[&args[..], &[path.to_str().ok_or("path not allowed")?]].concat(), None).await
        }
        _ => Err("text or path is required"),
    }
}

/// Canonical path of a png/jpg regular file inside the uploads dir (and whether it is a jpeg).
fn image_in_uploads(root: &Path, raw: &str) -> Option<(PathBuf, bool)> {
    let root = std::fs::canonicalize(root).ok()?;
    let path = std::fs::canonicalize(raw).ok()?;
    let meta = std::fs::metadata(&path).ok()?;
    if !path.starts_with(&root) || !meta.is_file() || meta.len() > MAX_IMAGE_BYTES {
        return None;
    }
    match path.extension()?.to_str()?.to_ascii_lowercase().as_str() {
        "png" => Some((path, false)),
        "jpg" | "jpeg" => Some((path, true)),
        _ => None,
    }
}

async fn run(program: &Path, args: &[&str], stdin: Option<&[u8]>) -> Result<(), &'static str> {
    const FAILED: &str = "clipboard failed";
    let mut child = Command::new(program)
        .args(args)
        .stdin(if stdin.is_some() { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        // pbcopy picks its text encoding from the locale; launchd gives us none, which garbles CJK.
        .env("LANG", "en_US.UTF-8")
        .env("LC_CTYPE", "UTF-8")
        .kill_on_drop(true)
        .spawn()
        .map_err(|_| FAILED)?;
    if let (Some(data), Some(mut pipe)) = (stdin, child.stdin.take()) {
        pipe.write_all(data).await.map_err(|_| FAILED)?;
    } // pipe dropped: EOF
    match tokio::time::timeout(TIMEOUT, child.wait()).await {
        Ok(Ok(status)) if status.success() => Ok(()),
        _ => Err(FAILED),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::{symlink, PermissionsExt};

    fn scratch(tag: &str) -> PathBuf {
        let dir = std::fs::canonicalize(std::env::temp_dir())
            .unwrap()
            .join(format!("cmux-pocket-clip-{}-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    /// Fake binaries that record `<name>.argv` (one arg per line), `<name>.stdin` and `<name>.env` (LANG, LC_CTYPE) next to themselves.
    fn fakes(dir: &Path, exit: i32) -> ClipboardCommands {
        let make = |name: &str| {
            let p = dir.join(name);
            let body = format!(
                "#!/bin/sh\nfor a in \"$@\"; do printf '%s\\n' \"$a\"; done > \"$0.argv\"\nprintf '%s\\n%s\\n' \"$LANG\" \"$LC_CTYPE\" > \"$0.env\"\ncat > \"$0.stdin\"\nexit {exit}\n"
            );
            std::fs::write(&p, body).unwrap();
            std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
            p
        };
        ClipboardCommands { pbcopy: make("pbcopy"), osascript: make("osascript") }
    }

    #[tokio::test]
    async fn text_goes_to_pbcopy_stdin() {
        let dir = scratch("text");
        let cmds = fakes(&dir, 0);
        let up = dir.join("uploads");
        assert_eq!(set(&cmds, &up, &json!({"text": "你好\n世界"})).await, Ok(()));
        assert_eq!(std::fs::read_to_string(dir.join("pbcopy.stdin")).unwrap(), "你好\n世界");
        assert!(!dir.join("osascript.argv").exists());
        assert_eq!(std::fs::read_to_string(dir.join("pbcopy.env")).unwrap(), "en_US.UTF-8\nUTF-8\n");
        assert_eq!(set(&fakes(&dir, 1), &up, &json!({"text": "x"})).await, Err("clipboard failed"));
        let missing = ClipboardCommands { pbcopy: dir.join("nope"), osascript: dir.join("nope") };
        assert_eq!(set(&missing, &up, &json!({"text": "x"})).await, Err("clipboard failed"));
    }

    #[tokio::test]
    async fn image_path_is_an_argument_never_part_of_the_script() {
        let dir = scratch("img");
        let cmds = fakes(&dir, 0);
        let up = dir.join("uploads/20260101");
        std::fs::create_dir_all(&up).unwrap();
        let png = up.join("貼上 \"x'.PNG");
        std::fs::write(&png, b"png").unwrap();
        assert_eq!(set(&cmds, &dir.join("uploads"), &json!({"path": png})).await, Ok(()));
        let argv = std::fs::read_to_string(dir.join("osascript.argv")).unwrap();
        let lines: Vec<&str> = argv.lines().collect();
        assert_eq!(lines.last().copied(), png.to_str());
        assert!(lines[..lines.len() - 1].iter().all(|l| !l.contains("uploads")));
        assert!(argv.contains("PNGf"));
        let jpg = up.join("a.jpeg");
        std::fs::write(&jpg, b"j").unwrap();
        assert_eq!(set(&cmds, &dir.join("uploads"), &json!({"path": jpg})).await, Ok(()));
        assert!(std::fs::read_to_string(dir.join("osascript.argv")).unwrap().contains("JPEG picture"));
    }

    #[tokio::test]
    async fn bad_params_and_paths_are_refused() {
        let dir = scratch("bad");
        let cmds = fakes(&dir, 0);
        let up = dir.join("uploads");
        std::fs::create_dir_all(&up).unwrap();
        let outside = dir.join("o.png");
        std::fs::write(&outside, b"x").unwrap();
        symlink(&outside, up.join("link.png")).unwrap();
        std::fs::write(up.join("a.txt"), b"x").unwrap();
        std::fs::create_dir_all(up.join("d.png")).unwrap();
        for p in [outside.clone(), up.join("link.png"), up.join("a.txt"), up.join("d.png"), up.join("missing.png"), up.join("../o.png")] {
            assert_eq!(set(&cmds, &up, &json!({"path": p})).await, Err("path not allowed"), "{p:?}");
        }
        let huge = "a".repeat(MAX_TEXT_BYTES + 1);
        assert_eq!(set(&cmds, &up, &json!({"text": huge})).await, Err("text too large"));
        for p in [json!({}), json!({"text": "a", "path": "b"}), json!({"text": 1}), json!({"path": null})] {
            assert_eq!(set(&cmds, &up, &p).await, Err("text or path is required"), "{p}");
        }
        assert!(!dir.join("pbcopy.argv").exists() && !dir.join("osascript.argv").exists());
    }
}
