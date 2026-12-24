//! Serves the embedded web client on the gateway listener. WebSocket upgrades are left untouched.

use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::time::{sleep, Instant};
use tracing::debug;

const HTML: &str = "text/html; charset=utf-8";
const CSS: &str = "text/css; charset=utf-8";
const JS: &str = "text/javascript; charset=utf-8";

/// path -> (content type, bytes). Exact match only and nothing read at runtime, so no traversal.
/// Later phases add files: one line each.
static FILES: &[(&str, &str, &[u8])] = &[
    ("/", HTML, include_bytes!("../../../web/index.html")),
    ("/web/index.html", HTML, include_bytes!("../../../web/index.html")),
    ("/web/style.css", CSS, include_bytes!("../../../web/style.css")),
    ("/web/app.js", JS, include_bytes!("../../../web/app.js")),
    ("/web/term.js", JS, include_bytes!("../../../web/term.js")),
    ("/web/input.js", JS, include_bytes!("../../../web/input.js")),
    ("/web/chat.js", JS, include_bytes!("../../../web/chat.js")),
    ("/web/markdown.js", JS, include_bytes!("../../../web/markdown.js")),
    ("/web/chatlogic.js", JS, include_bytes!("../../../web/chatlogic.js")),
    ("/web/dialog.js", JS, include_bytes!("../../../web/dialog.js")),
    ("/web/icons.js", JS, include_bytes!("../../../web/icons.js")),
    ("/web/usage.js", JS, include_bytes!("../../../web/usage.js")),
    ("/web/needsme.js", JS, include_bytes!("../../../web/needsme.js")),
    ("/web/settings.js", JS, include_bytes!("../../../web/settings.js")),
    ("/web/preview.js", JS, include_bytes!("../../../web/preview.js")),
    ("/web/files.js", JS, include_bytes!("../../../web/files.js")),
    ("/web/macclip.js", JS, include_bytes!("../../../web/macclip.js")),
    ("/web/artifacts.js", JS, include_bytes!("../../../web/artifacts.js")),
];

const HEAD_MAX: usize = 8 * 1024;
const HEAD_TIMEOUT: Duration = Duration::from_secs(5);

const COMMON_HEADERS: &str = "Cache-Control: no-cache\r\n\
X-Content-Type-Options: nosniff\r\n\
Referrer-Policy: no-referrer\r\n\
X-Frame-Options: DENY\r\n\
Content-Security-Policy: default-src 'self'; connect-src 'self'; img-src 'self' data: blob:; media-src blob:; style-src 'self'; script-src 'self'; frame-ancestors 'none'\r\n\
Connection: close\r\n";

/// Peeks the request head. Returns true when it was a plain HTTP request and has been answered
/// (the caller drops the stream); false leaves the stream unconsumed for the WebSocket handshake.
pub async fn serve_if_http(stream: &mut TcpStream) -> bool {
    let mut buf = [0u8; HEAD_MAX];
    let deadline = Instant::now() + HEAD_TIMEOUT;
    let head_len = loop {
        let Ok(Ok(n)) = tokio::time::timeout_at(deadline, stream.peek(&mut buf)).await else {
            return false;
        };
        if n == 0 {
            return false;
        }
        if let Some(pos) = buf[..n].windows(4).position(|w| w == b"\r\n\r\n") {
            break pos + 4;
        }
        if n == HEAD_MAX || Instant::now() >= deadline {
            return false;
        }
        sleep(Duration::from_millis(10)).await;
    };
    let Ok(head) = std::str::from_utf8(&buf[..head_len]) else {
        return false;
    };
    let mut lines = head.split("\r\n");
    let mut parts = lines.next().unwrap_or("").split(' ');
    let (Some(method), Some(target), Some(version), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
    else {
        return false;
    };
    if !version.starts_with("HTTP/1.") || method.is_empty() {
        return false;
    }
    let upgrades = lines.any(|l| {
        l.split_once(':').is_some_and(|(k, v)| {
            k.trim().eq_ignore_ascii_case("upgrade") && v.to_ascii_lowercase().contains("websocket")
        })
    });
    if upgrades {
        return false;
    }

    let (method, path) = (method.to_string(), target.split('?').next().unwrap_or("").to_string());
    let mut sink = vec![0u8; head_len];
    if stream.read_exact(&mut sink).await.is_err() {
        return true;
    }
    debug!("HTTP {} {}", method, path);

    let head_only = method == "HEAD";
    let (status, extra, body): (&str, String, &[u8]) = if method != "GET" && !head_only {
        ("405 Method Not Allowed", "Content-Type: text/plain; charset=utf-8\r\nAllow: GET, HEAD\r\n".into(), b"method not allowed")
    } else if let Some((_, ctype, bytes)) = FILES.iter().find(|(p, _, _)| *p == path) {
        ("200 OK", format!("Content-Type: {ctype}\r\n"), bytes)
    } else {
        ("404 Not Found", "Content-Type: text/plain; charset=utf-8\r\n".into(), b"not found")
    };
    let header = format!(
        "HTTP/1.1 {status}\r\n{extra}Content-Length: {}\r\n{COMMON_HEADERS}\r\n",
        body.len()
    );
    let _ = stream.write_all(header.as_bytes()).await;
    if !head_only {
        let _ = stream.write_all(body).await;
    }
    let _ = stream.shutdown().await;
    true
}
