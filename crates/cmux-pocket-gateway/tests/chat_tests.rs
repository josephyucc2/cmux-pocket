use cmux_pocket_cmux::{ClaudeSession, CmuxBackend, MockCmuxBackend};
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::io::Write;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{connect_async, MaybeTlsStream, WebSocketStream};

type Ws = WebSocketStream<MaybeTlsStream<tokio::net::TcpStream>>;

const TOKEN: &str = "chat-token";
const SURFACE: &str = "surf-main-1";

const MENU: &str = "\
────────────────────────────────────────────────────────────
 Bash command

   git push origin demo

 Do you want to proceed?
 ❯ 1. Yes
   2. No
";

/// Non-hidden scratch dir (tempdir names start with `.tmp` and trip the hidden-path rule).
fn scratch(tag: &str) -> PathBuf {
    let dir = std::fs::canonicalize(std::env::temp_dir())
        .unwrap()
        .join(format!("cmux-pocket-chat-it-{}-{tag}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn user_line(uuid: &str, text: &str) -> String {
    format!(
        "{}\n",
        json!({"type":"user","uuid":uuid,"message":{"role":"user","content":text}})
    )
}

async fn start(backend: Arc<dyn CmuxBackend>, uploads: PathBuf) -> u16 {
    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, backend)
            .unwrap()
            .with_uploads_root(uploads),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    port
}

async fn connect(port: u16) -> (Ws, Value) {
    let (mut ws, _) = connect_async(format!("ws://127.0.0.1:{port}")).await.unwrap();
    ws.send(Message::Text(json!({"type":"auth","token":TOKEN}).to_string()))
        .await
        .unwrap();
    let ok = next_json(&mut ws).await;
    assert_eq!(ok["type"], "auth_ok");
    (ws, ok)
}

async fn next_json(ws: &mut Ws) -> Value {
    let msg = tokio::time::timeout(Duration::from_secs(8), ws.next())
        .await
        .expect("timed out waiting for a frame")
        .unwrap()
        .unwrap();
    serde_json::from_str(msg.to_text().unwrap()).unwrap()
}

async fn rpc(ws: &mut Ws, method: &str, params: Value) -> Value {
    ws.send(Message::Text(
        json!({"id": "r", "method": method, "params": params}).to_string(),
    ))
    .await
    .unwrap();
    loop {
        let v = next_json(ws).await;
        if v["id"] == "r" {
            return v;
        }
    }
}

fn setup(tag: &str) -> (Arc<MockCmuxBackend>, PathBuf, PathBuf) {
    let backend = Arc::new(MockCmuxBackend::default());
    backend.set_surface_uuid(SURFACE, "UUID-MAIN");
    let dir = scratch(tag);
    let transcript = dir.join("t.jsonl");
    backend.set_claude_session(
        "UUID-MAIN",
        Some(ClaudeSession {
            session_id: "sess-1".into(),
            transcript_path: transcript.to_string_lossy().into(),
            cwd: Some(dir.to_string_lossy().into()),
            launch_working_directory: None,
        }),
    );
    (backend, dir, transcript)
}

#[tokio::test]
async fn history_then_live_update_when_the_file_grows() {
    let (backend, dir, transcript) = setup("live");
    std::fs::write(&transcript, user_line("u1", "first")).unwrap();
    let port = start(backend.clone(), dir.join("uploads")).await;
    let (mut ws, auth) = connect(port).await;
    assert!(auth["capabilities"].as_array().unwrap().iter().any(|c| c == "chat.v1"));

    let res = rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE})).await;
    let r = &res["result"];
    assert_eq!(r["session_id"], "sess-1");
    assert_eq!(r["reset"], true);
    assert!(r.get("default_model").is_some_and(Value::is_null));
    assert_eq!(r["items"].as_array().unwrap().len(), 1);
    let cursor = r["cursor"].as_str().unwrap().to_string();
    assert!(cursor.starts_with("sess-1:"));

    // Re-asking with the cursor returns nothing new and no reset.
    let again = rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE, "after": cursor})).await;
    assert_eq!(again["result"]["reset"], false);
    assert!(again["result"]["items"].as_array().unwrap().is_empty());

    std::fs::OpenOptions::new()
        .append(true)
        .open(&transcript)
        .unwrap()
        .write_all(user_line("u2", "second").as_bytes())
        .unwrap();

    let update = loop {
        let v = next_json(&mut ws).await;
        if v["event"] == "chat.update" {
            break v;
        }
    };
    let data = &update["data"];
    assert_eq!(data["surface_id"], SURFACE);
    assert_eq!(data["reset"], false);
    assert_eq!(data["items"][0]["text"], "second");
    assert_ne!(data["cursor"].as_str().unwrap(), cursor);

    let sess = rpc(&mut ws, "chat.session", json!({"surface_id": SURFACE})).await;
    assert_eq!(sess["result"]["session"]["session_id"], "sess-1");

    // After unwatch, growth of the file is no longer pushed.
    let un = rpc(&mut ws, "chat.unwatch", json!({})).await;
    assert_eq!(un["result"]["status"], "ok");
    std::fs::OpenOptions::new()
        .append(true)
        .open(&transcript)
        .unwrap()
        .write_all(user_line("u3", "third").as_bytes())
        .unwrap();
    let quiet = tokio::time::timeout(Duration::from_millis(2500), async {
        loop {
            let v = next_json(&mut ws).await;
            if v["event"] == "chat.update" {
                return v;
            }
        }
    })
    .await;
    assert!(quiet.is_err(), "no chat.update after chat.unwatch");
    let sess = rpc(&mut ws, "chat.session", json!({"surface_id": SURFACE})).await;
    assert_eq!(sess["result"]["session"]["session_id"], "sess-1");
}

#[tokio::test]
async fn no_session_is_an_empty_reset_not_an_error() {
    let backend = Arc::new(MockCmuxBackend::default());
    let port = start(backend, scratch("none").join("uploads")).await;
    let (mut ws, _) = connect(port).await;
    let res = rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE})).await;
    let r = &res["result"];
    assert!(r["session_id"].is_null() && r["cursor"].is_null());
    assert_eq!(r["reset"], true);
    assert!(r["items"].as_array().unwrap().is_empty());
    let missing = rpc(&mut ws, "chat.history", json!({})).await;
    assert_eq!(missing["error"]["code"], -32602);
    let denied = rpc(&mut ws, "file.read", json!({"surface_id": SURFACE, "path": "a.md"})).await;
    assert_eq!(denied["error"]["code"], -32602);
}

#[tokio::test]
async fn answer_validates_against_the_current_screen() {
    let (backend, dir, _) = setup("answer");
    backend.set_screen_text(SURFACE, MENU);
    let port = start(backend.clone(), dir.join("uploads")).await;
    let (mut ws, _) = connect(port).await;

    let prompt = rpc(&mut ws, "chat.prompt", json!({"surface_id": SURFACE})).await;
    let p = &prompt["result"]["prompt"];
    assert_eq!(p["question"], "Do you want to proceed?");
    assert_eq!(p["body"], "Bash command\n\n  git push origin demo");
    assert_eq!(prompt["result"]["input_ready"], false);
    let prompt_id = p["prompt_id"].as_str().unwrap().to_string();

    for bad in [
        json!({"surface_id": SURFACE, "key": "5"}),
        json!({"surface_id": SURFACE, "key": "12"}),
        json!({"surface_id": SURFACE, "key": "y"}),
        json!({"surface_id": SURFACE, "key": "1", "prompt_id": "stale"}),
        json!({"surface_id": SURFACE, "key": "1"}),
    ] {
        let res = rpc(&mut ws, "chat.answer", bad).await;
        assert_eq!(res["error"]["code"], -32602, "{res}");
    }
    assert!(backend.sent_inputs().is_empty(), "nothing may be typed on a mismatch");

    // Another command behind the same question is refused, a resize of the same dialog is not.
    backend.set_screen_text(SURFACE, &MENU.replace("push origin demo", "push origin main"));
    let other = rpc(&mut ws, "chat.answer", json!({"surface_id": SURFACE, "key": "1", "prompt_id": prompt_id})).await;
    assert_eq!(other["error"]["code"], -32602, "{other}");
    assert!(backend.sent_inputs().is_empty());
    backend.set_screen_text(SURFACE, &MENU.replace("────────────────────", "──────────").replace("push origin", "push\n   origin"));

    let good = rpc(
        &mut ws,
        "chat.answer",
        json!({"surface_id": SURFACE, "key": "2", "prompt_id": prompt_id}),
    )
    .await;
    assert_eq!(good["result"]["status"], "ok");
    assert_eq!(backend.sent_inputs(), vec![(SURFACE.to_string(), "2".to_string())]);

    // The menu is gone: answering is refused again.
    backend.set_screen_text(SURFACE, "────\n❯ \n────\n");
    let gone = rpc(&mut ws, "chat.answer", json!({"surface_id": SURFACE, "key": "1"})).await;
    assert_eq!(gone["error"]["code"], -32602);
    let ready = rpc(&mut ws, "chat.prompt", json!({"surface_id": SURFACE})).await;
    assert!(ready["result"]["prompt"].is_null());
    assert_eq!(ready["result"]["input_ready"], true);
    assert_eq!(backend.sent_inputs().len(), 1);
}

#[tokio::test]
async fn file_read_and_chunked_upload() {
    let (backend, dir, _) = setup("files");
    std::fs::write(dir.join("notes.md"), "hello").unwrap();
    let uploads = dir.join("uploads");
    let port = start(backend, uploads.clone()).await;
    let (mut ws, _) = connect(port).await;

    let read = rpc(&mut ws, "file.read", json!({"surface_id": SURFACE, "path": "notes.md"})).await;
    assert_eq!(read["result"]["mime"], "text/markdown");
    assert_eq!(read["result"]["data_base64"], "aGVsbG8=");
    let escape = rpc(&mut ws, "file.read", json!({"surface_id": SURFACE, "path": "../x.md"})).await;
    assert_eq!(escape["error"]["code"], -32602);

    let first = rpc(
        &mut ws,
        "file.upload",
        json!({"surface_id": SURFACE, "name": "pic.png", "data_base64": "YWJj"}),
    )
    .await;
    let path = first["result"]["path"].as_str().unwrap().to_string();
    assert_eq!(first["result"]["size"], 3);
    let second = rpc(
        &mut ws,
        "file.upload",
        json!({"surface_id": SURFACE, "name": "pic.png", "data_base64": "ZGVm", "path": path}),
    )
    .await;
    assert_eq!(second["result"]["size"], 6);
    assert_eq!(std::fs::read(&path).unwrap(), b"abcdef");
    let outside = dir.join("notes.md");
    let bad = rpc(
        &mut ws,
        "file.upload",
        json!({"surface_id": SURFACE, "name": "x", "data_base64": "YQ==", "path": outside}),
    )
    .await;
    assert_eq!(bad["error"]["code"], -32602);
    assert_eq!(std::fs::read(outside).unwrap(), b"hello");
    let junk = rpc(
        &mut ws,
        "file.upload",
        json!({"surface_id": SURFACE, "name": "x", "data_base64": "!!not base64"}),
    )
    .await;
    assert_eq!(junk["error"]["code"], -32602);

    // The phone's exact 1 MiB chunk passes; one byte more is refused before decoding.
    let b64 = |n: usize| base64::Engine::encode(&base64::engine::general_purpose::STANDARD, vec![7u8; n]);
    let full = rpc(&mut ws, "file.upload", json!({"surface_id": SURFACE, "name": "big.bin", "data_base64": b64(1 << 20)})).await;
    assert_eq!(full["result"]["size"], 1 << 20, "{full}");
    let over = rpc(&mut ws, "file.upload", json!({"surface_id": SURFACE, "name": "big.bin", "data_base64": b64((1 << 20) + 1)})).await;
    assert_eq!(over["error"]["message"], "upload too large");
}

fn mode_screen(hint: &str) -> String {
    let rule = "─".repeat(60);
    format!("● Done.\n\n{rule}\n❯ \n{rule}\n  {hint}")
}

#[tokio::test]
async fn mode_set_cycles_until_the_target_and_stops_after_one_lap() {
    let (backend, dir, _) = setup("mode");
    let port = start(backend.clone(), dir.join("uploads")).await;
    let (mut ws, _) = connect(port).await;
    // This session's cycle has no auto mode.
    let cycle = ["⏵⏵ accept edits on (shift+tab to cycle)", "⏸ plan mode on (shift+tab to cycle)", "⏸ manual mode on · ? for shortcuts"];
    let reset = || {
        backend.set_screen_text(SURFACE, &mode_screen(cycle[2]));
        backend.set_shift_tab_screens(cycle.iter().map(|h| mode_screen(h)).collect());
    };
    reset();
    let got = rpc(&mut ws, "chat.mode.get", json!({"surface_id": SURFACE})).await;
    assert_eq!(got["result"]["mode"], "manual");
    let set = rpc(&mut ws, "chat.mode.set", json!({"surface_id": SURFACE, "mode": "plan"})).await;
    assert_eq!(set["result"]["mode"], "plan");
    assert_eq!(backend.sent_inputs().len(), 2);

    reset();
    let lap = rpc(&mut ws, "chat.mode.set", json!({"surface_id": SURFACE, "mode": "auto"})).await;
    assert_eq!(lap["error"]["code"], -32041);
    assert_eq!(backend.sent_inputs().len(), 5, "one lap back to manual");

    // A dialog opened by the key press ends the cycle: Shift+Tab would answer it.
    reset();
    backend.set_shift_tab_screens(vec![MENU.to_string()]);
    let dialog = rpc(&mut ws, "chat.mode.set", json!({"surface_id": SURFACE, "mode": "plan"})).await;
    assert!(dialog["error"]["message"].is_string());
    assert_eq!(backend.sent_inputs().len(), 6);

    // Never pressed in a menu, while Claude works, or for an unknown mode.
    for (screen, mode) in [
        (MENU.to_string(), "plan"),
        (mode_screen("⏸ manual mode on · esc to interrupt"), "plan"),
        (mode_screen(cycle[2]), "bypass"),
    ] {
        backend.set_screen_text(SURFACE, &screen);
        let r = rpc(&mut ws, "chat.mode.set", json!({"surface_id": SURFACE, "mode": mode})).await;
        assert!(r["error"].is_object(), "{r}");
    }
    assert_eq!(backend.sent_inputs().len(), 6);
    std::fs::remove_dir_all(&dir).unwrap();
}

#[tokio::test]
async fn mode_set_does_not_block_the_connection_and_runs_once_per_surface() {
    let (backend, dir, _) = setup("modebusy");
    // Own surface: the in-flight set is process-wide and tests run in parallel.
    const BUSY: &str = "surf-busy";
    backend.set_screen_text(BUSY, &mode_screen("⏸ manual mode on"));
    let port = start(backend.clone(), dir.join("uploads")).await;
    let (mut ws, _) = connect(port).await;
    // No Shift+Tab screens: the first request waits about 2 s for a mode change that never comes.
    // "third" proves the refused "second" did not release the running request's claim.
    for id in ["slow", "second", "third", "other"] {
        let (method, params) = match id {
            "other" => ("chat.mode.get", json!({"surface_id": BUSY})),
            _ => ("chat.mode.set", json!({"surface_id": BUSY, "mode": "plan"})),
        };
        ws.send(Message::Text(json!({"id": id, "method": method, "params": params}).to_string())).await.unwrap();
    }
    let mut replies = Vec::new();
    while replies.len() < 4 {
        let v = next_json(&mut ws).await;
        if v["id"].is_string() {
            replies.push(v);
        }
    }
    assert_eq!(replies[3]["id"], "slow", "the others are answered while it runs: {replies:?}");
    for id in ["second", "third"] {
        let r = replies.iter().find(|r| r["id"] == id).unwrap();
        assert_eq!(r["error"]["message"], "正在切換中", "{id}");
    }
    assert_eq!(backend.sent_inputs().len(), 1);

    // Released afterwards.
    backend.set_shift_tab_screens(vec![mode_screen("⏸ plan mode on")]);
    let again = rpc(&mut ws, "chat.mode.set", json!({"surface_id": BUSY, "mode": "plan"})).await;
    assert_eq!(again["result"]["mode"], "plan");
    std::fs::remove_dir_all(&dir).unwrap();
}

#[tokio::test]
async fn models_come_from_the_catalog_and_an_unknown_id_types_nothing() {
    let (backend, dir, _) = setup("models");
    let transcript = dir.join("projects/-p/s.jsonl");
    std::fs::create_dir_all(dir.join("projects/-p")).unwrap();
    std::fs::create_dir_all(dir.join("cache/model-catalog")).unwrap();
    std::fs::write(&transcript, user_line("u1", "first")).unwrap();
    std::fs::write(dir.join("cache/model-catalog/x-cc.json"), include_str!("fixtures/model-catalog-cc.json")).unwrap();
    backend.set_claude_session(
        "UUID-MAIN",
        Some(ClaudeSession {
            session_id: "s".into(),
            transcript_path: transcript.to_string_lossy().into(),
            cwd: None,
            launch_working_directory: None,
        }),
    );
    let port = start(backend.clone(), dir.join("uploads")).await;
    let (mut ws, _) = connect(port).await;

    let res = rpc(&mut ws, "chat.models", json!({"surface_id": SURFACE})).await;
    let r = &res["result"];
    assert_eq!(r["source"], "catalog", "{res}");
    assert_eq!(r["account"], dir.file_name().unwrap().to_str().unwrap());
    assert!(r["fetched_at"].is_u64());
    assert_eq!(r["models"].as_array().unwrap().len(), 14);
    assert_eq!(r["models"][0]["id"], "claude-opus-5-6");
    assert_eq!(r["models"][0]["default_effort"], "medium");

    let bad = rpc(&mut ws, "chat.model.set", json!({"surface_id": SURFACE, "model": "claude-opus-9-9"})).await;
    assert_eq!(bad["error"]["code"], -32602, "{bad}");
    assert!(backend.sent_inputs().is_empty());
    std::fs::remove_dir_all(&dir).unwrap();
}

/// Fake `cmux-needs-me`: appends its args to `<dir>/seen.log`, then exits with `rc`.
fn fake_needs_me(dir: &std::path::Path, rc: i32) -> PathBuf {
    use std::os::unix::fs::PermissionsExt;
    let p = dir.join("needs-me");
    std::fs::write(&p, format!("#!/bin/sh\necho \"$@\" >> \"{}\"\nexit {rc}\n", dir.join("seen.log").display())).unwrap();
    std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
    p
}

async fn start_with_needs_me(backend: Arc<dyn CmuxBackend>, dir: &std::path::Path, command: PathBuf) -> u16 {
    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, backend)
            .unwrap()
            .with_uploads_root(dir.join("uploads"))
            .with_needs_me_command(command),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    port
}

async fn seen_log_after(dir: &std::path::Path, wait: Duration) -> String {
    tokio::time::sleep(wait).await;
    std::fs::read_to_string(dir.join("seen.log")).unwrap_or_default()
}

#[tokio::test]
async fn history_on_a_visible_client_marks_the_surface_seen_once_per_10_s() {
    let (backend, dir, transcript) = setup("seen");
    std::fs::write(&transcript, user_line("u1", "first")).unwrap();
    let port = start_with_needs_me(backend, &dir, fake_needs_me(&dir, 0)).await;
    let (mut ws, _) = connect(port).await;
    assert_eq!(rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE})).await["result"]["session_id"], "sess-1");
    assert_eq!(rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE})).await["result"]["session_id"], "sess-1");
    assert_eq!(seen_log_after(&dir, Duration::from_millis(800)).await, "seen --surface UUID-MAIN\n");
}

#[tokio::test]
async fn history_on_an_invisible_client_does_not_mark_seen() {
    let (backend, dir, transcript) = setup("seen-hidden");
    std::fs::write(&transcript, user_line("u1", "first")).unwrap();
    let port = start_with_needs_me(backend, &dir, fake_needs_me(&dir, 0)).await;
    let (mut ws, _) = connect(port).await;
    rpc(&mut ws, "mobile.client.visibility", json!({"visible": false})).await;
    assert_eq!(rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE})).await["result"]["session_id"], "sess-1");
    assert_eq!(seen_log_after(&dir, Duration::from_millis(800)).await, "");
}

#[tokio::test]
async fn failing_or_missing_needs_me_command_does_not_affect_history() {
    for (tag, failing) in [("seen-fail", true), ("seen-missing", false)] {
        let (backend, dir, transcript) = setup(tag);
        std::fs::write(&transcript, user_line("u1", "first")).unwrap();
        let command = if failing { fake_needs_me(&dir, 1) } else { dir.join("no-such-command") };
        let port = start_with_needs_me(backend, &dir, command).await;
        let (mut ws, _) = connect(port).await;
        let res = rpc(&mut ws, "chat.history", json!({"surface_id": SURFACE})).await;
        assert_eq!(res["result"]["items"].as_array().unwrap().len(), 1, "{tag}: {res}");
        // The connection stays usable after the command failed in the background.
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert!(rpc(&mut ws, "chat.unwatch", json!({})).await["result"]["status"] == "ok");
    }
}
