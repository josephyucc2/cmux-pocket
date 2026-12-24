use cmux_pocket_cmux::MockCmuxBackend;
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::path::Path;
use std::sync::Arc;
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

const TOKEN: &str = "artifacts-token";
const URL: &str = "https://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p";

async fn start(dir: &Path) -> String {
    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, Arc::new(MockCmuxBackend::default()))
            .unwrap()
            .with_artifact_dirs(vec![dir.join("projects")], dir.join("support")),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    format!("ws://127.0.0.1:{port}")
}

/// Sends one frame and returns the response with its id (skipping events).
async fn call<S>(ws: &mut S, frame: Value) -> Value
where
    S: StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>> + SinkExt<Message> + Unpin,
{
    let _ = ws.send(Message::Text(frame.to_string())).await;
    loop {
        let v: Value = serde_json::from_str(ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap();
        if v["id"] == frame["id"] {
            return v;
        }
    }
}

async fn authed(url: &str) -> impl StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>>
       + SinkExt<Message>
       + Unpin {
    let (mut ws, _) = connect_async(url).await.unwrap();
    ws.send(Message::Text(json!({"type":"auth","token":TOKEN}).to_string())).await.unwrap();
    ws.next().await.unwrap().unwrap();
    ws
}

fn pin(params: Value) -> Value {
    json!({"id": "p", "method": "artifacts.pin", "params": params})
}

#[tokio::test]
async fn pin_is_validated_and_survives_a_new_gateway() {
    let dir = std::env::temp_dir().join(format!("cmux-pocket-art-it-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("projects/p")).unwrap();
    let url = start(&dir).await;

    let (mut anon, _) = connect_async(&url).await.unwrap();
    anon.send(Message::Text(pin(json!({"url": URL, "pinned": true})).to_string())).await.unwrap();
    let refused = anon.next().await.unwrap().unwrap();
    assert!(refused.to_text().unwrap().contains("auth_error"));

    let mut ws = authed(&url).await;
    for params in [json!({"url": "https://evil.example/artifact/AAAAAAAAAAAA", "pinned": true}), json!({"pinned": false})] {
        let r = call(&mut ws, pin(params)).await;
        assert_eq!(r["error"], json!({"code": -32602, "message": "invalid artifact url"}));
    }
    assert_eq!(call(&mut ws, pin(json!({"url": URL}))).await["error"]["code"], -32602);
    let r = call(&mut ws, pin(json!({"url": URL, "pinned": true, "title": "\u{202E}  "}))).await;
    assert_eq!(r["result"], json!({"pins": [URL]}));

    let mut ws = authed(&start(&dir).await).await;
    let list = call(&mut ws, json!({"id": "l", "method": "artifacts.list", "params": {}})).await["result"].clone();
    assert_eq!(list["pins"], json!([URL]));
    let item = &list["artifacts"][0];
    assert_eq!((&item["title"], &item["pinned"], &item["source"]), (&json!("Artifact TvHjfGud"), &json!(true), &json!("main")));
    assert_eq!(item["updated_at"], item["last_seen"]);
    assert_eq!(call(&mut ws, pin(json!({"url": URL, "pinned": false}))).await["result"], json!({"pins": []}));
}
