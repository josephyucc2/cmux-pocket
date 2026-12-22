//! Claude chat view: transcript history / live updates, menu detection, files.

pub mod commands;
pub mod diff;
pub mod files;
pub mod menu;
pub mod mode;
pub mod models;
pub mod slash;
pub mod transcript;

use cmux_pocket_cmux::{ClaudeSession, CmuxBackend, CmuxError};
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};
use tokio::time::{sleep, timeout};
use tracing::debug;

use crate::dispatch::needs_me::SeenMarker;
use crate::identity::SurfaceIdentityMap;
use crate::session::ClientSession;
use transcript::{read_chat, Cursor, ReadOut};

/// How often each watching connection's transcript file is checked.
const FILE_POLL_INTERVAL: Duration = Duration::from_secs(1);
/// How often the surface's Claude session is re-resolved (spawns cmux).
const SESSION_RESOLVE_INTERVAL: Duration = Duration::from_secs(10);
/// One connection's poll must never stall the others for long.
const CLIENT_POLL_BUDGET: Duration = Duration::from_secs(20);

/// What one connection is following, as of the last read.
#[derive(Debug, Clone)]
pub struct ChatWatch {
    /// The surface id exactly as the client sent it.
    pub surface_id: String,
    pub session_id: Option<String>,
    pub transcript_path: Option<PathBuf>,
    /// Where the last delivered transcript read stopped.
    pub cursor: Cursor,
    pub resolved_at: Instant,
    /// (len, mtime) of the transcript at the last read; unchanged means nothing to read.
    pub last_stat: Option<(u64, std::time::SystemTime)>,
}

/// Finds the durable UUID of a surface given a `surface:N` ref or a UUID.
pub(crate) async fn resolve_uuid(
    backend: &Arc<dyn CmuxBackend>,
    identity: &SurfaceIdentityMap,
    surface_id: &str,
) -> Result<Option<String>, CmuxError> {
    if uuid::Uuid::parse_str(surface_id).is_ok() {
        return Ok(Some(surface_id.to_string()));
    }
    if let Some(uuid) = identity.uuid_for(surface_id) {
        return Ok(Some(uuid));
    }
    // The tree poller has not mapped it yet (just after startup).
    let workspaces = backend.list_workspaces().await?;
    Ok(workspaces
        .iter()
        .flat_map(|w| &w.surfaces)
        .find(|s| s.id == surface_id)
        .and_then(|s| s.surface_uuid.clone()))
}

/// The Claude session active on a surface, if any.
pub async fn lookup_session(
    backend: &Arc<dyn CmuxBackend>,
    identity: &SurfaceIdentityMap,
    surface_id: &str,
) -> Result<Option<ClaudeSession>, CmuxError> {
    match resolve_uuid(backend, identity, surface_id).await? {
        Some(uuid) => backend.claude_session_for_uuid(&uuid).await,
        None => Ok(None),
    }
}

/// The `model` in settings.json of the Claude config dir owning the transcript
/// (`<config_dir>/projects/<project>/<session>.jsonl`): what `/model` saves, e.g. "opus[1m]".
/// The transcript's own model ids never carry `[1m]`, so the phone uses this to tell them apart.
/// shortcut: a `--model` launch flag or a project settings override is not seen; read the process args if it matters.
pub async fn default_model(transcript: Option<&Path>) -> Option<String> {
    let dir = transcript?.ancestors().nth(3)?;
    let text = tokio::fs::read_to_string(dir.join("settings.json")).await.ok()?;
    let v: Value = serde_json::from_str(&text).ok()?;
    v["model"].as_str().map(str::to_string)
}

fn payload(surface_id: &str, session_id: Option<&str>, out: &ReadOut, default_model: Option<String>) -> Value {
    let (model, effort) = out.model.clone().unzip();
    json!({
        "surface_id": surface_id,
        "session_id": session_id,
        // Null when this read holds no assistant message: the phone keeps what it has.
        "model": model,
        "effort": effort.flatten(),
        "default_model": default_model,
        "items": out.items,
        "cursor": session_id.map(|s| format!("{s}:{}:{}", out.file_id, out.offset)),
        "reset": out.reset,
    })
}

fn cursor_of(out: &ReadOut) -> Cursor {
    Cursor {
        file_id: out.file_id,
        offset: out.offset,
    }
}

/// The stat to skip on next round: only once the read reached the stat'd length, since a
/// capped read (INCREMENT_BYTES) of a file that then stops changing must keep going.
fn settled_stat(stat: Option<(u64, SystemTime)>, out: &ReadOut) -> Option<(u64, SystemTime)> {
    stat.filter(|(len, _)| out.offset >= *len)
}

pub(crate) async fn read_blocking(path: PathBuf, after: Option<Cursor>) -> Result<ReadOut, CmuxError> {
    tokio::task::spawn_blocking(move || read_chat(&path, after))
        .await
        .map_err(|e| CmuxError::unavailable(format!("transcript read failed: {e}")))?
        .map_err(CmuxError::Io)
}

/// Builds the `chat.history` result and the watch state that follows it.
pub async fn history(
    backend: &Arc<dyn CmuxBackend>,
    identity: &SurfaceIdentityMap,
    surface_id: &str,
    after: Option<&str>,
) -> Result<(Value, ChatWatch), CmuxError> {
    let session = lookup_session(backend, identity, surface_id).await?;
    let mut watch = ChatWatch {
        surface_id: surface_id.to_string(),
        session_id: None,
        transcript_path: None,
        cursor: Cursor {
            file_id: 0,
            offset: 0,
        },
        resolved_at: Instant::now(),
        last_stat: None,
    };
    let Some(session) = session else {
        let out = ReadOut {
            reset: true,
            ..Default::default()
        };
        return Ok((payload(surface_id, None, &out, None), watch));
    };
    // The cursor only counts for the session it was issued for.
    let after_cursor = after.and_then(|a| {
        let mut parts = a.splitn(3, ':');
        let (sid, file_id, offset) = (parts.next()?, parts.next()?, parts.next()?);
        (sid == session.session_id).then_some(())?;
        Some(Cursor {
            file_id: file_id.parse().ok()?,
            offset: offset.parse().ok()?,
        })
    });
    let path = PathBuf::from(&session.transcript_path);
    let out = read_blocking(path.clone(), after_cursor).await?;
    let dm = default_model(Some(&path)).await;
    watch.session_id = Some(session.session_id.clone());
    watch.transcript_path = Some(path);
    watch.cursor = cursor_of(&out);
    Ok((payload(surface_id, Some(&session.session_id), &out, dm), watch))
}

/// Checks one watching connection for new transcript content and pushes it.
async fn poll_client(
    backend: &Arc<dyn CmuxBackend>,
    identity: &SurfaceIdentityMap,
    client: &ClientSession,
    seen: &SeenMarker,
) {
    let Some((generation, watch)) = client.chat_watch() else {
        return;
    };
    let mut next = watch.clone();
    let mut changed = false;
    if watch.resolved_at.elapsed() >= SESSION_RESOLVE_INTERVAL {
        // Failures back off too: keep the cached session and retry in 10 s.
        next.resolved_at = Instant::now();
        match lookup_session(backend, identity, &watch.surface_id).await {
            Ok(session) => {
                let new_id = session.as_ref().map(|s| s.session_id.clone());
                changed = new_id != watch.session_id;
                next.transcript_path = session.map(|s| PathBuf::from(s.transcript_path));
                if changed {
                    next.last_stat = None;
                    next.session_id = new_id;
                    next.cursor = Cursor {
                        file_id: 0,
                        offset: 0,
                    };
                }
            }
            Err(e) => debug!("chat session lookup failed: {e}"),
        }
    }

    let out = match next.transcript_path.clone() {
        None if changed => ReadOut {
            reset: true,
            ..Default::default()
        },
        None => {
            client.update_chat_watch(generation, next);
            return;
        }
        Some(path) => {
            // Stat before reading: growth during the read shows up as a difference next time.
            let stat = tokio::fs::metadata(&path)
                .await
                .ok()
                .and_then(|m| m.modified().ok().map(|t| (m.len(), t)));
            if !changed && stat.is_some() && stat == next.last_stat {
                client.update_chat_watch(generation, next);
                return;
            }
            match read_blocking(path, (!changed).then_some(next.cursor)).await {
            Ok(out) => {
                next.last_stat = settled_stat(stat, &out);
                out
            }
            Err(e) => {
                debug!("chat transcript read failed: {e}");
                next.last_stat = None;
                client.update_chat_watch(generation, next);
                return;
            }
            }
        }
    };
    next.cursor = cursor_of(&out);
    let session_id = next.session_id.clone();
    let surface_id = next.surface_id.clone();
    let next_path = next.transcript_path.clone();
    let push = changed || out.reset || !out.items.is_empty();
    // A newer chat.history replaced the watch while we were reading: drop the result.
    if client.update_chat_watch(generation, next) && push {
        let dm = default_model(next_path.as_deref()).await;
        let data = payload(&surface_id, session_id.as_deref(), &out, dm);
        let _ = client
            .enqueue_control(json!({"event": "chat.update", "data": data}), false)
            .await;
        // Only visible clients are polled: new content on an open chat page counts as seen.
        seen.mark(backend, identity, &surface_id);
    }
}

pub struct ChatPoller;

impl ChatPoller {
    pub async fn run(
        backend: Arc<dyn CmuxBackend>,
        identity: SurfaceIdentityMap,
        clients: Arc<Mutex<Vec<ClientSession>>>,
        seen: Arc<SeenMarker>,
    ) {
        loop {
            sleep(FILE_POLL_INTERVAL).await;
            let list: Vec<ClientSession> = clients.lock().clone();
            for client in list {
                if client.is_authenticated() && !client.is_closed() && client.is_visible() {
                    let _ = timeout(CLIENT_POLL_BUDGET, poll_client(&backend, &identity, &client, &seen))
                        .await;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn default_model_comes_from_the_owning_config_dir() {
        let dir = std::env::temp_dir().join(format!("cmux-pocket-dm-{}", std::process::id()));
        let t = dir.join("projects/-p/s.jsonl");
        std::fs::create_dir_all(t.parent().unwrap()).unwrap();
        assert_eq!(default_model(Some(&t)).await, None);
        std::fs::write(dir.join("settings.json"), r#"{"model":"opus[1m]","x":1}"#).unwrap();
        assert_eq!(default_model(Some(&t)).await.as_deref(), Some("opus[1m]"));
        std::fs::write(dir.join("settings.json"), "{bad").unwrap();
        assert_eq!(default_model(Some(&t)).await, None);
        assert_eq!(default_model(None).await, None);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn capped_read_keeps_going_until_eof() {
        use std::os::unix::fs::MetadataExt;
        let path = std::env::temp_dir().join(format!("cmux-pocket-chat-cap-{}.jsonl", std::process::id()));
        let line = format!("{}\n", json!({"type":"user","uuid":"u","message":{"role":"user","content":"x".repeat(1000)}}));
        let n = 3_000; // ~3 MB > INCREMENT_BYTES
        std::fs::write(&path, line.repeat(n)).unwrap();
        let meta = std::fs::metadata(&path).unwrap();
        let stat = Some((meta.len(), meta.modified().unwrap()));
        let mut cur = Cursor { file_id: meta.ino(), offset: 0 };
        let (mut got, mut rounds) = (0, 0);
        loop {
            let out = read_chat(&path, Some(cur)).unwrap();
            got += out.items.len();
            cur = cursor_of(&out);
            rounds += 1;
            // File never changes, yet the stat must stay unset until EOF.
            if settled_stat(stat, &out).is_some() {
                break;
            }
            assert!(rounds < 20);
        }
        std::fs::remove_file(&path).unwrap();
        assert!(rounds > 1);
        assert_eq!(got, n);
    }
}
