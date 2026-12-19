//! Dev-only harness for the web client: the real gateway over a mock cmux backend.
//! Run: cargo run -p cmux-pocket-gateway --example web_mock   (never talks to the real cmux)

use cmux_pocket_cmux::{CmuxBackend, MockCmuxBackend};
use cmux_pocket_gateway::CmuxGateway;
use cmux_pocket_protocol::{display_cell_width, RenderGridFrame};
use serde_json::{json, Value};
use std::sync::Arc;
use std::time::Duration;

fn spans(rows: &[(usize, usize, &str)]) -> Vec<Value> {
    rows.iter()
        .map(|(row, style, text)| {
            json!({"row": row, "column": 0, "style_id": style, "text": text, "cell_width": display_cell_width(text)})
        })
        .collect()
}

fn rich_frame() -> RenderGridFrame {
    let styles = json!([
        {"id":0,"foreground":"#D4D4D4","background":"#1E1E1E"},
        {"id":1,"foreground":"#CD3131","background":"#1E1E1E"},
        {"id":2,"foreground":"#0DBC79","background":"#1E1E1E"},
        {"id":3,"foreground":"#FF8800","background":"#003366"},
        {"id":4,"foreground":"#D4D4D4","background":"#1E1E1E","bold":true},
        {"id":5,"foreground":"#D4D4D4","background":"#1E1E1E","italic":true},
        {"id":6,"foreground":"#D4D4D4","background":"#1E1E1E","underline":true},
        {"id":7,"foreground":"#D4D4D4","background":"#1E1E1E","inverse":true}
    ]);
    let rows = spans(&[
        (0, 4, "cmux web mock: styles"),
        (1, 1, "red 16-color"),
        (2, 2, "green 16-color"),
        (3, 3, "truecolor #FF8800 on #003366"),
        (4, 4, "bold"),
        (5, 5, "italic"),
        (6, 6, "underline"),
        (7, 7, "inverse"),
        (9, 0, "繁體中文測試：你好，世界 😀 end"),
        (11, 0, "scroll up with the wheel: 250 lines of history"),
        (13, 2, "❯ "),
    ]);
    // Scrollback rows are indexed oldest-first.
    let scrollback: Vec<Value> = (0..250)
        .map(|i| {
            let t = format!("history line {:03}", i + 1);
            json!({"row": i, "column": 0, "style_id": 0, "text": t, "cell_width": t.len()})
        })
        .collect();
    serde_json::from_value(json!({
        "format": "cmux.render-grid.v1", "surface_id": "surf-main-1", "state_seq": 1,
        "render_epoch": "web-mock-rich", "render_revision": 1,
        "columns": 80, "rows": 24, "full": true,
        "cursor": {"row": 13, "column": 2, "visible": true, "style": "block", "blinking": false},
        "styles": styles, "row_spans": rows, "active_screen": "primary",
        "terminal_background": "#1E1E1E", "terminal_foreground": "#D4D4D4",
        "history_rows": 250, "row_space_revision": 1,
        "scrollback_rows": 250, "scrollback_spans": scrollback
    }))
    .expect("rich frame")
}

fn alternate_frame() -> RenderGridFrame {
    serde_json::from_value(json!({
        "format": "cmux.render-grid.v1", "surface_id": "surf-main-3", "state_seq": 1,
        "render_epoch": "web-mock-alt", "render_revision": 1,
        "columns": 80, "rows": 24, "full": true,
        "cursor": {"row": 0, "column": 0, "visible": false, "style": "block", "blinking": false},
        "styles": [{"id":0,"foreground":"#D4D4D4","background":"#1E1E1E"},{"id":1,"foreground":"#1E1E1E","background":"#D4D4D4"}],
        "row_spans": spans(&[(0, 1, " alternate screen (vim-like): wheel is sent to the host "), (2, 0, "no local scrollback here")]),
        "active_screen": "alternate", "history_rows": 0, "row_space_revision": 1
    }))
    .expect("alternate frame")
}

#[tokio::main]
async fn main() {
    let port: u16 = std::env::var("WEB_MOCK_PORT").ok().and_then(|p| p.parse().ok()).unwrap_or(18190);
    let token = std::env::var("WEB_MOCK_TOKEN").unwrap_or_else(|_| "mock-token".into());
    let tmp = std::env::temp_dir().join(format!("cmux-web-mock-{}", std::process::id()));
    std::fs::create_dir_all(&tmp).expect("temp dir");
    let missing = tmp.join("no-such-command");

    let backend = Arc::new(MockCmuxBackend::new());
    backend.set_frame_override("surf-main-1", Some(rich_frame()));
    backend.set_frame_override("surf-main-3", Some(alternate_frame()));

    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", port, &token, backend.clone())
            .expect("gateway")
            .with_uploads_root(tmp.join("uploads"))
            .with_updates_dir(tmp.join("updates"))
            .with_needs_me_state(tmp.join("needs-me.json"))
            .with_needs_me_command(missing.clone())
            .with_quota_command(missing.clone())
            .with_codex_quota_command(missing),
    );
    let listener = gateway.start().await.expect("bind");

    let live = backend.clone();
    tokio::spawn(async move {
        let mut n = 0u64;
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            n += 1;
            let _ = live
                .send_input("surf-android-2", &format!("I/ActivityManager: tick {n}\r"))
                .await;
        }
    });

    println!("web mock: http://127.0.0.1:{port}/  token: {token}  (Ctrl+C to stop)");
    tokio::select! {
        _ = gateway.clone().run_with_listener(listener) => {}
        _ = tokio::signal::ctrl_c() => {}
    }
    gateway.stop().await;
    let _ = std::fs::remove_dir_all(&tmp);
}
