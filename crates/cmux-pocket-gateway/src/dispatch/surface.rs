use cmux_pocket_cmux::claude_launch_command;
use cmux_pocket_protocol::rpc::{CODE_BACKEND_UNAVAILABLE, CODE_INVALID_PARAMS};
use serde_json::{json, Map, Value};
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

/// Validates the optional `cwd` / `launch` / `prompt` params into (cwd, shell command).
fn surface_start(
    params: &Value,
    home: Option<&str>,
) -> Result<(Option<String>, Option<String>), String> {
    let get = |k: &str| params.get(k).and_then(|v| v.as_str());
    let prompt = get("prompt");
    if get("cwd").is_some_and(|s| s.contains('\0')) || prompt.is_some_and(|s| s.contains('\0')) {
        return Err("cwd and prompt must not contain NUL".to_string());
    }

    let cwd = match get("cwd").map(str::trim).filter(|s| !s.is_empty()) {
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

    let command = match get("launch") {
        None => None,
        Some("claude") => Some(claude_launch_command(prompt)),
        Some(other) => return Err(format!("Unsupported launch: {other}")),
    };
    Ok((cwd, command))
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
    let (cwd, command) = match surface_start(params, home.as_deref()) {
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
    use super::surface_start;
    use serde_json::json;

    fn tmp() -> String {
        std::env::temp_dir().to_string_lossy().trim_end_matches('/').to_string()
    }

    #[test]
    fn no_new_params() {
        assert_eq!(surface_start(&json!({"title": "x"}), None), Ok((None, None)));
    }

    #[test]
    fn claude_prompt_is_quoted_verbatim() {
        let p = json!({"launch": "claude", "prompt": "it's\n$HOME `id` 你好"});
        let (cwd, cmd) = surface_start(&p, None).unwrap();
        assert_eq!(cwd, None);
        assert_eq!(cmd.as_deref(), Some("claude 'it'\\''s\n$HOME `id` 你好'"));
        let p = json!({"launch": "claude", "prompt": "  "});
        assert_eq!(surface_start(&p, None).unwrap().1.as_deref(), Some("claude"));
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
        assert_eq!(surface_start(&json!({"cwd": ""}), None), Ok((None, None)));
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
