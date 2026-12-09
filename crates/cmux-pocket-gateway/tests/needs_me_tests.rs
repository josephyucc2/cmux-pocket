use cmux_pocket_cmux::MockCmuxBackend;
use cmux_pocket_gateway::CmuxGateway;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::sync::Arc;
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

const TOKEN: &str = "needs-me-token";

async fn next_json<S: StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>> + Unpin>(
    ws: &mut S,
) -> Value {
    serde_json::from_str(ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap()
}

/// Sends one request and returns the response with that id (skipping events).
async fn call<S>(ws: &mut S, id: &str, method: &str) -> Value
where
    S: StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>>
        + SinkExt<Message>
        + Unpin,
{
    let _ = ws
        .send(Message::Text(json!({"id": id, "method": method, "params": {}}).to_string()))
        .await;
    loop {
        let v = next_json(ws).await;
        if v["id"] == id {
            return v;
        }
    }
}

async fn start(state: std::path::PathBuf) -> String {
    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", 0, TOKEN, Arc::new(MockCmuxBackend::default()))
            .unwrap()
            .with_needs_me_state(state),
    );
    let listener = gateway.start().await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = gateway.run_with_listener(listener).await;
    });
    format!("ws://127.0.0.1:{port}")
}

async fn authed(url: &str) -> impl StreamExt<Item = Result<Message, tokio_tungstenite::tungstenite::Error>>
       + SinkExt<Message>
       + Unpin {
    let (mut ws, _) = connect_async(url).await.unwrap();
    ws.send(Message::Text(json!({"type":"auth","token":TOKEN}).to_string()))
        .await
        .unwrap();
    assert_eq!(next_json(&mut ws).await["type"], "auth_ok");
    ws
}

#[tokio::test]
async fn needs_me_get_returns_trimmed_items() {
    let dir = std::env::temp_dir().join(format!("cmux-pocket-nm-it-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("state.json");
    let now = chrono_like_now();
    std::fs::write(
        &path,
        json!({"version":1,"updatedAt":now,"runMin":60,"running":[],
          "items":[{"n":1,"category":"waiting","label":"等你回覆",
            "workspace":{"id":"W","ref":"workspace:1","title":"Coedit"},
            "surface":{"id":"S","ref":"surface:6","title":"Tiger"},
            "since":"2026-12-09T10:19:02.273Z","summary":"x","notifId":null}]})
        .to_string(),
    )
    .unwrap();
    let url = start(path).await;
    let mut ws = authed(&url).await;
    let r = call(&mut ws, "n", "needsMe.get").await["result"].clone();
    assert_eq!(r["stale"], false);
    assert_eq!(r["updatedAt"], now);
    assert_eq!(r["items"][0]["category"], "waiting");
    assert_eq!(r["items"][0]["surface"], json!({"id":"S","title":"Tiger"}));
    assert!(r["items"][0].get("n").is_none() && r.get("running").is_none());
}

#[tokio::test]
async fn garbage_file_is_stale_and_connection_survives() {
    let dir = std::env::temp_dir().join(format!("cmux-pocket-nm-bad-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("state.json");
    std::fs::write(&path, "\u{0}{garbage").unwrap();
    let url = start(path).await;
    let mut ws = authed(&url).await;
    let r = call(&mut ws, "n", "needsMe.get").await;
    assert_eq!(r["result"], json!({"updatedAt":null,"stale":true,"items":[]}));
    assert!(call(&mut ws, "d", "diagnostics.stats").await.get("result").is_some());
}

/// ISO-8601 UTC "now" without a date crate.
fn chrono_like_now() -> String {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64;
    let (days, rem) = (secs.div_euclid(86_400), secs.rem_euclid(86_400));
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z",
        rem / 3600,
        rem % 3600 / 60,
        rem % 60
    )
}
