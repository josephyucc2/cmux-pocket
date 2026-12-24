//! Index of the claude.ai artifacts mentioned in the local Claude Code transcripts, plus the user's pins.
//! Nothing here ever contacts claude.ai.

use std::cmp::Reverse;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use parking_lot::{Mutex, MutexGuard};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tracing::{info, warn};

use crate::dispatch::usage::{iso_epoch, now_secs};

const URL_PREFIX: &str = "https://claude.ai/artifact/";
const NEEDLE: &[u8] = b"claude.ai/artifact/";
const INDEX_FILE: &str = "artifact-index.json";
const PINS_FILE: &str = "artifact-pins.json";
const INDEX_VERSION: u32 = 2;
const MAX_INDEX_BYTES: u64 = 64 << 20;
const MAX_PINS_BYTES: u64 = 1 << 20;
const MAX_PINS: usize = 100;
const MAX_LISTED: usize = 300;
const MAX_LINE: usize = 8 << 20;
const MAX_TITLE_CHARS: usize = 120;
/// JSON documents nested as strings inside a transcript line.
const MAX_JSON_DEPTH: u8 = 3;
const REFRESH_EVERY: Duration = Duration::from_secs(60);
const SCAN_THREADS: usize = 4;

#[derive(Clone, Debug, Serialize, Deserialize)]
struct Item {
    title: String,
    /// Only a date the artifact itself reported.
    updated_at: Option<String>,
    last_seen: String,
    main: bool,
}

impl Item {
    fn date(&self) -> &str {
        self.updated_at.as_deref().unwrap_or(&self.last_seen)
    }
}

#[derive(Clone, Copy, Serialize, Deserialize)]
struct FileState {
    ino: u64,
    len: u64,
    mtime_ns: i64,
    /// End of the last complete line: a half-written one is read again.
    offset: u64,
}

#[derive(Default, Serialize, Deserialize)]
struct Index {
    version: u32,
    indexed_at: Option<String>,
    files: HashMap<String, FileState>,
    items: HashMap<String, Item>,
}

#[derive(Serialize, Deserialize)]
struct Pin {
    url: String,
    title: String,
    pinned_at: String,
}

#[derive(Default)]
struct State {
    loaded: bool,
    index: Index,
    scanning: bool,
    last_scan: Option<Instant>,
}

#[derive(Debug, PartialEq)]
pub enum PinError {
    /// The request is refused.
    Invalid(&'static str),
    /// The pins file could not be read or written.
    Failed(String),
}

pub struct ArtifactStore {
    /// Transcript trees; the first one is the main account's.
    roots: Vec<PathBuf>,
    support_dir: PathBuf,
    state: Mutex<State>,
    /// Held across the pins read-modify-write.
    pins_lock: Mutex<()>,
}

impl ArtifactStore {
    pub fn new(roots: Vec<PathBuf>, support_dir: PathBuf) -> Self {
        Self { roots, support_dir, state: Mutex::default(), pins_lock: Mutex::default() }
    }

    pub fn for_home(home: &Path) -> Self {
        let roots = [".claude", ".claude-b", ".claude-c", ".claude-d", ".claude-e"]
            .iter()
            .map(|d| home.join(d).join("projects"))
            .collect();
        Self::new(roots, home.join("Library/Application Support/cmux-pocket-chat"))
    }

    /// `artifacts.list` result. Starts a background scan when one is due; never waits for it.
    pub fn list(self: &Arc<Self>, query: &str) -> Value {
        let pins = self.read_pins().unwrap_or_else(|e| {
            warn!("artifacts: {e}");
            Vec::new()
        });
        let (result, due) = {
            let mut st = self.lock();
            let due = !st.scanning && st.last_scan.is_none_or(|t| t.elapsed() >= REFRESH_EVERY);
            if due {
                st.scanning = true;
                st.last_scan = Some(Instant::now());
            }
            (listing(&st, &pins, query), due)
        };
        if due {
            let store = self.clone();
            std::thread::spawn(move || store.scan());
        }
        result
    }

    /// Adds or removes a pin; returns the pinned urls, oldest pin first.
    pub fn pin(&self, url: &str, pinned: bool, title: Option<&str>) -> Result<Vec<String>, PinError> {
        if !valid_url(url) {
            return Err(PinError::Invalid("invalid artifact url"));
        }
        let _guard = self.pins_lock.lock();
        let mut pins = self.read_pins().map_err(PinError::Failed)?;
        let changed = match (pinned, pins.iter().position(|p| p.url == url)) {
            (true, None) => {
                if pins.len() >= MAX_PINS {
                    return Err(PinError::Invalid("too many pins"));
                }
                let title = self
                    .lock()
                    .index
                    .items
                    .get(url)
                    .map(|i| i.title.clone())
                    .or_else(|| title.and_then(clean_title))
                    .unwrap_or_else(|| format!("Artifact {}", &url[URL_PREFIX.len()..][..8]));
                pins.push(Pin { url: url.into(), title, pinned_at: iso(now_secs()) });
                true
            }
            (false, Some(i)) => {
                pins.remove(i);
                true
            }
            _ => false,
        };
        if changed {
            let path = self.support_dir.join(PINS_FILE);
            serde_json::to_vec(&pins)
                .map_err(io::Error::from)
                .and_then(|bytes| write_atomic(&path, &bytes))
                .map_err(|e| PinError::Failed(format!("cannot save pins: {e}")))?;
        }
        Ok(pins.into_iter().map(|p| p.url).collect())
    }

    /// A missing file is "no pins"; an unreadable one is an error so that it is never overwritten.
    fn read_pins(&self) -> Result<Vec<Pin>, String> {
        match read_capped(&self.support_dir.join(PINS_FILE), MAX_PINS_BYTES) {
            Ok(bytes) => serde_json::from_slice(&bytes).map_err(|e| format!("pins file is corrupt: {e}")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(Vec::new()),
            Err(e) => Err(format!("cannot read pins: {e}")),
        }
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        let mut st = self.state.lock();
        if !st.loaded {
            st.index = load_index(&self.support_dir.join(INDEX_FILE));
            st.loaded = true;
        }
        st
    }

    /// Reads what is new in the transcripts and saves the index. Blocking; one at a time (see `list`).
    fn scan(&self) {
        // Cleared on unwind too, or a panic would stop every later refresh.
        struct Done<'a>(&'a Mutex<State>);
        impl Drop for Done<'_> {
            fn drop(&mut self) {
                self.0.lock().scanning = false;
            }
        }
        let _done = Done(&self.state);
        let started = Instant::now();

        let mut files = Vec::new();
        let mut seen_roots = HashSet::new();
        for (i, root) in self.roots.iter().enumerate() {
            // Account dirs share one tree through symlinked roots.
            let Ok(root) = fs::canonicalize(root) else { continue };
            if seen_roots.insert(root.clone()) {
                walk(&root, i == 0, 0, &mut files);
            }
        }
        // Newest first, so partial results are the useful ones.
        files.sort_by_key(|(_, _, m)| Reverse(m.mtime()));

        let next = AtomicUsize::new(0);
        std::thread::scope(|s| {
            for _ in 0..SCAN_THREADS {
                s.spawn(|| {
                    while let Some((path, main, meta)) = files.get(next.fetch_add(1, Ordering::Relaxed)) {
                        self.scan_file(path, *main, meta);
                    }
                });
            }
        });

        let live: HashSet<&str> = files.iter().map(|(p, _, _)| p.as_str()).collect();
        let (bytes, found) = {
            let mut st = self.lock();
            st.index.files.retain(|p, _| live.contains(p.as_str()));
            st.index.indexed_at = Some(iso(now_secs()));
            (serde_json::to_vec(&st.index), st.index.items.len())
        };
        let saved = bytes
            .map_err(io::Error::from)
            .and_then(|b| write_atomic(&self.support_dir.join(INDEX_FILE), &b));
        if let Err(e) = saved {
            warn!("artifacts: cannot save the index: {e}");
        }
        info!(files = files.len(), artifacts = found, ms = started.elapsed().as_millis() as u64, "artifact scan done");
    }

    fn scan_file(&self, path: &str, main: bool, meta: &fs::Metadata) {
        let (ino, len) = (meta.ino(), meta.len());
        let mtime_ns = meta.mtime().saturating_mul(1_000_000_000).saturating_add(meta.mtime_nsec());
        let prev = self.lock().index.files.get(path).copied();
        if prev.is_some_and(|p| p.ino == ino && p.len == len && p.mtime_ns == mtime_ns) {
            return;
        }
        // A shrunk or replaced file is read from the start.
        let start = prev.filter(|p| p.ino == ino && len >= p.len.max(p.offset)).map_or(0, |p| p.offset);
        let (found, offset) = match read_new(path, start, &iso(meta.mtime())) {
            Ok(read) => read,
            Err(e) => return warn!("artifacts: cannot read a transcript: {e}"),
        };
        let mut st = self.lock();
        for (url, mut item) in found {
            item.main = main;
            merge(&mut st.index.items, url, item);
        }
        st.index.files.insert(path.to_string(), FileState { ino, len, mtime_ns, offset });
    }
}

fn listing(st: &State, pins: &[Pin], query: &str) -> Value {
    let pinned: HashSet<&str> = pins.iter().map(|p| p.url.as_str()).collect();
    let query = query.to_lowercase();
    let newest = |(url, item): &(&str, Item)| (Reverse(iso_epoch(item.date())), url.to_string());
    let mut rows: Vec<(&str, Item)> = st
        .index
        .items
        .iter()
        .filter(|(url, i)| !pinned.contains(url.as_str()) && i.title.to_lowercase().contains(&query))
        .map(|(url, i)| (url.as_str(), i.clone()))
        .collect();
    rows.sort_by_cached_key(newest);
    rows.truncate(MAX_LISTED.saturating_sub(pins.len()));
    // Pinned ones are always listed, whatever the cap or the query.
    rows.extend(pins.iter().map(|p| {
        let item = st.index.items.get(&p.url).cloned().unwrap_or_else(|| Item {
            title: p.title.clone(),
            updated_at: None,
            last_seen: p.pinned_at.clone(),
            main: true,
        });
        (p.url.as_str(), item)
    }));
    rows.sort_by_cached_key(newest);
    let artifacts: Vec<Value> = rows
        .into_iter()
        .map(|(url, i)| {
            json!({"url": url, "title": i.title, "updated_at": i.date(), "last_seen": i.last_seen,
                "source": if i.main { "main" } else { "worker" }, "pinned": pinned.contains(url)})
        })
        .collect();
    json!({
        "artifacts": artifacts,
        "pins": pins.iter().map(|p| &p.url).collect::<Vec<_>>(),
        // Refreshes too: the reply that starts one is stale, so clients must ask again.
        "scanning": st.scanning,
        "indexed_at": st.index.indexed_at,
    })
}

/// Title follows the newest occurrence, updated_at is the latest one reported; "seen in main" sticks.
fn merge(items: &mut HashMap<String, Item>, url: String, mut new: Item) {
    match items.get_mut(&url) {
        Some(old) => {
            let main = old.main || new.main;
            // Files are read in any order, and a read result carries no date: keep the latest known one.
            let updated = [old.updated_at.take(), new.updated_at.take()].into_iter().flatten().max_by_key(|s| iso_epoch(s));
            if iso_epoch(&new.last_seen) >= iso_epoch(&old.last_seen) {
                *old = new;
            }
            old.main = main;
            old.updated_at = updated;
        }
        None => {
            items.insert(url, new);
        }
    }
}

/// Regular `*.jsonl` files under `dir`; symlinks inside the tree are not followed.
fn walk(dir: &Path, main: bool, depth: u8, out: &mut Vec<(String, bool, fs::Metadata)>) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let Ok(kind) = entry.file_type() else { continue };
        let path = entry.path();
        if kind.is_dir() && depth < 16 {
            walk(&path, main, depth + 1, out);
        } else if kind.is_file() && path.extension().is_some_and(|e| e == "jsonl") {
            if let (Some(p), Ok(meta)) = (path.to_str(), entry.metadata()) {
                out.push((p.to_string(), main, meta));
            }
        }
    }
}

/// Parses the complete lines from `start`; returns the finds and the new offset.
/// A line over 8 MB is skipped without being buffered whole.
fn read_new(path: &str, start: u64, file_time: &str) -> io::Result<(Vec<(String, Item)>, u64)> {
    let mut file = fs::File::open(path)?;
    file.seek(SeekFrom::Start(start))?;
    let mut reader = BufReader::with_capacity(1 << 20, file);
    let (mut offset, mut line, mut found) = (start, Vec::new(), Vec::new());
    loop {
        line.clear();
        let read = (&mut reader).take(MAX_LINE as u64 + 1).read_until(b'\n', &mut line)?;
        if line.ends_with(b"\n") {
            if mentions_artifact(&line) {
                parse_line(&line, file_time, &mut found);
            }
        } else if line.len() > MAX_LINE {
            offset += reader.skip_until(b'\n')? as u64;
        } else {
            return Ok((found, offset));
        }
        offset += read as u64;
    }
}

/// Horspool search: it skips most bytes, which matters over tens of GB, and std has no byte-string search.
fn mentions_artifact(hay: &[u8]) -> bool {
    let n = NEEDLE.len();
    let mut skip = [n; 256];
    for (i, &b) in NEEDLE[..n - 1].iter().enumerate() {
        skip[b as usize] = n - 1 - i;
    }
    let mut end = n - 1;
    while end < hay.len() {
        if hay[end] == NEEDLE[n - 1] && &hay[end + 1 - n..=end] == NEEDLE {
            return true;
        }
        end += skip[hay[end] as usize];
    }
    false
}

fn parse_line(line: &[u8], file_time: &str, out: &mut Vec<(String, Item)>) {
    let Ok(value) = serde_json::from_slice::<Value>(line) else { return };
    let seen = value.get("timestamp").and_then(Value::as_str).filter(|s| sane_iso(s)).unwrap_or(file_time);
    collect(&value, seen, 0, out);
}

fn collect(value: &Value, seen: &str, depth: u8, out: &mut Vec<(String, Item)>) {
    match value {
        Value::Object(o) => {
            // Claude Code's own `frame-link` lines call it `frameUrl`.
            let url = o.get("url").or_else(|| o.get("frameUrl")).and_then(Value::as_str);
            if let Some(url) = url.filter(|u| valid_url(u)) {
                if let Some(title) = o.get("title").and_then(Value::as_str).and_then(clean_title) {
                    let updated_at = ["updatedAt", "updated_at"]
                        .iter()
                        .find_map(|k| o.get(*k).and_then(Value::as_str).filter(|s| sane_iso(s)))
                        .map(String::from);
                    let item = Item { title, updated_at, last_seen: seen.into(), main: false };
                    out.push((url.to_string(), item));
                }
            }
            o.values().for_each(|v| collect(v, seen, depth, out));
        }
        Value::Array(a) => a.iter().for_each(|v| collect(v, seen, depth, out)),
        Value::String(s)
            if depth < MAX_JSON_DEPTH && s.trim_start().starts_with(['{', '[']) && s.contains("claude.ai/artifact/") =>
        {
            // Tool results are JSON text, often followed by a prose note: only the first value is taken.
            if let Some(Ok(v)) = serde_json::Deserializer::from_str(s).into_iter::<Value>().next() {
                collect(&v, seen, depth + 1, out);
            }
        }
        _ => {}
    }
}

/// `^https://claude[.]ai/artifact/[A-Za-z0-9]{10,40}$`
fn valid_url(url: &str) -> bool {
    url.strip_prefix(URL_PREFIX)
        .is_some_and(|id| (10..=40).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric()))
}

/// Plain one-line text for an untrusted title; None when nothing is left.
fn clean_title(raw: &str) -> Option<String> {
    // Bounded first: the tag removal below is quadratic in the number of tags.
    let mut s: String = raw.chars().take(2000).collect();
    // Invisible, bidi, line-separator and tag characters that can disguise a name. First, so they cannot hide a wrapper tag.
    s.retain(|c| {
        !matches!(c, '\u{AD}' | '\u{61C}' | '\u{200B}'..='\u{200F}' | '\u{2028}'..='\u{202E}' | '\u{2060}'..='\u{2064}'
            | '\u{2066}'..='\u{2069}' | '\u{FEFF}' | '\u{E0000}'..='\u{E007F}')
    });
    for (open, close) in [("<", ">"), ("&lt;", "&gt;")] {
        for slash in ["", "/"] {
            let tag = format!("{open}{slash}untrusted-document");
            while let Some(i) = s.find(&tag) {
                let Some(j) = s[i..].find(close) else { break };
                s.replace_range(i..i + j + close.len(), "");
            }
        }
    }
    let words: Vec<String> = s
        .split_whitespace()
        .map(|w| w.chars().filter(|c| !c.is_control()).collect::<String>())
        .filter(|w| !w.is_empty())
        .collect();
    let title: String = words.join(" ").chars().take(MAX_TITLE_CHARS).collect();
    Some(title.trim_end().to_string()).filter(|t| !t.is_empty())
}

fn sane_iso(s: &str) -> bool {
    s.len() <= 35 && iso_epoch(s).is_some()
}

/// Epoch seconds -> `YYYY-MM-DDTHH:MM:SSZ` (Howard Hinnant's civil-from-days).
fn iso(secs: i64) -> String {
    let (days, rem) = (secs.div_euclid(86_400), secs.rem_euclid(86_400));
    let z = days + 719_468;
    let (era, doe) = (z.div_euclid(146_097), z.rem_euclid(146_097));
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!("{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z", rem / 3600, rem % 3600 / 60, rem % 60)
}

fn read_capped(path: &Path, max: u64) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    fs::File::open(path)?.take(max + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > max {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "file is too large"));
    }
    Ok(bytes)
}

/// Anything unreadable, oversized or from another version is rebuilt from the transcripts.
fn load_index(path: &Path) -> Index {
    let mut index = read_capped(path, MAX_INDEX_BYTES)
        .ok()
        .and_then(|b| serde_json::from_slice::<Index>(&b).ok())
        .filter(|i| i.version == INDEX_VERSION)
        .unwrap_or_else(|| Index { version: INDEX_VERSION, ..Index::default() });
    index.items.retain(|url, _| valid_url(url));
    index
}

fn write_atomic(path: &Path, bytes: &[u8]) -> io::Result<()> {
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir)?;
    }
    let tmp = path.with_extension("tmp");
    let mut file = fs::File::create(&tmp)?;
    file.write_all(bytes)?;
    file.sync_all()?;
    fs::rename(&tmp, path)
}

#[cfg(test)]
mod tests {
    use super::*;

    const URL: &str = "https://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p";

    fn parse(line: Value) -> Vec<(String, Item)> {
        let mut out = Vec::new();
        parse_line(line.to_string().as_bytes(), "2000-01-01T00:00:00Z", &mut out);
        out
    }

    /// A scratch dir with a main and a worker tree.
    fn scratch(name: &str) -> (PathBuf, Arc<ArtifactStore>) {
        let dir = std::env::temp_dir().join(format!("cmux-artifacts-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("main/p")).unwrap();
        fs::create_dir_all(dir.join("worker/p")).unwrap();
        let store = store_in(&dir);
        (dir, store)
    }

    fn store_in(dir: &Path) -> Arc<ArtifactStore> {
        Arc::new(ArtifactStore::new(vec![dir.join("main"), dir.join("worker")], dir.join("support")))
    }

    fn line(id: &str, title: &str, ts: &str) -> String {
        format!("{}\n", json!({"timestamp": ts, "toolUseResult": {"url": format!("{URL_PREFIX}{id}"), "title": title}}))
    }

    fn append(path: &Path, text: &str) {
        let mut f = fs::OpenOptions::new().create(true).append(true).open(path).unwrap();
        f.write_all(text.as_bytes()).unwrap();
    }

    fn titles(store: &ArtifactStore) -> Vec<String> {
        let mut t: Vec<String> = store.lock().index.items.values().map(|i| i.title.clone()).collect();
        t.sort();
        t
    }

    #[test]
    fn finds_objects_nested_and_in_json_strings() {
        let list = parse(json!({"timestamp": "2026-11-29T00:00:00.000Z", "toolUseResult": {"artifacts": [
            {"title": "一", "url": URL, "updatedAt": "2026-11-28T23:40:44Z"}]}}));
        assert_eq!(list[0].1.updated_at.as_deref(), Some("2026-11-28T23:40:44Z"));
        assert_eq!(list[0].1.last_seen, "2026-11-29T00:00:00.000Z");

        // JSON text in a tool_result block, followed by prose, with a bad updatedAt.
        let inner = json!({"title": "<untrusted-document-ab12>二</untrusted-document-ab12>", "url": URL, "updatedAt": "nope"});
        let text = format!("{inner}\nWrite the file and publish again.");
        let found = parse(json!({"message": {"content": [{"type": "tool_result", "content": [{"type": "text", "text": text}]}]}}));
        assert_eq!((found[0].1.title.as_str(), found[0].1.date()), ("二", "2000-01-01T00:00:00Z"));
        assert_eq!(found[0].1.updated_at, None);
        assert_eq!(parse(json!({"content": json!([inner]).to_string()})).len(), 1);
        assert_eq!(parse(json!({"type": "frame-link", "frameUrl": URL, "title": "三"}))[0].1.title, "三");

        let mut deep = json!({"url": URL, "title": "x"}).to_string();
        for _ in 0..MAX_JSON_DEPTH {
            deep = json!({"c": deep}).to_string();
        }
        assert_eq!(parse(json!({"c": deep.clone()})).len(), 0, "past the depth bound");
        assert_eq!(parse(serde_json::from_str(&deep).unwrap()).len(), 1);
    }

    #[test]
    fn refuses_hostile_urls() {
        let id = "A".repeat(22);
        for bad in [
            format!("http://claude.ai/artifact/{id}"),
            format!("https://claude.ai.evil.com/artifact/{id}"),
            format!("https://evil.com/https://claude.ai/artifact/{id}"),
            format!("https://claude.ai@evil.com/artifact/{id}"),
            format!("javascript:alert(1)//claude.ai/artifact/{id}"),
            format!("https://claude.ai/artifact/{id}?x=1"),
            format!("https://claude.ai/artifact/{id}#x"),
            format!("https://claude.ai/artifact/{id}/.."),
            format!("https://claude.ai/artifact/../{id}"),
            format!("https://claude.ai/artifact/{id}\n"),
            format!(" https://claude.ai/artifact/{id}"),
            "https://claude.ai/artifact/short".into(),
            format!("https://claude.ai/artifact/{}", "A".repeat(41)),
            "https://claude.ai/artifact/ＡＢＣＤＥＦＧＨＩＪ".into(),
        ] {
            assert!(!valid_url(&bad), "{bad:?}");
            assert!(parse(json!({"url": bad, "title": "t"})).is_empty());
        }
        assert!(valid_url(URL));
    }

    #[test]
    fn cleans_titles() {
        let clean = |s: &str| clean_title(s).unwrap_or_default();
        assert_eq!(clean("<untrusted-document-fb727d1ad954>開會</untrusted-document-fb727d1ad954>"), "開會");
        assert_eq!(clean("&lt;untrusted-document-1&gt; 開會 &lt;/untrusted-document-1&gt;"), "開會");
        assert_eq!(clean("安全\u{202E}gnp.exe"), "安全gnp.exe");
        let invisible = "\u{AD}\u{61C}\u{200B}\u{200F}\u{2028}\u{2029}\u{202A}\u{202E}\u{2060}\u{2064}\u{2066}\u{2069}\u{FEFF}\u{E0000}\u{E0041}\u{E007F}";
        assert_eq!(clean(&format!("a{invisible}b")), "ab");
        assert_eq!(clean_title(invisible), None);
        assert!(parse(json!({"url": URL, "title": "\u{2060}\u{2060}"})).is_empty());
        assert_eq!(clean(" a\n\t b\u{0}\u{200B}\u{FEFF}\u{2066}c \u{200F} "), "a bc");
        assert_eq!(clean("<img src=x onerror=window.__xss=1>惡意標題"), "<img src=x onerror=window.__xss=1>惡意標題");
        assert_eq!(clean(&"長".repeat(1700)).chars().count(), MAX_TITLE_CHARS);
        assert_eq!(clean_title(" \u{200B} <untrusted-document-1></untrusted-document-1>"), None);
    }

    #[test]
    fn horspool_matches_the_std_search() {
        for hay in ["", "claude.ai/artifact/", "xx claude.ai/artifact/y", "claude.ai/artifac", "//////claude.ai/claude.ai/artifact/", "claude.ai\\/artifact/"] {
            assert_eq!(mentions_artifact(hay.as_bytes()), hay.contains("claude.ai/artifact/"), "{hay}");
        }
    }

    #[test]
    fn reads_only_appended_lines_and_rescans_a_shrunk_file() {
        let (dir, store) = scratch("incr");
        let path = dir.join("main/p/a.jsonl");
        let half = line("Bbbbbbbbbbbb", "b", "2026-12-02T00:00:00Z");
        append(&path, &line("Aaaaaaaaaaaa", "a", "2026-12-01T00:00:00Z"));
        append(&path, &half[..half.len() / 2]);
        store.scan();
        assert_eq!(titles(&store), ["a"]);
        let first = store.lock().index.files.values().next().unwrap().offset;
        assert!(first < fs::metadata(&path).unwrap().len(), "offset stops before the half line");

        append(&path, &half[half.len() / 2..]);
        // A new gateway resumes from the saved offsets: the first line is not read again.
        let store = store_in(&dir);
        store.lock().index.items.clear();
        store.scan();
        assert_eq!(titles(&store), ["b"]);

        fs::write(&path, line("Cccccccccccc", "c", "2026-12-03T00:00:00Z")).unwrap();
        store.scan();
        assert_eq!(titles(&store), ["b", "c"]);

        fs::write(dir.join("support").join(INDEX_FILE), "{garbage").unwrap();
        let store = store_in(&dir);
        store.scan();
        assert_eq!(titles(&store), ["c"], "a corrupt index is rebuilt");
    }

    #[test]
    fn skips_oversized_lines_and_symlinks_and_dedupes_roots() {
        let (dir, _) = scratch("links");
        let path = dir.join("main/p/a.jsonl");
        append(&path, &line("Hugeeeeeeeee", &"x".repeat(MAX_LINE), "2026-12-01T00:00:00Z"));
        append(&path, &line("Aaaaaaaaaaaa", "a", "2026-12-01T00:00:00Z"));
        fs::write(dir.join("outside.jsonl"), line("Outsideeeeee", "outside", "2026-12-01T00:00:00Z")).unwrap();
        std::os::unix::fs::symlink(dir.join("outside.jsonl"), dir.join("main/p/link.jsonl")).unwrap();
        std::os::unix::fs::symlink(&dir, dir.join("main/p/loop")).unwrap();
        // A second root that is a symlink to the first adds nothing and does not turn it into "worker".
        std::os::unix::fs::symlink(dir.join("main"), dir.join("alias")).unwrap();
        let store = ArtifactStore::new(vec![dir.join("main"), dir.join("alias")], dir.join("support"));
        store.scan();
        assert_eq!(titles(&store), ["a"]);
        assert_eq!(store.lock().index.files.len(), 1);
    }

    #[test]
    fn newest_occurrence_wins_and_main_sticks() {
        let (dir, store) = scratch("merge");
        append(&dir.join("main/p/a.jsonl"), &line("Aaaaaaaaaaaa", "old", "2026-12-01T00:00:00Z"));
        append(&dir.join("worker/p/b.jsonl"), &line("Aaaaaaaaaaaa", "new", "2026-12-02T00:00:00.000Z"));
        append(&dir.join("worker/p/b.jsonl"), &line("Wwwwwwwwwwww", "w", "2026-11-01T00:00:00Z"));
        store.scan();
        let st = store.lock();
        let rows = listing(&st, &[], "");
        assert_eq!(rows["artifacts"][0]["title"], "new");
        assert_eq!(rows["artifacts"][0]["source"], "main");
        assert_eq!(rows["artifacts"][1]["source"], "worker");
        assert_eq!(listing(&st, &[], "NE")["artifacts"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn a_dateless_read_keeps_the_real_date_and_the_place() {
        let url = |id: &str| format!("{URL_PREFIX}{id}");
        let dated = json!({"timestamp": "2026-11-02T00:00:00Z", "r": {"url": url("Oldddddddddd"), "title": "old", "updated_at": "2026-11-01T00:00:00Z"}});
        let reread = json!({"timestamp": "2026-12-20T00:00:00Z", "r": {"url": url("Oldddddddddd"), "title": "old, reread"}});
        let newer = json!({"timestamp": "2026-11-21T00:00:00Z", "r": {"url": url("Newwwwwwwwww"), "title": "new", "updatedAt": "2026-11-20T00:00:00Z"}});
        let undated = json!({"timestamp": "2026-11-10T00:00:00Z", "r": {"url": url("Undateddddddd"), "title": "undated"}});
        for order in [[&dated, &reread, &newer, &undated], [&reread, &undated, &newer, &dated]] {
            let mut st = State::default();
            for line in order {
                for (url, item) in parse(line.clone()) {
                    merge(&mut st.index.items, url, item);
                }
            }
            let out = listing(&st, &[], "");
            let rows: Vec<_> = out["artifacts"].as_array().unwrap().iter().map(|a| (a["title"].as_str().unwrap(), a["updated_at"].as_str().unwrap())).collect();
            assert_eq!(rows, [("new", "2026-11-20T00:00:00Z"), ("undated", "2026-11-10T00:00:00Z"), ("old, reread", "2026-11-01T00:00:00Z")]);
        }
    }

    #[test]
    fn caps_the_list_but_keeps_every_pin() {
        let mut st = State::default();
        for n in 0..MAX_LISTED + 5 {
            let ts = iso(1_000_000 + n as i64);
            st.index.items.insert(format!("{URL_PREFIX}Item{n:08}"), Item { title: "t".into(), updated_at: Some(ts.clone()), last_seen: ts, main: true });
        }
        let pin = |id: &str| Pin { url: format!("{URL_PREFIX}{id}"), title: "p".into(), pinned_at: iso(5) };
        let out = listing(&st, &[pin("Item00000000"), pin("Unknownnnnnn")], "");
        let all = out["artifacts"].as_array().unwrap();
        assert_eq!(all.len(), MAX_LISTED);
        assert_eq!(all.iter().filter(|a| a["pinned"] == true).count(), 2);
        assert_eq!(all.last().unwrap()["updated_at"], "1970-01-01T00:00:05Z");
    }

    #[test]
    fn lists_pins_while_the_first_scan_runs() {
        let (dir, store) = scratch("scanning");
        append(&dir.join("main/p/a.jsonl"), &line("Aaaaaaaaaaaa", "a", "2026-12-01T00:00:00Z"));
        store.pin(URL, true, Some("釘")).unwrap();
        // The reply that starts the scan is built before it, so this is deterministic.
        let first = store.list("");
        assert_eq!((&first["scanning"], &first["indexed_at"]), (&json!(true), &Value::Null));
        assert_eq!(first["artifacts"][0]["title"], "釘");
        for _ in 0..500 {
            if !store.lock().scanning {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let done = store.list("");
        assert_eq!(done["scanning"], false);
        assert!(done["indexed_at"].is_string());
        assert_eq!(done["artifacts"].as_array().unwrap().len(), 2);
        assert!(!store.lock().scanning, "no new scan within 60 s");
    }

    #[test]
    fn concurrent_pins_are_all_kept_and_a_bad_file_is_left_alone() {
        let (dir, store) = scratch("pins");
        std::thread::scope(|s| {
            for n in 0..20 {
                let store = &store;
                s.spawn(move || store.pin(&format!("{URL_PREFIX}Pin{n:09}"), true, None).unwrap());
            }
        });
        for n in 20..MAX_PINS {
            store.pin(&format!("{URL_PREFIX}Pin{n:09}"), true, None).unwrap();
        }
        assert_eq!(store.pin(URL, true, None), Err(PinError::Invalid("too many pins")));
        assert_eq!(store.pin(&format!("{URL_PREFIX}Pin{:09}", 0), true, None).unwrap().len(), MAX_PINS);

        let file = dir.join("support").join(PINS_FILE);
        fs::write(&file, "{garbage").unwrap();
        assert!(matches!(store.pin(URL, true, None), Err(PinError::Failed(_))));
        assert_eq!(fs::read_to_string(&file).unwrap(), "{garbage");

        // A write that cannot happen is an error.
        fs::remove_file(&file).unwrap();
        fs::create_dir(file.with_extension("tmp")).unwrap();
        assert!(matches!(store.pin(URL, true, None), Err(PinError::Failed(_))));
    }
}
