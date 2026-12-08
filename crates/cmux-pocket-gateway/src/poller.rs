use cmux_pocket_cmux::CmuxBackend;
use cmux_pocket_protocol::workspace::workspace_tree_signature;
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::sync::Arc;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::time::{Duration, Instant};
use tokio::sync::Notify;
use tokio::time::sleep;
use tracing::{debug, warn};

use crate::health::HealthTracker;
use crate::identity::SurfaceIdentityMap;
use crate::session::ClientSession;
use crate::surface_locks::SurfaceLockManager;

/// Surfaces that at least one session currently wants rendered.
pub fn wanted_surfaces(clients: &[ClientSession]) -> HashSet<String> {
    clients
        .iter()
        .filter(|c| c.is_authenticated() && c.is_subscribed_to("terminal.render_grid"))
        .filter(|c| c.wants_render())
        .filter_map(|c| c.active_surface_id())
        .collect()
}

/// Content signature of a frame that ignores counters live cmux bumps on every fetch.
pub fn frame_signature(frame: &Value) -> u64 {
    let mut v = frame.clone();
    if let Some(o) = v.as_object_mut() {
        for k in ["state_seq", "render_revision", "terminal_theme_revision"] {
            o.remove(k);
        }
    }
    let mut h = DefaultHasher::new();
    v.to_string().hash(&mut h);
    h.finish()
}

/// Fetches each surface in `fetch` once and pushes the frame to every interested session
/// whose last pushed content differs. Returns the content signature per fetched surface.
pub async fn fanout_screen_snapshots(
    clients: &[ClientSession],
    backend: &Arc<dyn CmuxBackend>,
    surface_locks: &SurfaceLockManager,
    health: &HealthTracker,
    fetch: &HashSet<String>,
) -> HashMap<String, u64> {
    let mut surface_map: HashMap<String, Vec<(ClientSession, u64)>> = HashMap::new();
    for client in clients {
        if client.is_authenticated()
            && client.is_subscribed_to("terminal.render_grid")
            && client.wants_render()
        {
            if let Some(surf_id) = client.active_surface_id() {
                if fetch.contains(&surf_id) {
                    let focus_gen = client.focus_generation();
                    surface_map
                        .entry(surf_id)
                        .or_default()
                        .push((client.clone(), focus_gen));
                }
            }
        }
    }

    let mut handles = Vec::new();
    for (surf_id, target_clients) in surface_map {
        let backend_clone = backend.clone();
        let lock = surface_locks.get_surface_mutex(&surf_id);
        let health_clone = health.clone();

        handles.push(tokio::spawn(async move {
            let _guard = lock.lock().await;
            match backend_clone.get_snapshot(&surf_id, 0).await {
                Ok(snapshot) => {
                    health_clone.mark_healthy();
                    let frame_val = serde_json::to_value(&snapshot).ok()?;
                    let sig = frame_signature(&frame_val);
                    for (client, focus_gen) in target_clients {
                        client.enqueue_render_frame_if_changed(
                            &surf_id,
                            focus_gen,
                            frame_val.clone(),
                            sig,
                        );
                    }
                    Some((surf_id, sig))
                }
                Err(e) => {
                    warn!("Snapshot fetch failed for surface {}: {}", surf_id, e);
                    health_clone.mark_unhealthy(e.to_string());
                    None
                }
            }
        }));
    }

    let mut out = HashMap::new();
    for handle in handles {
        if let Ok(Some((sid, sig))) = handle.await {
            out.insert(sid, sig);
        }
    }
    out
}

/// Per-surface adaptive schedule.
struct SurfaceSchedule {
    last_sig: Option<u64>,
    next_due: Instant,
    unchanged_streak: u32,
}

const CHANGED_INTERVAL: Duration = Duration::from_millis(150);
const PRIORITY_INTERVAL: Duration = Duration::from_millis(50);
const MAX_IDLE_INTERVAL: Duration = Duration::from_millis(1000);

pub struct ScreenPoller;

impl ScreenPoller {
    pub async fn run(
        backend: Arc<dyn CmuxBackend>,
        surface_locks: SurfaceLockManager,
        health: HealthTracker,
        clients: Arc<Mutex<Vec<ClientSession>>>,
        priority_surfaces: Arc<Mutex<HashSet<String>>>,
        refresh_trigger: Arc<Notify>,
    ) {
        let mut schedule: HashMap<String, SurfaceSchedule> = HashMap::new();
        loop {
            tokio::select! {
                _ = refresh_trigger.notified() => {},
                _ = sleep(Duration::from_millis(50)) => {},
            }

            let priority: HashSet<String> = std::mem::take(&mut *priority_surfaces.lock());
            let client_list: Vec<ClientSession> = clients.lock().clone();
            let wanted = wanted_surfaces(&client_list);
            schedule.retain(|sid, _| wanted.contains(sid));

            let now = Instant::now();
            let due: HashSet<String> = wanted
                .into_iter()
                .filter(|sid| {
                    priority.contains(sid)
                        || schedule.get(sid).map_or(true, |s| now >= s.next_due)
                })
                .collect();
            if due.is_empty() {
                continue;
            }

            let sigs =
                fanout_screen_snapshots(&client_list, &backend, &surface_locks, &health, &due)
                    .await;

            let now = Instant::now();
            for sid in due {
                let Some(sig) = sigs.get(&sid).copied() else {
                    // Fetch failed: retry at the idle cadence.
                    schedule.insert(
                        sid,
                        SurfaceSchedule {
                            last_sig: None,
                            next_due: now + MAX_IDLE_INTERVAL,
                            unchanged_streak: 0,
                        },
                    );
                    continue;
                };
                let entry = schedule.entry(sid.clone()).or_insert(SurfaceSchedule {
                    last_sig: None,
                    next_due: now,
                    unchanged_streak: 0,
                });
                let changed = entry.last_sig != Some(sig);
                entry.last_sig = Some(sig);
                entry.unchanged_streak = if changed { 0 } else { entry.unchanged_streak + 1 };
                let wait = if priority.contains(&sid) {
                    PRIORITY_INTERVAL
                } else if changed {
                    CHANGED_INTERVAL
                } else {
                    (Duration::from_millis(100) * 2u32.saturating_pow(entry.unchanged_streak))
                        .min(MAX_IDLE_INTERVAL)
                };
                entry.next_due = now + wait;
            }
        }
    }
}

/// How often the tree and agent lifecycle snapshot are refreshed.
///
/// Agent turn state changes are user-visible (a working surface must stop
/// showing idle within a couple of seconds), so the combined poll runs faster
/// than the previous structural-only cadence. Broadcasts still happen only when
/// the signature changes.
const TREE_POLL_INTERVAL: Duration = Duration::from_secs(2);
/// Slower cadence while no visible authenticated phone is connected.
const TREE_POLL_IDLE_INTERVAL: Duration = Duration::from_secs(10);

pub struct TreePoller;

impl TreePoller {
    pub async fn run<F, Fut>(
        backend: Arc<dyn CmuxBackend>,
        health: HealthTracker,
        identity: SurfaceIdentityMap,
        clients: Arc<Mutex<Vec<ClientSession>>>,
        broadcast_fn: F,
    ) where
        F: Fn(&'static str, Value) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        let mut last_tree_sig: Option<String> = None;

        loop {
            let any_visible = clients
                .lock()
                .iter()
                .any(|c| c.is_authenticated() && c.is_visible());
            sleep(if any_visible {
                TREE_POLL_INTERVAL
            } else {
                TREE_POLL_IDLE_INTERVAL
            })
            .await;

            match backend.list_workspaces().await {
                Ok(workspaces) => {
                    health.mark_healthy();
                    // Refresh the UUID -> ref map on every poll, not only when
                    // the broadcast signature changes: completion events are
                    // translated through it and must not depend on a rename.
                    identity.update(&workspaces);
                    let sig = workspace_tree_signature(&workspaces);
                    if last_tree_sig.as_deref() != Some(&sig) {
                        last_tree_sig = Some(sig);
                        let broadcast_data = json!({
                            "action": "sync",
                            "workspaces": workspaces,
                        });
                        broadcast_fn("workspace.tree", broadcast_data).await;
                    }
                }
                Err(e) => {
                    debug!("Tree poller list_workspaces error: {}", e);
                    health.mark_unhealthy(e.to_string());
                }
            }
        }
    }
}
