//! `usage.accounts` RPC: usage of every Claude account on this Mac, read from `claude-quota`.

use std::future::Future;
use std::path::{Path, PathBuf};
use std::time::Duration;

use cmux_pocket_protocol::rpc::CODE_BACKEND_UNAVAILABLE;
use serde::Deserialize;
use serde_json::{json, Map, Value};
use tokio::sync::Mutex;
use tokio::time::Instant;

use crate::dispatch::DispatchContext;
use crate::error::GatewayError;

const RUN_TIMEOUT: Duration = Duration::from_secs(25);
const FRESH_THROTTLE: Duration = Duration::from_secs(60);
/// (alias, claude.json relative to HOME)
const ACCOUNTS: [(&str, &str); 3] = [
    ("main", ".claude.json"),
    ("b", ".claude-b/.claude.json"),
    ("c", ".claude-c/.claude.json"),
];

/// Shared by all clients: the command to run and the last `--fresh` attempt.
/// The lock is held for a whole run, so runs are serialized (claude-quota's cache writes are not atomic).
pub struct UsageState {
    command: PathBuf,
    last_fresh: Mutex<Option<Instant>>,
}

impl UsageState {
    pub fn new(command: PathBuf) -> Self {
        Self {
            command,
            last_fresh: Mutex::new(None),
        }
    }
}

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    params: &Value,
) -> Result<(), GatewayError> {
    let fresh = params.get("fresh").and_then(Value::as_bool).unwrap_or(false);
    let (session, id, state) = (ctx.session.clone(), id_val.clone(), ctx.usage.clone());
    // The reader loop awaits dispatch inline; a 25 s command must not block terminal input.
    tokio::spawn(async move {
        let frame = match accounts(&state, fresh).await {
            Ok(result) => json!({"id": id, "result": result}),
            Err(message) => {
                json!({"id": id, "error": {"code": CODE_BACKEND_UNAVAILABLE, "message": message}})
            }
        };
        let _ = session.send_json(frame).await;
    });
    Ok(())
}

async fn accounts(state: &UsageState, fresh: bool) -> Result<Value, String> {
    let raw = fetch(&state.last_fresh, fresh, |f| run_quota(&state.command, f)).await?;
    let home = std::env::var_os("HOME").map(PathBuf::from);
    let now = now_secs();
    let (emails, burn) = tokio::task::spawn_blocking(move || {
        let home = home.unwrap_or_default();
        let emails: Vec<(String, String)> = ACCOUNTS
            .iter()
            .filter_map(|(alias, rel)| Some((alias.to_string(), read_email(&home.join(rel))?)))
            .collect();
        (emails, read_burn_until(&home.join(".config/claude-quota/burn.json"), now))
    })
    .await
    .unwrap_or_default();
    Ok(convert(&raw, &emails, burn, now))
}

/// Runs `run(fresh)` under the lock. A second fresh within 60 s of the last one is a normal read.
async fn fetch<F, Fut>(last: &Mutex<Option<Instant>>, fresh: bool, run: F) -> Result<Value, String>
where
    F: FnOnce(bool) -> Fut,
    Fut: Future<Output = Result<Value, String>>,
{
    let mut guard = last.lock().await;
    let fresh = fresh && guard.map_or(true, |t| t.elapsed() >= FRESH_THROTTLE);
    if fresh {
        *guard = Some(Instant::now());
    }
    run(fresh).await
}

/// Runs the absolute path directly (no shell, no PATH lookup); only fixed args are passed.
async fn run_quota(command: &Path, fresh: bool) -> Result<Value, String> {
    let mut cmd = tokio::process::Command::new(command);
    cmd.args(["--json", "--all"]);
    if fresh {
        cmd.arg("--fresh");
    }
    cmd.stdin(std::process::Stdio::null()).kill_on_drop(true);
    let out = match tokio::time::timeout(RUN_TIMEOUT, cmd.output()).await {
        Err(_) => return Err("查詢額度逾時（25 秒），請稍後再試".into()),
        Ok(Err(e)) if e.kind() == std::io::ErrorKind::NotFound => {
            return Err(format!("找不到 claude-quota：{}", command.display()))
        }
        Ok(Err(e)) => return Err(format!("無法啟動 claude-quota：{e}")),
        Ok(Ok(out)) => out,
    };
    if !out.status.success() {
        let stderr = String::from_utf8_lossy(&out.stderr);
        let last: String = stderr
            .lines()
            .rev()
            .find(|l| !l.trim().is_empty())
            .unwrap_or("")
            .chars()
            .take(200)
            .collect();
        return Err(format!("claude-quota 執行失敗（{}）：{last}", out.status));
    }
    serde_json::from_slice(&out.stdout).map_err(|_| "claude-quota 輸出不是有效的 JSON".to_string())
}

pub(crate) fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

#[derive(Deserialize)]
struct ClaudeJson {
    #[serde(rename = "oauthAccount")]
    oauth_account: Option<OauthAccount>,
}
#[derive(Deserialize)]
struct OauthAccount {
    #[serde(rename = "emailAddress")]
    email_address: Option<String>,
}

fn read_email(path: &Path) -> Option<String> {
    let parsed: ClaudeJson = serde_json::from_slice(&std::fs::read(path).ok()?).ok()?;
    parsed.oauth_account?.email_address
}

/// `until` from burn.json, verbatim, only when it is a valid ISO time in the future.
fn read_burn_until(path: &Path, now: i64) -> Option<String> {
    #[derive(Deserialize)]
    struct Burn {
        until: Option<String>,
    }
    let until = serde_json::from_slice::<Burn>(&std::fs::read(path).ok()?)
        .ok()?
        .until?;
    (iso_epoch(&until)? > now).then_some(until)
}

fn digits(s: &str) -> Option<i64> {
    if s.is_empty() || s.len() > 9 || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

/// `YYYY-MM-DDTHH:MM[:SS[.frac]]` + `Z` or `±HH:MM` -> epoch seconds. Never panics (ASCII only).
pub(crate) fn iso_epoch(s: &str) -> Option<i64> {
    if !s.is_ascii() {
        return None;
    }
    let (date, rest) = s.split_once('T')?;
    let (time, offset) = if let Some(t) = rest.strip_suffix('Z') {
        (t, 0)
    } else {
        let i = rest.rfind(['+', '-'])?;
        let (t, o) = rest.split_at(i);
        let (h, m) = o[1..].split_once(':')?;
        let secs = digits(h)? * 3600 + digits(m)? * 60;
        (t, if o.starts_with('-') { -secs } else { secs })
    };
    let mut d = date.split('-');
    let (y, mo, dd) = (digits(d.next()?)?, digits(d.next()?)?, digits(d.next()?)?);
    let mut t = time.split(':');
    let (h, mi) = (digits(t.next()?)?, digits(t.next()?)?);
    let sec = match t.next() {
        Some(x) => digits(x.split('.').next()?)?,
        None => 0,
    };
    if d.next().is_some()
        || t.next().is_some()
        || !(1..=12).contains(&mo)
        || !(1..=31).contains(&dd)
        || h > 23
        || mi > 59
        || sec > 60
    {
        return None;
    }
    let y = if mo <= 2 { y - 1 } else { y };
    let yoe = y % 400;
    let doy = (153 * (mo + if mo > 2 { -3 } else { 9 }) + 2) / 5 + dd - 1;
    let days = (y / 400) * 146_097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468;
    Some(days * 86_400 + h * 3600 + mi * 60 + sec - offset)
}

fn window(v: &Value) -> Option<Value> {
    let o = v.as_object()?;
    Some(json!({"pct": o.get("pct")?, "resets_at": o.get("resets_at").cloned().unwrap_or(Value::Null)}))
}

fn convert(raw: &Value, emails: &[(String, String)], burn_until: Option<String>, now: i64) -> Value {
    let mut accounts = Vec::new();
    for (alias, _) in ACCOUNTS {
        let Some(a) = raw.get(alias).and_then(Value::as_object) else {
            continue;
        };
        let mut o = Map::new();
        o.insert("alias".into(), alias.into());
        if let Some((_, e)) = emails.iter().find(|(k, _)| k == alias) {
            o.insert("email".into(), e.clone().into());
        }
        o.insert("source".into(), a.get("source").cloned().unwrap_or_else(|| "none".into()));
        if let Some(n) = a.get("note").filter(|n| n.is_string()) {
            o.insert("note".into(), n.clone());
        }
        o.insert("at".into(), a.get("at").cloned().unwrap_or(Value::Null));
        let usage = a.get("usage");
        for key in ["five_hour", "seven_day"] {
            if let Some(w) = usage.and_then(|u| u.get(key)).and_then(window) {
                o.insert(key.into(), w);
            }
        }
        let scoped: Vec<Value> = usage
            .and_then(|u| u.get("weekly_scoped"))
            .and_then(Value::as_object)
            .into_iter()
            .flatten()
            .filter_map(|(name, w)| {
                let mut w = window(w)?;
                w["name"] = name.clone().into();
                Some(w)
            })
            .collect();
        o.insert("scoped".into(), scoped.into());
        accounts.push(Value::Object(o));
    }
    let mut result = json!({"accounts": accounts, "fetched_at": now});
    if let Some(b) = burn_until {
        result["burn_until"] = b.into();
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn raw() -> Value {
        json!({
            "c": {"at": 3.0, "source": "none", "usage": null},
            "b": {"at": 2.5, "source": "stale", "note": "rate limited", "usage": {
                "five_hour": {"pct": 94.0, "resets_at": null}, "seven_day": null}},
            "main": {"at": 1.0, "source": "live", "usage": {
                "five_hour": {"pct": 10.0, "resets_at": "2026-12-08T10:00:00+00:00"},
                "seven_day": {"pct": 20.0, "resets_at": "2026-12-12T10:00:00+00:00"},
                "weekly_scoped": {"Fable": {"pct": 0.0, "resets_at": "2026-12-12T10:00:00+00:00"}}}}
        })
    }

    #[test]
    fn convert_orders_and_omits() {
        let emails = vec![("main".to_string(), "a@b.c".to_string())];
        let r = convert(&raw(), &emails, None, 99);
        let a = r["accounts"].as_array().unwrap();
        let names: Vec<_> = a.iter().map(|x| x["alias"].as_str().unwrap()).collect();
        assert_eq!(names, ["main", "b", "c"]);
        assert_eq!(r["fetched_at"], 99);
        assert!(r.get("burn_until").is_none());
        assert_eq!(a[0]["email"], "a@b.c");
        assert_eq!(a[0]["five_hour"]["pct"], 10.0);
        assert_eq!(
            a[0]["scoped"],
            json!([{"name": "Fable", "pct": 0.0, "resets_at": "2026-12-12T10:00:00+00:00"}])
        );
        // stale + note, null seven_day omitted, resets_at null kept, no email
        assert_eq!(a[1]["source"], "stale");
        assert_eq!(a[1]["note"], "rate limited");
        assert!(a[1].get("seven_day").is_none() && a[1].get("email").is_none());
        assert!(a[1]["five_hour"]["resets_at"].is_null());
        // usage null
        assert!(a[2].get("five_hour").is_none() && a[2].get("note").is_none());
        assert_eq!(a[2]["scoped"], json!([]));
        // missing alias skipped
        let r = convert(&json!({"b": raw()["b"].clone()}), &[], Some("x".into()), 1);
        assert_eq!(r["accounts"].as_array().unwrap().len(), 1);
        assert_eq!(r["burn_until"], "x");
    }

    #[test]
    fn iso_parsing() {
        assert_eq!(iso_epoch("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(iso_epoch("2026-12-08T10:30Z"), Some(1_796_725_800));
        assert_eq!(iso_epoch("2026-12-08T10:30:00.123456Z"), Some(1_796_725_800));
        assert_eq!(iso_epoch("2026-12-08T18:30:00+08:00"), Some(1_796_725_800));
        assert_eq!(iso_epoch("2026-12-08T05:30:00-05:00"), Some(1_796_725_800));
        for bad in [
            "",
            "garbage",
            "2026-12-08",
            "2026-12-08T10:30:00",
            "2026-13-08T10:30Z",
            "2026-12-08T25:30Z",
            "２０２６-12-08T10:30Z",
            "2026-12-08T10:30:00+é:00",
            "2026-12-08T10:30:00+08",
            "T",
            "-T+",
            "2026-12-08Té",
        ] {
            assert_eq!(iso_epoch(bad), None, "{bad}");
        }
    }

    #[test]
    fn burn_future_expired_garbage() {
        let dir = std::env::temp_dir().join(format!("usage-burn-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let p = dir.join("burn.json");
        let now = 1_796_725_800; // 2026-12-08T10:30Z
        let write = |s: &str| std::fs::write(&p, s).unwrap();
        write(r#"{"until":"2026-12-11T06:00:00+08:00"}"#);
        assert_eq!(read_burn_until(&p, now).as_deref(), Some("2026-12-11T06:00:00+08:00"));
        write(r#"{"until":"2026-12-08T18:30:00+08:00"}"#); // equals now: expired
        assert_eq!(read_burn_until(&p, now), None);
        write(r#"{"until":"2026-12-08T10:31:00Z"}"#);
        assert!(read_burn_until(&p, now).is_some());
        write(r#"{"until":"soon"}"#);
        assert_eq!(read_burn_until(&p, now), None);
        write("not json");
        assert_eq!(read_burn_until(&p, now), None);
        assert_eq!(read_burn_until(&dir.join("missing"), now), None);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn email_extracts_only_that_field() {
        let p = std::env::temp_dir().join(format!("usage-email-{}.json", std::process::id()));
        std::fs::write(&p, r#"{"x":1,"oauthAccount":{"emailAddress":"me@x.io","other":2}}"#).unwrap();
        assert_eq!(read_email(&p).as_deref(), Some("me@x.io"));
        std::fs::write(&p, "{}").unwrap();
        assert_eq!(read_email(&p), None);
        let _ = std::fs::remove_file(p);
    }

    #[tokio::test(start_paused = true)]
    async fn fresh_throttle_and_flags() {
        let last = Mutex::new(None);
        let seen = std::sync::Mutex::new(Vec::new());
        let go = |fresh: bool| {
            let (seen, last) = (&seen, &last);
            async move {
                fetch(last, fresh, |f| async move {
                    seen.lock().unwrap().push(f);
                    Ok(json!({}))
                })
                .await
                .unwrap()
            }
        };
        go(false).await; // plain read
        go(true).await; // fresh runs
        go(true).await; // within 60 s: normal read
        tokio::time::advance(Duration::from_secs(61)).await;
        go(true).await; // fresh again
        assert_eq!(*seen.lock().unwrap(), [false, true, false, true]);
        // a failed fresh run is passed through and still counts for the throttle
        let last = Mutex::new(None);
        let err = fetch(&last, true, |_| async { Err::<Value, _>("壞了".to_string()) }).await;
        assert_eq!(err.unwrap_err(), "壞了");
        assert!(last.lock().await.is_some());
    }

    #[tokio::test]
    async fn run_errors_are_readable() {
        let e = run_quota(Path::new("/nonexistent/claude-quota"), false).await.unwrap_err();
        assert!(e.contains("找不到"), "{e}");
        let e = run_quota(Path::new("/usr/bin/false"), false).await.unwrap_err();
        assert!(e.contains("執行失敗"), "{e}");
        let e = run_quota(Path::new("/bin/echo"), false).await.unwrap_err(); // prints args, not JSON
        assert!(e.contains("JSON"), "{e}");
    }

    /// Runs the REAL claude-quota: `cargo test -p cmux-pocket-gateway real_claude_quota -- --ignored --nocapture`.
    #[tokio::test]
    #[ignore]
    async fn real_claude_quota() {
        let home = PathBuf::from(std::env::var_os("HOME").unwrap());
        let state = UsageState::new(home.join(".local/bin/claude-quota"));
        let v = accounts(&state, false).await.unwrap();
        println!("{}", serde_json::to_string_pretty(&v).unwrap());
    }
}
