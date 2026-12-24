use async_trait::async_trait;
use cmux_pocket_cmux::CmuxBackend;
use cmux_pocket_macos::loopback::validate_loopback_host;
use cmux_pocket_protocol::auth::{
    default_capabilities, AuthOk, CAP_TERMINAL_VIEWPORT, PROTOCOL_SERVER_VERSION,
};
use futures_util::StreamExt;
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::{HashSet, VecDeque};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Notify;
use tokio::task::JoinHandle;
use tokio::time::{sleep, timeout};
use tokio_tungstenite::tungstenite::Message;
use tracing::{debug, info, warn};

use crate::agent::AgentEventSupervisor;
use crate::artifacts::ArtifactStore;
use crate::chat::ChatPoller;
use crate::auth::{build_auth_error_invalid_token, build_auth_error_unauthenticated, verify_token};
use crate::dispatch::usage::UsageState;
use crate::dispatch::clipboard::ClipboardCommands;
use crate::dispatch::{dispatch_rpc, DispatchContext, GatewayCallbacks};
use crate::error::GatewayError;
use crate::health::HealthTracker;
use crate::host::{SharedHostController, UnsupportedHostController};
use crate::identity::SurfaceIdentityMap;
use crate::poller::{ScreenPoller, TreePoller};
use crate::session::ClientSession;
use crate::stats::GatewayStats;
use crate::surface_locks::SurfaceLockManager;
use crate::viewport::ViewportLeaseManager;

/// Interval between readiness probes after a remote wake request.
const WAKE_PROBE_INTERVAL: Duration = Duration::from_millis(500);
/// How long a wake request waits for the cmux socket to become usable.
const WAKE_PROBE_TIMEOUT: Duration = Duration::from_secs(15);

/// Core Cmux Gateway server instance managing WebSocket listener, sessions, and background pollers.
pub struct CmuxGateway {
    pub host: String,
    pub port: u16,
    pub auth_token: String,
    pub backend: Arc<dyn CmuxBackend>,
    pub health: HealthTracker,
    pub surface_locks: SurfaceLockManager,
    host_controller: SharedHostController,
    wake_watch_active: Arc<AtomicBool>,
    pub viewport_leases: ViewportLeaseManager,
    clients: Arc<Mutex<Vec<ClientSession>>>,
    surface_identity: SurfaceIdentityMap,
    uploads_root: PathBuf,
    clipboard: ClipboardCommands,
    updates_dir: PathBuf,
    usage: Arc<UsageState>,
    needs_me_state: PathBuf,
    artifacts: Arc<ArtifactStore>,
    needs_me_seen: Arc<crate::dispatch::needs_me::SeenMarker>,
    priority_surfaces: Arc<Mutex<HashSet<String>>>,
    refresh_trigger: Arc<Notify>,
    shutdown_notify: Arc<Notify>,
    tasks: Arc<Mutex<Vec<JoinHandle<()>>>>,
    stats: Arc<GatewayStats>,
}

#[async_trait]
impl GatewayCallbacks for CmuxGateway {
    async fn broadcast(&self, event: &str, data: Value) {
        self.broadcast_event(event, data).await;
    }

    fn request_priority_refresh(&self, surface_id: String) {
        self.request_priority_refresh(surface_id);
    }

    fn request_wake_watch(&self) {
        self.spawn_wake_watch();
    }
}

/// Frames read ahead per connection while one request runs.
const MAX_BACKLOG: usize = 64;

/// The request id when `frame` is the phone's liveness probe (`diagnostics.stats`).
fn probe_id(frame: &Option<Result<Message, tokio_tungstenite::tungstenite::Error>>) -> Option<Value> {
    let Some(Ok(Message::Text(text))) = frame else {
        return None;
    };
    // Cheap length check first: uploads are ~1 MB of JSON and must not be parsed twice.
    if text.len() > 512 {
        return None;
    }
    let v: Value = serde_json::from_str(text).ok()?;
    (v["method"] == "diagnostics.stats").then(|| v["id"].clone())
}

/// Delivers one event frame to every authenticated client subscribed to the topic.
async fn broadcast_clients(
    clients: &Arc<Mutex<Vec<ClientSession>>>,
    event_name: &str,
    data: Value,
) {
    let client_list: Vec<ClientSession> = {
        let guard = clients.lock();
        guard.clone()
    };

    let event_msg = json!({
        "event": event_name,
        "data": data,
    });

    for client in client_list {
        // Backgrounded phones skip tree updates; they get one sync when they return.
        // needsMe.alert is deliberately not gated: background phones must receive it.
        if (event_name == "workspace.tree" || event_name == "needsMe.changed") && !client.is_visible() {
            continue;
        }
        if client.is_authenticated() && client.is_subscribed_to(event_name) {
            let _ = client.send_json(event_msg.clone()).await;
        }
    }
}

fn default_uploads_root() -> PathBuf {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    home.join("Library/Caches/cmux-pocket/uploads")
}

fn default_updates_dir() -> PathBuf {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    home.join("Library/Application Support/cmux-pocket-chat/updates")
}

fn default_artifacts() -> Arc<ArtifactStore> {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    Arc::new(ArtifactStore::for_home(&home))
}

fn default_quota_command(name: &str) -> PathBuf {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    home.join(".local/bin").join(name)
}

fn default_needs_me_state() -> PathBuf {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    home.join(".local/state/cmux-needs-me/state.json")
}

impl CmuxGateway {
    /// Creates a new `CmuxGateway` after enforcing strict loopback-only bind host validation.
    #[allow(clippy::result_large_err)]
    pub fn new(
        host: impl Into<String>,
        port: u16,
        auth_token: impl Into<String>,
        backend: Arc<dyn CmuxBackend>,
    ) -> Result<Self, GatewayError> {
        let h = host.into();
        let token = auth_token.into();

        validate_loopback_host(&h)?;

        if token.trim().is_empty() {
            return Err(GatewayError::AuthFailed(
                "auth_token must not be empty".to_string(),
            ));
        }

        let surface_locks = SurfaceLockManager::new();
        let viewport_leases = ViewportLeaseManager::new(backend.clone(), surface_locks.clone());

        Ok(Self {
            host: h,
            port,
            auth_token: token,
            backend,
            health: HealthTracker::new(),
            surface_locks,
            host_controller: Arc::new(UnsupportedHostController),
            wake_watch_active: Arc::new(AtomicBool::new(false)),
            viewport_leases,
            clients: Arc::new(Mutex::new(Vec::new())),
            surface_identity: SurfaceIdentityMap::new(),
            uploads_root: default_uploads_root(),
            clipboard: ClipboardCommands::default(),
            updates_dir: default_updates_dir(),
            usage: Arc::new(UsageState::new(default_quota_command("claude-quota"), default_quota_command("codex-quota"))),
            needs_me_state: default_needs_me_state(),
            artifacts: default_artifacts(),
            needs_me_seen: Arc::new(crate::dispatch::needs_me::SeenMarker::new(default_quota_command("cmux-needs-me"))),
            priority_surfaces: Arc::new(Mutex::new(HashSet::new())),
            refresh_trigger: Arc::new(Notify::new()),
            shutdown_notify: Arc::new(Notify::new()),
            tasks: Arc::new(Mutex::new(Vec::new())),
            stats: GatewayStats::new(),
        })
    }

    /// Returns the configured bind address formatted as host:port.
    pub fn bind_addr(&self) -> String {
        format!("{}:{}", self.host, self.port)
    }

    /// Installs the host controller that serves `mobile.host.*` RPCs.
    pub fn with_host_controller(mut self, host_controller: SharedHostController) -> Self {
        self.host_controller = host_controller;
        self
    }

    /// Overrides where `update.*` RPCs look for `latest.json` and the APK.
    pub fn with_updates_dir(mut self, updates_dir: PathBuf) -> Self {
        self.updates_dir = updates_dir;
        self
    }

    /// Overrides the transcript trees behind `artifacts.*` (the first is the main account's) and
    /// where the index and pins are kept.
    pub fn with_artifact_dirs(mut self, roots: Vec<PathBuf>, support_dir: PathBuf) -> Self {
        self.artifacts = Arc::new(ArtifactStore::new(roots, support_dir));
        self
    }

    /// Overrides the collector's `state.json` behind `needsMe.get`.
    pub fn with_needs_me_state(mut self, path: PathBuf) -> Self {
        self.needs_me_state = path;
        self
    }

    /// Overrides the `cmux-needs-me` executable run as `seen --surface <UUID>` when a chat is viewed.
    pub fn with_needs_me_command(mut self, command: PathBuf) -> Self {
        self.needs_me_seen = Arc::new(crate::dispatch::needs_me::SeenMarker::new(command));
        self
    }

    /// Overrides the `claude-quota` executable behind `usage.accounts`.
    pub fn with_quota_command(mut self, command: PathBuf) -> Self {
        self.usage = Arc::new(UsageState::new(command, self.usage.codex_command.clone()));
        self
    }

    /// Overrides the `codex-quota` executable behind `usage.accounts`.
    pub fn with_codex_quota_command(mut self, command: PathBuf) -> Self {
        self.usage = Arc::new(UsageState::new(self.usage.command.clone(), command));
        self
    }

    /// Overrides where `file.upload` stores attachments (tests inject a scratch dir).
    pub fn with_uploads_root(mut self, uploads_root: PathBuf) -> Self {
        self.uploads_root = uploads_root;
        self
    }

    /// Overrides the pbcopy / osascript binaries behind `host.clipboard.set` (tests and the dev mock inject fakes).
    pub fn with_clipboard_commands(mut self, clipboard: ClipboardCommands) -> Self {
        self.clipboard = clipboard;
        self
    }

    /// Polls cmux every 500ms for up to 15s after a wake request, then broadcasts the tree once.
    fn spawn_wake_watch(&self) {
        if self.wake_watch_active.swap(true, Ordering::AcqRel) {
            return;
        }

        let backend = self.backend.clone();
        let health = self.health.clone();
        let clients = self.clients.clone();
        let active = self.wake_watch_active.clone();
        // Bounded (15s) and self-terminating; not tracked so repeated wakes cannot
        // accumulate completed handles for the lifetime of the Gateway.
        drop(tokio::spawn(async move {
            let deadline = Instant::now() + WAKE_PROBE_TIMEOUT;
            let ready = loop {
                if backend.ping().await.is_ok() {
                    break true;
                }
                if Instant::now() >= deadline {
                    break false;
                }
                sleep(WAKE_PROBE_INTERVAL).await;
            };

            if ready {
                health.mark_healthy();
                if let Ok(workspaces) = backend.list_workspaces().await {
                    broadcast_clients(
                        &clients,
                        "workspace.tree",
                        json!({ "action": "sync", "workspaces": workspaces }),
                    )
                    .await;
                }
            }

            active.store(false, Ordering::Release);
        }));
    }

    /// Triggers an immediate priority refresh for a specific surface.
    pub fn request_priority_refresh(&self, surface_id: String) {
        if !surface_id.is_empty() {
            let mut guard = self.priority_surfaces.lock();
            guard.insert(surface_id);
            drop(guard);
            self.refresh_trigger.notify_one();
        }
    }

    /// Broadcasts an event to all connected and authenticated clients subscribed to `event_name`.
    pub async fn broadcast_event(&self, event_name: &str, data: Value) {
        broadcast_clients(&self.clients, event_name, data).await;
    }

    /// Fetches a surface snapshot while holding the per-surface lock.
    pub async fn get_surface_snapshot(
        &self,
        surface_id: &str,
        max_scrollback_rows: usize,
    ) -> Result<Value, GatewayError> {
        let lock = self.surface_locks.get_surface_mutex(surface_id);
        let _guard = lock.lock().await;
        let snapshot = self
            .backend
            .get_snapshot(surface_id, max_scrollback_rows)
            .await?;
        self.health.mark_healthy();
        Ok(serde_json::to_value(snapshot)?)
    }

    /// Handles a terminal scroll operation under the per-surface lock.
    pub async fn handle_surface_scroll(
        &self,
        surface_id: &str,
        delta_lines: f64,
        col: usize,
        row: usize,
    ) -> Result<Value, GatewayError> {
        let lock = self.surface_locks.get_surface_mutex(surface_id);
        let _guard = lock.lock().await;
        let frame = self
            .backend
            .handle_scroll(surface_id, delta_lines, col, row)
            .await?;
        self.health.mark_healthy();
        Ok(serde_json::to_value(frame)?)
    }

    /// Handles a single incoming TCP connection.
    pub async fn handle_connection(self: Arc<Self>, mut stream: TcpStream, peer_addr: SocketAddr) {
        if crate::web::serve_if_http(&mut stream).await {
            return;
        }
        let ws_stream = match tokio_tungstenite::accept_async(stream).await {
            Ok(ws) => ws,
            Err(e) => {
                debug!("WebSocket handshake failed from {}: {}", peer_addr, e);
                return;
            }
        };

        let session_id = uuid::Uuid::new_v4().to_string();
        let (session, control_rx) = ClientSession::with_stats(session_id.clone(), self.stats.clone());

        {
            let mut guard = self.clients.lock();
            guard.push(session.clone());
        }

        info!(
            "Client connected: session_id={} from {}",
            session_id, peer_addr
        );

        let (mut ws_sink, mut ws_stream) = ws_stream.split();

        // Spawn writer task
        let session_writer = session.clone();
        let mut writer_handle = tokio::spawn(async move {
            session_writer.run_writer(&mut ws_sink, control_rx).await;
        });

        // Reader loop
        let mut writer_done = false;
        // Frames that arrived while a request was running, still handled strictly in order.
        let mut backlog = VecDeque::new();
        // Without a writer no request can be answered: drop the socket so the phone reconnects.
        while !session.is_closed() {
            let next = match backlog.pop_front() {
                Some(next) => next,
                None => tokio::select! {
                    next = ws_stream.next() => next,
                    _ = &mut writer_handle => {
                        writer_done = true;
                        break;
                    }
                },
            };
            let Some(msg_res) = next else { break };
            let msg = match msg_res {
                Ok(m) => m,
                Err(e) => {
                    debug!("WebSocket read error for {}: {}", session_id, e);
                    break;
                }
            };

            let text = match msg {
                Message::Text(t) => t.to_string(),
                Message::Binary(b) => match String::from_utf8(b) {
                    Ok(s) => s,
                    Err(_) => {
                        let _ = session
                            .send_json(json!({
                                "error": "invalid_utf8",
                                "detail": "Binary frame was not valid UTF-8",
                            }))
                            .await;
                        continue;
                    }
                },
                Message::Ping(_) | Message::Pong(_) => continue,
                Message::Close(_) => break,
                Message::Frame(_) => continue,
            };

            let parsed: Value = match serde_json::from_str(&text) {
                Ok(v) => v,
                Err(e) => {
                    let _ = session
                        .send_json(json!({
                            "error": "invalid_json",
                            "detail": e.to_string(),
                        }))
                        .await;
                    continue;
                }
            };

            // 1. Unauthenticated client handshake check
            if !session.is_authenticated() {
                let msg_type = parsed.get("type").and_then(|v| v.as_str());
                let has_token = parsed.get("token").is_some();

                if msg_type == Some("auth") || has_token {
                    let token = parsed.get("token").and_then(|v| v.as_str()).unwrap_or("");
                    if verify_token(&self.auth_token, token) {
                        session.set_authenticated(true);
                        info!("Client {} authenticated successfully", session_id);
                        let mut capabilities = default_capabilities();
                        if !self.viewport_leases.supported().await {
                            capabilities.retain(|cap| cap != CAP_TERMINAL_VIEWPORT);
                        }
                        let auth_ok_payload = AuthOk::with_capabilities(
                            &session_id,
                            PROTOCOL_SERVER_VERSION,
                            capabilities,
                        );
                        let mut auth_ok_val = serde_json::to_value(&auth_ok_payload).unwrap();
                        if parsed.get("compression").and_then(|v| v.as_str()) == Some("deflate") {
                            session.enable_compression();
                            auth_ok_val["compression"] = json!("deflate");
                        }
                        let _ = session.send_json(auth_ok_val).await;
                    } else {
                        warn!(
                            "Client {} authentication rejected: invalid token",
                            session_id
                        );
                        let auth_err_payload = build_auth_error_invalid_token();
                        // auth_error must happen-before close frame 1008
                        let _ = session
                            .send_json(serde_json::to_value(&auth_err_payload).unwrap())
                            .await;
                        let _ = session.send_close(1008, "Auth failed").await;
                        session.close();
                        break;
                    }
                } else {
                    warn!(
                        "Client {} authentication rejected: missing auth frame",
                        session_id
                    );
                    let auth_err_payload = build_auth_error_unauthenticated();
                    let _ = session
                        .send_json(serde_json::to_value(&auth_err_payload).unwrap())
                        .await;
                    let _ = session.send_close(1008, "Unauthenticated").await;
                    session.close();
                    break;
                }
                continue;
            }

            // 2. Authenticated JSON-RPC dispatch
            let req_id = parsed.get("id").cloned();
            let method = match parsed.get("method").and_then(|v| v.as_str()) {
                Some(m) => m,
                None => continue,
            };
            let params = parsed.get("params").cloned().unwrap_or_else(|| json!({}));
            self.stats.record_inbound(method);
            if let Some(id) = &req_id {
                session.note_request(id, method);
            }

            let ctx = DispatchContext {
                session: &session,
                backend: &self.backend,
                health: &self.health,
                surface_locks: &self.surface_locks,
                host: &self.host_controller,
                viewport_leases: &self.viewport_leases,
                identity: &self.surface_identity,
                uploads_root: &self.uploads_root,
                clipboard: &self.clipboard,
                updates_dir: &self.updates_dir,
                usage: &self.usage,
                needs_me_state: &self.needs_me_state,
                needs_me_seen: &self.needs_me_seen,
                artifacts: &self.artifacts,
                callbacks: self.as_ref(),
            };

            let mut request = std::pin::pin!(dispatch_rpc(ctx, req_id, method, params));
            // Keep reading meanwhile: a slow cmux must not delay pongs or the phone's liveness probe.
            let result = loop {
                let ended = matches!(
                    backlog.back(),
                    Some(None | Some(Err(_)) | Some(Ok(Message::Close(_))))
                );
                tokio::select! {
                    result = &mut request => break result,
                    next = ws_stream.next(), if !ended && backlog.len() < MAX_BACKLOG => {
                        match probe_id(&next) {
                            Some(id) => {
                                let res = json!({"id": id, "result": self.stats.snapshot()});
                                let _ = session.enqueue_control(res, false).await;
                            }
                            None => backlog.push_back(next),
                        }
                    }
                }
            };
            if let Err(e) = result {
                debug!("RPC dispatch error for {}: {}", session_id, e);
            }
        }

        // Cleanup session. Release the viewport report before waiting on the
        // writer: a half-dead socket must not keep the Mac grid constrained,
        // and the release itself is bounded so cleanup cannot hang here.
        // Entries are removed from the lease maps before the first await, so
        // this call cannot strand state even if one host clear is slow.
        session.close();
        self.viewport_leases.release_session(&session_id).await;
        if !writer_done {
            let _ = timeout(Duration::from_secs(2), writer_handle).await;
        }

        let mut guard = self.clients.lock();
        guard.retain(|c| c.session_id != session_id);
        info!(
            "Client disconnected and cleaned up: session_id={}",
            session_id
        );
    }

    /// Spawns background pollers (screen poller, tree poller, and agent event supervisor).
    pub fn spawn_background_tasks(self: &Arc<Self>) {
        let self_screen = self.clone();
        let screen_handle = tokio::spawn(async move {
            ScreenPoller::run(
                self_screen.backend.clone(),
                self_screen.surface_locks.clone(),
                self_screen.health.clone(),
                self_screen.clients.clone(),
                self_screen.priority_surfaces.clone(),
                self_screen.refresh_trigger.clone(),
            )
            .await;
        });

        let self_tree = self.clone();
        let tree_handle = tokio::spawn(async move {
            TreePoller::run(
                self_tree.backend.clone(),
                self_tree.health.clone(),
                self_tree.surface_identity.clone(),
                self_tree.clients.clone(),
                move |event, data| {
                    let self_b = self_tree.clone();
                    async move {
                        self_b.broadcast_event(event, data).await;
                    }
                },
            )
            .await;
        });

        let self_agent = self.clone();
        let agent_handle = tokio::spawn(async move {
            AgentEventSupervisor::run(
                self_agent.backend.clone(),
                self_agent.surface_identity.clone(),
                move |event, data| {
                    let self_b = self_agent.clone();
                    async move {
                        self_b.broadcast_event(event, data).await;
                    }
                },
            )
            .await;
        });

        let self_chat = self.clone();
        let chat_handle = tokio::spawn(async move {
            ChatPoller::run(
                self_chat.backend.clone(),
                self_chat.surface_identity.clone(),
                self_chat.clients.clone(),
                self_chat.needs_me_seen.clone(),
            )
            .await;
        });

        let (clients, path) = (self.clients.clone(), self.needs_me_state.clone());
        let needs_me_handle = tokio::spawn(async move {
            let mut watcher = crate::dispatch::needs_me::Watcher::new(path);
            loop {
                let (w, (changed, alert)) = tokio::task::spawn_blocking(move || {
                    let out = watcher.tick(crate::dispatch::usage::now_secs());
                    (watcher, out)
                })
                .await
                .expect("needs_me watcher task");
                watcher = w;
                if let Some(data) = changed {
                    broadcast_clients(&clients, "needsMe.changed", data).await;
                }
                if let Some(data) = alert {
                    broadcast_clients(&clients, "needsMe.alert", data).await;
                }
                sleep(Duration::from_secs(5)).await;
            }
        });
        let stats_handle = tokio::spawn(self.stats.clone().run_rollover());
        let thumb_handle = tokio::spawn(crate::chat::files::run_thumb_pruner());
        let upload_sweep_handle = tokio::spawn(crate::chat::files::run_upload_sweeper(self.uploads_root.clone()));
        let prompts = crate::dispatch::surface::prompt_dir(&self.uploads_root);
        tokio::task::spawn_blocking(move || {
            crate::dispatch::surface::sweep_prompt_files(&prompts, Duration::from_secs(3600))
        });

        let mut guard = self.tasks.lock();
        guard.push(stats_handle);
        guard.push(needs_me_handle);
        guard.push(thumb_handle);
        guard.push(upload_sweep_handle);
        guard.push(chat_handle);
        guard.push(screen_handle);
        guard.push(tree_handle);
        guard.push(agent_handle);
    }

    /// Starts the gateway TCP listener and background pollers, returning the bound `TcpListener`.
    pub async fn start(self: &Arc<Self>) -> Result<TcpListener, GatewayError> {
        let addr = self.bind_addr();
        let listener = TcpListener::bind(&addr).await?;
        info!("cmux WebSocket Gateway listening on ws://{} (web client at http://{}/)", addr, addr);

        self.spawn_background_tasks();
        Ok(listener)
    }

    /// Runs the listener accept loop until a shutdown signal or cancellation.
    pub async fn run_with_listener(
        self: Arc<Self>,
        listener: TcpListener,
    ) -> Result<(), GatewayError> {
        loop {
            tokio::select! {
                _ = self.shutdown_notify.notified() => {
                    info!("Gateway received shutdown notification");
                    break;
                }
                accept_res = listener.accept() => {
                    match accept_res {
                        Ok((stream, peer_addr)) => {
                            let self_conn = self.clone();
                            tokio::spawn(async move {
                                self_conn.handle_connection(stream, peer_addr).await;
                            });
                        }
                        Err(e) => {
                            warn!("Accept error: {}", e);
                        }
                    }
                }
            }
        }

        self.stop().await;
        Ok(())
    }

    /// Stops all background tasks and active client sessions gracefully.
    pub async fn stop(&self) {
        self.shutdown_notify.notify_waiters();

        // Abort background tasks
        {
            let mut tasks = self.tasks.lock();
            for handle in tasks.drain(..) {
                handle.abort();
            }
        }

        // Close all client sessions
        let clients = {
            let mut guard = self.clients.lock();
            let c = guard.clone();
            guard.clear();
            c
        };

        for client in clients {
            client.close();
        }

        self.viewport_leases.shutdown().await;

        info!("Gateway stopped");
    }
}
