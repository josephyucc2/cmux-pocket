use cmux_pocket_cmux::claude_launch_command;
use cmux_pocket_protocol::rpc::{CODE_BACKEND_UNAVAILABLE, CODE_INTERNAL_ERROR, CODE_INVALID_PARAMS};
use serde_json::{json, Map, Value};
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::Duration;
use tracing::warn;

use crate::dispatch::DispatchContext;
use crate::error::GatewayError;

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    method: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    match method {
        "mobile.surface.create" => handle_create(ctx, id_val, params).await,
        "mobile.surface.close" => handle_close(ctx, id_val, params).await,
        "mobile.surface.rename" => handle_rename(ctx, id_val, params).await,
        "mobile.surface.focus" => handle_focus(ctx, id_val, params).await,
        _ => super::send_unknown_method(ctx, id_val, method).await,
    }
}

/// An optional string param: absent or null is None, any other non-string type is an error.
fn opt_str<'a>(params: &'a Value, key: &str) -> Result<Option<&'a str>, String> {
    match params.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(s)) if s.contains('\0') => Err(format!("{key} must not contain NUL")),
        Some(Value::String(s)) => Ok(Some(s)),
        Some(_) => Err(format!("{key} must be a string")),
    }
}

/// Validates the optional `cwd` / `launch` / `prompt` / `account` params into
/// (cwd, launch claude, first prompt for claude, claude account "b"/"c"/"d"; None = main).
fn surface_start(
    params: &Value,
    home: Option<&str>,
) -> Result<(Option<String>, bool, Option<String>, Option<String>), String> {
    let (cwd, launch, prompt) = (opt_str(params, "cwd")?, opt_str(params, "launch")?, opt_str(params, "prompt")?);
    let account = match opt_str(params, "account")? {
        None | Some("") | Some("main") => None,
        Some(a @ ("b" | "c" | "d")) => Some(a),
        Some(other) => return Err(format!("Unsupported account: {other}")),
    };

    let cwd = match cwd.map(str::trim).filter(|s| !s.is_empty()) {
        None => None,
        Some(raw) => {
            let expanded = match (raw, home) {
                ("~", Some(h)) => h.to_string(),
                (r, Some(h)) if r.starts_with("~/") => format!("{h}{}", &r[1..]),
                _ => raw.to_string(),
            };
            if !expanded.starts_with('/') {
                return Err(format!("Working directory must be an absolute path: {raw}"));
            }
            if !std::path::Path::new(&expanded).is_dir() {
                return Err(format!("Working directory not found: {expanded}"));
            }
            Some(expanded)
        }
    };

    let claude = match launch {
        None => false,
        Some("claude") => true,
        Some(other) => return Err(format!("Unsupported launch: {other}")),
    };
    let prompt = prompt.filter(|p| claude && !p.trim().is_empty()).map(String::from);
    let account = account.filter(|_| claude).map(String::from);
    Ok((cwd, claude, prompt, account))
}

/// First prompts wait here for the new terminal's shell, next to uploads in the gateway's cache dir.
pub(crate) fn prompt_dir(uploads_root: &Path) -> PathBuf {
    uploads_root.with_file_name("prompts")
}

/// Deletes prompt files older than `max_age` (a shell that never ran its command leaves one).
pub(crate) fn sweep_prompt_files(dir: &Path, max_age: Duration) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let age = entry.metadata().ok().filter(|m| m.is_file()).and_then(|m| m.modified().ok());
        if age.and_then(|t| t.elapsed().ok()).is_some_and(|a| a > max_age) {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// Writes `prompt` to a new 0600 file in the 0700 `dir` and returns its path, which is safe to
/// type into a terminal inside single quotes (printable ASCII, no `'`).
fn write_prompt_file(dir: &Path, prompt: &str) -> std::io::Result<PathBuf> {
    cmux_pocket_macos::create_dir_user_only(dir).map_err(|e| std::io::Error::other(e.to_string()))?;
    let path = dir.join(format!("{}.txt", uuid::Uuid::new_v4().simple()));
    let typed = path.to_str().unwrap_or("'");
    if typed.chars().any(|c| !(c.is_ascii_graphic() || c == ' ') || c == '\'') {
        return Err(std::io::Error::other(format!("prompt dir cannot be typed safely: {typed:?}")));
    }
    let mut file = std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&path)?;
    // `claude -- mcp` still runs the mcp subcommand, and `$(...)` eats every trailing newline, so the
    // prompt is trimmed first and then gets exactly one trailing space: enough to never name one.
    let body = format!("{} ", prompt.trim_end());
    if let Err(e) = file.write_all(body.as_bytes()) {
        let _ = std::fs::remove_file(&path);
        return Err(e);
    }
    Ok(path)
}

pub(crate) async fn handle_create(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    let mutation_id = params.get("mutation_id").cloned();
    let ws_key = params
        .get("workspace_key")
        .or_else(|| params.get("workspace_id"))
        .and_then(|v| v.as_str())
        .unwrap_or("ws-main");
    let title = params.get("title").and_then(|v| v.as_str());
    let surf_type = params
        .get("type")
        .and_then(|v| v.as_str())
        .unwrap_or("terminal");

    let home = std::env::var("HOME").ok();
    let (cwd, claude, prompt, account) = match surface_start(params, home.as_deref()) {
        Ok(v) => v,
        Err(message) => {
            let err_res = json!({
                "id": id_val,
                "error": { "code": CODE_INVALID_PARAMS, "message": message }
            });
            ctx.session.send_json(err_res).await?;
            return Ok(());
        }
    };

    let mut prompt_file = None;
    let command = match prompt {
        _ if !claude => None,
        None => Some(claude_launch_command(None, account.as_deref())),
        Some(prompt) => {
            let dir = prompt_dir(ctx.uploads_root);
            sweep_prompt_files(&dir, Duration::from_secs(3600));
            match write_prompt_file(&dir, &prompt) {
                Ok(path) => {
                    let command = claude_launch_command(path.to_str(), account.as_deref());
                    prompt_file = Some(path);
                    Some(command)
                }
                Err(e) => {
                    warn!("could not save the first prompt: {e}");
                    let err_res = json!({
                        "id": id_val,
                        "error": {
                            "code": CODE_INTERNAL_ERROR,
                            "message": format!("Could not save the first message: {e}"),
                        }
                    });
                    ctx.session.send_json(err_res).await?;
                    return Ok(());
                }
            }
        }
    };

    match ctx
        .backend
        .create_surface(
            ws_key,
            title,
            Some(surf_type),
            cwd.as_deref(),
            command.as_deref(),
        )
        .await
    {
        Ok(new_surf) => {
            ctx.health.mark_healthy();
            let mut res_map = Map::new();
            res_map.insert("status".to_string(), Value::String("ok".to_string()));
            res_map.insert("surface".to_string(), serde_json::to_value(&new_surf)?);
            if let Some(m_id) = &mutation_id {
                res_map.insert("mutation_id".to_string(), m_id.clone());
            }

            let res = json!({
                "id": id_val,
                "result": Value::Object(res_map),
            });
            ctx.session.send_json(res).await?;

            // Broadcast workspace.tree event
            let mut b_map = Map::new();
            b_map.insert(
                "action".to_string(),
                Value::String("surface_created".to_string()),
            );
            b_map.insert("surface".to_string(), serde_json::to_value(&new_surf)?);
            if let Some(m_id) = mutation_id {
                b_map.insert("mutation_id".to_string(), m_id);
            }

            ctx.callbacks
                .broadcast("workspace.tree", Value::Object(b_map))
                .await;
        }
        Err(e) => {
            if let Some(path) = &prompt_file {
                let _ = std::fs::remove_file(path);
            }
            warn!("create_surface failed: {}", e);
            ctx.health.mark_unhealthy(e.to_string());
            let err_res = json!({
                "id": id_val,
                "error": {
                    "code": CODE_BACKEND_UNAVAILABLE,
                    "message": format!("Surface creation failed: {}", e),
                }
            });
            ctx.session.send_json(err_res).await?;
        }
    }
    Ok(())
}

pub(crate) async fn handle_close(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    let mutation_id = params.get("mutation_id").cloned();
    let surf_id = params
        .get("surface_id")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let ws_key = params.get("workspace_key").and_then(|v| v.as_str());

    match ctx.backend.close_surface(surf_id, ws_key).await {
        Ok(success) => {
            ctx.health.mark_healthy();
            if success && ctx.session.active_surface_id().as_deref() == Some(surf_id) {
                ctx.session.set_active_surface(None);
            }

            let mut res_map = Map::new();
            res_map.insert(
                "status".to_string(),
                Value::String(if success { "ok" } else { "error" }.to_string()),
            );
            res_map.insert("surface_id".to_string(), Value::String(surf_id.to_string()));
            if let Some(m_id) = &mutation_id {
                res_map.insert("mutation_id".to_string(), m_id.clone());
            }

            let res = json!({
                "id": id_val,
                "result": Value::Object(res_map),
            });
            ctx.session.send_json(res).await?;

            // Broadcast workspace.tree event
            let mut b_map = Map::new();
            b_map.insert(
                "action".to_string(),
                Value::String("surface_closed".to_string()),
            );
            b_map.insert("surface_id".to_string(), Value::String(surf_id.to_string()));
            if let Some(m_id) = mutation_id {
                b_map.insert("mutation_id".to_string(), m_id);
            }

            ctx.callbacks
                .broadcast("workspace.tree", Value::Object(b_map))
                .await;
        }
        Err(e) => {
            warn!("close_surface failed: {}", e);
            ctx.health.mark_unhealthy(e.to_string());
            let err_res = json!({
                "id": id_val,
                "error": {
                    "code": CODE_BACKEND_UNAVAILABLE,
                    "message": format!("Surface close failed: {}", e),
                }
            });
            ctx.session.send_json(err_res).await?;
        }
    }
    Ok(())
}

pub(crate) async fn handle_rename(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    let mutation_id = params.get("mutation_id").cloned();
    let surf_id = params
        .get("surface_id")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let title = params
        .get("title")
        .or_else(|| params.get("name"))
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let ws_key = params.get("workspace_key").and_then(|v| v.as_str());

    match ctx.backend.rename_surface(surf_id, title, ws_key).await {
        Ok(renamed_surf) => {
            ctx.health.mark_healthy();
            let mut res_map = Map::new();
            res_map.insert("status".to_string(), Value::String("ok".to_string()));
            res_map.insert("surface".to_string(), serde_json::to_value(&renamed_surf)?);
            if let Some(m_id) = &mutation_id {
                res_map.insert("mutation_id".to_string(), m_id.clone());
            }

            let res = json!({
                "id": id_val,
                "result": Value::Object(res_map),
            });
            ctx.session.send_json(res).await?;

            // Broadcast workspace.tree event
            let mut b_map = Map::new();
            b_map.insert(
                "action".to_string(),
                Value::String("surface_renamed".to_string()),
            );
            b_map.insert("surface".to_string(), serde_json::to_value(&renamed_surf)?);
            if let Some(m_id) = mutation_id {
                b_map.insert("mutation_id".to_string(), m_id);
            }

            ctx.callbacks
                .broadcast("workspace.tree", Value::Object(b_map))
                .await;
        }
        Err(e) => {
            warn!("rename_surface failed: {}", e);
            ctx.health.mark_unhealthy(e.to_string());
            let err_res = json!({
                "id": id_val,
                "error": {
                    "code": CODE_BACKEND_UNAVAILABLE,
                    "message": format!("Surface rename failed: {}", e),
                }
            });
            ctx.session.send_json(err_res).await?;
        }
    }
    Ok(())
}

pub(crate) async fn handle_focus(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    let mutation_id = params.get("mutation_id").cloned();
    let surf_id = params
        .get("surface_id")
        .and_then(|v| v.as_str())
        .unwrap_or("");

    ctx.session.set_active_surface(Some(surf_id.to_string()));

    let mut res_map = Map::new();
    res_map.insert("status".to_string(), Value::String("ok".to_string()));
    res_map.insert("surface_id".to_string(), Value::String(surf_id.to_string()));
    if let Some(m_id) = mutation_id {
        res_map.insert("mutation_id".to_string(), m_id);
    }

    let res = json!({
        "id": id_val,
        "result": Value::Object(res_map),
    });
    ctx.session.send_json(res).await?;

    if ctx.session.is_subscribed_to("terminal.render_grid") && !surf_id.is_empty() {
        ctx.callbacks.request_priority_refresh(surf_id.to_string());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn tmp() -> String {
        std::env::temp_dir().to_string_lossy().trim_end_matches('/').to_string()
    }

    #[test]
    fn no_new_params() {
        assert_eq!(surface_start(&json!({"title": "x"}), None), Ok((None, false, None, None)));
        let nulls = json!({"cwd": null, "launch": null, "prompt": null, "account": null});
        assert_eq!(surface_start(&nulls, None), Ok((None, false, None, None)));
    }

    #[test]
    fn claude_prompt_passes_verbatim() {
        let raw = "it's\n$HOME `id` 你好";
        let p = json!({"launch": "claude", "prompt": raw});
        assert_eq!(surface_start(&p, None), Ok((None, true, Some(raw.to_string()), None)));
        let p = json!({"launch": "claude", "prompt": "  "});
        assert_eq!(surface_start(&p, None), Ok((None, true, None, None)));
        // A prompt without launch starts nothing.
        assert_eq!(surface_start(&json!({"prompt": "hi"}), None), Ok((None, false, None, None)));
    }

    #[test]
    fn account_is_whitelisted_and_needs_claude() {
        for (raw, want) in [("", None), ("main", None), ("b", Some("b")), ("c", Some("c")), ("d", Some("d"))] {
            let p = json!({"launch": "claude", "account": raw});
            assert_eq!(surface_start(&p, None), Ok((None, true, None, want.map(String::from))), "{raw}");
        }
        assert_eq!(surface_start(&json!({"launch": "claude"}), None), Ok((None, true, None, None)));
        for bad in ["a", "B", "claude-b", "b; rm -rf ~", " b"] {
            let err = surface_start(&json!({"launch": "claude", "account": bad}), None).unwrap_err();
            assert_eq!(err, format!("Unsupported account: {bad}"));
        }
        // Rejected even without launch; valid but ignored without launch=claude.
        assert!(surface_start(&json!({"account": "z"}), None).is_err());
        assert_eq!(surface_start(&json!({"account": "b"}), None), Ok((None, false, None, None)));
        assert!(surface_start(&json!({"account": 1}), None).unwrap_err().ends_with("must be a string"));
    }

    #[test]
    fn wrong_types_are_rejected_not_ignored() {
        for p in [
            json!({"cwd": 123}),
            json!({"launch": true}),
            json!({"launch": "claude", "prompt": 5}),
            json!({"cwd": ["/tmp"]}),
            json!({"launch": {"x": 1}}),
        ] {
            let err = surface_start(&p, None).unwrap_err();
            assert!(err.ends_with("must be a string"), "{p}: {err}");
        }
    }

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("cmux_pocket_prompt_{name}_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn hostile_prompts_never_reach_the_typed_line() {
        use std::os::unix::fs::PermissionsExt;
        let dir = scratch("hostile");
        let long_cjk = "測".repeat(3000);
        for prompt in ["a\u{3}b\u{15}'; touch /tmp/x #", "def f():\n\treturn 1\t# tab", long_cjk.as_str()] {
            let path = write_prompt_file(&dir, prompt).unwrap();
            let command = claude_launch_command(path.to_str(), None);
            assert!(command.chars().all(|c| c.is_ascii_graphic() || c == ' '), "{command:?}");
            // Fixed shape: only the generated path varies, never the prompt.
            let template = claude_launch_command(Some(""), None).len();
            assert_eq!(command.len(), template + 2 * path.as_os_str().len());
            let saved = std::fs::read_to_string(&path).unwrap();
            assert_eq!(saved, format!("{} ", prompt.trim_end()), "{prompt:?}");
            assert_eq!(std::fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        }
        assert_eq!(std::fs::metadata(&dir).unwrap().permissions().mode() & 0o777, 0o700);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn trailing_whitespace_never_names_a_subcommand() {
        let dir = scratch("word");
        // `$(command cat f)` drops every trailing newline, so "mcp\n" would reach claude as the
        // `mcp` subcommand. Exactly one trailing space is what makes it one argument.
        for (prompt, want) in [
            ("mcp", "mcp "),
            ("mcp\n", "mcp "),
            ("mcp \n\n\t ", "mcp "),
            ("fix the login bug\n", "fix the login bug "),
        ] {
            let path = write_prompt_file(&dir, prompt).unwrap();
            assert_eq!(std::fs::read_to_string(&path).unwrap(), want, "{prompt:?}");
        }
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn sweep_removes_only_old_prompt_files() {
        let dir = scratch("sweep");
        let old = write_prompt_file(&dir, "old one").unwrap();
        let fresh = write_prompt_file(&dir, "fresh one").unwrap();
        let two_hours_ago = std::time::SystemTime::now() - Duration::from_secs(7200);
        std::fs::File::options().write(true).open(&old).unwrap().set_modified(two_hours_ago).unwrap();
        sweep_prompt_files(&dir, Duration::from_secs(3600));
        assert!(!old.exists());
        assert!(fresh.exists());
        std::fs::remove_dir_all(&dir).unwrap();
        sweep_prompt_files(&dir, Duration::from_secs(3600)); // missing dir is fine
    }

    #[test]
    fn prompt_dir_sits_next_to_uploads() {
        assert_eq!(prompt_dir(Path::new("/c/cmux-pocket/uploads")), Path::new("/c/cmux-pocket/prompts"));
    }

    #[test]
    fn tilde_expands_and_dirs_checked() {
        let home = tmp();
        let sub = format!("{home}/cmux_pocket_surface_test_sub");
        std::fs::create_dir_all(&sub).unwrap();
        let ok = surface_start(&json!({"cwd": " ~ "}), Some(&home)).unwrap();
        assert_eq!(ok.0.as_deref(), Some(home.as_str()));
        let ok = surface_start(&json!({"cwd": "~/cmux_pocket_surface_test_sub"}), Some(&home));
        assert_eq!(ok.unwrap().0.as_deref(), Some(sub.as_str()));
        std::fs::remove_dir(&sub).unwrap();
        assert!(surface_start(&json!({"cwd": "~/cmux_pocket_surface_test_sub"}), Some(&home))
            .unwrap_err()
            .starts_with("Working directory not found"));
        assert_eq!(surface_start(&json!({"cwd": ""}), None), Ok((None, false, None, None)));
    }

    #[test]
    fn rejects_bad_input() {
        assert!(surface_start(&json!({"cwd": "relative/x"}), None)
            .unwrap_err()
            .starts_with("Working directory must be an absolute path"));
        assert!(surface_start(&json!({"cwd": "/no/such/dir/xyz"}), None).is_err());
        assert!(surface_start(&json!({"launch": "bash"}), None)
            .unwrap_err()
            .starts_with("Unsupported launch"));
        assert!(surface_start(&json!({"cwd": "/tmp\u{0}"}), None).is_err());
        assert!(surface_start(&json!({"launch": "claude", "prompt": "a\u{0}b"}), None).is_err());
    }
}
