//! `chat.*` and `file.*` RPCs for the phone's Claude chat view.

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use cmux_pocket_cmux::{ClaudeSession, CmuxBackend, CmuxError, TerminalInputKind};
use cmux_pocket_protocol::rpc::{CODE_BACKEND_UNAVAILABLE, CODE_INVALID_PARAMS};
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tracing::info;

use crate::chat::files::{self, MAX_UPLOAD_CHUNK};
use crate::chat::{self, menu, mode, models, slash};
use crate::dispatch::DispatchContext;
use crate::error::GatewayError;
use crate::identity::SurfaceIdentityMap;

/// Screen lines read when looking for a menu.
const SCREEN_LINES: usize = 120;
/// `chat.mode.set`: the session's Shift+Tab cycle does not have that mode.
const CODE_MODE_UNSUPPORTED: i32 = -32041;

async fn fail(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    code: i32,
    message: impl Into<String>,
) -> Result<(), GatewayError> {
    ctx.session
        .send_json(json!({"id": id_val, "error": {"code": code, "message": message.into()}}))
        .await
}

async fn backend_fail(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    e: CmuxError,
) -> Result<(), GatewayError> {
    // Only this request failed (closed surface, unreadable transcript): the
    // pollers own the global cmux health, so it is left alone here.
    fail(ctx, id_val, CODE_BACKEND_UNAVAILABLE, format!("cmux unavailable: {e}")).await
}

async fn ok(ctx: &DispatchContext<'_>, id_val: &Value, result: Value) -> Result<(), GatewayError> {
    ctx.session.send_json(json!({"id": id_val, "result": result})).await
}

/// The Claude config dir of the surface's session, else the default account.
fn config_dir(session: Option<&ClaudeSession>) -> PathBuf {
    session
        .and_then(|s| chat::commands::account_of(Path::new(&s.transcript_path)))
        .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".claude")))
        .unwrap_or_default()
}

async fn load_catalog(dir: PathBuf) -> Option<models::Catalog> {
    tokio::task::spawn_blocking(move || models::load(&dir)).await.ok().flatten()
}

/// [models::check] for `chat.model.set`, against the surface's catalog and current model.
async fn check_model(
    backend: &Arc<dyn CmuxBackend>,
    identity: &SurfaceIdentityMap,
    surface_id: &str,
    model: Option<&str>,
    effort: Option<&str>,
) -> Result<(), &'static str> {
    let session = chat::lookup_session(backend, identity, surface_id).await.ok().flatten();
    let list = load_catalog(config_dir(session.as_ref())).await.map(|c| c.models).unwrap_or_default();
    let mut current = Vec::new();
    if model.is_none() {
        if let Some(path) = session.map(|s| PathBuf::from(s.transcript_path)) {
            // The default too: `/model` saves it, while the transcript names the old model until the
            // next reply, and "switch model, then set effort" must not be refused.
            current.extend(chat::default_model(Some(&path)).await);
            current.extend(chat::read_blocking(path, None).await.ok().and_then(|o| o.model).map(|(m, _)| m));
        }
    }
    models::check(&list, model, effort, &current.iter().map(String::as_str).collect::<Vec<_>>())
}

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    method: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    let text = |key: &str| params.get(key).and_then(Value::as_str).filter(|s| !s.is_empty());
    if method == "file.upload" {
        return upload(ctx, id_val, params).await;
    }
    if method == "chat.unwatch" {
        ctx.session.clear_chat_watch();
        return ok(ctx, id_val, json!({"status": "ok"})).await;
    }
    let Some(surface_id) = text("surface_id") else {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "surface_id is required").await;
    };

    match method {
        "chat.session" => {
            match chat::lookup_session(ctx.backend, ctx.identity, surface_id).await {
                Ok(session) => ok(ctx, id_val, json!({"session": session})).await,
                Err(e) => backend_fail(ctx, id_val, e).await,
            }
        }
        "chat.history" => {
            match chat::history(ctx.backend, ctx.identity, surface_id, text("after")).await {
                Ok((result, watch)) => {
                    ctx.health.mark_healthy();
                    ctx.session.set_chat_watch(watch);
                    if ctx.session.is_visible() {
                        ctx.needs_me_seen.mark(ctx.backend, ctx.identity, surface_id);
                    }
                    ok(ctx, id_val, result).await
                }
                Err(e) => backend_fail(ctx, id_val, e).await,
            }
        }
        "chat.prompt" => match ctx.backend.read_screen_text(surface_id, SCREEN_LINES).await {
            Ok(screen) => ok(ctx, id_val, menu::parse_menu(&screen).to_json()).await,
            Err(e) => backend_fail(ctx, id_val, e).await,
        },
        "chat.answer" => answer(ctx, id_val, surface_id, params).await,
        "chat.commands" => {
            // Scanning must never fail the menu: no session just means built-ins + the default account.
            let session = chat::lookup_session(ctx.backend, ctx.identity, surface_id).await.ok().flatten();
            let cwd = session.as_ref().and_then(|s| s.cwd.clone().or_else(|| s.launch_working_directory.clone()));
            let account = config_dir(session.as_ref());
            let found = tokio::task::spawn_blocking(move || chat::commands::commands(cwd.as_deref().map(Path::new), &account)).await;
            ok(ctx, id_val, json!({"commands": found.unwrap_or_default()})).await
        }
        "chat.models" => {
            let session = chat::lookup_session(ctx.backend, ctx.identity, surface_id).await.ok().flatten();
            let dir = config_dir(session.as_ref());
            let account = dir.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            let (list, source, fetched_at) = match load_catalog(dir).await {
                Some(c) => (c.models, "catalog", Some(c.fetched_at)),
                None => (models::fallback(), "fallback", None),
            };
            ok(ctx, id_val, json!({"models": list, "source": source, "fetched_at": fetched_at, "account": account})).await
        }
        "chat.mode.get" => match mode::get_mode(ctx.backend, surface_id).await {
            Ok(state) => ok(ctx, id_val, json!({"mode": state.map(|s| s.mode)})).await,
            Err(e) => backend_fail(ctx, id_val, e).await,
        },
        "chat.mode.set" => {
            let (session, id, backend) = (ctx.session.clone(), id_val.clone(), ctx.backend.clone());
            let (surface_id, target) = (surface_id.to_string(), text("mode").unwrap_or("").to_string());
            // The reader loop awaits dispatch inline; a slow cycle must not block terminal input.
            tokio::spawn(async move {
                let (code, message) = match mode::set_mode(&backend, &surface_id, &target).await {
                    Ok(mode) => {
                        let _ = session.send_json(json!({"id": id, "result": {"mode": mode}})).await;
                        return;
                    }
                    Err(mode::SetModeError::Invalid) => {
                        (CODE_INVALID_PARAMS, "mode must be manual, accept_edits, plan or auto".to_string())
                    }
                    Err(mode::SetModeError::Unsupported) => (CODE_MODE_UNSUPPORTED, "這個 session 不支援這個模式".to_string()),
                    Err(mode::SetModeError::Refused(m)) => (CODE_BACKEND_UNAVAILABLE, m.to_string()),
                    Err(mode::SetModeError::Backend(e)) => (CODE_BACKEND_UNAVAILABLE, format!("cmux unavailable: {e}")),
                };
                let _ = session.send_json(json!({"id": id, "error": {"code": code, "message": message}})).await;
            });
            Ok(())
        }
        "chat.model.set" | "chat.mcp.list" | "chat.mcp.reconnect" => {
            let (session, id, backend) = (ctx.session.clone(), id_val.clone(), ctx.backend.clone());
            let (surface_id, method, params) = (surface_id.to_string(), method.to_string(), params.clone());
            let identity = ctx.identity.clone();
            // Like chat.mode.set: typing and waiting for Claude must not block this connection.
            tokio::spawn(async move {
                let arg = |key: &str| params.get(key).and_then(Value::as_str).filter(|s| !s.is_empty());
                let term = slash::Surface { backend, id: surface_id };
                let result = match method.as_str() {
                    "chat.model.set" => match check_model(&term.backend, &identity, &term.id, arg("model"), arg("effort")).await {
                        Ok(()) => slash::set_model(&term, arg("model"), arg("effort")).await,
                        Err(why) => Err(slash::SlashError::Invalid(why)),
                    },
                    "chat.mcp.list" => slash::mcp_list(&term).await,
                    _ => slash::mcp_reconnect(&term, arg("name").unwrap_or("")).await,
                };
                let reply = match result {
                    Ok(v) => json!({"id": id, "result": v}),
                    Err(e) => {
                        let (code, message) = match e {
                            slash::SlashError::Invalid(m) => (CODE_INVALID_PARAMS, m.to_string()),
                            slash::SlashError::Refused(m) => (CODE_BACKEND_UNAVAILABLE, m),
                            slash::SlashError::Backend(e) => (CODE_BACKEND_UNAVAILABLE, format!("cmux unavailable: {e}")),
                        };
                        json!({"id": id, "error": {"code": code, "message": message}})
                    }
                };
                let _ = session.send_json(reply).await;
            });
            Ok(())
        }
        "file.read" => read_file(ctx, id_val, surface_id, params).await,
        "chat.image" => read_image(ctx, id_val, surface_id, params).await,
        _ => super::send_unknown_method(ctx, id_val, method).await,
    }
}

async fn answer(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    surface_id: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    // Never the dialog's text: commands can hold secrets.
    let log = |result: &str| info!(surface = surface_id, result, "chat.answer");
    let key = match params.get("key") {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    };
    if !matches!(key.as_bytes(), [b'1'..=b'9']) {
        log("refused: bad key");
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "key must be a single digit 1-9").await;
    }
    let screen = match ctx.backend.read_screen_text(surface_id, SCREEN_LINES).await {
        Ok(s) => s,
        Err(e) => {
            log("failed: screen unreadable");
            return backend_fail(ctx, id_val, e).await;
        }
    };
    // Re-read the screen: the menu the user saw may be gone or have changed.
    let Some(prompt) = menu::parse_menu(&screen).prompt else {
        log("refused: no menu");
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "no menu is waiting for an answer").await;
    };
    if !prompt.options.iter().any(|(k, _)| *k == key) {
        log("refused: not an option");
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "key is not one of the options").await;
    }
    // The id covers the dialog content the user was shown; without it there is
    // no proof they saw what they are approving.
    if params.get("prompt_id").and_then(Value::as_str) != Some(prompt.prompt_id.as_str()) {
        log("refused: menu changed");
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "the menu has changed").await;
    }
    match ctx
        .backend
        .send_input_with_kind(surface_id, &key, TerminalInputKind::Text)
        .await
    {
        Ok(()) => {
            log("sent");
            ctx.health.mark_healthy();
            ok(ctx, id_val, json!({"status": "ok"})).await?;
            ctx.callbacks.request_priority_refresh(surface_id.to_string());
            Ok(())
        }
        Err(e) => {
            log("failed: key not sent");
            backend_fail(ctx, id_val, e).await
        }
    }
}

async fn read_file(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    surface_id: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    let Some(path) = params.get("path").and_then(Value::as_str) else {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "path is required").await;
    };
    let session = match chat::lookup_session(ctx.backend, ctx.identity, surface_id).await {
        Ok(Some(s)) => s,
        Ok(None) => return fail(ctx, id_val, CODE_INVALID_PARAMS, files::DENIED).await,
        Err(e) => return backend_fail(ctx, id_val, e).await,
    };
    // The uploads dir too: the phone shows the images it attached to prompts.
    let roots: Vec<PathBuf> = [session.cwd, session.launch_working_directory]
        .into_iter()
        .flatten()
        .map(PathBuf::from)
        .chain(std::iter::once(ctx.uploads_root.to_path_buf()))
        .collect();
    let path = path.to_string();
    let offset = params.get("offset").and_then(Value::as_u64);
    let length = params.get("length").and_then(Value::as_u64);
    let max_px = params.get("max_px").and_then(Value::as_u64).map(|v| v.clamp(64, 2048) as u32);
    let download = params.get("download").and_then(Value::as_bool).unwrap_or(false);
    let home = std::env::var_os("HOME").map(PathBuf::from);
    let result = tokio::task::spawn_blocking(move || {
        files::read_file(&roots, home.as_deref(), &path, offset, length, max_px, download)
    })
    .await;
    match result {
        Ok(Ok(v)) => ok(ctx, id_val, v).await,
        Ok(Err(msg)) => fail(ctx, id_val, CODE_INVALID_PARAMS, msg).await,
        Err(_) => fail(ctx, id_val, CODE_INVALID_PARAMS, files::DENIED).await,
    }
}

/// Largest chunk `chat.image` returns, matching the phone's upload chunk.
const IMAGE_CHUNK: u64 = 1 << 20;

/// An image pasted into a prompt lives base64 inside the transcript line; the
/// history only carries a ref to it, fetched here in chunks of at most 1 MB.
async fn read_image(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    surface_id: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    let Some(image_ref) = params.get("ref").and_then(Value::as_str).map(str::to_string) else {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "ref is required").await;
    };
    let session = match chat::lookup_session(ctx.backend, ctx.identity, surface_id).await {
        Ok(Some(s)) => s,
        Ok(None) => return fail(ctx, id_val, CODE_INVALID_PARAMS, files::DENIED).await,
        Err(e) => return backend_fail(ctx, id_val, e).await,
    };
    let path = PathBuf::from(session.transcript_path);
    let offset = params.get("offset").and_then(Value::as_u64).unwrap_or(0);
    let length = params
        .get("length")
        .and_then(Value::as_u64)
        .unwrap_or(IMAGE_CHUNK)
        .min(IMAGE_CHUNK);
    let result = tokio::task::spawn_blocking(move || {
        chat::transcript::image_block(&path, &image_ref, files::MAX_IMAGE_BYTES)
    })
    .await;
    match result {
        Ok(Ok((mime, bytes))) => {
            let size = bytes.len() as u64;
            let start = offset.min(size) as usize;
            let end = (offset.saturating_add(length)).min(size) as usize;
            ok(ctx, id_val, json!({
                "mime": mime,
                "size": size,
                "data_base64": B64.encode(&bytes[start..end]),
            }))
            .await
        }
        Ok(Err(msg)) => fail(ctx, id_val, CODE_INVALID_PARAMS, msg).await,
        Err(_) => fail(ctx, id_val, CODE_INVALID_PARAMS, files::DENIED).await,
    }
}

async fn upload(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    let name = params.get("name").and_then(Value::as_str).unwrap_or("");
    let encoded = params.get("data_base64").and_then(Value::as_str);
    let Some(encoded) = encoded else {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "data_base64 is required").await;
    };
    // Reject before decoding so an oversized frame cannot cost memory twice.
    if encoded.len() > MAX_UPLOAD_CHUNK.div_ceil(3) * 4 {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "upload too large").await;
    }
    let Ok(data) = B64.decode(encoded) else {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "data_base64 is not valid base64").await;
    };
    if data.len() > MAX_UPLOAD_CHUNK {
        return fail(ctx, id_val, CODE_INVALID_PARAMS, "upload too large").await; // padding slack in the length check above
    }
    let root = ctx.uploads_root.to_path_buf();
    let name = name.to_string();
    let continue_path = params.get("path").and_then(Value::as_str).map(str::to_string);
    let result = tokio::task::spawn_blocking(move || {
        files::upload(&root, &name, &data, continue_path.as_deref())
    })
    .await;
    match result {
        Ok(Ok((path, size))) => {
            ok(ctx, id_val, json!({"path": path.to_string_lossy(), "size": size})).await
        }
        Ok(Err(msg)) => fail(ctx, id_val, CODE_INVALID_PARAMS, msg).await,
        Err(_) => fail(ctx, id_val, CODE_INVALID_PARAMS, files::DENIED).await,
    }
}
