use futures_util::SinkExt;
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use tokio::sync::{mpsc, oneshot, Notify};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
use tokio_tungstenite::tungstenite::protocol::CloseFrame;
use tokio_tungstenite::tungstenite::Message;
use tracing::{error, warn};

use crate::chat::ChatWatch;
use crate::error::GatewayError;
use crate::stats::GatewayStats;

/// JSON at least this long is sent zlib-compressed (Binary) once negotiated.
pub const COMPRESS_MIN_BYTES: usize = 1024;

/// Long enough for a 1 MiB update chunk on a slow mobile link.
const SEND_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);

/// Type of control message to be delivered via the FIFO control lane.
pub enum ControlItem {
    Json(Value),
    Close { code: u16, reason: String },
}

/// Structure representing a control message to be delivered via the FIFO control lane.
pub struct ControlMessage {
    pub item: ControlItem,
    pub ack_sender: Option<oneshot::Sender<Result<(), GatewayError>>>,
}

/// Structure representing a coalesced latest-wins render frame slot.
#[derive(Debug, Clone)]
pub struct RenderSlot {
    pub surface_id: String,
    pub focus_generation: u64,
    pub frame: Value,
}

/// Thread-safe interior session state.
#[derive(Debug, Default)]
pub struct SessionState {
    pub active_surface_id: Option<String>,
    pub focus_generation: u64,
    pub subscribed_topics: HashSet<String>,
    pub latest_render_frame: Option<RenderSlot>,
    /// The chat transcript this connection follows, tagged with a generation
    /// so a poll that started before a newer `chat.history` is discarded.
    pub chat_watch: Option<(u64, ChatWatch)>,
    pub chat_watch_generation: u64,
    /// Phone app is in the background (`mobile.client.visibility`); default visible.
    pub hidden: bool,
    /// Phone shows the chat tab instead of the terminal.
    pub chat_view: bool,
    /// Content signature of the last render frame queued for this session.
    pub last_render_sig: Option<u64>,
}

/// Manages one connected client session with dual-lane WebSocket scheduling:
/// 1. FIFO control lane for RPC responses, errors, mutations, explicit replays, and close frames.
/// 2. Bounded latest-wins slot for periodic render grid frames.
#[derive(Clone)]
pub struct ClientSession {
    pub session_id: String,
    pub authenticated: Arc<AtomicBool>,
    pub closed: Arc<AtomicBool>,
    state: Arc<Mutex<SessionState>>,
    control_tx: mpsc::UnboundedSender<ControlMessage>,
    notify: Arc<Notify>,
    stats: Arc<GatewayStats>,
    compress: Arc<AtomicBool>,
    /// Request id -> method, so the writer can label RPC responses.
    pending: Arc<Mutex<HashMap<String, String>>>,
}

impl ClientSession {
    /// Creates a new `ClientSession` and returns both the handle and receiver for the writer loop.
    pub fn new(session_id: String) -> (Self, mpsc::UnboundedReceiver<ControlMessage>) {
        Self::with_stats(session_id, GatewayStats::new())
    }

    pub fn with_stats(
        session_id: String,
        stats: Arc<GatewayStats>,
    ) -> (Self, mpsc::UnboundedReceiver<ControlMessage>) {
        let (control_tx, control_rx) = mpsc::unbounded_channel();
        let notify = Arc::new(Notify::new());
        let session = Self {
            session_id,
            authenticated: Arc::new(AtomicBool::new(false)),
            closed: Arc::new(AtomicBool::new(false)),
            state: Arc::new(Mutex::new(SessionState::default())),
            control_tx,
            notify,
            stats,
            compress: Arc::new(AtomicBool::new(false)),
            pending: Arc::new(Mutex::new(HashMap::new())),
        };
        (session, control_rx)
    }

    /// Checks if the session is authenticated.
    pub fn is_authenticated(&self) -> bool {
        self.authenticated.load(Ordering::SeqCst)
    }

    /// Sets the authentication status of the session.
    pub fn set_authenticated(&self, auth: bool) {
        self.authenticated.store(auth, Ordering::SeqCst);
    }

    /// Checks if the session is closed.
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::SeqCst)
    }

    /// Retrieves the current active surface ID.
    pub fn active_surface_id(&self) -> Option<String> {
        let guard = self.state.lock();
        guard.active_surface_id.clone()
    }

    /// Retrieves the current focus generation counter.
    pub fn focus_generation(&self) -> u64 {
        let guard = self.state.lock();
        guard.focus_generation
    }

    /// Sets the active surface ID. If the active surface changes, increments the focus generation
    /// and clears any pending render frame from previous focus.
    pub fn set_active_surface(&self, surface_id: Option<String>) {
        let mut guard = self.state.lock();
        if guard.active_surface_id != surface_id {
            guard.active_surface_id = surface_id;
            guard.focus_generation = guard.focus_generation.wrapping_add(1);
            guard.latest_render_frame = None;
            guard.last_render_sig = None;
        }
    }

    pub fn stats(&self) -> &Arc<GatewayStats> {
        &self.stats
    }

    /// Turns on zlib compression of large outbound frames (after `auth.compression`).
    pub fn enable_compression(&self) {
        self.compress.store(true, Ordering::SeqCst);
    }

    /// Remembers which method a request id belongs to (labels its response in stats).
    pub fn note_request(&self, id: &Value, method: &str) {
        if id.is_null() {
            return;
        }
        let mut p = self.pending.lock();
        if p.len() > 1024 {
            p.clear();
        }
        p.insert(id.to_string(), method.to_string());
    }

    /// False while the app is backgrounded.
    pub fn is_visible(&self) -> bool {
        !self.state.lock().hidden
    }

    /// True when render frames should be fetched and pushed for this session.
    pub fn wants_render(&self) -> bool {
        let g = self.state.lock();
        !g.hidden && !g.chat_view
    }

    /// Stores visibility; returns true when the phone just came back to the terminal
    /// (needs a fresh frame, and a tree sync if it became visible).
    pub fn set_visibility(&self, visible: bool, chat_view: bool) -> bool {
        let mut g = self.state.lock();
        let was_active = !g.hidden && !g.chat_view;
        let was_visible = !g.hidden;
        g.hidden = !visible;
        g.chat_view = chat_view;
        (visible && !was_visible) || (visible && !chat_view && !was_active)
    }

    /// Forgets the last pushed frame signature so the next frame is always sent.
    pub fn reset_render_sig(&self) {
        self.state.lock().last_render_sig = None;
    }

    /// Sends a `terminal.render_grid` frame directly (bypassing the poller) and forgets the
    /// last polled signature, so the poller re-sends even if the screen returns to its last frame.
    pub async fn send_render_grid_direct(&self, data: Value) -> Result<(), GatewayError> {
        let r = self
            .send_json(serde_json::json!({"event": "terminal.render_grid", "data": data}))
            .await;
        self.reset_render_sig();
        r
    }

    /// Like `enqueue_render_frame`, but skips a frame whose content signature equals the last one queued.
    pub fn enqueue_render_frame_if_changed(
        &self,
        surface_id: &str,
        focus_gen: u64,
        frame: Value,
        sig: u64,
    ) -> bool {
        {
            let g = self.state.lock();
            if g.last_render_sig == Some(sig)
                && g.active_surface_id.as_deref() == Some(surface_id)
                && g.focus_generation == focus_gen
            {
                return true;
            }
        }
        let ok = self.enqueue_render_frame(surface_id, focus_gen, frame);
        if ok {
            let mut g = self.state.lock();
            if g.focus_generation == focus_gen {
                g.last_render_sig = Some(sig);
            }
        }
        ok
    }

    /// Starts following a chat transcript, replacing any previous watch.
    pub fn set_chat_watch(&self, watch: ChatWatch) {
        let mut guard = self.state.lock();
        guard.chat_watch_generation = guard.chat_watch_generation.wrapping_add(1);
        guard.chat_watch = Some((guard.chat_watch_generation, watch));
    }

    /// Stops following any chat transcript (the phone left the chat view).
    pub fn clear_chat_watch(&self) {
        let mut guard = self.state.lock();
        guard.chat_watch_generation = guard.chat_watch_generation.wrapping_add(1);
        guard.chat_watch = None;
    }

    /// The current chat watch and its generation.
    pub fn chat_watch(&self) -> Option<(u64, ChatWatch)> {
        self.state.lock().chat_watch.clone()
    }

    /// Stores new watch state only if the watch was not replaced since `generation`.
    pub fn update_chat_watch(&self, generation: u64, watch: ChatWatch) -> bool {
        let mut guard = self.state.lock();
        match guard.chat_watch.as_mut() {
            Some((g, w)) if *g == generation => {
                *w = watch;
                true
            }
            _ => false,
        }
    }

    /// Adds topics to the client's subscription set.
    pub fn subscribe_topics(&self, topics: &[String]) {
        let mut guard = self.state.lock();
        for t in topics {
            guard.subscribed_topics.insert(t.clone());
        }
    }

    /// Checks if a client is subscribed to a specific topic.
    pub fn is_subscribed_to(&self, topic: &str) -> bool {
        let guard = self.state.lock();
        guard.subscribed_topics.contains(topic)
    }

    /// Retrieves a copy of all currently subscribed topics.
    pub fn subscribed_topics(&self) -> HashSet<String> {
        let guard = self.state.lock();
        guard.subscribed_topics.clone()
    }

    /// Enqueues a JSON message to the FIFO control queue.
    /// If `wait` is true, awaits actual transmission over the WebSocket wire.
    pub async fn enqueue_control(&self, payload: Value, wait: bool) -> Result<(), GatewayError> {
        if self.is_closed() {
            return Err(GatewayError::SessionClosed);
        }

        let (ack_sender, ack_receiver) = if wait {
            let (tx, rx) = oneshot::channel();
            (Some(tx), Some(rx))
        } else {
            (None, None)
        };

        self.control_tx
            .send(ControlMessage {
                item: ControlItem::Json(payload),
                ack_sender,
            })
            .map_err(|_| GatewayError::SessionClosed)?;

        self.notify.notify_one();

        if let Some(rx) = ack_receiver {
            match rx.await {
                Ok(res) => res,
                Err(_) => Err(GatewayError::SessionClosed),
            }
        } else {
            Ok(())
        }
    }

    /// Convenience wrapper for sending JSON messages with transmission guarantee.
    pub async fn send_json(&self, payload: Value) -> Result<(), GatewayError> {
        self.enqueue_control(payload, true).await
    }

    /// Enqueues a WebSocket close frame to the FIFO control queue and awaits its delivery.
    pub async fn send_close(
        &self,
        code: u16,
        reason: impl Into<String>,
    ) -> Result<(), GatewayError> {
        if self.is_closed() {
            return Ok(());
        }

        let (tx, rx) = oneshot::channel();
        let msg = ControlMessage {
            item: ControlItem::Close {
                code,
                reason: reason.into(),
            },
            ack_sender: Some(tx),
        };

        self.control_tx
            .send(msg)
            .map_err(|_| GatewayError::SessionClosed)?;

        self.notify.notify_one();
        let _ = rx.await;
        Ok(())
    }

    /// Enqueues or coalesces a render frame.
    /// Full frames coalesce in the bounded latest-wins slot.
    /// Non-full/delta frames return `false` indicating priority refresh recovery is required.
    pub fn enqueue_render_frame(&self, surface_id: &str, focus_gen: u64, frame: Value) -> bool {
        if self.is_closed() {
            return true;
        }

        let mut guard = self.state.lock();
        // Discard frame if active surface or focus generation does not match
        if guard.active_surface_id.as_deref() != Some(surface_id)
            || guard.focus_generation != focus_gen
        {
            return true;
        }

        let is_full = frame.get("full").and_then(|v| v.as_bool()).unwrap_or(true);

        if !is_full {
            // Delta frame cannot be safely buffered in unbounded queue; caller should trigger recovery
            return false;
        }

        guard.latest_render_frame = Some(RenderSlot {
            surface_id: surface_id.to_string(),
            focus_generation: focus_gen,
            frame,
        });

        drop(guard);
        self.notify.notify_one();
        true
    }

    /// Returns the currently pending latest render frame, if any.
    pub fn get_latest_render_frame(&self) -> Option<RenderSlot> {
        let guard = self.state.lock();
        guard.latest_render_frame.clone()
    }

    /// Closes the session and unblocks any waiting callers.
    pub fn close(&self) {
        if !self.closed.swap(true, Ordering::SeqCst) {
            let mut guard = self.state.lock();
            guard.latest_render_frame = None;
            drop(guard);
            self.notify.notify_waiters();
        }
    }

    /// Stats label for an outbound JSON message.
    fn stat_kind(&self, val: &Value) -> String {
        if let Some(ev) = val.get("event").and_then(|v| v.as_str()) {
            return format!("event:{ev}");
        }
        if matches!(
            val.get("type").and_then(|v| v.as_str()),
            Some("auth_ok" | "auth_error")
        ) {
            return "auth".to_string();
        }
        if let Some(id) = val.get("id") {
            return match self.pending.lock().remove(&id.to_string()) {
                Some(m) => format!("rpc:{m}"),
                None => "rpc".to_string(),
            };
        }
        "other".to_string()
    }

    /// Runs the writer loop on the split WebSocket sink until session close.
    pub async fn run_writer<S>(
        self,
        mut sink: S,
        mut control_rx: mpsc::UnboundedReceiver<ControlMessage>,
    ) where
        S: futures_util::Sink<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
    {
        while !self.is_closed() {
            // Check if there are messages to send
            let mut has_control = false;
            let mut render_to_send: Option<RenderSlot> = None;

            {
                let mut guard = self.state.lock();
                // Check render slot
                if let Some(slot) = guard.latest_render_frame.take() {
                    if guard.active_surface_id.as_deref() == Some(&slot.surface_id)
                        && guard.focus_generation == slot.focus_generation
                    {
                        render_to_send = Some(slot);
                    }
                }
            }

            // 1. Drain control queue
            while let Ok(msg) = control_rx.try_recv() {
                has_control = true;
                match msg.item {
                    ControlItem::Json(val) => {
                        let raw = match serde_json::to_string(&val) {
                            Ok(s) => s,
                            Err(e) => {
                                error!("Failed to serialize control message: {}", e);
                                if let Some(ack) = msg.ack_sender {
                                    let _ = ack.send(Err(GatewayError::Json(e)));
                                }
                                continue;
                            }
                        };

                        let kind = self.stat_kind(&val);
                        let raw_len = raw.len();
                        let (message, wire) = encode(raw, self.compress.load(Ordering::SeqCst));
                        let send_res = send_bounded(&mut sink, message).await;
                        if send_res.is_ok() {
                            self.stats.record(&kind, wire, raw_len);
                        }
                        match send_res {
                            Ok(()) => {
                                if let Some(ack) = msg.ack_sender {
                                    let _ = ack.send(Ok(()));
                                }
                            }
                            Err(e) => {
                                warn!("WebSocket send error: {}", e);
                                if let Some(ack) = msg.ack_sender {
                                    let _ = ack.send(Err(GatewayError::WebSocket(Box::new(e))));
                                }
                                self.close();
                                break;
                            }
                        }
                    }
                    ControlItem::Close { code, reason } => {
                        let close_msg = Message::Close(Some(CloseFrame {
                            code: CloseCode::from(code),
                            reason: reason.into(),
                        }));
                        let _ = send_bounded(&mut sink, close_msg).await;
                        if let Some(ack) = msg.ack_sender {
                            let _ = ack.send(Ok(()));
                        }
                        self.close();
                        break;
                    }
                }
            }

            // If we broke due to send error or close frame, exit
            if self.is_closed() {
                break;
            }

            // 2. Deliver latest render frame if valid
            if let Some(slot) = render_to_send.take() {
                let frame_msg = json!({
                    "event": "terminal.render_grid",
                    "data": slot.frame,
                });
                if let Ok(raw) = serde_json::to_string(&frame_msg) {
                    let raw_len = raw.len();
                    let (message, wire) = encode(raw, self.compress.load(Ordering::SeqCst));
                    if let Err(e) = send_bounded(&mut sink, message).await {
                        warn!("WebSocket render frame send error: {}", e);
                        self.close();
                        break;
                    }
                    self.stats
                        .record("event:terminal.render_grid", wire, raw_len);
                }
            }

            // 3. Wait for new work if nothing was processed
            if !has_control && render_to_send.is_none() && !self.is_closed() {
                self.notify.notified().await;
            }
        }

        // Drain any remaining control messages with SessionClosed error
        while let Ok(msg) = control_rx.try_recv() {
            if let Some(ack) = msg.ack_sender {
                let _ = ack.send(Err(GatewayError::SessionClosed));
            }
        }
    }
}

/// A phone that vanished without closing leaves a socket that accepts no more bytes. Broadcasts and
/// surface locks wait for the send, so it must fail instead of stalling every other connection.
async fn send_bounded<S>(
    sink: &mut S,
    message: Message,
) -> Result<(), tokio_tungstenite::tungstenite::Error>
where
    S: futures_util::Sink<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    match tokio::time::timeout(SEND_TIMEOUT, sink.send(message)).await {
        Ok(res) => res,
        Err(_) => Err(std::io::Error::from(std::io::ErrorKind::TimedOut).into()),
    }
}

/// Text frame, or (compression negotiated, JSON >= 1024 bytes) a Binary zlib frame.
/// Returns the message and its payload size on the wire.
fn encode(raw: String, compress: bool) -> (Message, usize) {
    if compress && raw.len() >= COMPRESS_MIN_BYTES {
        use flate2::{write::ZlibEncoder, Compression};
        use std::io::Write;
        let mut enc = ZlibEncoder::new(Vec::new(), Compression::fast());
        if enc.write_all(raw.as_bytes()).is_ok() {
            if let Ok(buf) = enc.finish() {
                let n = buf.len();
                return (Message::Binary(buf), n);
            }
        }
    }
    let n = raw.len();
    (Message::Text(raw), n)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test(start_paused = true)]
    async fn stalled_socket_closes_the_session() {
        let (s, rx) = ClientSession::new("t".into());
        let stalled = futures_util::sink::unfold((), |_, _: Message| {
            std::future::pending::<Result<(), tokio_tungstenite::tungstenite::Error>>()
        });
        let writer = tokio::spawn(s.clone().run_writer(Box::pin(stalled), rx));
        assert!(s.send_json(json!({"n": 1})).await.is_err());
        writer.await.unwrap();
        assert!(s.is_closed());
    }

    #[tokio::test]
    async fn direct_send_clears_poller_sig() {
        let (s, mut rx) = ClientSession::new("t".into());
        s.set_active_surface(Some("s1".into()));
        let g = s.focus_generation();
        let a = json!({"full": true, "n": 1});
        assert!(s.enqueue_render_frame_if_changed("s1", g, a.clone(), 1));
        // direct send B (drain control queue so send completes)
        let h = tokio::spawn(async move { while let Some(m) = rx.recv().await {
                if let Some(a) = m.ack_sender {
                    let _ = a.send(Ok(()));
                }
            }
        });
        s.send_render_grid_direct(json!({"n": 2})).await.unwrap();
        // screen returns to A: poller must queue it again
        assert!(s.enqueue_render_frame_if_changed("s1", g, a, 1));
        assert!(s.state.lock().latest_render_frame.is_some());
        h.abort();
    }
}
