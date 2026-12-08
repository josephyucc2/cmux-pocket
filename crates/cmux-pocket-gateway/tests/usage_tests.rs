use cmux_pocket_cmux::MockCmuxBackend;
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::sync::Arc;
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

const TOKEN: &str = "usage-token";

async fn next_json<S: StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>> + Unpin>(
    ws: &mut S,
) -> Value {
    serde_json::from_str(ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap()
}

#[tokio::test]
async fn usage_accounts_requires_auth_and_does_not_block_the_reader() {
    use std::os::unix::fs::PermissionsExt;
    let dir = std::env::temp_dir().join(format!("cmux-pocket-usage-it-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let stub = dir.join("claude-quota");
    std::fs::write(
        &stub,
        "#!/bin/sh\nsleep 1\necho '{\"b\":{\"at\":1.0,\"source\":\"cache\",\"usage\":null}}'\n",
    )
    .unwrap();
    std::fs::set_permissions(&stub, std::fs::Permissions::from_mode(0o755)).unwrap();

    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, Arc::new(MockCmuxBackend::default()))
            .unwrap()
            .with_quota_command(stub),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    let url = format!("ws://127.0.0.1:{port}");
    let req = |id: &str, method: &str| json!({"id": id, "method": method, "params": {}}).to_string();

    let (mut anon, _) = connect_async(&url).await.unwrap();
    anon.send(Message::Text(req("u", "usage.accounts"))).await.unwrap();
    assert_eq!(next_json(&mut anon).await["type"], "auth_error");

    let (mut ws, _) = connect_async(&url).await.unwrap();
    ws.send(Message::Text(json!({"type":"auth","token":TOKEN}).to_string()))
        .await
        .unwrap();
    assert_eq!(next_json(&mut ws).await["type"], "auth_ok");
    ws.send(Message::Text(req("u", "usage.accounts"))).await.unwrap();
    ws.send(Message::Text(req("s", "diagnostics.stats"))).await.unwrap();
    let mut order = Vec::new();
    while order.len() < 2 {
        let v = next_json(&mut ws).await;
        match v["id"].as_str() {
            Some("s") => order.push("s"),
            Some("u") => {
                assert_eq!(v["result"]["accounts"][0]["alias"], "b");
                order.push("u");
            }
            _ => {}
        }
    }
    assert_eq!(order, ["s", "u"]);
}
