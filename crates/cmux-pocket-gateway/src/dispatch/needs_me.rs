//! `needsMe.get` RPC and the `needsMe.changed` watcher: the "needs me" board written by an external
//! collector to `state.json` every 10 s. The gateway only trims it to the wire shape; categories are not recomputed.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use cmux_pocket_cmux::CmuxBackend;
use parking_lot::Mutex;
use serde_json::{json, Value};
use tracing::{debug, info, warn};

use super::usage::{iso_epoch, now_secs};
use crate::dispatch::DispatchContext;
use crate::error::GatewayError;
use crate::identity::SurfaceIdentityMap;

/// The collector rewrites every 10 s; older than this means it stopped.
const STALE_AFTER_SECS: i64 = 60;

pub(crate) async fn dispatch(ctx: &DispatchContext<'_>, id_val: &Value) -> Result<(), GatewayError> {
    let path = ctx.needs_me_state.to_path_buf();
    let result = tokio::task::spawn_blocking(move || convert(read(&path).as_ref(), now_secs()))
        .await
        .unwrap_or_else(|_| convert(None, 0));
    ctx.session.send_json(json!({"id": id_val, "result": result})).await
}

/// The collector writes a few KB; anything past this is treated as a broken file (stale).
const MAX_STATE_BYTES: u64 = 1 << 20;
const MAX_ITEMS: usize = 200;

fn read(path: &Path) -> Option<Value> {
    if std::fs::metadata(path).ok()?.len() > MAX_STATE_BYTES {
        return None;
    }
    serde_json::from_slice(&std::fs::read(path).ok()?).ok()
}

fn str_or_null(v: &Value, key: &str) -> Value {
    v.get(key).filter(|x| x.is_string()).cloned().unwrap_or(Value::Null)
}

fn str_or_empty(v: &Value, key: &str) -> Value {
    json!(v.get(key).and_then(Value::as_str).unwrap_or(""))
}

fn side(v: &Value, key: &str) -> Value {
    let o = v.get(key).unwrap_or(&Value::Null);
    json!({"id": str_or_null(o, "id"), "title": str_or_empty(o, "title")})
}

/// Raw state file (None = missing / unreadable / bad JSON) -> wire result.
fn convert(raw: Option<&Value>, now: i64) -> Value {
    let Some(raw) = raw else {
        return json!({"updatedAt": null, "stale": true, "items": []});
    };
    let updated_at = str_or_null(raw, "updatedAt");
    let fresh = updated_at
        .as_str()
        .and_then(iso_epoch)
        .is_some_and(|t| now - t <= STALE_AFTER_SECS);
    let items: Vec<Value> = raw
        .get("items")
        .and_then(Value::as_array)
        // "done" is for the collector's other readers only; clients never see it.
        .map(|a| a.iter().filter(|i| i.is_object() && i["category"] != "done").take(MAX_ITEMS).map(item).collect())
        .unwrap_or_default();
    json!({"updatedAt": updated_at, "stale": !fresh, "items": items})
}

fn item(i: &Value) -> Value {
    json!({
        "category": str_or_null(i, "category"),
        "label": str_or_empty(i, "label"),
        "workspace": side(i, "workspace"),
        "surface": side(i, "surface"),
        "since": str_or_null(i, "since"),
        "summary": str_or_empty(i, "summary"),
        "kind": str_or_null(i, "kind"),
        "cwd": str_or_null(i, "cwd"),
    })
}

const WAITING_ALERT_SECS: i64 = 180;

/// Dedup key of a wire item: surface id (worker items: cwd) | category | since.
fn alert_key(i: &Value) -> Option<String> {
    let id = i["surface"]["id"].as_str().or_else(|| i["cwd"].as_str())?;
    Some(format!("{id}|{}|{}", i["category"].as_str()?, i["since"].as_str().unwrap_or("")))
}

fn alertable(i: &Value, now: i64) -> bool {
    match i["category"].as_str() {
        Some("stuck" | "long") => true,
        Some("waiting") => i["since"]
            .as_str()
            .and_then(iso_epoch)
            .is_some_and(|t| now - t >= WAITING_ALERT_SECS),
        _ => false,
    }
}

/// One alert pass: forgets keys of gone / changed items, notifies alertable ones not yet notified.
/// Returns the `needsMe.alert` payload only when `notified` changed.
fn alert_round(items: &[Value], now: i64, notified: &mut HashSet<String>) -> Option<Value> {
    let keys: HashSet<String> = items.iter().filter_map(alert_key).collect();
    let before = notified.len();
    notified.retain(|k| keys.contains(k));
    let forgot = notified.len() != before;
    let mut fresh = Vec::new();
    for i in items.iter().filter(|i| alertable(i, now)) {
        let Some(k) = alert_key(i) else { continue };
        if notified.insert(k.clone()) {
            let mut w = i.clone();
            w["key"] = json!(k);
            fresh.push(w);
        }
    }
    if fresh.is_empty() && !forgot {
        return None;
    }
    let mut live: Vec<&String> = notified.iter().collect();
    live.sort();
    let cats: Vec<&str> = fresh.iter().map(|w| w["category"].as_str().unwrap_or("?")).collect();
    info!(fresh = fresh.len(), live = live.len(), categories = ?cats, "needsMe.alert");
    Some(json!({"fresh": fresh, "live": live}))
}

const SEEN_THROTTLE: Duration = Duration::from_secs(10);
const SEEN_TIMEOUT: Duration = Duration::from_secs(5);

/// A visible phone showing a surface's chat = the user looked at it: runs
/// `<command> seen --surface <UUID>` so the collector drops that surface's "done" item.
pub struct SeenMarker {
    command: PathBuf,
    last: Mutex<HashMap<String, Instant>>,
}

impl SeenMarker {
    pub fn new(command: PathBuf) -> Self {
        Self { command, last: Mutex::new(HashMap::new()) }
    }

    /// True when `surface` was not marked in the last 10 s (and records it as marked now).
    fn take(&self, surface: &str, now: Instant) -> bool {
        let mut last = self.last.lock();
        last.retain(|_, t| now.duration_since(*t) < SEEN_THROTTLE);
        if last.contains_key(surface) {
            return false;
        }
        last.insert(surface.to_string(), now);
        true
    }

    /// Fire-and-forget: never delays or fails the caller; failures are only logged.
    pub fn mark(&self, backend: &Arc<dyn CmuxBackend>, identity: &SurfaceIdentityMap, surface_id: &str) {
        if !self.take(surface_id, Instant::now()) {
            return;
        }
        let (command, backend, identity) = (self.command.clone(), backend.clone(), identity.clone());
        let surface_id = surface_id.to_string();
        tokio::spawn(async move {
            let uuid = match crate::chat::resolve_uuid(&backend, &identity, &surface_id).await {
                Ok(Some(uuid)) => uuid,
                Ok(None) => return debug!("needs-me seen: no UUID for {surface_id}"),
                Err(e) => return debug!("needs-me seen: resolving {surface_id} failed: {e}"),
            };
            if let Err(e) = run_seen(&command, &uuid).await {
                warn!("needs-me seen --surface {uuid}: {e}");
            }
        });
    }
}

async fn run_seen(command: &Path, uuid: &str) -> Result<(), String> {
    // launchd's PATH has no Homebrew, and the script is `#!/usr/bin/env node`.
    let path = match std::env::var("PATH") {
        Ok(p) if !p.is_empty() => format!("{p}:/opt/homebrew/bin:/usr/local/bin"),
        _ => "/usr/bin:/bin:/opt/homebrew/bin:/usr/local/bin".to_string(),
    };
    let mut cmd = tokio::process::Command::new(command);
    cmd.args(["seen", "--surface", uuid])
        .env("PATH", path)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    match tokio::time::timeout(SEEN_TIMEOUT, cmd.output()).await {
        Err(_) => Err("timed out (5 s)".to_string()),
        Ok(Err(e)) => Err(format!("{}: {e}", command.display())),
        Ok(Ok(out)) if out.status.success() => Ok(()),
        Ok(Ok(out)) => Err(format!("{}: {}", out.status, String::from_utf8_lossy(&out.stderr).trim())),
    }
}

/// Polls the state file; re-reads only when its mtime changes, recomputes staleness every tick.
pub struct Watcher {
    path: PathBuf,
    /// `None` = never looked; `Some(None)` = file absent.
    mtime: Option<Option<SystemTime>>,
    raw: Option<Value>,
    last: Option<(Value, bool)>,
    notified: HashSet<String>,
}

impl Watcher {
    pub fn new(path: PathBuf) -> Self {
        Self { path, mtime: None, raw: None, last: None, notified: HashSet::new() }
    }

    /// Returns the full `needsMe.changed` payload when `(items, stale)` differs from the last one returned.
    /// `updatedAt` is deliberately not compared: it changes every 10 s.
    /// Also returns the `needsMe.alert` payload (see `alert_round`), computed every tick since waiting
    /// items cross the threshold with time alone; skipped while the state is stale.
    pub fn tick(&mut self, now: i64) -> (Option<Value>, Option<Value>) {
        let mtime = std::fs::metadata(&self.path).and_then(|m| m.modified()).ok();
        if self.mtime != Some(mtime) {
            self.mtime = Some(mtime);
            self.raw = read(&self.path);
        }
        let out = convert(self.raw.as_ref(), now);
        let stale = out["stale"] == true;
        let alert = if stale {
            None
        } else {
            alert_round(out["items"].as_array().map_or(&[], Vec::as_slice), now, &mut self.notified)
        };
        let key = (out["items"].clone(), stale);
        if self.last.as_ref() == Some(&key) {
            return (None, alert);
        }
        self.last = Some(key);
        (Some(out), alert)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seen_is_throttled_per_surface_for_10_s() {
        let m = SeenMarker::new(PathBuf::from("/nonexistent"));
        let t = Instant::now();
        assert!(m.take("A", t));
        assert!(!m.take("A", t + Duration::from_secs(9)));
        assert!(m.take("B", t + Duration::from_secs(9)), "other surfaces are independent");
        assert!(m.take("A", t + Duration::from_secs(10)));
        assert_eq!(m.last.lock().len(), 2, "expired entries are pruned");
    }

    #[tokio::test]
    async fn run_seen_reports_failures_without_panicking() {
        let dir = std::env::temp_dir().join(format!("needs-me-seen-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let script = |name: &str, body: &str| {
            use std::os::unix::fs::PermissionsExt;
            let p = dir.join(name);
            std::fs::write(&p, format!("#!/bin/sh\n{body}\n")).unwrap();
            std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
            p
        };
        let ok = script("ok", "echo \"$@\" > \"$(dirname \"$0\")/args\"");
        assert_eq!(run_seen(&ok, "U-1").await, Ok(()));
        assert_eq!(std::fs::read_to_string(dir.join("args")).unwrap().trim(), "seen --surface U-1");
        let bad = script("bad", "echo boom >&2; exit 1");
        assert!(run_seen(&bad, "U-1").await.unwrap_err().contains("boom"));
        assert!(run_seen(&dir.join("missing"), "U-1").await.is_err());
    }

    const T0: &str = "2026-12-09T10:53:30.089Z";

    fn t0() -> i64 {
        iso_epoch(T0).unwrap()
    }

    fn full() -> Value {
        json!({"version":1,"updatedAt":T0,"runMin":60,
          "items":[{"n":1,"category":"waiting","label":"等你回覆",
            "workspace":{"id":"FA94","ref":"workspace:1","title":"Coedit"},
            "surface":{"id":"6184","ref":"surface:6","title":"TigerDragon"},
            "since":"2026-12-09T10:19:02.273Z","summary":"一行摘要","notifId":null}],
          "runningSince":{},"running":[],"workerLog":{},"notified":{}})
    }

    #[test]
    fn parses_full_item_and_drops_internal_fields() {
        let r = convert(Some(&full()), t0());
        assert_eq!(r["updatedAt"], T0);
        assert_eq!(r["stale"], false);
        assert_eq!(
            r["items"][0],
            json!({"category":"waiting","label":"等你回覆",
              "workspace":{"id":"FA94","title":"Coedit"},
              "surface":{"id":"6184","title":"TigerDragon"},
              "since":"2026-12-09T10:19:02.273Z","summary":"一行摘要","kind":null,"cwd":null})
        );
        assert_eq!(r.as_object().unwrap().len(), 3);
    }

    #[test]
    fn missing_fields_become_null_or_empty_and_non_objects_are_skipped() {
        let raw = json!({"updatedAt":T0,"items":[7,{}, "x"]});
        let r = convert(Some(&raw), t0());
        assert_eq!(r["items"].as_array().unwrap().len(), 1);
        assert_eq!(
            r["items"][0],
            json!({"category":null,"label":"","workspace":{"id":null,"title":""},
              "surface":{"id":null,"title":""},"since":null,"summary":"","kind":null,"cwd":null})
        );
    }

    #[test]
    fn worker_item_keeps_kind_and_cwd() {
        let raw = json!({"updatedAt":T0,"items":[{"category":"stuck","kind":"worker","cwd":"/p","worker":"w",
          "workspace":{"id":null,"title":"/p"},"surface":{"id":null,"title":"worker-w w"}}]});
        let i = &convert(Some(&raw), t0())["items"][0];
        assert_eq!((i["kind"].as_str(), i["cwd"].as_str()), (Some("worker"), Some("/p")));
        assert!(i["workspace"]["id"].is_null() && i["surface"]["id"].is_null());
        assert!(i.get("worker").is_none());
    }

    #[test]
    fn unreadable_is_stale_and_empty() {
        let r = convert(None, t0());
        assert_eq!(r, json!({"updatedAt":null,"stale":true,"items":[]}));
        let dir = std::env::temp_dir().join(format!("needs-me-unit-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let bad = dir.join("bad.json");
        std::fs::write(&bad, "{not json").unwrap();
        assert!(read(&bad).is_none());
        assert!(read(&dir.join("missing.json")).is_none());
    }

    #[test]
    fn stale_threshold() {
        assert_eq!(convert(Some(&full()), t0() + 59)["stale"], false);
        assert_eq!(convert(Some(&full()), t0() + 61)["stale"], true);
        assert_eq!(convert(Some(&json!({"items":[]})), t0())["stale"], true);
        assert_eq!(convert(Some(&json!({"updatedAt":"junk"})), t0())["stale"], true);
    }

    fn write(path: &Path, updated: &str, summary: &str) {
        let mut v = full();
        v["updatedAt"] = json!(updated);
        v["items"][0]["summary"] = json!(summary);
        std::fs::write(path, v.to_string()).unwrap();
    }

    #[test]
    fn watcher_broadcasts_only_on_items_or_stale_change() {
        let dir = std::env::temp_dir().join(format!("needs-me-watch-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("state.json");
        write(&path, T0, "a");
        let mut w = Watcher::new(path.clone());
        let now = t0();
        assert!(w.tick(now).0.is_some(), "first tick broadcasts");
        assert!(w.tick(now + 5).0.is_none(), "nothing changed");
        // new updatedAt, same items; force a fresh mtime
        std::thread::sleep(std::time::Duration::from_millis(20));
        write(&path, "2026-12-09T10:53:40.000Z", "a");
        assert!(w.tick(now + 10).0.is_none(), "updatedAt alone is not a change");
        std::thread::sleep(std::time::Duration::from_millis(20));
        write(&path, "2026-12-09T10:53:50.000Z", "b");
        let out = w.tick(now + 20).0.expect("items changed");
        assert_eq!(out["items"][0]["summary"], "b");
        // collector stops: mtime unchanged, 61 s after the last updatedAt
        let t = iso_epoch("2026-12-09T10:53:50.000Z").unwrap();
        assert!(w.tick(t + 30).0.is_none());
        assert_eq!(w.tick(t + 61).0.expect("stale flip")["stale"], true);
        assert!(w.tick(t + 66).0.is_none());
    }

    fn it(cat: &str, sid: Option<&str>, since: &str) -> Value {
        json!({"category": cat, "surface": {"id": sid}, "since": since, "cwd": "/w", "kind": null})
    }

    #[test]
    fn alert_rules() {
        let mut n = HashSet::new();
        let t = iso_epoch("2026-12-09T10:00:00.000Z").unwrap();
        let w = it("waiting", Some("S1"), "2026-12-09T10:00:00.000Z");
        let st = it("stuck", Some("S2"), "2026-12-09T10:00:00.000Z");
        // stuck immediately, waiting not yet at 2 min
        let a = alert_round(&[w.clone(), st.clone()], t + 120, &mut n).unwrap();
        assert_eq!(a["fresh"].as_array().unwrap().len(), 1);
        assert_eq!(a["fresh"][0]["key"], "S2|stuck|2026-12-09T10:00:00.000Z");
        // waiting at 3 min
        let a = alert_round(&[w.clone(), st.clone()], t + 180, &mut n).unwrap();
        assert_eq!(a["fresh"][0]["key"], "S1|waiting|2026-12-09T10:00:00.000Z");
        assert_eq!(a["live"].as_array().unwrap().len(), 2);
        // same key: nothing
        assert!(alert_round(&[w.clone(), st.clone()], t + 200, &mut n).is_none());
        // item gone: push with smaller live, no fresh
        let a = alert_round(&[st.clone()], t + 210, &mut n).unwrap();
        assert_eq!(a["fresh"].as_array().unwrap().len(), 0);
        assert_eq!(a["live"].as_array().unwrap().len(), 1);
        // reappears with a new since: alerted again
        let w2 = it("waiting", Some("S1"), "2026-12-09T10:05:00.000Z");
        assert!(alert_round(&[w2.clone(), st.clone()], t + 400, &mut n).is_none());
        let a = alert_round(&[w2, st], t + 480, &mut n).unwrap();
        assert_eq!(a["fresh"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn done_items_are_dropped_before_the_cap() {
        let mut items = vec![json!({"category":"done"}); MAX_ITEMS];
        items.push(json!({"category":"stuck"}));
        let r = convert(Some(&json!({"updatedAt":T0,"items":items})), t0());
        assert_eq!(r["items"].as_array().unwrap().len(), 1);
        assert_eq!(r["items"][0]["category"], "stuck");
    }

    #[test]
    fn long_alerts_immediately() {
        let mut n = HashSet::new();
        let t = iso_epoch("2026-12-09T10:00:00.000Z").unwrap();
        let l = it("long", Some("S4"), "2026-12-09T10:00:00.000Z");
        let w = it("waiting", Some("S1"), "2026-12-09T10:00:00.000Z");
        let a = alert_round(&[l, w.clone()], t, &mut n).unwrap();
        let cats: Vec<&str> = a["fresh"].as_array().unwrap().iter().map(|i| i["category"].as_str().unwrap()).collect();
        assert_eq!(cats, ["long"]);
        assert!(alert_round(&[w.clone()], t + 179, &mut n).is_some_and(|a| a["fresh"].as_array().unwrap().is_empty()));
        assert_eq!(alert_round(&[w], t + 180, &mut n).unwrap()["fresh"][0]["category"], "waiting");
    }

    #[test]
    fn alert_worker_key_uses_cwd_and_keyless_never_alerts() {
        let mut n = HashSet::new();
        let a = alert_round(&[it("stuck", None, "x")], 0, &mut n).unwrap();
        assert_eq!(a["fresh"][0]["key"], "/w|stuck|x");
        let mut bad = it("stuck", None, "x");
        bad["cwd"] = Value::Null;
        assert!(alert_round(&[bad], 0, &mut HashSet::new()).is_none());
    }

    #[test]
    fn watcher_skips_alert_when_stale() {
        let dir = std::env::temp_dir().join(format!("needs-me-alert-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("state.json");
        let mut v = full();
        v["updatedAt"] = json!(T0);
        v["items"][0]["category"] = json!("stuck");
        std::fs::write(&path, v.to_string()).unwrap();
        let mut w = Watcher::new(path);
        assert!(w.tick(t0() + 120).1.is_none(), "stale: no alert");
        assert!(w.tick(t0()).1.is_some(), "fresh: alert");
        assert!(w.tick(t0() + 5).1.is_none(), "no change: no push");
    }
}
