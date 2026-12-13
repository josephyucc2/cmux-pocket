//! Line diffs of the file-changing tools (Edit, MultiEdit, Write): the optional `diff` field of a tool item.
//!
//! `{"add": N, "del": M, "lines": [..], "more": K}`: each line starts with its tag, `' '` unchanged,
//! `'-'` removed, `'+'` added or `'@'` (alone) for unchanged lines left out between changes.
//! `add` / `del` count the whole diff; `more` (only when cut) is how many lines were not sent.

use super::transcript::truncate_chars;
use serde_json::{json, Value};

/// Unchanged lines kept on each side of a change.
const CONTEXT: usize = 2;
const MAX_LINES: usize = 200;
const MAX_BYTES: usize = 16 << 10;
const LINE_CHARS: usize = 500;
/// Largest LCS table (old × new changed lines); 4 MB of u32.
const MAX_CELLS: usize = 1 << 20;

type Line<'a> = (char, &'a str);

fn s<'a>(v: &'a Value, k: &str) -> Option<&'a str> {
    v.get(k).and_then(Value::as_str)
}

/// The `diff` value for a tool call, or `None` for other tools and input missing its strings.
pub fn tool_diff(name: &str, input: &Value) -> Option<Value> {
    let mut lines = Vec::new();
    match name {
        "Edit" => hunks(s(input, "old_string")?, s(input, "new_string")?, &mut lines),
        "MultiEdit" => {
            for e in input.get("edits")?.as_array()? {
                hunks(s(e, "old_string")?, s(e, "new_string")?, &mut lines);
            }
        }
        "Write" => lines.extend(s(input, "content")?.lines().map(|l| ('+', l))),
        _ => return None,
    }
    Some(encode(&lines))
}

/// Appends the changes of one old → new replacement with their context; a gap line goes
/// between hunks and before this replacement's first hunk when earlier lines exist.
fn hunks<'a>(old: &'a str, new: &'a str, out: &mut Vec<Line<'a>>) {
    let ops = diff_lines(&old.lines().collect::<Vec<_>>(), &new.lines().collect::<Vec<_>>());
    let mut near = vec![false; ops.len()];
    let mut dist = usize::MAX;
    for (i, op) in ops.iter().enumerate() {
        dist = if op.0 == ' ' { dist.saturating_add(1) } else { 0 };
        near[i] = dist <= CONTEXT;
    }
    dist = usize::MAX;
    for (i, op) in ops.iter().enumerate().rev() {
        dist = if op.0 == ' ' { dist.saturating_add(1) } else { 0 };
        near[i] |= dist <= CONTEXT;
    }
    let mut prev: Option<usize> = None;
    for (i, op) in ops.iter().enumerate().filter(|(i, _)| near[*i]) {
        let skipped = match prev {
            Some(p) => p + 1 != i,
            None => out.last().is_some_and(|l| l.0 != '@'),
        };
        if skipped {
            out.push(('@', ""));
        }
        out.push(*op);
        prev = Some(i);
    }
}

/// Line diff by LCS after trimming the common head and tail; removals come before additions.
fn diff_lines<'a>(a: &[&'a str], b: &[&'a str]) -> Vec<Line<'a>> {
    let pre = a.iter().zip(b).take_while(|(x, y)| x == y).count();
    let (a, b, head) = (&a[pre..], &b[pre..], &a[..pre]);
    let suf = a.iter().rev().zip(b.iter().rev()).take_while(|(x, y)| x == y).count();
    let (a, b, tail) = (&a[..a.len() - suf], &b[..b.len() - suf], &a[a.len() - suf..]);
    let mut out: Vec<Line> = head.iter().map(|l| (' ', *l)).collect();
    let (n, m) = (a.len(), b.len());
    if n.saturating_mul(m) > MAX_CELLS {
        // shortcut: past the table cap every changed line shows as removed, then added; fine for rewrites that big.
        out.extend(a.iter().map(|l| ('-', *l)));
        out.extend(b.iter().map(|l| ('+', *l)));
    } else {
        // t[i * w + j]: LCS length of a[i..] and b[j..].
        let w = m + 1;
        let mut t = vec![0u32; (n + 1) * w];
        for i in (0..n).rev() {
            for j in (0..m).rev() {
                t[i * w + j] = if a[i] == b[j] {
                    t[(i + 1) * w + j + 1] + 1
                } else {
                    t[(i + 1) * w + j].max(t[i * w + j + 1])
                };
            }
        }
        let (mut i, mut j) = (0, 0);
        while i < n || j < m {
            if i < n && j < m && a[i] == b[j] {
                out.push((' ', a[i]));
                i += 1;
                j += 1;
            } else if i < n && (j == m || t[(i + 1) * w + j] >= t[i * w + j + 1]) {
                out.push(('-', a[i]));
                i += 1;
            } else {
                out.push(('+', b[j]));
                j += 1;
            }
        }
    }
    out.extend(tail.iter().map(|l| (' ', *l)));
    out
}

fn encode(lines: &[Line]) -> Value {
    let count = |tag| lines.iter().filter(|l| l.0 == tag).count();
    let mut sent = Vec::new();
    let mut bytes = 0;
    for (tag, text) in lines {
        let line = format!("{tag}{}", truncate_chars(text, LINE_CHARS));
        bytes += line.len();
        if sent.len() == MAX_LINES || bytes > MAX_BYTES {
            break;
        }
        sent.push(line);
    }
    let mut v = json!({"add": count('+'), "del": count('-'), "lines": sent});
    let more = lines[sent.len()..].iter().filter(|l| l.0 != '@').count();
    if more > 0 {
        v["more"] = json!(more);
    }
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edit(old: &str, new: &str) -> Value {
        tool_diff("Edit", &json!({"file_path": "/a/b.rs", "old_string": old, "new_string": new})).unwrap()
    }

    #[test]
    fn edit_marks_changed_lines_between_context() {
        let d = edit("a\nb\nc", "a\nB\nc\nd");
        assert_eq!(d, json!({"add": 2, "del": 1, "lines": [" a", "-b", "+B", " c", "+d"]}));
    }

    #[test]
    fn far_apart_changes_keep_two_context_lines_and_a_gap() {
        let old: Vec<String> = (0..12).map(|i| format!("l{i}")).collect();
        let mut new = old.clone();
        new[0] = "X".into();
        new[11] = "Y".into();
        let d = edit(&old.join("\n"), &new.join("\n"));
        assert_eq!(
            d["lines"],
            json!(["-l0", "+X", " l1", " l2", "@", " l9", " l10", "-l11", "+Y"])
        );
        assert_eq!((d["add"].as_u64(), d["del"].as_u64()), (Some(2), Some(2)));
    }

    #[test]
    fn insertion_in_the_middle_is_found_by_lcs() {
        let d = edit("a\nb\nc\nd\ne", "a\nb\nx\nc\nd\ny\ne");
        assert_eq!(d["lines"], json!([" a", " b", "+x", " c", " d", "+y", " e"]));
    }

    #[test]
    fn write_is_all_added_and_multi_edit_separates_edits() {
        let w = tool_diff("Write", &json!({"file_path": "/n.txt", "content": "one\ntwo\n"})).unwrap();
        assert_eq!(w, json!({"add": 2, "del": 0, "lines": ["+one", "+two"]}));
        let m = tool_diff(
            "MultiEdit",
            &json!({"file_path": "/m.rs", "edits": [
                {"old_string": "a", "new_string": "b"},
                {"old_string": "c", "new_string": "d", "replace_all": true},
            ]}),
        )
        .unwrap();
        assert_eq!(m["lines"], json!(["-a", "+b", "@", "-c", "+d"]));
    }

    #[test]
    fn other_tools_and_incomplete_input_have_no_diff() {
        assert!(tool_diff("Bash", &json!({"command": "ls"})).is_none());
        assert!(tool_diff("Edit", &json!({"file_path": "/a", "old_string": "x"})).is_none());
        assert!(tool_diff("MultiEdit", &json!({"edits": [{"old_string": "x"}]})).is_none());
    }

    #[test]
    fn long_diffs_are_cut_by_lines_then_by_bytes() {
        let content: String = (0..300).map(|i| format!("line {i}\n")).collect();
        let d = tool_diff("Write", &json!({"content": content})).unwrap();
        assert_eq!(d["lines"].as_array().unwrap().len(), MAX_LINES);
        assert_eq!((d["add"].as_u64(), d["more"].as_u64()), (Some(300), Some(100)));

        let wide: String = (0..100).map(|_| format!("{}\n", "x".repeat(1_000))).collect();
        let d = tool_diff("Write", &json!({"content": wide})).unwrap();
        let sent = d["lines"].as_array().unwrap();
        let bytes: usize = sent.iter().map(|l| l.as_str().unwrap().len()).sum();
        assert!(bytes <= MAX_BYTES, "{bytes}");
        assert_eq!(sent[0].as_str().unwrap().chars().count(), LINE_CHARS + 1);
        assert_eq!(d["more"].as_u64().unwrap() as usize, 100 - sent.len());

        assert!(edit("a", "b").get("more").is_none());
    }

    #[test]
    fn huge_rewrites_fall_back_to_removed_then_added() {
        let old: String = (0..1_100).map(|i| format!("o{i}\n")).collect();
        let new: String = (0..1_100).map(|i| format!("n{i}\n")).collect();
        let d = edit(&old, &new);
        assert_eq!((d["add"].as_u64(), d["del"].as_u64()), (Some(1_100), Some(1_100)));
        assert_eq!(d["lines"][0], "-o0");
    }
}
