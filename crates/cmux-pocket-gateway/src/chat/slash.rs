//! Model / effort switching and MCP server reconnects, typed into Claude Code as
//! slash commands (`/model <alias>`, `/effort <level>`, `/mcp reconnect <name>`)
//! and read back from the `⎿` line Claude prints under the echoed command.
//! Only `/mcp` with no argument opens a menu; it is read and closed with Esc.

use cmux_pocket_cmux::{CmuxBackend, CmuxError, TerminalInputKind};
use serde_json::{json, Value};
use std::sync::Arc;
use std::time::Duration;
use tokio::time::{sleep, timeout};

use super::menu::{last_input_box, parse_menu, unbox};
use super::mode::{claim, parse_mode};

const SCREEN_LINES: usize = 120;
const READ_INTERVAL: Duration = Duration::from_millis(150);
/// Typing a command must show up in the input box within this.
const ECHO_WAIT: Duration = Duration::from_secs(3);
const MODEL_TIMEOUT: Duration = Duration::from_secs(30);
const MCP_LIST_TIMEOUT: Duration = Duration::from_secs(10);
/// A reconnect waits for the server's handshake (remote servers can be slow).
const RECONNECT_TIMEOUT: Duration = Duration::from_secs(40);
const ESC: &str = "\x1b";
const ENTER: &str = "\r";
const CTRL_C: &str = "\x03";

pub const MODELS: &[&str] = &["opus", "sonnet", "haiku", "fable"];
/// `/effort` options in Claude Code 2.1.339 (every model offered all five).
pub const EFFORTS: &[&str] = &["low", "medium", "high", "xhigh", "max"];

#[derive(Debug)]
pub enum SlashError {
    Invalid(&'static str),
    /// Refused or failed with a message for the phone.
    Refused(String),
    Backend(CmuxError),
}

impl From<CmuxError> for SlashError {
    fn from(e: CmuxError) -> Self {
        Self::Backend(e)
    }
}

fn refused(m: impl Into<String>) -> SlashError {
    SlashError::Refused(m.into())
}

/// Text in the input box, minus Claude's `Try "…"` placeholder; `None` without an input box.
pub fn draft(screen: &str) -> Option<String> {
    let lines: Vec<String> = screen.lines().map(unbox).collect();
    let (start, end) = last_input_box(&lines)?;
    let text: Vec<&str> = lines[start + 1..end]
        .iter()
        .map(|l| l.trim().trim_start_matches('❯').trim())
        .filter(|l| !l.is_empty())
        .collect();
    let text = text.join("\n");
    // shortcut: a real draft that starts with `Try "` reads as empty; dim text is not in read-screen.
    Some(if text.starts_with("Try \"") { String::new() } else { text })
}

/// Why typing a command now would be unsafe, or `None` when Claude is idle at an empty input box.
pub fn not_ready(screen: &str) -> Option<&'static str> {
    let Some(state) = parse_mode(screen) else {
        return Some("終端現在不是輸入狀態，請到 Mac 上確認");
    };
    if state.working {
        return Some("Claude 工作中，完成後再試");
    }
    if draft(screen).is_none_or(|d| !d.is_empty()) {
        return Some("Mac 端輸入框有未送出的文字，先清空再試");
    }
    None
}

/// Lines echoing `cmd` as a sent prompt (`❯ cmd`), outside the input box.
fn echo_lines(lines: &[String], cmd: &str) -> Vec<usize> {
    let boxed = last_input_box(lines).map(|(s, _)| s);
    (0..lines.len())
        .filter(|&i| Some(i) != boxed.map(|s| s + 1))
        .filter(|&i| lines[i].trim_start().strip_prefix('❯').map(str::trim) == Some(cmd))
        .collect()
}

/// The `⎿` reply under the newest echo of `cmd`, if it has more echoes than `before`.
pub fn command_result(screen: &str, cmd: &str, before: usize) -> Option<String> {
    let lines: Vec<String> = screen.lines().map(unbox).collect();
    let echoes = echo_lines(&lines, cmd);
    if echoes.len() <= before {
        return None;
    }
    let at = *echoes.last()?;
    let line = lines.get(at + 1)?.trim();
    line.strip_prefix('⎿').map(|r| r.trim().to_string())
}

fn echo_count(screen: &str, cmd: &str) -> usize {
    let lines: Vec<String> = screen.lines().map(unbox).collect();
    echo_lines(&lines, cmd).len()
}

/// The "Switch model?" confirmation Claude shows when the conversation is cached for the old model.
pub fn is_switch_confirm(screen: &str) -> bool {
    let tail: Vec<String> = screen.lines().rev().take(12).map(|l| unbox(l).trim().to_string()).collect();
    tail.iter().any(|l| l == "Switch model?")
        && tail.iter().any(|l| l.starts_with("❯ 1. Yes, switch to"))
}

async fn read(backend: &Arc<dyn CmuxBackend>, surface_id: &str) -> Result<String, CmuxError> {
    backend.read_screen_text(surface_id, SCREEN_LINES).await
}

async fn key(backend: &Arc<dyn CmuxBackend>, surface_id: &str, k: &str) -> Result<(), CmuxError> {
    backend.send_input_with_kind(surface_id, k, TerminalInputKind::Key).await
}

/// Types `cmd` into the idle, empty input box and returns the screen after Enter.
/// Returns the echo count seen before sending, for [command_result].
async fn type_command(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    cmd: &str,
) -> Result<usize, SlashError> {
    let screen = read(backend, surface_id).await?;
    if let Some(why) = not_ready(&screen) {
        return Err(refused(why));
    }
    let before = echo_count(&screen, cmd);
    backend.send_input_with_kind(surface_id, cmd, TerminalInputKind::Text).await?;
    let mut typed = false;
    for _ in 0..(ECHO_WAIT.as_millis() / READ_INTERVAL.as_millis()) {
        sleep(READ_INTERVAL).await;
        if draft(&read(backend, surface_id).await?).as_deref() == Some(cmd) {
            typed = true;
            break;
        }
    }
    if !typed {
        // Our text (or part of it) may sit in the box: clear it rather than leave it for the user.
        if draft(&read(backend, surface_id).await?).is_some_and(|d| !d.is_empty()) {
            key(backend, surface_id, CTRL_C).await?;
        }
        return Err(refused("輸入框沒有出現指令，沒有送出，請到 Mac 上確認"));
    }
    key(backend, surface_id, ENTER).await?;
    Ok(before)
}

/// Waits for the reply line of `cmd`; `confirm` answers the model-switch confirmation.
async fn await_result(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    cmd: &str,
    before: usize,
    confirm: bool,
) -> Result<String, SlashError> {
    let mut confirmed = false;
    loop {
        sleep(READ_INTERVAL).await;
        let screen = read(backend, surface_id).await?;
        if let Some(out) = command_result(&screen, cmd, before) {
            return Ok(out);
        }
        if confirm && is_switch_confirm(&screen) {
            // It may still show for a read or two after the key; a stuck one ends in the timeout's Esc.
            if !confirmed {
                backend.send_input_with_kind(surface_id, "1", TerminalInputKind::Text).await?;
                confirmed = true;
            }
            continue;
        }
        // Any other dialog is not ours to answer: back out of it.
        if parse_menu(&screen).prompt.is_some() || is_switch_confirm(&screen) {
            key(backend, surface_id, ESC).await?;
            return Err(refused("出現預期外的選單，已按 Esc 退出，請到 Mac 上確認"));
        }
    }
}

/// After a timeout or error the terminal may sit in a menu: one Esc if the input box is gone.
async fn leave_menus(backend: &Arc<dyn CmuxBackend>, surface_id: &str) {
    if let Ok(screen) = read(backend, surface_id).await {
        if parse_mode(&screen).is_none() {
            let _ = key(backend, surface_id, ESC).await;
        }
    }
}

async fn guarded<T>(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    limit: Duration,
    work: impl std::future::Future<Output = Result<T, SlashError>>,
) -> Result<T, SlashError> {
    let Some(_claim) = claim(surface_id) else {
        return Err(refused("正在操作中，稍後再試"));
    };
    match timeout(limit, work).await {
        Ok(Ok(v)) => Ok(v),
        Ok(Err(e)) => {
            if !matches!(e, SlashError::Invalid(_)) {
                leave_menus(backend, surface_id).await;
            }
            Err(e)
        }
        Err(_) => {
            leave_menus(backend, surface_id).await;
            Err(refused("等太久沒有結果，請到 Mac 上確認"))
        }
    }
}

/// "Opus 5.5" -> "claude-opus-5-5", the id form the transcript uses.
pub fn model_id(label: &str) -> String {
    format!("claude-{}", label.trim().to_lowercase().replace([' ', '.'], "-"))
}

/// Model label out of `/model`'s reply, e.g. "Set model to Sonnet 5.5 and saved as …".
pub fn parse_model_reply(reply: &str) -> Option<String> {
    let rest = reply
        .strip_prefix("Set model to ")
        .or_else(|| reply.strip_prefix("Kept model as "))?;
    let label = rest.split(" and ").next()?.split(" (").next()?.trim();
    (!label.is_empty()).then(|| label.to_string())
}

/// Effort out of `/effort`'s reply, e.g. "Set effort level to low (saved as …)".
pub fn parse_effort_reply(reply: &str) -> Option<String> {
    let rest = reply.strip_prefix("Set effort level to ")?;
    let level = rest.split([' ', ':']).next()?;
    EFFORTS.contains(&level).then(|| level.to_string())
}

/// `chat.model.set`: switches the model (saved as the default for new sessions) and optionally effort.
pub async fn set_model(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    model: &str,
    effort: Option<&str>,
) -> Result<Value, SlashError> {
    if !MODELS.contains(&model) {
        return Err(SlashError::Invalid("model must be opus, sonnet, haiku or fable"));
    }
    if effort.is_some_and(|e| !EFFORTS.contains(&e)) {
        return Err(SlashError::Invalid("effort must be low, medium, high, xhigh or max"));
    }
    guarded(backend, surface_id, MODEL_TIMEOUT, async {
        let cmd = format!("/model {model}");
        let before = type_command(backend, surface_id, &cmd).await?;
        let reply = await_result(backend, surface_id, &cmd, before, true).await?;
        let label = parse_model_reply(&reply).ok_or_else(|| refused(format!("切換模型失敗：{reply}")))?;
        let mut set_effort = None;
        if let Some(level) = effort {
            let cmd = format!("/effort {level}");
            let before = type_command(backend, surface_id, &cmd).await?;
            let reply = await_result(backend, surface_id, &cmd, before, false).await?;
            set_effort = Some(
                parse_effort_reply(&reply)
                    .ok_or_else(|| refused(format!("模型已切到 {label}，但 effort 設定失敗：{reply}")))?,
            );
        }
        Ok(json!({"model": model_id(&label), "label": label, "effort": set_effort}))
    })
    .await
}

#[derive(Debug, PartialEq, Eq)]
pub struct McpServer {
    pub name: String,
    pub status: &'static str,
    pub detail: String,
}

/// The `/mcp` menu's server rows; `None` when the menu is not (fully) on screen.
pub fn parse_mcp_list(screen: &str) -> Option<Vec<McpServer>> {
    let lines: Vec<String> = screen.lines().map(unbox).collect();
    let head = lines.iter().rposition(|l| l.trim() == "MCP servers")?;
    let foot = (head..lines.len()).find(|&i| lines[i].contains("Esc to close"))?;
    let mut servers = Vec::new();
    for line in &lines[head + 1..foot] {
        let t = line.trim().trim_start_matches('❯').trim_start();
        let mut chars = t.chars();
        let status = match chars.next() {
            Some('✔') => "connected",
            Some('✘') => "failed",
            Some('⚠') => "needs_auth",
            Some('◯') => "disabled",
            // Section headers, "→ Show unused connectors", the server count.
            _ => continue,
        };
        let rest = chars.as_str().trim();
        // Name and detail are separated by a column gap; names may contain single spaces.
        let (name, detail) = match rest.find("  ") {
            Some(i) => (rest[..i].trim(), rest[i..].trim()),
            None => (rest, ""),
        };
        let status = if status == "needs_auth" && !(detail.contains("sign") || detail.contains("auth")) {
            "failed"
        } else {
            status
        };
        servers.push(McpServer { name: name.to_string(), status, detail: detail.to_string() });
    }
    Some(servers)
}

/// `chat.mcp.list`: opens `/mcp`, reads the list, closes it with Esc.
pub async fn mcp_list(backend: &Arc<dyn CmuxBackend>, surface_id: &str) -> Result<Value, SlashError> {
    guarded(backend, surface_id, MCP_LIST_TIMEOUT, async {
        type_command(backend, surface_id, "/mcp").await?;
        let servers = loop {
            sleep(READ_INTERVAL).await;
            let screen = read(backend, surface_id).await?;
            if let Some(list) = parse_mcp_list(&screen) {
                break list;
            }
            if parse_menu(&screen).prompt.is_some() {
                key(backend, surface_id, ESC).await?;
                return Err(refused("出現預期外的選單，已按 Esc 退出，請到 Mac 上確認"));
            }
        };
        key(backend, surface_id, ESC).await?;
        // Hand the terminal back only once the input box is back.
        loop {
            sleep(READ_INTERVAL).await;
            if parse_mode(&read(backend, surface_id).await?).is_some() {
                break;
            }
        }
        let rows: Vec<Value> = servers
            .iter()
            .map(|s| json!({"name": s.name, "status": s.status, "detail": s.detail}))
            .collect();
        Ok(json!({"servers": rows}))
    })
    .await
}

/// `chat.mcp.reconnect`: `/mcp reconnect <name>`, no menu involved.
pub async fn mcp_reconnect(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    name: &str,
) -> Result<Value, SlashError> {
    // The name is typed into the terminal: no control characters, no runaway length.
    if name.trim().is_empty() || name.len() > 200 || name.chars().any(char::is_control) {
        return Err(SlashError::Invalid("name is not a valid MCP server name"));
    }
    guarded(backend, surface_id, RECONNECT_TIMEOUT, async {
        let cmd = format!("/mcp reconnect {}", name.trim());
        let before = type_command(backend, surface_id, &cmd).await?;
        let reply = await_result(backend, surface_id, &cmd, before, false).await?;
        if reply.starts_with("Reconnected to ") {
            Ok(json!({"message": reply}))
        } else {
            Err(refused(format!("重新連線失敗：{reply}")))
        }
    })
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Screens recorded from Claude Code 2.1.339 in a cmux surface; rules shortened.
    fn rule() -> String {
        "─".repeat(60)
    }

    fn idle(draft: &str, above: &str) -> String {
        let rule = rule();
        format!("{above}\n● full  $0.12  last $0.12  1s          Review  Audit  Board  Details [-]\n{rule}\n❯ {draft}\n{rule}\n  ⏵⏵ auto mode on (shift+tab to cycle)")
    }

    #[test]
    fn ready_only_when_idle_and_empty() {
        assert_eq!(not_ready(&idle("", "")), None);
        // Trailing space Claude leaves after a command, and the fresh-session placeholder.
        assert_eq!(not_ready(&idle(" ", "")), None);
        assert_eq!(not_ready(&idle("Try \"create a util logging.py that…\"", "")), None);
        assert_eq!(not_ready(&idle("half a sentence", "")), Some("Mac 端輸入框有未送出的文字，先清空再試"));
        let busy = idle("", "").replace("(shift+tab to cycle)", "(shift+tab to cycle) · esc to interrupt");
        assert_eq!(not_ready(&busy), Some("Claude 工作中，完成後再試"));
        assert!(not_ready(&mcp_screen()).is_some());
    }

    #[test]
    fn reads_the_reply_under_the_newest_echo() {
        let above = "❯ /model sonnet\n  ⎿  Set model to Sonnet 5.5 and saved as your default for new sessions\n❯ reply with just: ok\n⏺ ok\n✻ Cooked for 1s · done 11:58 PM";
        let screen = idle("", above);
        assert_eq!(
            command_result(&screen, "/model sonnet", 0).as_deref(),
            Some("Set model to Sonnet 5.5 and saved as your default for new sessions")
        );
        // An earlier run of the same command is not this one's reply.
        assert_eq!(command_result(&screen, "/model sonnet", 1), None);
        // The command still sitting in the input box is not an echo.
        assert_eq!(command_result(&idle("/model opus", above), "/model opus", 0), None);
        assert_eq!(echo_count(&idle("/model sonnet", above), "/model sonnet"), 1);
        assert_eq!(draft(&idle("/model opus", above)).as_deref(), Some("/model opus"));
    }

    #[test]
    fn parses_model_and_effort_replies() {
        assert_eq!(parse_model_reply("Set model to Opus 5.5 and saved as your default for new sessions").as_deref(), Some("Opus 5.5"));
        assert_eq!(parse_model_reply("Kept model as Opus 5.5").as_deref(), Some("Opus 5.5"));
        assert_eq!(parse_model_reply("Unknown model: foo"), None);
        assert_eq!(model_id("Sonnet 5.5"), "claude-sonnet-5-5");
        assert_eq!(
            parse_effort_reply("Set effort level to low (saved as your default for new sessions): Quick, straightforward implementation with minimal overhead").as_deref(),
            Some("low")
        );
        assert_eq!(parse_effort_reply("Unknown option: bogus. Options: low, medium, high, xhigh, max, auto, ultracode [on|off]"), None);
    }

    #[test]
    fn spots_the_switch_model_confirmation() {
        let screen = "⏺ ok\n✻ Cooked for 1s · done 11:58 PM\n  \n  Switch model?\n  Your next response will be slower and use more tokens\n  This conversation is cached for the current model. Switching to Opus 5.5 means the full history gets re-read.\n  ❯ 1. Yes, switch to Opus 5.5\n    2. No, go back\n  Enter to confirm · Esc to cancel";
        assert!(is_switch_confirm(screen));
        assert!(!is_switch_confirm(&idle("", "")));
        assert!(not_ready(screen).is_some());
    }

    fn mcp_screen() -> String {
        "❯ /mcp reconnect nosuch\n  ⎿  MCP server \"nosuch\" not found\n  MCP servers\n  36 servers\n    Local MCPs (/Users/x/.claude-b/.claude.json [project: /private/tmp/e2e-e-cwd])\n    ✘ e2e-bogus\n  ❯ ◯ e2e-ok\n    User MCPs (/Users/x/.claude-b/.claude.json)\n    ✔ sssapi-game-status        26 tools\n    claude.ai\n    ✔ claude.ai Claude Data     11 tools\n    ⚠ claude.ai Gmail           needs sign-in\n    → Show unused connectors    25 hidden\n    Other MCPs\n    ✔ cmux-cua                  39 tools\n  Learn more: https://code.claude.com/docs/en/mcp\n  ↑/↓ to navigate · Enter to view · Esc to close".to_string()
    }

    #[test]
    fn parses_the_mcp_menu() {
        let got = parse_mcp_list(&mcp_screen()).unwrap();
        let rows: Vec<(&str, &str, &str)> = got.iter().map(|s| (s.name.as_str(), s.status, s.detail.as_str())).collect();
        assert_eq!(
            rows,
            vec![
                ("e2e-bogus", "failed", ""),
                ("e2e-ok", "disabled", ""),
                ("sssapi-game-status", "connected", "26 tools"),
                ("claude.ai Claude Data", "connected", "11 tools"),
                ("claude.ai Gmail", "needs_auth", "needs sign-in"),
                ("cmux-cua", "connected", "39 tools"),
            ]
        );
        // A server's detail page is not the list.
        let detail = "  e2e-ok\n  MCP server\n  Status:           ✘ failed\n  ❯ Reconnect\n    Disable in this project\n    Back\n  ↑/↓ to navigate · Enter to select · Esc to go back";
        assert_eq!(parse_mcp_list(detail), None);
        assert_eq!(parse_mcp_list(&idle("", "")), None);
    }

    #[test]
    fn reconnect_replies_are_read() {
        let above = "❯ /mcp reconnect e2e-bogus\n  ⎿  Couldn't reconnect to e2e-bogus\n❯ /mcp reconnect sssapi-game-status\n  ⎿  Reconnected to sssapi-game-status";
        let screen = idle("", above);
        assert_eq!(command_result(&screen, "/mcp reconnect e2e-bogus", 0).as_deref(), Some("Couldn't reconnect to e2e-bogus"));
        assert_eq!(command_result(&screen, "/mcp reconnect sssapi-game-status", 0).as_deref(), Some("Reconnected to sssapi-game-status"));
    }
}
