//! Outbound / inbound traffic counters, served by `diagnostics.stats`.

use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::{Duration, Instant};

#[derive(Debug, Default, Clone, Copy)]
struct Counter {
    msgs: u64,
    bytes: u64,
    raw_bytes: u64,
}

type Window = BTreeMap<String, Counter>;

#[derive(Default)]
struct Inner {
    totals: Window,
    current: Window,
    last: Window,
}

pub struct GatewayStats {
    started: Instant,
    inner: Mutex<Inner>,
}

fn window_json(w: &Window) -> Value {
    let map: serde_json::Map<String, Value> = w
        .iter()
        .map(|(k, c)| {
            (
                k.clone(),
                json!({"msgs": c.msgs, "bytes": c.bytes, "raw_bytes": c.raw_bytes}),
            )
        })
        .collect();
    Value::Object(map)
}

fn summary(w: &Window) -> String {
    w.iter()
        .map(|(k, c)| format!("{k}={}msgs/{}B({}B raw)", c.msgs, c.bytes, c.raw_bytes))
        .collect::<Vec<_>>()
        .join(", ")
}

impl GatewayStats {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            started: Instant::now(),
            inner: Mutex::new(Inner::default()),
        })
    }

    /// Counts one message of `kind` (`wire` = bytes after compression, `raw` = JSON length).
    pub fn record(&self, kind: &str, wire: usize, raw: usize) {
        let mut g = self.inner.lock();
        let inner = &mut *g;
        for w in [&mut inner.totals, &mut inner.current] {
            let c = w.entry(kind.to_string()).or_default();
            c.msgs += 1;
            c.bytes += wire as u64;
            c.raw_bytes += raw as u64;
        }
    }

    pub fn record_inbound(&self, method: &str) {
        self.record(&format!("in:{method}"), 0, 0);
    }

    /// Logs the finished minute (if any traffic) and starts a new one.
    pub fn roll_minute(&self) {
        let mut g = self.inner.lock();
        if !g.current.is_empty() {
            tracing::debug!("traffic last minute: {}", summary(&g.current));
        }
        g.last = std::mem::take(&mut g.current);
    }

    pub fn snapshot(&self) -> Value {
        let g = self.inner.lock();
        json!({
            "uptime_s": self.started.elapsed().as_secs(),
            "totals": window_json(&g.totals),
            "last_minute": window_json(&g.last),
            "current_minute": window_json(&g.current),
        })
    }

    /// Background task: roll the window every 60s.
    pub async fn run_rollover(self: Arc<Self>) {
        loop {
            tokio::time::sleep(Duration::from_secs(60)).await;
            self.roll_minute();
        }
    }
}
