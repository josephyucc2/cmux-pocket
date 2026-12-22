//! Model / effort switching and MCP server reconnects, typed into Claude Code as
//! slash commands (`/model <alias>`, `/effort <level>`, `/mcp reconnect <name>`)
//! and read back from the `⎿` line Claude prints under the echoed command.
//! Only `/mcp` with no argument opens a menu; it is read and closed with Esc.

use async_trait::async_trait;
use cmux_pocket_cmux::{CmuxBackend, CmuxError, TerminalInputKind};
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::time::{error::Elapsed, sleep, timeout};

use super::menu::{last_input_box, parse_menu, unbox};
use super::mode::{claim, parse_mode, Switching};
use super::models::valid_model;

const SCREEN_LINES: usize = 120;
const READ_INTERVAL: Duration = Duration::from_millis(150);
/// Typing a command must show up in the input box within this.
const ECHO_WAIT: Duration = Duration::from_secs(3);
/// The phone waits this + 15 s (ChatController): 45 s for `chat.model.set`.
const MODEL_TIMEOUT: Duration = Duration::from_secs(30);
/// The phone waits this + 15 s (ChatController): 25 s for `chat.mcp.list`.
const MCP_LIST_TIMEOUT: Duration = Duration::from_secs(10);
/// A reconnect waits for the server's handshake (remote servers can be slow).
/// The phone waits this + 15 s (ChatController): 55 s for `chat.mcp.reconnect`.
const RECONNECT_TIMEOUT: Duration = Duration::from_secs(40);
/// Escs (each waited out) before giving up on getting the input box back.
const RESTORE_TRIES: usize = 4;
/// Reads after one Esc: a second Esc at the prompt would open Claude's rewind menu.
const READS_PER_ESC: usize = 10;
/// Worst case of [Op::restore] after a timeout (the reads' own latency is the slack to the +15 s).
const RESTORE_WORST: Duration = Duration::from_millis((RESTORE_TRIES * READS_PER_ESC) as u64 * READ_INTERVAL.as_millis() as u64);
const _: () = assert!(RESTORE_WORST.as_secs() <= 8);
const ESC: &str = "\x1b";
const ENTER: &str = "\r";
const CTRL_C: &str = "\x03";

/// Aliases `/model` takes; the `[1m]` variants keep the 1M-context default some accounts use.
pub const MODELS: &[&str] = &["opus", "sonnet", "haiku", "fable", "opus[1m]", "sonnet[1m]"];
/// `/effort` options in Claude Code 2.1.339; what a model without a catalog entry takes.
pub const EFFORTS: &[&str] = &["low", "medium", "high", "xhigh", "max"];

/// MCP server names each surface's last `chat.mcp.list` showed; reconnect only takes these.
static KNOWN_SERVERS: Mutex<Option<HashMap<String, Vec<String>>>> = Mutex::new(None);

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

/// The terminal the flows drive; a scripted fake in the tests.
#[async_trait]
pub trait Term: Send + Sync {
    fn id(&self) -> &str;
    async fn read(&self) -> Result<String, CmuxError>;
    async fn send(&self, text: &str, kind: TerminalInputKind) -> Result<(), CmuxError>;
}

pub struct Surface {
    pub backend: Arc<dyn CmuxBackend>,
    pub id: String,
}

#[async_trait]
impl Term for Surface {
    fn id(&self) -> &str {
        &self.id
    }
    async fn read(&self) -> Result<String, CmuxError> {
        self.backend.read_screen_text(&self.id, SCREEN_LINES).await
    }
    async fn send(&self, text: &str, kind: TerminalInputKind) -> Result<(), CmuxError> {
        self.backend.send_input_with_kind(&self.id, text, kind).await
    }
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

const UNEXPECTED_MENU: &str = "出現預期外的選單，請到 Mac 上確認";

/// A dialog waiting on the user (permission, question…): not ours, so never closed with Esc.
fn foreign_dialog(screen: &str) -> bool {
    parse_menu(screen).prompt.is_some() && !is_switch_confirm(screen) && parse_mcp_list(screen).is_none()
}

/// One keystroke-driving operation on a claimed surface.
struct Op<'a> {
    term: &'a dyn Term,
    _claim: Switching<'a>,
    /// Our command sits in the input box, typed but not entered.
    typed: Mutex<Option<String>>,
    /// Something was sent: the terminal may need putting back.
    touched: AtomicBool,
}

impl<'a> Op<'a> {
    fn start(term: &'a dyn Term) -> Result<Self, SlashError> {
        let claim = claim(term.id()).ok_or_else(|| refused("正在操作中，稍後再試"))?;
        Ok(Self { term, _claim: claim, typed: Mutex::new(None), touched: AtomicBool::new(false) })
    }

    async fn read(&self) -> Result<String, CmuxError> {
        self.term.read().await
    }

    async fn send(&self, text: &str, kind: TerminalInputKind) -> Result<(), CmuxError> {
        self.touched.store(true, Ordering::SeqCst);
        self.term.send(text, kind).await
    }

    async fn key(&self, k: &str) -> Result<(), CmuxError> {
        self.send(k, TerminalInputKind::Key).await
    }

    /// Types `cmd` into the idle, empty input box and presses Enter once it shows there.
    /// Returns the echo count seen before sending, for [command_result].
    async fn type_command(&self, cmd: &str) -> Result<usize, SlashError> {
        let screen = self.read().await?;
        if let Some(why) = not_ready(&screen) {
            return Err(refused(why));
        }
        let before = echo_count(&screen, cmd);
        *self.typed.lock() = Some(cmd.to_string());
        self.send(cmd, TerminalInputKind::Text).await?;
        let mut shown = false;
        for _ in 0..(ECHO_WAIT.as_millis() / READ_INTERVAL.as_millis()) {
            sleep(READ_INTERVAL).await;
            if draft(&self.read().await?).as_deref() == Some(cmd) {
                shown = true;
                break;
            }
        }
        if !shown {
            return Err(refused("輸入框沒有出現指令，沒有送出，請到 Mac 上確認"));
        }
        self.key(ENTER).await?;
        *self.typed.lock() = None;
        Ok(before)
    }

    /// Waits for the reply line of `cmd`; `confirm` answers the model-switch confirmation.
    async fn await_result(&self, cmd: &str, before: usize, confirm: bool) -> Result<String, SlashError> {
        let mut confirmed = false;
        loop {
            sleep(READ_INTERVAL).await;
            let screen = self.read().await?;
            if let Some(out) = command_result(&screen, cmd, before) {
                return Ok(out);
            }
            if confirm && is_switch_confirm(&screen) {
                // It may still show for a read or two after the key; a stuck one ends in the timeout's Esc.
                if !confirmed {
                    self.send("1", TerminalInputKind::Text).await?;
                    confirmed = true;
                }
                continue;
            }
            // Any other dialog is not ours to answer; [Op::restore] decides what may be closed.
            if parse_menu(&screen).prompt.is_some() || is_switch_confirm(&screen) {
                return Err(refused(UNEXPECTED_MENU));
            }
        }
    }

    /// Hands the terminal back at the input box: clears our unentered command (only when the box
    /// holds exactly it, never text typed on the Mac meanwhile) and backs out of our own menus one Esc
    /// at a time. A foreign dialog is left alone (Esc would deny the user's permission prompt).
    async fn restore(&self) -> Result<(), &'static str> {
        const NOT_BACK: &str = "終端沒有回到輸入狀態，請到 Mac 上確認";
        if !self.touched.load(Ordering::SeqCst) {
            return Ok(());
        }
        let mut typed = self.typed.lock().take();
        for _ in 0..RESTORE_TRIES {
            let Ok(screen) = self.read().await else {
                sleep(READ_INTERVAL).await;
                continue;
            };
            if parse_mode(&screen).is_some() {
                if typed.is_some() && draft(&screen) == typed {
                    typed = None;
                    let _ = self.key(CTRL_C).await;
                    sleep(READ_INTERVAL).await;
                    continue;
                }
                return Ok(());
            }
            if foreign_dialog(&screen) {
                return Err(UNEXPECTED_MENU);
            }
            let _ = self.key(ESC).await;
            for _ in 0..READS_PER_ESC {
                sleep(READ_INTERVAL).await;
                if self.read().await.is_ok_and(|s| parse_mode(&s).is_some()) {
                    break;
                }
            }
        }
        match self.read().await {
            Ok(s) if parse_mode(&s).is_some() => Ok(()),
            Ok(s) if foreign_dialog(&s) => Err(UNEXPECTED_MENU),
            _ => Err(NOT_BACK),
        }
    }

    /// Ends the operation: a timeout becomes an error and the terminal is always put back.
    async fn finish<V>(&self, r: Result<Result<V, SlashError>, Elapsed>) -> Result<V, SlashError> {
        let r = r.unwrap_or_else(|_| Err(refused("等太久沒有結果，請到 Mac 上確認")));
        let back = self.restore().await;
        match (r, back) {
            (Ok(_), Err(why)) => Err(refused(why)),
            (r, _) => r,
        }
    }
}

/// An effort level id: nothing but a short lowercase word is ever typed after `/effort `.
pub fn is_level(s: &str) -> bool {
    (1..=16).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_lowercase())
}

/// "Opus 5.5" -> "claude-opus-5-5", the id form the transcript uses. Some versions reply with the id itself.
pub fn model_id(label: &str) -> String {
    if label.starts_with("claude-") {
        return label.to_string();
    }
    format!("claude-{}", label.trim().to_lowercase().replace([' ', '.'], "-"))
}

/// Model label out of `/model`'s reply, e.g. "Set model to Sonnet 5.5 and saved as …".
pub fn parse_model_reply(reply: &str) -> Option<String> {
    let rest = reply
        .strip_prefix("Set model to ")
        .or_else(|| reply.strip_prefix("Kept model as "))?;
    let label = rest.split(" and ").next()?.split(" (").next()?.trim();
    // Only the first screen line is read: a narrow terminal can wrap right after "and".
    // Some versions quote the name in backticks.
    let label = label.strip_suffix(" and").unwrap_or(label).trim_matches('`');
    (!label.is_empty()).then(|| label.to_string())
}

/// Effort out of `/effort`'s reply, e.g. "Set effort level to low (saved as …)".
pub fn parse_effort_reply(reply: &str) -> Option<String> {
    let rest = reply.strip_prefix("Set effort level to ")?;
    let level = rest.split([' ', ':']).next()?;
    is_level(level).then(|| level.to_string())
}

/// `chat.model.set`: `/model` only when `model` is given (saved as the default for new sessions),
/// then `/effort` when `effort` is given. Which names are offered is [super::models::check]'s job (run
/// by the caller); the checks here only keep any other character from reaching the terminal.
pub async fn set_model(term: &dyn Term, model: Option<&str>, effort: Option<&str>) -> Result<Value, SlashError> {
    if model.is_none() && effort.is_none() {
        return Err(SlashError::Invalid("model or effort is required"));
    }
    if model.is_some_and(|m| !valid_model(m)) {
        return Err(SlashError::Invalid("model is not a valid model name"));
    }
    if effort.is_some_and(|e| !is_level(e)) {
        return Err(SlashError::Invalid("effort is not a valid level"));
    }
    let op = Op::start(term)?;
    let r = timeout(MODEL_TIMEOUT, async {
        let mut set_model = None;
        if let Some(alias) = model {
            let cmd = format!("/model {alias}");
            let before = op.type_command(&cmd).await?;
            let reply = op.await_result(&cmd, before, true).await?;
            let label = parse_model_reply(&reply).ok_or_else(|| refused(format!("切換模型失敗：{reply}")))?;
            let mut id = model_id(&label);
            if alias.ends_with("[1m]") && !id.ends_with("[1m]") {
                id.push_str("[1m]");
            }
            set_model = Some((id, label));
        }
        let mut set_effort = None;
        if let Some(level) = effort {
            let cmd = format!("/effort {level}");
            let before = op.type_command(&cmd).await?;
            let reply = op.await_result(&cmd, before, false).await?;
            let done = match &set_model {
                Some((_, label)) => format!("模型已切到 {label}，但 "),
                None => String::new(),
            };
            set_effort = Some(
                parse_effort_reply(&reply).ok_or_else(|| refused(format!("{done}effort 設定失敗：{reply}")))?,
            );
        }
        let (id, label) = set_model.unzip();
        Ok(json!({"model": id, "label": label, "effort": set_effort}))
    })
    .await;
    op.finish(r).await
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
pub async fn mcp_list(term: &dyn Term) -> Result<Value, SlashError> {
    let op = Op::start(term)?;
    let r = timeout(MCP_LIST_TIMEOUT, async {
        op.type_command("/mcp").await?;
        loop {
            sleep(READ_INTERVAL).await;
            let screen = op.read().await?;
            // The open menu hides the input box; a list above a box is an old one.
            if parse_mode(&screen).is_none() {
                if let Some(list) = parse_mcp_list(&screen) {
                    return Ok(list);
                }
            }
            if foreign_dialog(&screen) {
                return Err(refused(UNEXPECTED_MENU));
            }
        }
    })
    .await;
    // Closing the list is [Op::restore]'s Esc.
    let servers = op.finish(r).await?;
    let names = servers.iter().map(|s| s.name.clone()).filter(|n| safe_server_name(n)).collect();
    KNOWN_SERVERS.lock().get_or_insert_with(HashMap::new).insert(term.id().to_string(), names);
    let rows: Vec<Value> = servers
        .iter()
        .map(|s| json!({"name": s.name, "status": s.status, "detail": s.detail}))
        .collect();
    Ok(json!({"servers": rows}))
}

/// Names that are safe to type after `/mcp reconnect `: ASCII letters, digits, `._:@-` and single
/// inner spaces (claude.ai connectors are named like "claude.ai Claude Docs"). No `\`, no newline.
pub fn safe_server_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 100
        && name.trim() == name
        && !name.contains("  ")
        && name.chars().all(|c| c.is_ascii_alphanumeric() || "._:@- ".contains(c))
}

/// `chat.mcp.reconnect`: `/mcp reconnect <name>`, no menu involved. The name must be one the
/// surface's last `chat.mcp.list` showed.
pub async fn mcp_reconnect(term: &dyn Term, name: &str) -> Result<Value, SlashError> {
    if !safe_server_name(name) {
        return Err(SlashError::Invalid("name is not a valid MCP server name"));
    }
    let known = KNOWN_SERVERS
        .lock()
        .as_ref()
        .and_then(|m| m.get(term.id()))
        .is_some_and(|names| names.iter().any(|n| n == name));
    if !known {
        return Err(SlashError::Invalid("name is not in the last MCP server list; list again"));
    }
    let op = Op::start(term)?;
    let r = timeout(RECONNECT_TIMEOUT, async {
        let cmd = format!("/mcp reconnect {name}");
        let before = op.type_command(&cmd).await?;
        let reply = op.await_result(&cmd, before, false).await?;
        if reply.starts_with("Reconnected to ") {
            Ok(json!({"message": reply}))
        } else {
            Err(refused(format!("重新連線失敗：{reply}")))
        }
    })
    .await;
    op.finish(r).await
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
        for wrapped in ["Set model to claude-opus-5-6 and", "Set model to `claude-opus-5-6` and", "Kept model as claude-opus-5-6 ("] {
            assert_eq!(parse_model_reply(wrapped).as_deref(), Some("claude-opus-5-6"), "{wrapped}");
        }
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

    /// Claude Code as the flows see it: history above, the input box, or a menu instead of the box.
    #[derive(Default)]
    struct Sim {
        above: String,
        draft: String,
        menu: Option<String>,
        working: bool,
    }

    impl Sim {
        fn render(&self) -> String {
            match &self.menu {
                Some(menu) => format!("{}\n{menu}", self.above),
                None if self.working => idle(&self.draft, &self.above)
                    .replace("(shift+tab to cycle)", "(shift+tab to cycle) · esc to interrupt"),
                None => idle(&self.draft, &self.above),
            }
        }
        /// Claude ran the command in the box and printed `reply` under its echo.
        fn reply(&mut self, cmd: &str, reply: &str) {
            self.above = format!("{}\n❯ {cmd}\n  ⎿  {reply}", self.above);
            self.draft.clear();
        }
    }

    type Script = Box<dyn Fn(&mut Sim, &str) -> bool + Send + Sync>;

    /// A scripted terminal: `script` handles an input first (true = handled), then the defaults
    /// apply: text types into the box, Ctrl-C clears it, Esc closes a menu.
    struct Fake {
        id: String,
        sim: Mutex<Sim>,
        sent: Mutex<Vec<String>>,
        script: Script,
        fail_enter: bool,
    }

    impl Fake {
        fn new(id: &str, sim: Sim, script: impl Fn(&mut Sim, &str) -> bool + Send + Sync + 'static) -> Self {
            Self { id: id.into(), sim: Mutex::new(sim), sent: Mutex::new(Vec::new()), script: Box::new(script), fail_enter: false }
        }
        fn sent(&self) -> Vec<String> {
            self.sent.lock().clone()
        }
        fn at_box(&self) -> bool {
            parse_mode(&self.sim.lock().render()).is_some()
        }
    }

    #[async_trait]
    impl Term for Fake {
        fn id(&self) -> &str {
            &self.id
        }
        async fn read(&self) -> Result<String, CmuxError> {
            Ok(self.sim.lock().render())
        }
        async fn send(&self, text: &str, _kind: TerminalInputKind) -> Result<(), CmuxError> {
            self.sent.lock().push(text.to_string());
            if self.fail_enter && text == ENTER {
                return Err(CmuxError::unavailable("send-key failed"));
            }
            let mut sim = self.sim.lock();
            if (self.script)(&mut sim, text) {
                return Ok(());
            }
            match text {
                CTRL_C => sim.draft.clear(),
                ESC => sim.menu = None,
                ENTER => {}
                t if sim.menu.is_none() => sim.draft.push_str(t),
                _ => {}
            }
            Ok(())
        }
    }

    fn none(_: &mut Sim, _: &str) -> bool {
        false
    }

    const SWITCH: &str = "  Switch model?\n  Your next response will be slower and use more tokens\n  ❯ 1. Yes, switch to Opus 5.5\n    2. No, go back\n  Enter to confirm · Esc to cancel";
    const PERMISSION: &str = "────────────────────────────────────────────────────────────\n Bash command\n\n   rm -rf build\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No";

    fn mcp_menu() -> String {
        let s = mcp_screen();
        s[s.find("  MCP servers").unwrap()..].to_string()
    }

    #[tokio::test(start_paused = true)]
    async fn model_switch_answers_only_the_switch_confirmation_then_sets_effort() {
        let t = Fake::new("slash-model", Sim::default(), |s, k| match (k, s.draft.as_str(), s.menu.is_some()) {
            (ENTER, "/model opus", _) => {
                s.draft.clear();
                s.menu = Some(SWITCH.into());
                true
            }
            ("1", _, true) => {
                s.menu = None;
                s.reply("/model opus", "Set model to Opus 5.5 and saved as your default for new sessions");
                true
            }
            (ENTER, "/effort low", _) => {
                s.reply("/effort low", "Set effort level to low (saved as your default for new sessions): Quick");
                true
            }
            _ => false,
        });
        let r = set_model(&t, Some("opus"), Some("low")).await.unwrap();
        assert_eq!(r, json!({"model": "claude-opus-5-5", "label": "Opus 5.5", "effort": "low"}));
        assert_eq!(t.sent(), ["/model opus", ENTER, "1", "/effort low", ENTER]);
        assert!(t.at_box());
    }

    #[tokio::test(start_paused = true)]
    async fn effort_alone_does_not_touch_the_model_and_1m_is_kept() {
        let t = Fake::new("slash-effort", Sim::default(), |s, k| {
            let d = s.draft.clone();
            match (k, d.as_str()) {
                (ENTER, "/effort high") => s.reply(&d, "Set effort level to high (saved as your default for new sessions): x"),
                (ENTER, "/model opus[1m]") => s.reply(&d, "Set model to Opus 5.5 (1M context) and saved as your default for new sessions"),
                _ => return false,
            }
            true
        });
        let r = set_model(&t, None, Some("high")).await.unwrap();
        assert_eq!(r, json!({"model": null, "label": null, "effort": "high"}));
        assert_eq!(t.sent(), ["/effort high", ENTER]);
        let r = set_model(&t, Some("opus[1m]"), None).await.unwrap();
        assert_eq!(r["model"], "claude-opus-5-5[1m]");
        assert!(matches!(set_model(&t, None, None).await, Err(SlashError::Invalid(_))));
        assert!(matches!(set_model(&t, Some("opus\n/clear"), None).await, Err(SlashError::Invalid(_))));
    }

    #[tokio::test(start_paused = true)]
    async fn a_catalog_id_is_typed_and_either_reply_form_reads_back() {
        for (i, (typed, reply, label, id)) in [
            ("claude-opus-5-6", "Set model to `Opus 5.6` and saved as your default for new sessions", "Opus 5.6", "claude-opus-5-6"),
            ("claude-opus-5-6", "Set model to `claude-opus-5-6` and saved as your default for new sessions", "claude-opus-5-6", "claude-opus-5-6"),
            ("claude-opus-5-6[1m]", "Set model to claude-opus-5-6[1m] and saved as your default for new sessions", "claude-opus-5-6[1m]", "claude-opus-5-6[1m]"),
        ]
        .into_iter()
        .enumerate()
        {
            let cmd = format!("/model {typed}");
            let t = Fake::new(&format!("slash-id-{i}"), Sim::default(), move |s, k| {
                let d = s.draft.clone();
                if k != ENTER || d != cmd {
                    return false;
                }
                s.reply(&d, reply);
                true
            });
            let r = set_model(&t, Some(typed), None).await.unwrap();
            assert_eq!(r, json!({"model": id, "label": label, "effort": null}));
        }
        let t = Fake::new("slash-id-bad", Sim::default(), none);
        for (model, effort) in [(Some("claude-opus-5-6; rm"), None), (Some("claude-opus-5-6\n"), None), (None, Some("low\n/clear")), (None, Some("Low"))] {
            assert!(matches!(set_model(&t, model, effort).await, Err(SlashError::Invalid(_))), "{model:?} {effort:?}");
        }
        assert!(t.sent().is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn a_draft_work_or_an_open_menu_sends_no_key() {
        for (id, sim, want) in [
            ("slash-draft", Sim { draft: "half a sentence".into(), ..Sim::default() }, "Mac 端輸入框有未送出的文字，先清空再試"),
            ("slash-busy", Sim { working: true, ..Sim::default() }, "Claude 工作中，完成後再試"),
            ("slash-menu", Sim { menu: Some(PERMISSION.into()), ..Sim::default() }, "終端現在不是輸入狀態，請到 Mac 上確認"),
        ] {
            let t = Fake::new(id, sim, none);
            match set_model(&t, Some("sonnet"), Some("low")).await {
                Err(SlashError::Refused(m)) => assert_eq!(m, want, "{id}"),
                other => panic!("{id}: {other:?}"),
            }
            assert!(matches!(mcp_list(&t).await, Err(SlashError::Refused(_))), "{id}");
            assert!(t.sent().is_empty(), "{id}: {:?}", t.sent());
        }
    }

    #[tokio::test(start_paused = true)]
    async fn an_unexpected_menu_is_left_alone() {
        let t = Fake::new("slash-unexpected", Sim::default(), |s, k| {
            if k == ENTER && s.draft == "/model sonnet" {
                s.draft.clear();
                s.menu = Some(PERMISSION.into());
                return true;
            }
            false
        });
        match set_model(&t, Some("sonnet"), None).await {
            Err(SlashError::Refused(m)) => assert!(m.contains("預期外的選單"), "{m}"),
            other => panic!("{other:?}"),
        }
        assert_eq!(t.sent(), ["/model sonnet", ENTER]);
        assert!(!t.at_box());
    }

    #[tokio::test(start_paused = true)]
    async fn restore_never_escapes_a_permission_dialog_after_a_timeout() {
        let t = Fake::new("slash-timeout-perm", Sim::default(), |s, k| {
            if k == ENTER && s.draft == "/effort low" {
                s.draft.clear();
                s.menu = Some(PERMISSION.into());
                return true;
            }
            false
        });
        assert!(matches!(set_model(&t, None, Some("low")).await, Err(SlashError::Refused(_))));
        assert!(!t.sent().iter().any(|k| k == ESC || k == CTRL_C), "{:?}", t.sent());
        assert!(!t.at_box());
    }

    #[tokio::test(start_paused = true)]
    async fn mcp_list_closes_the_menu_and_reconnect_takes_only_listed_safe_names() {
        let t = Fake::new("slash-mcp", Sim::default(), |s, k| {
            let d = s.draft.clone();
            match (k, d.as_str()) {
                (ENTER, "/mcp") => {
                    s.draft.clear();
                    s.menu = Some(mcp_menu());
                }
                (ENTER, "/mcp reconnect sssapi-game-status") => s.reply(&d, "Reconnected to sssapi-game-status"),
                (ENTER, "/mcp reconnect e2e-bogus") => s.reply(&d, "Couldn't reconnect to e2e-bogus"),
                _ => return false,
            }
            true
        });
        // Nothing listed yet: even a known-good name is refused.
        assert!(matches!(mcp_reconnect(&t, "sssapi-game-status").await, Err(SlashError::Invalid(_))));
        let r = mcp_list(&t).await.unwrap();
        assert_eq!(r["servers"].as_array().unwrap().len(), 6);
        assert_eq!(t.sent(), ["/mcp", ENTER, ESC]);
        assert!(t.at_box());

        assert_eq!(mcp_reconnect(&t, "sssapi-game-status").await.unwrap(), json!({"message": "Reconnected to sssapi-game-status"}));
        match mcp_reconnect(&t, "e2e-bogus").await {
            Err(SlashError::Refused(m)) => assert_eq!(m, "重新連線失敗：Couldn't reconnect to e2e-bogus"),
            other => panic!("{other:?}"),
        }
        let sent = t.sent().len();
        for bad in ["x\n/clear", "x\\n/clear", "sssapi-game-status\n", "nosuch", "a\u{1b}b", " sssapi-game-status", "a/b"] {
            assert!(matches!(mcp_reconnect(&t, bad).await, Err(SlashError::Invalid(_))), "{bad:?}");
        }
        assert_eq!(t.sent().len(), sent, "a refused name sends nothing");
        assert!(safe_server_name("claude.ai Claude Docs"));
    }

    #[tokio::test(start_paused = true)]
    async fn a_timeout_escapes_back_to_the_input_box() {
        // `/mcp` never shows its list, and the first Esc is swallowed.
        let escs = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let seen = escs.clone();
        let t = Fake::new("slash-timeout", Sim::default(), move |s, k| match k {
            ENTER if s.draft == "/mcp" => {
                s.draft.clear();
                s.menu = Some("  Loading MCP servers…".into());
                true
            }
            ESC => seen.fetch_add(1, Ordering::SeqCst) == 0,
            _ => false,
        });
        match mcp_list(&t).await {
            Err(SlashError::Refused(m)) => assert_eq!(m, "等太久沒有結果，請到 Mac 上確認"),
            other => panic!("{other:?}"),
        }
        assert_eq!(t.sent(), ["/mcp", ENTER, ESC, ESC]);
        assert!(t.at_box());
    }

    #[tokio::test(start_paused = true)]
    async fn an_unentered_command_is_cleared_but_text_typed_on_the_mac_is_kept() {
        let mut t = Fake::new("slash-enter-fails", Sim::default(), none);
        t.fail_enter = true;
        assert!(matches!(mcp_list(&t).await, Err(SlashError::Backend(_))));
        assert_eq!(t.sent(), ["/mcp", ENTER, CTRL_C]);
        assert!(t.sim.lock().draft.is_empty());

        // Someone types on the Mac while our command goes in: the box never holds exactly ours.
        let t = Fake::new("slash-mixed", Sim::default(), |s, k| {
            if k == "/mcp" {
                s.draft.push_str("/mcpx");
                return true;
            }
            false
        });
        match mcp_list(&t).await {
            Err(SlashError::Refused(m)) => assert!(m.contains("沒有出現指令"), "{m}"),
            other => panic!("{other:?}"),
        }
        assert_eq!(t.sent(), ["/mcp"]);
        assert_eq!(t.sim.lock().draft, "/mcpx");
    }

    #[tokio::test(start_paused = true)]
    async fn a_claimed_surface_sends_nothing() {
        let t = Fake::new("slash-claimed", Sim::default(), none);
        let held = claim("slash-claimed").unwrap();
        assert!(matches!(set_model(&t, Some("opus"), None).await, Err(SlashError::Refused(_))));
        // The refused request did not release the running one's claim.
        assert!(claim("slash-claimed").is_none());
        drop(held);
        assert!(t.sent().is_empty());
        assert!(claim("slash-claimed").is_some());
    }
}
