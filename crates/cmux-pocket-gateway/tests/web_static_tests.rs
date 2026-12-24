use cmux_pocket_cmux::MockCmuxBackend;
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

const TOKEN: &str = "web-test-token";

async fn spawn_gateway() -> (Arc<CmuxGateway>, u16) {
    let backend = Arc::new(MockCmuxBackend::default());
    let gw = Arc::new(CmuxGateway::new("127.0.0.1", 0, TOKEN, backend).unwrap());
    let listener = gw.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let runner = gw.clone();
    tokio::spawn(async move {
        let _ = runner.run_with_listener(listener).await;
    });
    (gw, port)
}

async fn http(port: u16, req: &str) -> String {
    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    s.write_all(req.as_bytes()).await.unwrap();
    let mut out = Vec::new();
    s.read_to_end(&mut out).await.unwrap();
    String::from_utf8_lossy(&out).into_owned()
}

fn get(path: &str) -> String {
    format!("GET {path} HTTP/1.1\r\nHost: x\r\n\r\n")
}

fn status(resp: &str) -> &str {
    resp.lines().next().unwrap_or("")
}

#[tokio::test]
async fn serves_embedded_files() {
    let (gw, port) = spawn_gateway().await;
    let r = http(port, &get("/")).await;
    assert!(status(&r).contains("200"), "{r}");
    assert!(r.contains("text/html"));
    assert!(r.contains("<html"));
    assert!(r.contains("Content-Security-Policy"));
    // Previews play video / audio from blob: URLs; nothing else may load media.
    assert!(r.contains("media-src blob:;"), "{r}");
    assert!(r.contains("img-src 'self' data: blob:;"), "{r}");
    assert!(!r.contains("frame-src"), "{r}");
    assert!(http(port, &get("/web/app.js")).await.contains("text/javascript"));
    assert!(http(port, &get("/web/style.css")).await.contains("text/css"));
    for f in ["chat", "markdown", "chatlogic", "dialog", "usage", "needsme", "settings", "preview", "files", "artifacts"] {
        assert!(http(port, &get(&format!("/web/{f}.js"))).await.contains("text/javascript"), "{f}");
    }
    assert!(status(&http(port, &get("/?x=1")).await).contains("200"));
    gw.stop().await;
}

#[tokio::test]
async fn rejects_other_paths_and_methods() {
    let (gw, port) = spawn_gateway().await;
    for p in ["/nope", "/web/", "/favicon.ico", "/web/../Cargo.toml", "/web/%2e%2e/Cargo.toml", "/../../etc/passwd"] {
        assert!(status(&http(port, &get(p)).await).contains("404"), "{p}");
    }
    let r = http(port, "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n").await;
    assert!(status(&r).contains("405"), "{r}");
    assert!(r.contains("Allow: GET, HEAD"));
    gw.stop().await;
}

#[tokio::test]
async fn head_has_no_body_and_split_head_works() {
    let (gw, port) = spawn_gateway().await;
    let r = http(port, "HEAD / HTTP/1.1\r\nHost: x\r\n\r\n").await;
    assert!(status(&r).contains("200"));
    assert!(r.contains("Content-Length"));
    assert!(r.ends_with("\r\n\r\n"), "HEAD must carry no body");

    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    s.write_all(b"GET / HTTP/1.1\r\nHost: x\r\n").await.unwrap();
    tokio::time::sleep(Duration::from_millis(50)).await;
    s.write_all(b"\r\n").await.unwrap();
    let mut out = String::new();
    s.read_to_string(&mut out).await.unwrap();
    assert!(status(&out).contains("200"), "{out}");
    gw.stop().await;
}

#[tokio::test]
async fn websocket_still_works_alongside_http() {
    let (gw, port) = spawn_gateway().await;
    let (mut ws, _) = connect_async(format!("ws://127.0.0.1:{port}")).await.unwrap();
    let http_task = tokio::spawn(async move {
        for _ in 0..5 {
            assert!(status(&http(port, &get("/")).await).contains("200"));
        }
    });
    ws.send(Message::Text(json!({"type":"auth","token":TOKEN,"client_id":"t"}).to_string()))
        .await
        .unwrap();
    let msg = ws.next().await.unwrap().unwrap();
    let v: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
    assert_eq!(v["type"], "auth_ok");
    http_task.await.unwrap();
    gw.stop().await;
}
