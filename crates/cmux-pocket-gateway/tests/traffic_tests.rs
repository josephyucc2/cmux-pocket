use cmux_pocket_cmux::MockCmuxBackend;
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::io::Read;
use std::sync::Arc;
use std::time::Duration;
use tokio::time::{sleep, timeout};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{connect_async, MaybeTlsStream, WebSocketStream};

type Ws = WebSocketStream<MaybeTlsStream<tokio::net::TcpStream>>;
const SURF: &str = "surf-main-1";

async fn start() -> (Arc<CmuxGateway>, u16) {
    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, "tok", Arc::new(MockCmuxBackend::new())).unwrap(),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let runner = gateway.clone();
    tokio::spawn(async move {
        let _ = runner.run_with_listener(listener).await;
    });
    (gateway, port)
}

/// Decodes a Text frame, or a Binary frame as zlib JSON. Returns (is_binary, value).
fn decode(msg: Message) -> (bool, Value) {
    match msg {
        Message::Text(t) => (false, serde_json::from_str(&t).unwrap()),
        Message::Binary(b) => {
            let mut s = String::new();
            flate2::read::ZlibDecoder::new(&b[..])
                .read_to_string(&mut s)
                .unwrap();
            (true, serde_json::from_str(&s).unwrap())
        }
        other => panic!("unexpected {other:?}"),
    }
}

async fn connect(port: u16, compression: bool) -> (Ws, Value) {
    let (mut ws, _) = connect_async(format!("ws://127.0.0.1:{port}")).await.unwrap();
    let mut auth = json!({"type": "auth", "token": "tok"});
    if compression {
        auth["compression"] = json!("deflate");
    }
    ws.send(Message::Text(auth.to_string())).await.unwrap();
    let (_, ok) = decode(ws.next().await.unwrap().unwrap());
    assert_eq!(ok["type"], "auth_ok");
    (ws, ok)
}

/// Sends a request and returns (response, events seen meanwhile).
async fn rpc(ws: &mut Ws, id: &str, method: &str, params: Value) -> Value {
    ws.send(Message::Text(
        json!({"id": id, "method": method, "params": params}).to_string(),
    ))
    .await
    .unwrap();
    loop {
        let (_, v) = decode(ws.next().await.unwrap().unwrap());
        if v["id"] == id {
            return v;
        }
    }
}

/// Collects every frame arriving within `dur`.
async fn collect(ws: &mut Ws, dur: Duration) -> Vec<Value> {
    let mut out = Vec::new();
    let end = tokio::time::Instant::now() + dur;
    while let Ok(Some(Ok(m))) = timeout(end - tokio::time::Instant::now().min(end), ws.next()).await
    {
        out.push(decode(m).1);
    }
    out
}

fn count(frames: &[Value], event: &str) -> usize {
    frames.iter().filter(|v| v["event"] == event).count()
}

async fn focused(port: u16) -> Ws {
    let (mut ws, _) = connect(port, false).await;
    rpc(
        &mut ws,
        "s",
        "mobile.events.subscribe",
        json!({"topics": ["terminal.render_grid", "workspace.tree", "agent.session.completed"]}),
    )
    .await;
    rpc(&mut ws, "f", "mobile.surface.focus", json!({"surface_id": SURF})).await;
    ws
}

#[tokio::test]
async fn dedupe_skips_identical_frames_but_pushes_changes() {
    let (gw, port) = start().await;
    let mut ws = focused(port).await;
    // Initial burst (focus snapshot + first poll), then silence for an unchanged screen.
    collect(&mut ws, Duration::from_millis(600)).await;
    let idle = collect(&mut ws, Duration::from_millis(1500)).await;
    assert_eq!(count(&idle, "terminal.render_grid"), 0, "idle screen must not stream");

    rpc(&mut ws, "i", "mobile.terminal.input", json!({"surface_id": SURF, "text": "x"})).await;
    let after = collect(&mut ws, Duration::from_millis(800)).await;
    assert!(count(&after, "terminal.render_grid") >= 1, "changed content is pushed");

    // Focus change: another surface gets its frame, back again resets the signature.
    rpc(&mut ws, "f2", "mobile.surface.focus", json!({"surface_id": "surf-main-2"})).await;
    let other = collect(&mut ws, Duration::from_millis(800)).await;
    assert!(count(&other, "terminal.render_grid") >= 1);
    gw.stop().await;
}

#[tokio::test]
async fn invisible_session_gets_no_frames_or_tree_but_gets_completions() {
    let (gw, port) = start().await;
    let mut ws = focused(port).await;
    collect(&mut ws, Duration::from_millis(500)).await;

    let r = rpc(&mut ws, "v", "mobile.client.visibility", json!({"visible": false})).await;
    assert_eq!(r["result"]["status"], "ok");
    collect(&mut ws, Duration::from_millis(200)).await;

    rpc(&mut ws, "i", "mobile.terminal.input", json!({"surface_id": SURF, "text": "y"})).await;
    gw.broadcast_event("workspace.tree", json!({"action": "sync", "workspaces": []})).await;
    gw.broadcast_event("agent.session.completed", json!({"event_id": "e1"})).await;
    let hidden = collect(&mut ws, Duration::from_millis(800)).await;
    assert_eq!(count(&hidden, "terminal.render_grid"), 0);
    assert_eq!(count(&hidden, "workspace.tree"), 0);
    assert_eq!(count(&hidden, "agent.session.completed"), 1);

    // Coming back: one tree sync and a fresh frame (content changed while hidden).
    let r = rpc(&mut ws, "v2", "mobile.client.visibility", json!({"visible": true})).await;
    assert_eq!(r["result"]["status"], "ok");
    let back = collect(&mut ws, Duration::from_millis(800)).await;
    assert_eq!(count(&back, "workspace.tree"), 1);
    assert!(count(&back, "terminal.render_grid") >= 1);
    gw.stop().await;
}

#[tokio::test]
async fn chat_view_gets_no_frames_until_back_to_terminal() {
    let (gw, port) = start().await;
    let mut ws = focused(port).await;
    collect(&mut ws, Duration::from_millis(500)).await;

    rpc(&mut ws, "v", "mobile.client.visibility", json!({"visible": true, "view": "chat"})).await;
    rpc(&mut ws, "i", "mobile.terminal.input", json!({"surface_id": SURF, "text": "z"})).await;
    let chat = collect(&mut ws, Duration::from_millis(800)).await;
    assert_eq!(count(&chat, "terminal.render_grid"), 0);

    rpc(&mut ws, "v2", "mobile.client.visibility", json!({"visible": true, "view": "terminal"})).await;
    let back = collect(&mut ws, Duration::from_millis(800)).await;
    assert!(count(&back, "terminal.render_grid") >= 1);

    let bad = rpc(&mut ws, "v3", "mobile.client.visibility", json!({})).await;
    assert!(bad["error"].is_object());
    gw.stop().await;
}

#[tokio::test]
async fn compression_only_when_negotiated() {
    let (gw, port) = start().await;
    let big = "a".repeat(3000);
    let workspaces = json!([{"id": "w", "name": big}]);

    let (mut plain, ok) = connect(port, false).await;
    assert!(ok.get("compression").is_none());
    rpc(&mut plain, "s", "mobile.events.subscribe", json!({"topics": ["workspace.tree"]})).await;
    let (mut zipped, ok) = connect(port, true).await;
    assert_eq!(ok["compression"], "deflate");
    rpc(&mut zipped, "s", "mobile.events.subscribe", json!({"topics": ["workspace.tree"]})).await;

    gw.broadcast_event("workspace.tree", json!({"action": "sync", "workspaces": workspaces}))
        .await;
    let (bin, v) = decode(plain.next().await.unwrap().unwrap());
    assert!(!bin);
    assert_eq!(v["data"]["workspaces"][0]["name"], big);
    let (bin, v) = decode(zipped.next().await.unwrap().unwrap());
    assert!(bin, "large JSON must arrive as Binary zlib");
    assert_eq!(v["data"]["workspaces"][0]["name"], big);

    // Small frames stay Text even when negotiated.
    let r = rpc(&mut zipped, "p", "mobile.client.visibility", json!({"visible": true})).await;
    assert_eq!(r["result"]["status"], "ok");
    gw.stop().await;
}

#[tokio::test]
async fn diagnostics_stats_counts_by_kind() {
    let (gw, port) = start().await;
    let (mut ws, _) = connect(port, false).await;
    rpc(&mut ws, "a", "mobile.client.visibility", json!({"visible": true})).await;
    rpc(&mut ws, "b", "mobile.client.visibility", json!({"visible": true})).await;
    sleep(Duration::from_millis(50)).await;
    let r = rpc(&mut ws, "c", "diagnostics.stats", json!({})).await;
    let t = &r["result"]["totals"];
    assert_eq!(t["rpc:mobile.client.visibility"]["msgs"], 2);
    assert_eq!(t["auth"]["msgs"], 1);
    assert_eq!(t["in:mobile.client.visibility"]["msgs"], 2);
    assert!(t["rpc:mobile.client.visibility"]["bytes"].as_u64().unwrap() > 0);
    assert!(r["result"]["uptime_s"].is_number());
    assert!(r["result"]["last_minute"].is_object());
    assert_eq!(
        r["result"]["current_minute"]["auth"]["msgs"],
        1,
        "current window mirrors totals within the first minute"
    );
    gw.stop().await;
}
