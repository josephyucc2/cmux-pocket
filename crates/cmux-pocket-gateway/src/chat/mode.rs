//! Claude Code's permission mode: read from the hint line under the input box,
//! changed with Shift+Tab, which cycles through the modes the session offers.

use cmux_pocket_cmux::{CmuxBackend, CmuxError, TerminalInputKind};
use parking_lot::Mutex;
use std::collections::BTreeSet;
use std::sync::Arc;
use std::time::Duration;
use tokio::time::{sleep, timeout};

use super::menu::{last_input_box, parse_menu, unbox};

/// Claude Code 2.1.339 labels. The glyph keeps a custom status line from matching.
const LABELS: &[(&str, &str)] = &[
    ("⏸ manual mode on", "manual"),
    ("⏵⏵ accept edits on", "accept_edits"),
    ("⏸ plan mode on", "plan"),
    ("⏵⏵ auto mode on", "auto"),
    ("⏵⏵ bypass permissions on", "bypass"),
    ("⏵⏵ don't ask on", "dont_ask"),
];
const SETTABLE: &[&str] = &["manual", "accept_edits", "plan", "auto"];
const SHIFT_TAB: &str = "\x1b[Z";
const SCREEN_LINES: usize = 120;
/// More presses than there are modes, in case the start mode is not in the cycle.
const MAX_PRESSES: usize = 8;
const READ_INTERVAL: Duration = Duration::from_millis(100);
const READS_PER_PRESS: usize = 20;
const SET_TIMEOUT: Duration = Duration::from_secs(10);

/// Surfaces whose mode is being changed: two cycles at once would press past each other's target.
static SWITCHING: Mutex<BTreeSet<String>> = Mutex::new(BTreeSet::new());

pub(super) struct Switching<'a>(&'a str);

/// Claims the surface for one keystroke-driving operation (mode, model, MCP); `None` while another runs.
pub(super) fn claim(surface_id: &str) -> Option<Switching<'_>> {
    SWITCHING.lock().insert(surface_id.to_string()).then(|| Switching(surface_id))
}

impl Drop for Switching<'_> {
    fn drop(&mut self) {
        SWITCHING.lock().remove(self.0);
    }
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub struct ModeState {
    pub mode: &'static str,
    /// Claude is busy: a permission dialog could open between reading and pressing.
    pub working: bool,
}

/// `None` when the ordinary input box is not showing or the mode cannot be read.
pub fn parse_mode(screen: &str) -> Option<ModeState> {
    if !parse_menu(screen).input_ready {
        return None;
    }
    let lines: Vec<String> = screen.lines().map(unbox).collect();
    let (_, end) = last_input_box(&lines)?;
    let hints = lines[end + 1..].join("\n");
    let mode = LABELS
        .iter()
        .find(|(label, _)| hints.contains(label))
        .map(|(_, mode)| *mode)
        // Older versions print no label in manual mode, only this hint.
        .or_else(|| hints.contains("? for shortcuts").then_some("manual"))?;
    Some(ModeState {
        mode,
        working: hints.contains("esc to interrupt"),
    })
}

#[derive(Debug)]
pub enum SetModeError {
    Invalid,
    /// Went round the whole cycle without meeting the mode.
    Unsupported,
    Refused(&'static str),
    Backend(CmuxError),
}

impl From<CmuxError> for SetModeError {
    fn from(e: CmuxError) -> Self {
        Self::Backend(e)
    }
}

pub async fn get_mode(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
) -> Result<Option<ModeState>, CmuxError> {
    Ok(parse_mode(&backend.read_screen_text(surface_id, SCREEN_LINES).await?))
}

/// Changes the mode, one request per surface at a time and at most [SET_TIMEOUT].
pub async fn set_mode(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    target: &str,
) -> Result<&'static str, SetModeError> {
    let Some(_switching) = claim(surface_id) else {
        return Err(SetModeError::Refused("正在切換中"));
    };
    timeout(SET_TIMEOUT, cycle_to(backend, surface_id, target))
        .await
        .unwrap_or(Err(SetModeError::Refused("切換模式逾時，請到終端確認")))
}

/// Presses Shift+Tab until `target` shows. In a permission dialog that key means
/// "allow all edits", so every press needs a fresh read of an idle input box.
async fn cycle_to(
    backend: &Arc<dyn CmuxBackend>,
    surface_id: &str,
    target: &str,
) -> Result<&'static str, SetModeError> {
    if !SETTABLE.contains(&target) {
        return Err(SetModeError::Invalid);
    }
    let start = get_mode(backend, surface_id)
        .await?
        .ok_or(SetModeError::Refused("終端現在不是輸入狀態，模式沒有切換"))?;
    let mut current = start;
    for _ in 0..MAX_PRESSES {
        if current.mode == target {
            return Ok(current.mode);
        }
        if current.working {
            return Err(SetModeError::Refused("Claude 工作中，停下來後再切換模式"));
        }
        backend
            .send_input_with_kind(surface_id, SHIFT_TAB, TerminalInputKind::Key)
            .await?;
        let mut next = None;
        for _ in 0..READS_PER_PRESS {
            sleep(READ_INTERVAL).await;
            next = get_mode(backend, surface_id).await?.filter(|n| n.mode != current.mode);
            if next.is_some() {
                break;
            }
        }
        current = next.ok_or(SetModeError::Refused("終端沒有切換模式，請到終端確認"))?;
        if current.mode == start.mode {
            return Err(SetModeError::Unsupported);
        }
    }
    Err(SetModeError::Unsupported)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Recorded from Claude Code 2.1.339 in a cmux surface; only the rule is shortened.
    fn screen(hint: &str) -> String {
        let rule = "─".repeat(60);
        format!("✻ Cooked for 2s · done 10:34 PM\n● full  $0.12  last $0.12  2s\n\n{rule}\n❯ \n{rule}\n  {hint}")
    }

    #[test]
    fn reads_every_recorded_label() {
        for (hint, mode, working) in [
            ("⏸ manual mode on · ? for shortcuts", "manual", false),
            ("⏸ manual mode on", "manual", false),
            ("⏸ manual mode on · esc to interrupt", "manual", true),
            ("⏵⏵ accept edits on (shift+tab to cycle)", "accept_edits", false),
            ("⏵⏵ accept edits on (shift+tab to cycle) · esc to interrupt", "accept_edits", true),
            ("⏸ plan mode on (shift+tab to cycle)", "plan", false),
            ("⏵⏵ auto mode on (shift+tab to cycle)", "auto", false),
            ("? for shortcuts", "manual", false),
        ] {
            assert_eq!(parse_mode(&screen(hint)), Some(ModeState { mode, working }), "{hint}");
        }
    }

    #[test]
    fn unknown_hint_or_open_dialog_has_no_mode() {
        assert_eq!(parse_mode(&screen("Press ctrl+c again to exit")), None);
        let rule = "─".repeat(60);
        let menu = format!("{}\n{rule}\n Edit file\n\n Make this edit?\n ❯ 1. Yes\n   2. Yes, allow all edits (shift+tab)\n   3. No", screen("⏸ manual mode on"));
        assert_eq!(parse_mode(&menu), None);
        // The label only counts below the input box, not in the conversation.
        assert_eq!(parse_mode(&format!("⏵⏵ auto mode on\n{}", screen("hello"))), None);
    }
}
