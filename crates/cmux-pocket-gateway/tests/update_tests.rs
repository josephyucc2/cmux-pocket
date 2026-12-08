use cmux_pocket_cmux::MockCmuxBackend;
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::sync::Arc;
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

const TOKEN: &str = "update-token";

async fn next_json<S: StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>> + Unpin>(
    ws: &mut S,
) -> Value {
    serde_json::from_str(ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap()
}

#[tokio::test]
async fn update_rpcs_require_auth() {
    let dir = std::fs::canonicalize(std::env::temp_dir())
        .unwrap()
        .join(format!("cmux-pocket-update-it-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(
        dir.join("latest.json"),
        json!({"versionCode": 7, "file": "a.apk"}).to_string(),
    )
    .unwrap();
    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, Arc::new(MockCmuxBackend::default()))
            .unwrap()
            .with_updates_dir(dir),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    let url = format!("ws://127.0.0.1:{port}");
    let req = json!({"id": "r", "method": "update.check", "params": {}}).to_string();

    let (mut anon, _) = connect_async(&url).await.unwrap();
    anon.send(Message::Text(req.clone())).await.unwrap();
    assert_eq!(next_json(&mut anon).await["type"], "auth_error");

    let (mut ws, _) = connect_async(&url).await.unwrap();
    ws.send(Message::Text(json!({"type":"auth","token":TOKEN}).to_string()))
        .await
        .unwrap();
    assert_eq!(next_json(&mut ws).await["type"], "auth_ok");
    ws.send(Message::Text(req)).await.unwrap();
    loop {
        let v = next_json(&mut ws).await;
        if v["id"] == "r" {
            assert_eq!(v["result"]["versionCode"], 7);
            break;
        }
    }
}
