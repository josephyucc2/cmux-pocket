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
    let stub = |name: &str, body: &str| {
        let p = dir.join(name);
        std::fs::write(&p, format!("#!/bin/sh\n{body}\n")).unwrap();
        std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
        p
    };
    let claude = stub("claude-quota", "sleep 1\necho '{\"b\":{\"at\":1.0,\"source\":\"cache\",\"usage\":null}}'");
    let codex = stub(
        "codex-quota",
        "echo '{\"codex\":{\"at\":1.0,\"source\":\"session\",\"plan\":\"team\",\"usage\":{\"five_hour\":{\"pct\":5.0,\"resets_at\":null}}}}'",
    );
    let broken = stub("claude-broken", "echo boom >&2\nexit 1");

    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, Arc::new(MockCmuxBackend::default()))
            .unwrap()
            .with_codex_quota_command(codex.clone())
            .with_quota_command(claude),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    let url = format!("ws://127.0.0.1:{port}");
    // claude fails, codex fine: codex card plus "error"
    let gateway2 = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, Arc::new(MockCmuxBackend::default()))
            .unwrap()
            .with_quota_command(broken)
            .with_codex_quota_command(codex),
    );
    let listener2 = gateway2.start().await.unwrap();
    let url2 = format!("ws://127.0.0.1:{}", listener2.local_addr().unwrap().port());
    tokio::spawn(async move {
        let _ = gateway2.run_with_listener(listener2).await;
    });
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
                assert_eq!(v["result"]["accounts"][1]["alias"], "codex");
                assert_eq!(v["result"]["accounts"][1]["plan"], "team");
                assert!(v["result"].get("error").is_none());
                order.push("u");
            }
            _ => {}
        }
    }
    assert_eq!(order, ["s", "u"]);

    let (mut ws2, _) = connect_async(&url2).await.unwrap();
    ws2.send(Message::Text(json!({"type":"auth","token":TOKEN}).to_string()))
        .await
        .unwrap();
    assert_eq!(next_json(&mut ws2).await["type"], "auth_ok");
    ws2.send(Message::Text(req("u", "usage.accounts"))).await.unwrap();
    let v = next_json(&mut ws2).await;
    assert_eq!(v["result"]["accounts"][0]["alias"], "codex");
    assert!(v["result"]["error"].as_str().unwrap().contains("claude-broken"));
}
