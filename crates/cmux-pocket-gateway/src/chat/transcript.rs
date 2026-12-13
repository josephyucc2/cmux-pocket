//! Claude Code transcript (JSONL) parsing and bounded tail / incremental reads.
//!
//! Transcripts can be over a gigabyte with multi-megabyte lines, so nothing here
//! ever reads a whole file. The format drifts: unknown types, broken lines and
//! missing fields are skipped, never reported.

use serde_json::{json, Value};
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::os::unix::fs::MetadataExt;
use std::path::Path;

pub const TAIL_BYTES: u64 = 8 << 20;
pub const WIDE_TAIL_BYTES: u64 = 64 << 20;
pub const MAX_ITEMS: usize = 3_000;
/// Tool details older than this many items are shortened: agentic turns hold
/// hundreds of tool calls, which would otherwise crowd out the conversation.
const FULL_DETAIL_ITEMS: usize = 200;
const OLD_DETAIL_LIMIT: usize = 200;
/// A tail with fewer user/assistant messages than this is read again, wider.
const MIN_MESSAGES: usize = 20;
pub const MAX_ITEMS_BYTES: usize = 1_000_000;
/// One incremental read takes at most this much; the rest follows on later polls.
pub const INCREMENT_BYTES: u64 = 1 << 20;
const TEXT_LIMIT: usize = 20_000;
/// Compaction summaries run 9k–21k chars and are sent whole; this only bounds a malformed one.
const SUMMARY_LIMIT: usize = 200_000;
const DETAIL_LIMIT: usize = 4_000;

/// Prefixes of user "text" that is really harness output rather than typing.
const SKIPPED_USER_PREFIXES: &[&str] = &[
    "<local-command-",
    "<bash-stdout",
    "<bash-stderr",
    "<task-notification",
    "<system-reminder",
    "<artifact-content-authored-by-others",
    "[Request interrupted",
];

pub(super) fn truncate_chars(s: &str, max: usize) -> String {
    match s.char_indices().nth(max) {
        Some((i, _)) => s[..i].to_string(),
        None => s.to_string(),
    }
}

fn between<'a>(s: &'a str, open: &str, close: &str) -> Option<&'a str> {
    let start = s.find(open)? + open.len();
    let end = s[start..].find(close)? + start;
    Some(&s[start..end])
}

/// Returns the visible user text, or `None` when it is not something the user typed.
fn user_text(s: &str, origin_kind: Option<&str>) -> Option<String> {
    let text = match origin_kind {
        Some("human") => s.trim().to_string(),
        Some(_) => return None,
        None => {
            let t = s.trim();
            if let Some(name) = between(t, "<command-name>", "</command-name>") {
                let name = name.trim();
                let args = between(t, "<command-args>", "</command-args>")
                    .unwrap_or("")
                    .trim();
                let name = if name.starts_with('/') {
                    name.to_string()
                } else {
                    format!("/{name}")
                };
                if args.is_empty() {
                    name
                } else {
                    format!("{name} {args}")
                }
            } else if let Some(cmd) = between(t, "<bash-input>", "</bash-input>") {
                format!("! {}", cmd.trim())
            } else if SKIPPED_USER_PREFIXES.iter().any(|p| t.starts_with(p)) {
                return None;
            } else {
                t.to_string()
            }
        }
    };
    (!text.is_empty()).then(|| truncate_chars(&text, TEXT_LIMIT))
}

fn flag(v: &Value, key: &str) -> bool {
    v.get(key).and_then(Value::as_bool) == Some(true)
}

/// Text of a tool_result `content` (string or block array).
fn tool_result_text(content: &Value) -> String {
    match content {
        Value::String(s) => s.clone(),
        Value::Array(blocks) => blocks
            .iter()
            .filter_map(|b| match b.get("type").and_then(Value::as_str) {
                Some("text") => b.get("text").and_then(Value::as_str).map(str::to_string),
                Some("image") => Some("[圖片]".to_string()),
                _ => None,
            })
            .collect::<Vec<_>>()
            .join("\n"),
        _ => String::new(),
    }
}

fn base_name(path: &str) -> &str {
    path.rsplit('/').next().unwrap_or(path)
}

fn tool_summary(name: &str, input: &Value) -> String {
    let field = |k: &str| {
        input
            .get(k)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
    };
    match name {
        "REPL" => field("description").unwrap_or(name).to_string(),
        "Bash" => match field("description") {
            Some(d) => d.to_string(),
            None => match field("command") {
                Some(c) => truncate_chars(&c.replace(['\n', '\r'], " "), 60),
                None => name.to_string(),
            },
        },
        "Read" | "Edit" | "MultiEdit" | "Write" => field("file_path")
            .map(|p| base_name(p).to_string())
            .unwrap_or_else(|| name.to_string()),
        _ => name.to_string(),
    }
}

fn tool_input_text(name: &str, input: &Value) -> String {
    let pick = |keys: &[&str]| {
        keys.iter()
            .find_map(|k| input.get(*k).and_then(Value::as_str))
            .map(str::to_string)
    };
    let text = match name {
        "Bash" => pick(&["command"]),
        "REPL" => pick(&["code", "script"]),
        _ => None,
    };
    truncate_chars(
        &text.unwrap_or_else(|| serde_json::to_string_pretty(input).unwrap_or_default()),
        DETAIL_LIMIT,
    )
}

/// Claude Code writes `[Image: source: <path>]` as a meta line right after a
/// prompt whose image it read from a file.
fn image_source(content: &Value) -> Option<&str> {
    let t = match content {
        Value::String(s) => s.as_str(),
        Value::Array(b) if b.len() == 1 => b[0].get("text")?.as_str()?,
        _ => return None,
    };
    let path = t.trim().strip_prefix("[Image: source: ")?.strip_suffix(']')?;
    (!path.is_empty()).then_some(path)
}

/// Drops the `[Image #N]` placeholders Claude Code puts where an image was pasted.
fn strip_image_tags(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(i) = rest.find("[Image #") {
        let tail = &rest[i + 8..];
        let digits = tail.bytes().take_while(u8::is_ascii_digit).count();
        if digits > 0 && tail[digits..].starts_with(']') {
            out.push_str(&rest[..i]);
            rest = &tail[digits + 1..];
        } else {
            out.push_str(&rest[..i + 8]);
            rest = tail;
        }
    }
    out.push_str(rest);
    out.trim().to_string()
}

/// The text Claude Code continues from after `/compact` or an automatic compaction.
fn compact_summary_item(v: &Value, prefix: &str) -> Option<Value> {
    let text = tool_result_text(&v["message"]["content"]);
    let text = text.trim();
    if text.is_empty() {
        return None;
    }
    let mut item = json!({"id": format!("{prefix}:0"), "kind": "compactSummary", "text": truncate_chars(text, SUMMARY_LIMIT)});
    if let Some(ts) = v.get("timestamp").and_then(Value::as_str) {
        item["timestamp"] = json!(ts);
    }
    Some(item)
}

/// `line_id` is `o<byte offset>` of the line; image refs point back at it so
/// the phone can fetch the inline (base64) data later with `chat.image`.
fn user_items(v: &Value, prefix: &str, line_id: &str) -> Vec<Value> {
    if flag(v, "isCompactSummary") {
        return compact_summary_item(v, prefix).into_iter().collect();
    }
    let meta = flag(v, "isMeta");
    if meta {
        if let Some(path) = image_source(&v["message"]["content"]) {
            return vec![json!({"kind": IMAGE_SOURCE, "path": path})];
        }
    }
    let origin = v
        .get("origin")
        .and_then(|o| o.get("kind"))
        .and_then(Value::as_str);
    let content = &v["message"]["content"];
    let mut items = Vec::new();
    match content {
        Value::String(s) => {
            if !meta {
                if let Some(text) = user_text(s, origin) {
                    items.push(json!({"id": format!("{prefix}:0"), "kind": "user", "text": text}));
                }
            }
        }
        Value::Array(blocks) => {
            let mut texts = Vec::new();
            let mut raw_text_blocks = 0;
            let mut has_image = false;
            let mut images = Vec::new();
            let mut first = None;
            let mut results = Vec::new();
            for (i, b) in blocks.iter().enumerate() {
                match b.get("type").and_then(Value::as_str) {
                    Some("text") => {
                        raw_text_blocks += 1;
                        first.get_or_insert(i);
                        if let Some(t) = b.get("text").and_then(Value::as_str) {
                            texts.extend(user_text(t, origin));
                        }
                    }
                    Some("image") => {
                        has_image = true;
                        first.get_or_insert(i);
                        if b["source"]["type"].as_str() == Some("base64") {
                            images.push(json!({"ref": format!("{line_id}:{i}")}));
                        }
                    }
                    Some("tool_result") => {
                        let full = tool_result_text(&b["content"]);
                        results.push(json!({
                            "id": format!("{prefix}:{i}"),
                            "kind": "tool_result",
                            "tool_id": b.get("tool_use_id").and_then(Value::as_str).unwrap_or(""),
                            "ok": !flag(b, "is_error"),
                            "lines": full.lines().count(),
                            "text": truncate_chars(&full, DETAIL_LIMIT),
                        }));
                    }
                    _ => {}
                }
            }
            let text = if !images.is_empty() {
                Some(strip_image_tags(&texts.join("\n")))
            } else if !texts.is_empty() {
                Some(texts.join("\n"))
            } else if raw_text_blocks == 0 && has_image && matches!(origin, None | Some("human")) {
                Some("[圖片]".to_string())
            } else {
                None
            };
            if let (false, Some(text)) = (meta, text) {
                let mut item = json!({
                    "id": format!("{prefix}:{}", first.unwrap_or(0)),
                    "kind": "user",
                    "text": text,
                });
                if !images.is_empty() && matches!(origin, None | Some("human")) {
                    item["images"] = Value::Array(images);
                }
                items.push(item);
            }
            items.extend(results);
        }
        _ => {}
    }
    items
}

/// Claude Code's progress summary ("… · summary" in the terminal) is a thinking block whose signature,
/// a base64 protobuf, names its kind near the start: "narration" instead of "thinking".
fn is_narration(signature: &str) -> bool {
    use base64::Engine;
    // 64 chars are whole base64 groups; a non-ASCII cut or bad base64 is an ordinary thinking block.
    let head = signature.get(..64).unwrap_or(signature).trim_end_matches('=');
    base64::engine::general_purpose::STANDARD_NO_PAD
        .decode(head)
        .is_ok_and(|bytes| bytes.windows(9).any(|w| w == b"narration"))
}

fn assistant_items(v: &Value, prefix: &str) -> Vec<Value> {
    let content = &v["message"]["content"];
    if let Some(s) = content.as_str() {
        return if s.trim().is_empty() {
            vec![]
        } else {
            vec![json!({"id": format!("{prefix}:0"), "kind": "text", "text": truncate_chars(s, TEXT_LIMIT)})]
        };
    }
    let seconds = v
        .get("thinkingDurationMs")
        .and_then(Value::as_f64)
        .map(|ms| ((ms / 1000.0).round() as u64).max(1));
    let mut items = Vec::new();
    for (i, b) in content.as_array().into_iter().flatten().enumerate() {
        let id = format!("{prefix}:{i}");
        match b.get("type").and_then(Value::as_str) {
            Some("thinking") => {
                let text = b.get("thinking").and_then(Value::as_str).unwrap_or("");
                if !text.trim().is_empty() && is_narration(b.get("signature").and_then(Value::as_str).unwrap_or("")) {
                    items.push(json!({"id": id, "kind": "narration", "text": truncate_chars(text, TEXT_LIMIT)}));
                    continue;
                }
                let mut item = json!({"id": id, "kind": "thinking"});
                if let Some(s) = seconds {
                    item["seconds"] = json!(s);
                }
                match b.get("thinking").and_then(Value::as_str) {
                    Some(t) if !t.trim().is_empty() => {
                        item["text"] = json!(truncate_chars(t, DETAIL_LIMIT))
                    }
                    _ => {}
                }
                items.push(item);
            }
            Some("text") => match b.get("text").and_then(Value::as_str) {
                Some(t) if !t.trim().is_empty() => {
                    items.push(json!({"id": id, "kind": "text", "text": truncate_chars(t, TEXT_LIMIT)}))
                }
                _ => {}
            },
            Some("tool_use") => {
                let name = b.get("name").and_then(Value::as_str).unwrap_or("tool");
                let input = b.get("input").cloned().unwrap_or(Value::Null);
                let mut item = json!({
                    "id": id,
                    "kind": "tool",
                    "tool_id": b.get("id").and_then(Value::as_str).unwrap_or(""),
                    "name": name,
                    "summary": tool_summary(name, &input),
                    "input": tool_input_text(name, &input),
                });
                if let Some(diff) = super::diff::tool_diff(name, &input) {
                    // The diff carries the content; the path alone keeps apps without diffs from getting it twice.
                    item["input"] = json!(input.get("file_path").and_then(Value::as_str).unwrap_or(""));
                    item["diff"] = diff;
                }
                items.push(item);
            }
            _ => {}
        }
    }
    items
}

fn queued_items(v: &Value, prefix: &str) -> Vec<Value> {
    let a = &v["attachment"];
    let origin = a
        .get("origin")
        .and_then(|o| o.get("kind"))
        .and_then(Value::as_str);
    if a.get("type").and_then(Value::as_str) != Some("queued_command")
        || a.get("commandMode").and_then(Value::as_str) != Some("prompt")
        || flag(a, "isMeta")
        || flag(v, "isMeta")
        || !matches!(origin, None | Some("human"))
    {
        return vec![];
    }
    let raw = tool_result_text(&a["prompt"]);
    user_text(&raw, origin)
        .map(|text| vec![json!({"id": format!("{prefix}:0"), "kind": "user", "text": text})])
        .unwrap_or_default()
}

/// Parses one JSONL line into zero or more chat items. `fallback_id` names the
/// line when it has no `uuid` (callers pass its byte offset).
pub fn parse_line(line: &str, fallback_id: &str) -> Vec<Value> {
    let Ok(v) = serde_json::from_str::<Value>(line) else {
        return vec![];
    };
    if flag(&v, "isSidechain") {
        return vec![];
    }
    let prefix = v
        .get("uuid")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .unwrap_or(fallback_id);
    match v.get("type").and_then(Value::as_str) {
        Some("user") => user_items(&v, prefix, fallback_id),
        Some("assistant") => assistant_items(&v, prefix),
        Some("attachment") => queued_items(&v, prefix),
        _ => vec![],
    }
}

/// Result of one transcript read.
#[derive(Debug, Default)]
pub struct ReadOut {
    pub items: Vec<Value>,
    /// Byte offset just past the last complete line that was read.
    pub offset: u64,
    /// The caller must replace what it has instead of appending.
    pub reset: bool,
    /// Inode of the file that was read (0 when missing), to notice replacement.
    pub file_id: u64,
    /// (model id, effort) of the newest assistant message in this read.
    pub model: Option<(String, Option<String>)>,
}

/// Where a previous read stopped: the file it read and the byte offset.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Cursor {
    pub file_id: u64,
    pub offset: u64,
}

/// Parses complete lines of `buf` (which starts at file offset `base`);
/// returns the items and the offset past the last newline.
fn parse_buffer(buf: &[u8], base: u64, skip_first_partial: bool) -> (Vec<Value>, u64) {
    let Some(last_nl) = buf.iter().rposition(|b| *b == b'\n') else {
        return (vec![], base);
    };
    let mut start = 0;
    if skip_first_partial {
        match buf[..=last_nl].iter().position(|b| *b == b'\n') {
            Some(i) => start = i + 1,
            None => return (vec![], base + last_nl as u64 + 1),
        }
    }
    let mut items: Vec<Value> = Vec::new();
    let mut pos = start;
    while pos <= last_nl {
        let end = pos + buf[pos..].iter().position(|b| *b == b'\n').unwrap_or(0);
        if let Ok(line) = std::str::from_utf8(&buf[pos..end]) {
            items.extend(parse_line(line, &format!("o{}", base + pos as u64)));
        }
        pos = end + 1;
    }
    (attach_image_sources(items), base + last_nl as u64 + 1)
}

/// Model and effort of the newest main-thread reply; broken or partial lines are skipped.
fn last_model(buf: &[u8]) -> Option<(String, Option<String>)> {
    buf.rsplit(|b| *b == b'\n').find_map(|line| {
        let line = std::str::from_utf8(line).ok().filter(|l| l.contains("\"assistant\""))?;
        let v: Value = serde_json::from_str(line).ok()?;
        if v["type"] != "assistant" || flag(&v, "isSidechain") {
            return None;
        }
        // API errors are written as assistant messages from the model "<synthetic>".
        let model = v["message"]["model"].as_str().filter(|m| !m.starts_with('<'))?;
        Some((model.to_string(), v["effort"].as_str().map(str::to_string)))
    })
}

/// Internal marker kind: a `[Image: source: ..]` line, merged into the prompt before it.
const IMAGE_SOURCE: &str = "image_source";

/// Gives each inline image of a prompt the file path Claude Code read it from,
/// in order. shortcut: a source line in the next incremental read than its
/// prompt is dropped (the image still loads by ref); both are written together.
fn attach_image_sources(items: Vec<Value>) -> Vec<Value> {
    let mut out: Vec<Value> = Vec::with_capacity(items.len());
    let mut target: Option<usize> = None;
    for item in items {
        if item["kind"] != IMAGE_SOURCE {
            if item["kind"] == "user" {
                target = item.get("images").map(|_| out.len());
            }
            out.push(item);
            continue;
        }
        let Some(t) = target else { continue };
        if let Some(Value::Array(images)) = out[t].get_mut("images") {
            if let Some(img) = images.iter_mut().find(|i| i.get("path").is_none()) {
                img["path"] = item["path"].clone();
            }
        }
    }
    out
}

/// Longest transcript line [image_block] will read (a 10 MB image is ~14 MB base64).
const MAX_IMAGE_LINE: u64 = 16 << 20;

/// Decodes the inline image `ref` (`o<line offset>:<block index>`, from a user
/// item's `images`) out of the transcript. Returns (media type, bytes).
pub fn image_block(path: &Path, image_ref: &str, max_bytes: u64) -> Result<(String, Vec<u8>), String> {
    let bad = || "image not found".to_string();
    let (off, index) = image_ref
        .strip_prefix('o')
        .and_then(|r| r.split_once(':'))
        .and_then(|(o, i)| Some((o.parse::<u64>().ok()?, i.parse::<usize>().ok()?)))
        .ok_or_else(bad)?;
    let mut file = File::open(path).map_err(|_| bad())?;
    let len = file.metadata().map_err(|_| bad())?.len();
    if off >= len || (off > 0 && read_range(&mut file, off - 1, off).map_err(|_| bad())?.first() != Some(&b'\n')) {
        return Err(bad());
    }
    let buf = read_range(&mut file, off, len.min(off + MAX_IMAGE_LINE)).map_err(|_| bad())?;
    let end = buf.iter().position(|b| *b == b'\n').ok_or_else(bad)?;
    let v: Value = serde_json::from_slice(&buf[..end]).map_err(|_| bad())?;
    if v["type"] != "user" || flag(&v, "isSidechain") {
        return Err(bad());
    }
    let src = &v["message"]["content"][index]["source"];
    if v["message"]["content"][index]["type"] != "image" || src["type"] != "base64" {
        return Err(bad());
    }
    let data = src["data"].as_str().ok_or_else(bad)?;
    if data.len() as u64 > max_bytes / 3 * 4 + 4 {
        return Err("image too large".to_string());
    }
    use base64::Engine;
    let bytes = base64::engine::general_purpose::STANDARD.decode(data).map_err(|_| bad())?;
    if bytes.len() as u64 > max_bytes {
        return Err("image too large".to_string());
    }
    let mime = src["media_type"].as_str().unwrap_or("image/png").to_string();
    Ok((mime, bytes))
}

fn read_range(file: &mut File, from: u64, to: u64) -> io::Result<Vec<u8>> {
    file.seek(SeekFrom::Start(from))?;
    let mut buf = Vec::with_capacity((to - from) as usize);
    file.take(to - from).read_to_end(&mut buf)?;
    Ok(buf)
}

/// Keeps the newest items within the count and serialized-size caps.
fn newest_within_caps(mut items: Vec<Value>) -> Vec<Value> {
    let old = items.len().saturating_sub(FULL_DETAIL_ITEMS);
    for item in &mut items[..old] {
        let field = match item["kind"].as_str() {
            Some("tool") => {
                // Old diffs keep their +N −M; the lines go, counted in `more`.
                if let Some(diff) = item.get_mut("diff").and_then(Value::as_object_mut) {
                    let sent = diff.remove("lines").and_then(|l| l.as_array().map(|l| l.iter().filter(|s| *s != "@").count()));
                    let more = diff.get("more").and_then(Value::as_u64).unwrap_or(0) + sent.unwrap_or(0) as u64;
                    if more > 0 {
                        diff.insert("more".into(), json!(more));
                    }
                }
                "input"
            }
            Some("tool_result") => "text",
            _ => continue,
        };
        item[field] = json!(truncate_chars(item[field].as_str().unwrap_or(""), OLD_DETAIL_LIMIT));
    }
    let mut total = 0;
    let mut keep = 0;
    for item in items.iter().rev().take(MAX_ITEMS) {
        total += item.to_string().len();
        if total > MAX_ITEMS_BYTES && keep > 0 {
            break;
        }
        keep += 1;
    }
    items[items.len() - keep..].to_vec()
}

fn read_tail(file: &mut File, len: u64) -> io::Result<ReadOut> {
    let mut window = TAIL_BYTES;
    loop {
        let start = len.saturating_sub(window);
        let buf = read_range(file, start, len)?;
        let (items, offset) = parse_buffer(&buf, start, start > 0);
        let messages = items
            .iter()
            .filter(|i| matches!(i["kind"].as_str(), Some("user" | "text")))
            .count();
        if messages >= MIN_MESSAGES || start == 0 || window >= WIDE_TAIL_BYTES {
            return Ok(ReadOut {
                items: newest_within_caps(items),
                offset,
                reset: true,
                file_id: 0,
                model: last_model(&buf),
            });
        }
        window = WIDE_TAIL_BYTES;
    }
}

/// Reads a transcript. With `after` (the cursor of a previous read) only newer
/// complete lines are returned, at most [INCREMENT_BYTES] at a time. The cursor
/// is stale when the file was replaced (other inode, or the offset no longer
/// follows a newline), shrank, or the reader fell more than the tail window
/// behind; then it falls back to a reset read of the file tail. A missing file
/// reads as empty.
pub fn read_chat(path: &Path, after: Option<Cursor>) -> io::Result<ReadOut> {
    let mut file = match File::open(path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            let unchanged = after.is_some_and(|c| c.file_id == 0 && c.offset == 0);
            return Ok(ReadOut {
                reset: !unchanged,
                ..Default::default()
            });
        }
        Err(e) => return Err(e),
    };
    let meta = file.metadata()?;
    let (len, file_id) = (meta.len(), meta.ino());
    let mut out = match after {
        Some(c) if c.file_id == file_id && c.offset <= len && len - c.offset <= TAIL_BYTES => {
            match read_increment(&mut file, c.offset, len)? {
                Some(out) => out,
                None => read_tail(&mut file, len)?,
            }
        }
        _ => read_tail(&mut file, len)?,
    };
    out.file_id = file_id;
    Ok(out)
}

/// `None` when the cursor turns out not to sit on a line boundary, or one line
/// is too long to ever finish within the tail window.
fn read_increment(file: &mut File, off: u64, len: u64) -> io::Result<Option<ReadOut>> {
    if off > 0 && read_range(file, off - 1, off)?.first() != Some(&b'\n') {
        return Ok(None);
    }
    let mut end = len.min(off + INCREMENT_BYTES);
    let mut buf = read_range(file, off, end)?;
    if end < len && !buf.contains(&b'\n') {
        // A single multi-megabyte line: read through it in one go.
        end = len.min(off + TAIL_BYTES);
        buf = read_range(file, off, end)?;
        if end < len && !buf.contains(&b'\n') {
            return Ok(None);
        }
    }
    let (items, offset) = parse_buffer(&buf, off, false);
    Ok(Some(ReadOut {
        items,
        offset,
        reset: false,
        file_id: 0,
        model: last_model(&buf[..(offset - off) as usize]),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn line(v: Value) -> String {
        format!("{v}\n")
    }

    fn user(uuid: &str, content: Value) -> Value {
        json!({"type":"user","uuid":uuid,"message":{"role":"user","content":content}})
    }

    #[test]
    fn model_comes_from_the_newest_main_thread_reply() {
        let reply = |model: &str, side: bool| line(json!({"type":"assistant","isSidechain":side,"effort":"high","message":{"model":model,"content":[]}}));
        let buf = [
            reply("claude-haiku-5-5", false),
            reply("claude-opus-5-5", false),
            reply("claude-sonnet-5-5", true),
            reply("<synthetic>", false),
            line(user("u", json!("assistant"))),
            "{\"type\":\"assistant\",".into(),
        ]
        .concat();
        assert_eq!(last_model(buf.as_bytes()), Some(("claude-opus-5-5".into(), Some("high".into()))));
        assert_eq!(last_model(b""), None);
    }

    fn kinds(items: &[Value]) -> Vec<&str> {
        items.iter().map(|i| i["kind"].as_str().unwrap()).collect()
    }

    #[test]
    fn user_string_and_blocks() {
        let items = parse_line(&user("u1", json!("hello")).to_string(), "x");
        assert_eq!(items, vec![json!({"id":"u1:0","kind":"user","text":"hello"})]);

        let blocks = json!([{"type":"image"},{"type":"text","text":"look"}]);
        let items = parse_line(&user("u2", blocks).to_string(), "x");
        assert_eq!(items[0]["text"], "look");
        assert_eq!(items[0]["id"], "u2:0");

        let items = parse_line(&user("u3", json!([{"type":"image"}])).to_string(), "x");
        assert_eq!(items[0]["text"], "[圖片]");
    }

    #[test]
    fn inline_images_become_refs_with_source_paths() {
        let img = |d: &str| json!({"type":"image","source":{"type":"base64","media_type":"image/png","data":d}});
        let mut prompt = user("u9", json!([{"type":"text","text":"[Image #1] ok [Image #2]"}, img("QUJD"), img("REVG")]));
        prompt["origin"] = json!({"kind":"human"});
        let mut src = user("m1", json!([{"type":"text","text":"[Image: source: /up/a.png]"}]));
        src["isMeta"] = json!(true);
        let buf = format!("{}{}", line(prompt.clone()), line(src));
        let (items, _) = parse_buffer(buf.as_bytes(), 0, false);
        assert_eq!(items.len(), 1);
        assert_eq!(items[0]["text"], "ok");
        assert_eq!(items[0]["images"], json!([{"ref":"o0:1","path":"/up/a.png"},{"ref":"o0:2"}]));
        let raw = items[0].to_string();
        assert!(!raw.contains("QUJD") && !raw.contains("REVG"), "base64 must not reach the phone");

        let path = temp_file("imgref");
        std::fs::write(&path, format!("{{\"type\":\"x\"}}\n{}", line(prompt))).unwrap();
        let first = std::fs::read(&path).unwrap().iter().position(|b| *b == b'\n').unwrap() + 1;
        let (mime, bytes) = image_block(&path, &format!("o{first}:2"), 1 << 20).unwrap();
        assert_eq!((mime.as_str(), bytes.as_slice()), ("image/png", &b"DEF"[..]));
        assert!(image_block(&path, &format!("o{first}:0"), 1 << 20).is_err()); // text block
        assert!(image_block(&path, &format!("o{}:1", first + 1), 1 << 20).is_err()); // not a line start
        assert!(image_block(&path, "o0:1", 1 << 20).is_err()); // not a user line
        assert!(image_block(&path, "x", 1 << 20).is_err());
        assert_eq!(image_block(&path, &format!("o{first}:1"), 1).unwrap_err(), "image too large");
        std::fs::remove_file(path).ok();
    }

    #[test]
    fn strips_only_image_tags() {
        assert_eq!(strip_image_tags("[Image #1]好"), "好");
        assert_eq!(strip_image_tags("a [Image #x] [Image #12]"), "a [Image #x]");
    }

    #[test]
    fn skips_sidechain_meta_unknown_and_broken() {
        let mut side = user("s", json!("hi"));
        side["isSidechain"] = json!(true);
        assert!(parse_line(&side.to_string(), "x").is_empty());
        let mut meta = user("m", json!("hi"));
        meta["isMeta"] = json!(true);
        assert!(parse_line(&meta.to_string(), "x").is_empty());
        // api-request-blob carries a message field but is not a message
        let blob = json!({"type":"api-request-blob","message":{"content":"secret"}});
        assert!(parse_line(&blob.to_string(), "x").is_empty());
        assert!(parse_line(r#"{"type":"queue-operation"}"#, "x").is_empty());
        assert!(parse_line("{broken", "x").is_empty());
        assert!(parse_line(r#"{"type":"user"}"#, "x").is_empty());
    }

    fn summary(uuid: &str, content: Value) -> Value {
        let mut v = user(uuid, content);
        v["isCompactSummary"] = json!(true);
        v["isVisibleInTranscriptOnly"] = json!(true);
        v["timestamp"] = json!("2026-12-04T09:43:09.885Z");
        v
    }

    #[test]
    fn compact_summary_is_sent_whole() {
        let long = format!("This session is being continued from a previous conversation.\n\n{}", "摘".repeat(TEXT_LIMIT + 5));
        let items = parse_line(&summary("c1", json!(long)).to_string(), "x");
        assert_eq!(items.len(), 1);
        assert_eq!(items[0]["id"], "c1:0");
        assert_eq!(items[0]["kind"], "compactSummary");
        assert_eq!(items[0]["timestamp"], "2026-12-04T09:43:09.885Z");
        assert_eq!(items[0]["text"], long.as_str());

        // content blocks: text parts are joined, other blocks dropped
        let blocks = json!([{"type":"text","text":"part one"},{"type":"tool_use","id":"t"},{"type":"text","text":"part two"}]);
        let items = parse_line(&summary("c2", blocks).to_string(), "x");
        assert_eq!(items[0]["text"], "part one\npart two");

        // without a timestamp the field is left out; an empty summary is dropped
        let mut bare = summary("c3", json!("s"));
        bare.as_object_mut().unwrap().remove("timestamp");
        assert!(parse_line(&bare.to_string(), "x")[0].get("timestamp").is_none());
        assert!(parse_line(&summary("c4", json!("  ")).to_string(), "x").is_empty());
        assert!(parse_line(&summary("c5", json!([])).to_string(), "x").is_empty());
    }

    #[test]
    fn every_compaction_is_kept_and_increments_send_only_new_ones() {
        let path = temp_file("compact");
        let first = format!(
            "{}{}{}",
            line(user("u1", json!("hi"))),
            line(summary("c1", json!("first summary"))),
            line(user("u2", json!("again"))),
        );
        std::fs::write(&path, &first).unwrap();
        let out = read_chat(&path, None).unwrap();
        assert_eq!(kinds(&out.items), ["user", "compactSummary", "user"]);
        let cur = Cursor { file_id: out.file_id, offset: out.offset };

        let mut f = std::fs::OpenOptions::new().append(true).open(&path).unwrap();
        f.write_all(line(summary("c2", json!([{"type":"text","text":"second summary"}]))).as_bytes()).unwrap();
        let next = read_chat(&path, Some(cur)).unwrap();
        assert!(!next.reset);
        assert_eq!(next.items, vec![json!({"id":"c2:0","kind":"compactSummary","text":"second summary","timestamp":"2026-12-04T09:43:09.885Z"})]);

        let all = read_chat(&path, None).unwrap();
        let texts: Vec<_> = all.items.iter().filter(|i| i["kind"] == "compactSummary").map(|i| i["text"].as_str().unwrap()).collect();
        assert_eq!(texts, ["first summary", "second summary"]);
        std::fs::remove_file(path).ok();
    }

    #[test]
    fn meta_user_keeps_tool_results() {
        let mut v = user(
            "m",
            json!([{"type":"tool_result","tool_use_id":"t1","content":"a\nb","is_error":true}]),
        );
        v["isMeta"] = json!(true);
        let items = parse_line(&v.to_string(), "x");
        assert_eq!(items.len(), 1);
        assert_eq!(items[0]["kind"], "tool_result");
        assert_eq!(items[0]["ok"], false);
        assert_eq!(items[0]["lines"], 2);
        assert_eq!(items[0]["tool_id"], "t1");
    }

    #[test]
    fn command_tags_and_harness_text() {
        let cmd = "<command-message>x</command-message>\n<command-name>/x</command-name>\n<command-args>y</command-args>";
        assert_eq!(parse_line(&user("a", json!(cmd)).to_string(), "x")[0]["text"], "/x y");
        let bash = "<bash-input>ls -l</bash-input>";
        assert_eq!(parse_line(&user("b", json!(bash)).to_string(), "x")[0]["text"], "! ls -l");
        for skipped in [
            "<local-command-stdout>x</local-command-stdout>",
            "<bash-stdout>x</bash-stdout>",
            "<task-notification>x",
            "<system-reminder>x",
            "[Request interrupted by user]",
        ] {
            assert!(parse_line(&user("c", json!(skipped)).to_string(), "x").is_empty());
        }
        // a user may really type markup
        assert_eq!(parse_line(&user("d", json!("<div>hi</div>")).to_string(), "x")[0]["text"], "<div>hi</div>");
        // non-human origin is dropped
        let mut peer = user("e", json!("from a peer"));
        peer["origin"] = json!({"kind":"peer"});
        assert!(parse_line(&peer.to_string(), "x").is_empty());
        let mut human = user("f", json!("<system-reminder>typed"));
        human["origin"] = json!({"kind":"human"});
        assert_eq!(parse_line(&human.to_string(), "x").len(), 1);
    }

    #[test]
    fn narration_is_told_from_thinking_by_signature() {
        // Signature heads copied from a real transcript.
        let narration = "CAQS5AYKEQgUGAI4AUIJbmFycmF0aW9uEgyoQ1Uj";
        let thinking = "CAQS0QcKEAgUGAI4AUIIdGhpbmtpbmcSDKebArU3";
        let v = json!({"type":"assistant","uuid":"a1","thinkingDurationMs":2000,"message":{"content":[
            {"type":"thinking","thinking":"A done, B next.","signature":narration},
            {"type":"thinking","thinking":"","signature":thinking},
            {"type":"thinking","thinking":"","signature":narration},
            {"type":"thinking","thinking":"plain","signature":thinking},
            {"type":"thinking","thinking":"bad","signature":"narration!! not base64"},
            {"type":"thinking","thinking":"cut","signature":format!("{}é", "A".repeat(63))},
            {"type":"thinking","thinking":"none"},
        ]}});
        let items = parse_line(&v.to_string(), "x");
        assert_eq!(kinds(&items), ["narration", "thinking", "thinking", "thinking", "thinking", "thinking", "thinking"]);
        assert_eq!(items[0], json!({"id":"a1:0","kind":"narration","text":"A done, B next."}));
        assert!(items[1].get("text").is_none() && items[2].get("text").is_none());
        assert_eq!(items[1]["seconds"], 2);
        assert_eq!(items[4]["text"], "bad");
        // The marker is found in a full-length signature too, and with padding.
        assert!(is_narration(&format!("{narration}{}", "A".repeat(200))));
        assert!(is_narration("QglubmFycmF0aW9uEg=="));
        assert!(!is_narration(""));
    }

    #[test]
    fn assistant_blocks() {
        let v = json!({"type":"assistant","uuid":"a1","thinkingDurationMs":512,"message":{"content":[
            {"type":"thinking","thinking":""},
            {"type":"text","text":"answer"},
            {"type":"tool_use","id":"tu1","name":"Bash","input":{"command":"echo hi\nthere","description":"Say hi"}},
            {"type":"tool_use","id":"tu2","name":"Read","input":{"file_path":"/a/b/c.rs"}},
            {"type":"tool_use","id":"tu3","name":"Glob","input":{"pattern":"*.rs"}},
        ]}});
        let items = parse_line(&v.to_string(), "x");
        assert_eq!(kinds(&items), ["thinking", "text", "tool", "tool", "tool"]);
        assert_eq!(items[0]["seconds"], 1);
        assert!(items[0].get("text").is_none());
        assert_eq!(items[1]["id"], "a1:1");
        assert_eq!(items[2]["summary"], "Say hi");
        assert_eq!(items[2]["input"], "echo hi\nthere");
        assert_eq!(items[3]["summary"], "c.rs");
        assert_eq!(items[4]["summary"], "Glob");
        assert!(items[4]["input"].as_str().unwrap().contains("pattern"));
    }

    #[test]
    fn file_tools_carry_a_diff_and_only_the_path_as_input() {
        let v = json!({"type":"assistant","uuid":"a1","message":{"content":[
            {"type":"tool_use","id":"tu1","name":"Edit","input":{"file_path":"/a/b/c.rs","old_string":"x\ny","new_string":"x\nz"}},
            {"type":"tool_use","id":"tu2","name":"MultiEdit","input":{"file_path":"/a/m.rs","edits":[{"old_string":"p","new_string":"q"}]}},
            {"type":"tool_use","id":"tu3","name":"Bash","input":{"command":"ls"}},
        ]}});
        let items = parse_line(&v.to_string(), "x");
        assert_eq!(items[0]["summary"], "c.rs");
        assert_eq!(items[0]["input"], "/a/b/c.rs");
        assert_eq!(items[0]["diff"], json!({"add": 1, "del": 1, "lines": [" x", "-y", "+z"]}));
        assert_eq!(items[1]["summary"], "m.rs");
        assert_eq!(items[1]["diff"]["lines"], json!(["-p", "+q"]));
        assert!(items[2].get("diff").is_none());
    }

    #[test]
    fn old_diffs_keep_counts_without_lines() {
        let edit = json!({"id": "e", "kind": "tool", "name": "Edit", "input": "/a.rs",
            "diff": {"add": 1, "del": 1, "lines": ["-a", "@", "+b"], "more": 3}});
        let mut items = vec![edit];
        items.extend((0..FULL_DETAIL_ITEMS).map(|i| json!({"id": format!("t{i}"), "kind": "text", "text": "t"})));
        let out = newest_within_caps(items);
        assert_eq!(out[0]["diff"], json!({"add": 1, "del": 1, "more": 5}));
    }

    #[test]
    fn bash_summary_falls_back_to_command() {
        let s = tool_summary("Bash", &json!({"command": "a\nb"}));
        assert_eq!(s, "a b");
        let long = "x".repeat(100);
        assert_eq!(tool_summary("Bash", &json!({"command": long})).chars().count(), 60);
        assert_eq!(tool_input_text("REPL", &json!({"script": "1+1"})), "1+1");
    }

    #[test]
    fn queued_command_counts_only_human_prompts() {
        let q = |a: Value| json!({"type":"attachment","uuid":"q1","attachment":a});
        let ok = q(json!({"type":"queued_command","prompt":[{"type":"text","text":"later"}],"commandMode":"prompt","origin":{"kind":"human"}}));
        assert_eq!(parse_line(&ok.to_string(), "x")[0]["text"], "later");
        let no_origin = q(json!({"type":"queued_command","prompt":"plain","commandMode":"prompt"}));
        assert_eq!(parse_line(&no_origin.to_string(), "x").len(), 1);
        for bad in [
            json!({"type":"queued_command","prompt":"p","commandMode":"bash"}),
            json!({"type":"queued_command","prompt":"p","commandMode":"prompt","origin":{"kind":"task-notification"}}),
            json!({"type":"queued_command","prompt":"p","commandMode":"prompt","isMeta":true}),
            json!({"type":"other"}),
        ] {
            assert!(parse_line(&q(bad).to_string(), "x").is_empty());
        }
    }

    #[test]
    fn truncates_on_char_boundaries() {
        let long = "字".repeat(25_000);
        let items = parse_line(&user("t", json!(long)).to_string(), "x");
        assert_eq!(items[0]["text"].as_str().unwrap().chars().count(), TEXT_LIMIT);
    }

    #[test]
    fn fallback_id_when_no_uuid() {
        let v = json!({"type":"user","message":{"content":"hi"}});
        assert_eq!(parse_line(&v.to_string(), "o42")[0]["id"], "o42:0");
    }

    fn cur(out: &ReadOut) -> Option<Cursor> {
        Some(Cursor {
            file_id: out.file_id,
            offset: out.offset,
        })
    }

    #[test]
    fn replaced_file_resets_even_when_longer() {
        let path = temp_file("rot.jsonl");
        std::fs::write(&path, line(user("u1", json!("old")))).unwrap();
        let first = read_chat(&path, None).unwrap();
        // a new file renamed over the old path, longer than the old cursor
        let tmp = temp_file("rot.new");
        let fresh: String = (0..5).map(|i| line(user(&format!("n{i}"), json!("new")))).collect();
        std::fs::write(&tmp, fresh).unwrap();
        std::fs::rename(&tmp, &path).unwrap();
        let out = read_chat(&path, cur(&first)).unwrap();
        assert!(out.reset);
        assert_eq!(out.items.len(), 5);
        assert_ne!(out.file_id, first.file_id);
        // same inode but the cursor no longer sits after a newline
        let bad = Some(Cursor { file_id: out.file_id, offset: 3 });
        assert!(read_chat(&path, bad).unwrap().reset);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn increments_are_batched_to_a_megabyte() {
        let path = temp_file("batch.jsonl");
        std::fs::write(&path, line(user("u0", json!("start")))).unwrap();
        let first = read_chat(&path, None).unwrap();
        let pad = "x".repeat(100_000);
        let mut f = std::fs::OpenOptions::new().append(true).open(&path).unwrap();
        for i in 0..30 {
            f.write_all(line(user(&format!("b{i}"), json!(pad))).as_bytes()).unwrap();
        }
        let mut c = cur(&first);
        let mut got = 0;
        let mut rounds = 0;
        loop {
            let out = read_chat(&path, c).unwrap();
            assert!(!out.reset);
            assert!(out.offset - c.unwrap().offset <= INCREMENT_BYTES);
            if out.items.is_empty() {
                break;
            }
            got += out.items.len();
            rounds += 1;
            c = cur(&out);
        }
        assert_eq!(got, 30);
        assert!(rounds >= 3);
        // one line longer than a batch still gets through
        f.write_all(line(user("huge", json!("y".repeat(3 << 20)))).as_bytes()).unwrap();
        let out = read_chat(&path, c).unwrap();
        assert_eq!(out.items.len(), 1);
        std::fs::remove_file(&path).ok();
    }

    fn temp_file(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("cmux-pocket-chat-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        dir.join(name)
    }

    #[test]
    fn tail_incremental_partial_and_shrink() {
        let path = temp_file("t1.jsonl");
        let mut f = File::create(&path).unwrap();
        f.write_all(line(user("u1", json!("one"))).as_bytes()).unwrap();
        // second line is still being written (no newline)
        let second = line(user("u2", json!("two")));
        f.write_all(&second.as_bytes()[..10]).unwrap();

        let first = read_chat(&path, None).unwrap();
        assert!(first.reset);
        assert_eq!(first.items.len(), 1);

        f.write_all(&second.as_bytes()[10..]).unwrap();
        let inc = read_chat(&path, cur(&first)).unwrap();
        assert!(!inc.reset);
        assert_eq!(inc.items.len(), 1);
        assert_eq!(inc.items[0]["text"], "two");
        assert!(inc.offset > first.offset);

        let none = read_chat(&path, cur(&inc)).unwrap();
        assert!(none.items.is_empty() && !none.reset);

        // file shrank (new session reused the path)
        std::fs::write(&path, line(user("u9", json!("fresh")))).unwrap();
        let reset = read_chat(&path, cur(&inc)).unwrap();
        assert!(reset.reset);
        assert_eq!(reset.items[0]["text"], "fresh");
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn missing_file_is_empty_not_an_error() {
        let path = temp_file("missing.jsonl");
        let first = read_chat(&path, None).unwrap();
        assert!(first.items.is_empty() && first.reset && first.offset == 0);
        let again = read_chat(&path, cur(&first)).unwrap();
        assert!(again.items.is_empty() && !again.reset);
    }

    #[test]
    fn tail_drops_partial_first_line_and_widens() {
        let path = temp_file("big.jsonl");
        let mut f = File::create(&path).unwrap();
        f.write_all(line(user("early", json!("early question"))).as_bytes()).unwrap();
        // 9 MB of lines that are not conversation (e.g. blobs) pushes the user line out of 8 MB
        let blob = line(json!({"type":"api-request-blob","pad":"x".repeat(1 << 20)}));
        for _ in 0..9 {
            f.write_all(blob.as_bytes()).unwrap();
        }
        let out = read_chat(&path, None).unwrap();
        assert_eq!(out.items.len(), 1, "widened to 64 MB to find the conversation");
        assert_eq!(out.items[0]["text"], "early question");

        // a far-behind reader gets a reset instead of a huge incremental read
        let behind = read_chat(&path, Some(Cursor { file_id: out.file_id, offset: 1 })).unwrap();
        assert!(behind.reset);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn caps_item_count() {
        let total = MAX_ITEMS + 100;
        let items: Vec<Value> = (0..total).map(|i| json!({"id": i, "kind": "text", "text": "x"})).collect();
        let kept = newest_within_caps(items);
        assert_eq!(kept.len(), MAX_ITEMS);
        assert_eq!(kept.last().unwrap()["id"], total - 1);

        let big: Vec<Value> = (0..5).map(|i| json!({"id": i, "text": "y".repeat(400_000)})).collect();
        let kept = newest_within_caps(big);
        assert_eq!(kept.len(), 2);
        assert_eq!(kept.last().unwrap()["id"], 4);
    }
}
