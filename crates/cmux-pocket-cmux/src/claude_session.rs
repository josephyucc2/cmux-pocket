//! Claude Code session lookup for one surface (`cmux sessions list`).

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// The Claude Code session currently active on a surface.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ClaudeSession {
    pub session_id: String,
    pub transcript_path: String,
    pub cwd: Option<String>,
    pub launch_working_directory: Option<String>,
}

/// Picks the active Claude session out of `cmux sessions list --json` output.
///
/// Fields may be null and the shape may drift, so anything unexpected yields `None`.
pub fn parse_claude_session(raw: &str) -> Option<ClaudeSession> {
    let value: Value = serde_json::from_str(raw).ok()?;
    let text = |v: &Value, key: &str| {
        v.get(key)
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    };
    value.get("sessions")?.as_array()?.iter().find_map(|s| {
        if s.get("active_for_surface").and_then(Value::as_bool) != Some(true)
            || s.get("agent").and_then(Value::as_str) != Some("claude")
        {
            return None;
        }
        Some(ClaudeSession {
            session_id: text(s, "session_id")?,
            transcript_path: text(s, "transcript_path")?,
            cwd: text(s, "cwd"),
            launch_working_directory: text(s, "launch_working_directory"),
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::args::{read_screen_lines_args, sessions_list_args};

    #[test]
    fn picks_active_claude_session() {
        let raw = r#"{"sessions":[
            {"active_for_surface":false,"agent":"claude","session_id":"old","transcript_path":"/t/old.jsonl"},
            {"active_for_surface":true,"agent":"codex","session_id":"cx","transcript_path":"/t/cx"},
            {"active_for_surface":true,"agent":"claude","session_id":"s1","transcript_path":"/t/s1.jsonl","cwd":"/w","launch_working_directory":null}
        ]}"#;
        let s = parse_claude_session(raw).unwrap();
        assert_eq!(s.session_id, "s1");
        assert_eq!(s.cwd.as_deref(), Some("/w"));
        assert_eq!(s.launch_working_directory, None);
    }

    #[test]
    fn missing_or_broken_yields_none() {
        assert!(parse_claude_session("not json").is_none());
        assert!(parse_claude_session(r#"{"sessions":[]}"#).is_none());
        let no_path = r#"{"sessions":[{"active_for_surface":true,"agent":"claude","session_id":"s","transcript_path":null}]}"#;
        assert!(parse_claude_session(no_path).is_none());
    }

    #[test]
    fn argv_shapes() {
        assert_eq!(
            sessions_list_args("U-1"),
            ["sessions", "list", "--surface", "U-1", "--json"]
        );
        assert_eq!(
            read_screen_lines_args("surface:3", 40),
            ["read-screen", "--surface", "surface:3", "--lines", "40"]
        );
    }
}
