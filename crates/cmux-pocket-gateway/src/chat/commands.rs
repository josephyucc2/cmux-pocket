//! `chat.commands`: the phone's "/" menu — Claude Code built-ins plus the custom commands,
//! skills and enabled plugins visible from the session's cwd and account (config) dir.

use parking_lot::Mutex;
use serde::Serialize;
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::LazyLock;
use std::time::{Duration, Instant};

const CACHE_TTL: Duration = Duration::from_secs(60);
const MAX_READ: u64 = 16 * 1024;
const MAX_DEPTH: usize = 3;
const MAX_ENTRIES: usize = 2000;
const MAX_COMMANDS: usize = 500;
const MAX_PLUGINS: usize = 50;
const MAX_DESC: usize = 100;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Builtin,
    Command,
    Skill,
}

#[derive(Debug, Clone, Serialize)]
pub struct SlashCommand {
    pub name: String,
    pub description: String,
    #[serde(skip)]
    pub kind: Kind,
}

// shortcut: built-ins typed by hand, no /exit /login /logout; update when Claude Code adds commands.
const BUILTINS: [(&str, &str); 27] = [
    ("add-dir", "新增可存取的工作目錄"),
    ("agents", "管理子 agent"),
    ("clear", "清除對話，從頭開始"),
    ("compact", "壓縮對話只留摘要，可附上要保留的重點"),
    ("config", "開啟設定"),
    ("context", "顯示 context 用量"),
    ("copy", "把 Claude 上一則回覆複製到 Mac 剪貼簿"),
    ("cost", "顯示這次對話的花費與時間"),
    ("doctor", "檢查 Claude Code 的安裝與設定"),
    ("effort", "設定思考強度"),
    ("export", "匯出對話"),
    ("help", "說明與所有指令"),
    ("hooks", "管理 hook"),
    ("init", "產生這個專案的 CLAUDE.md"),
    ("mcp", "管理 MCP 伺服器"),
    ("memory", "編輯 CLAUDE.md 記憶檔"),
    ("model", "切換模型"),
    ("permissions", "管理工具權限規則"),
    ("plugin", "管理外掛"),
    ("release-notes", "看版本更新內容"),
    ("resume", "接續之前的對話"),
    ("review", "審查 pull request"),
    ("rewind", "倒回先前的對話或程式碼"),
    ("security-review", "對目前分支的修改做安全審查"),
    ("status", "顯示版本、模型與帳號"),
    ("statusline", "設定狀態列"),
    ("usage", "顯示方案用量與額度"),
];

type Key = (Option<PathBuf>, PathBuf);
static CACHE: LazyLock<Mutex<HashMap<Key, (Instant, Vec<SlashCommand>)>>> = LazyLock::new(Default::default);

/// One scan at a time: clients that miss the cache together wait for the first one's result.
static SCAN: Mutex<()> = parking_lot::const_mutex(());

/// The Claude config dir owning `<account>/projects/<project>/<session>.jsonl`; None for any other shape.
pub fn account_of(transcript: &Path) -> Option<PathBuf> {
    let projects = transcript.ancestors().nth(2)?;
    if projects.file_name()? != std::ffi::OsStr::new("projects") {
        return None;
    }
    projects.parent().map(Path::to_path_buf)
}

/// `scan`, remembered for 60 s: the menu opens on every "/" and the scan hits the disk.
pub fn commands(cwd: Option<&Path>, account: &Path) -> Vec<SlashCommand> {
    cached((cwd.map(Path::to_path_buf), account.to_path_buf()), || scan(cwd, account))
}

fn cached(key: Key, scan: impl FnOnce() -> Vec<SlashCommand>) -> Vec<SlashCommand> {
    let hit = |key: &Key| CACHE.lock().get(key).filter(|(at, _)| at.elapsed() < CACHE_TTL).map(|(_, v)| v.clone());
    if let Some(v) = hit(&key) {
        return v;
    }
    let _scan = SCAN.lock();
    if let Some(v) = hit(&key) {
        return v;
    }
    let v = scan();
    let mut cache = CACHE.lock();
    cache.retain(|_, (at, _)| at.elapsed() < CACHE_TTL);
    cache.insert(key, (Instant::now(), v.clone()));
    v
}

/// Built-ins, then project and account commands / skills, then enabled plugins; first name wins, sorted.
pub fn scan(cwd: Option<&Path>, account: &Path) -> Vec<SlashCommand> {
    let mut out: Vec<SlashCommand> = BUILTINS
        .iter()
        .map(|(n, d)| SlashCommand { name: n.to_string(), description: d.to_string(), kind: Kind::Builtin })
        .collect();
    let mut budget = MAX_ENTRIES;
    let mut roots: Vec<(PathBuf, Option<String>)> = Vec::new();
    if let Some(cwd) = cwd {
        roots.push((cwd.join(".claude"), None));
    }
    roots.push((account.to_path_buf(), None));
    // Commands of both scopes come before skills of either, as in the precedence list.
    let mut order: Vec<(PathBuf, Option<String>, bool)> = roots.iter().map(|(r, p)| (r.clone(), p.clone(), false)).collect();
    order.extend(roots.iter().map(|(r, p)| (r.clone(), p.clone(), true)));
    for (root, prefix, skills) in order {
        scan_root(&root, prefix.as_deref(), skills, &mut budget, &mut out);
    }
    for (name, path) in enabled_plugins(account) {
        scan_root(&path, Some(&name), false, &mut budget, &mut out);
        scan_root(&path, Some(&name), true, &mut budget, &mut out);
    }
    let mut seen = HashSet::new();
    out.retain(|c| seen.insert(c.name.clone()));
    out.sort_by_key(|c| c.name.to_ascii_lowercase());
    out
}

fn external(out: &[SlashCommand]) -> usize {
    out.iter().filter(|c| c.kind != Kind::Builtin).count()
}

fn scan_root(root: &Path, prefix: Option<&str>, skills: bool, budget: &mut usize, out: &mut Vec<SlashCommand>) {
    let name = |n: String| prefix.map_or(n.clone(), |p| format!("{p}:{n}"));
    if skills {
        let Ok(rd) = std::fs::read_dir(root.join("skills")) else { return };
        let mut dirs: Vec<_> = rd.flatten().collect();
        dirs.sort_by_key(|e| e.file_name());
        for e in dirs {
            if *budget == 0 || external(out) >= MAX_COMMANDS {
                return;
            }
            *budget -= 1;
            let dir_name = e.file_name().to_string_lossy().into_owned();
            // Deliberate: a symlinked skill dir IS read (only its SKILL.md): most skills here are installed that way.
            if dir_name.starts_with('.') || !std::fs::metadata(e.path()).is_ok_and(|m| m.is_dir()) {
                continue;
            }
            let Some(text) = read_head(&e.path().join("SKILL.md")) else { continue };
            let (fm, _) = frontmatter(&text);
            if fm.get("user-invocable").is_some_and(|v| v == "false") {
                continue;
            }
            let n = fm.get("name").filter(|n| !n.is_empty()).cloned().unwrap_or(dir_name);
            let description = one_line(fm.get("description").map_or("", String::as_str));
            out.push(SlashCommand { name: name(n), description, kind: Kind::Skill });
        }
    } else {
        let mut files = Vec::new();
        walk(&root.join("commands"), 0, budget, &mut files);
        for f in files {
            if external(out) >= MAX_COMMANDS {
                return;
            }
            let Some(text) = read_head(&f) else { continue };
            let (fm, body) = frontmatter(&text);
            let desc = fm.get("description").filter(|d| !d.is_empty()).cloned().unwrap_or_else(|| {
                let first = body.lines().map(|l| l.trim_start_matches('#').trim()).find(|l| !l.is_empty());
                first.unwrap_or("").to_string()
            });
            let stem = f.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
            out.push(SlashCommand { name: name(stem), description: one_line(&desc), kind: Kind::Command });
        }
    }
}

/// `*.md` files under `dir`, never following symlinks (a link could escape or loop).
fn walk(dir: &Path, depth: usize, budget: &mut usize, files: &mut Vec<PathBuf>) {
    let Ok(rd) = std::fs::read_dir(dir) else { return };
    let mut entries: Vec<_> = rd.flatten().collect();
    entries.sort_by_key(|e| e.file_name());
    for e in entries {
        if *budget == 0 {
            return;
        }
        *budget -= 1;
        if e.file_name().to_string_lossy().starts_with('.') {
            continue;
        }
        let Ok(m) = std::fs::symlink_metadata(e.path()) else { continue };
        if m.is_dir() && depth < MAX_DEPTH {
            walk(&e.path(), depth + 1, budget, files);
        } else if m.is_file() && e.path().extension().is_some_and(|x| x == "md") {
            files.push(e.path());
        }
    }
}

/// (`plugin` name, install path) of plugins switched on in the account settings.json.
/// shortcut: only the account settings.json enabledPlugins is read (project-level enables are ignored).
fn enabled_plugins(account: &Path) -> Vec<(String, PathBuf)> {
    let json = |p: &str| -> Option<Value> { serde_json::from_str(&std::fs::read_to_string(account.join(p)).ok()?).ok() };
    let (Some(settings), Some(installed)) = (json("settings.json"), json("plugins/installed_plugins.json")) else {
        return Vec::new();
    };
    let mut keys: Vec<&String> = settings["enabledPlugins"]
        .as_object()
        .map(|m| m.iter().filter(|(_, v)| **v == Value::Bool(true)).map(|(k, _)| k).collect())
        .unwrap_or_default();
    keys.sort();
    keys.into_iter()
        .filter_map(|k| {
            let path = installed["plugins"][k.as_str()][0]["installPath"].as_str()?;
            Some((k.split('@').next().unwrap_or(k).to_string(), PathBuf::from(path)))
        })
        .take(MAX_PLUGINS)
        .collect()
}

fn read_head(path: &Path) -> Option<String> {
    // Regular files only: opening a FIFO named SKILL.md would block the scan.
    if !std::fs::metadata(path).ok()?.is_file() {
        return None;
    }
    let mut buf = Vec::new();
    std::fs::File::open(path).ok()?.take(MAX_READ).read_to_end(&mut buf).ok()?;
    Some(String::from_utf8_lossy(&buf).into_owned())
}

/// Top-level `key: value` pairs of a leading `---` block, and the text after it.
fn frontmatter(text: &str) -> (HashMap<String, String>, &str) {
    let mut fm = HashMap::new();
    let mut lines = text.split_inclusive('\n');
    let Some(first) = lines.next().filter(|l| l.trim_end() == "---") else {
        return (fm, text);
    };
    let mut used = first.len();
    let mut pending: Option<(String, Vec<String>)> = None;
    let flush = |fm: &mut HashMap<String, String>, p: Option<(String, Vec<String>)>| {
        if let Some((k, parts)) = p {
            fm.insert(k, parts.join(" "));
        }
    };
    for line in lines {
        used += line.len();
        let l = line.trim_end();
        if l == "---" {
            flush(&mut fm, pending);
            return (fm, &text[used.min(text.len())..]);
        }
        if l.starts_with([' ', '\t']) {
            if let Some((_, parts)) = pending.as_mut() {
                parts.push(l.trim().to_string());
            }
            continue;
        }
        flush(&mut fm, pending.take());
        let Some((k, v)) = l.split_once(':') else { continue };
        let v = v.trim();
        if v.is_empty() || v.starts_with(['>', '|']) {
            pending = Some((k.trim().to_string(), Vec::new()));
        } else {
            let unq = match v.strip_prefix('"').and_then(|s| s.strip_suffix('"')) {
                // Only the escape that shows up in descriptions; other YAML escapes stay as written.
                Some(s) => s.replace("\\\"", "\""),
                None => v.strip_prefix('\'').and_then(|s| s.strip_suffix('\'')).unwrap_or(v).to_string(),
            };
            fm.insert(k.trim().to_string(), unq);
        }
    }
    // No closing `---` inside the read window: not frontmatter.
    (HashMap::new(), text)
}

fn one_line(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(MAX_DESC).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::symlink;

    struct Tmp(PathBuf);
    impl Tmp {
        fn new(tag: &str) -> Self {
            let p = std::env::temp_dir().join(format!("cmux-pocket-cmds-{tag}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&p);
            fs::create_dir_all(&p).unwrap();
            Tmp(p)
        }
        fn write(&self, rel: &str, text: &str) {
            let p = self.0.join(rel);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(p, text).unwrap();
        }
    }
    impl Drop for Tmp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn find<'a>(v: &'a [SlashCommand], name: &str) -> Option<&'a SlashCommand> {
        v.iter().find(|c| c.name == name)
    }

    #[test]
    fn account_dir_needs_the_projects_layout() {
        assert_eq!(account_of(Path::new("/u/.claude-b/projects/-p/s.jsonl")), Some(PathBuf::from("/u/.claude-b")));
        assert_eq!(account_of(Path::new("/u/.claude/other/-p/s.jsonl")), None);
        assert_eq!(account_of(Path::new("-p/s.jsonl")), None);
    }

    #[test]
    fn concurrent_misses_scan_once() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let key: Key = (None, PathBuf::from(format!("/nonexistent/cmux-pocket-cache-{}", std::process::id())));
        let scans = AtomicUsize::new(0);
        std::thread::scope(|s| {
            for _ in 0..8 {
                s.spawn(|| {
                    cached(key.clone(), || {
                        scans.fetch_add(1, Ordering::SeqCst);
                        std::thread::sleep(Duration::from_millis(50));
                        Vec::new()
                    })
                });
            }
        });
        assert_eq!(scans.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn fifo_skill_is_skipped() {
        let t = Tmp::new("fifo");
        fs::create_dir_all(t.0.join("acct/skills/pipe")).unwrap();
        let made = std::process::Command::new("mkfifo").arg(t.0.join("acct/skills/pipe/SKILL.md")).status().unwrap();
        assert!(made.success());
        assert!(find(&scan(None, &t.0.join("acct")), "pipe").is_none());
    }

    #[test]
    fn missing_dirs_give_sorted_builtins() {
        let t = Tmp::new("none");
        let v = scan(Some(&t.0.join("nope")), &t.0.join("nope2"));
        assert_eq!(v.len(), 27);
        assert!(v.iter().all(|c| c.kind == Kind::Builtin));
        assert_eq!(find(&v, "compact").unwrap().description, "壓縮對話只留摘要，可附上要保留的重點");
        assert!(v.windows(2).all(|w| w[0].name.to_ascii_lowercase() <= w[1].name.to_ascii_lowercase()));
    }

    #[test]
    fn commands_use_stem_and_description_rules() {
        let t = Tmp::new("cmd");
        t.write("p/.claude/commands/a/b/deep.md", "---\ndescription: 'from fm'\n---\nbody");
        t.write("p/.claude/commands/plain.md", "\n## First line\nmore");
        t.write("p/.claude/commands/a/b/c/d/toodeep.md", "x");
        t.write("p/.claude/commands/.hidden.md", "x");
        t.write("outside/escape.md", "x");
        symlink(t.0.join("outside"), t.0.join("p/.claude/commands/link")).unwrap();
        let v = scan(Some(&t.0.join("p")), &t.0.join("acct"));
        assert_eq!(find(&v, "deep").unwrap().description, "from fm");
        assert_eq!(find(&v, "plain").unwrap().description, "First line");
        assert!(find(&v, "toodeep").is_none());
        assert!(find(&v, "hidden").is_none());
        assert!(find(&v, "escape").is_none());
    }

    #[test]
    fn skills_frontmatter_and_symlinks() {
        let t = Tmp::new("skill");
        t.write(
            "acct/skills/audit/SKILL.md",
            "---\nname: ponytail-audit\ndescription: >\n  Quality audit of a whole repo: bugs, security holes, what breaks under real\n  load, risky code without tests,\n---\n",
        );
        t.write(
            "acct/skills/imp/SKILL.md",
            "---\nname: impeccable\ndescription: \"Use to design, \\\"redesign\\\"\"\nversion: 4.12.1\nuser-invocable: true\n---\n",
        );
        t.write("acct/skills/hidden/SKILL.md", "---\nname: secret\nuser-invocable: false\n---\n");
        t.write("acct/skills/noname/SKILL.md", "---\ndescription: d\n---\n");
        t.write("real/linked/SKILL.md", "---\ndescription: via link\n---\n");
        symlink(t.0.join("real/linked"), t.0.join("acct/skills/linked")).unwrap();
        let v = scan(None, &t.0.join("acct"));
        assert_eq!(
            find(&v, "ponytail-audit").unwrap().description,
            "Quality audit of a whole repo: bugs, security holes, what breaks under real load, risky code without tests,"
                .chars()
                .take(100)
                .collect::<String>()
        );
        assert_eq!(find(&v, "impeccable").unwrap().description, "Use to design, \"redesign\"");
        assert!(find(&v, "secret").is_none());
        assert_eq!(find(&v, "noname").unwrap().kind, Kind::Skill);
        assert_eq!(find(&v, "linked").unwrap().description, "via link");
    }

    #[test]
    fn plugins_only_when_enabled() {
        let t = Tmp::new("plug");
        let (on, off) = (t.0.join("cache/on"), t.0.join("cache/off"));
        t.write("cache/on/commands/go.md", "# Go");
        t.write("cache/on/skills/s/SKILL.md", "---\nname: sk\ndescription: d\n---\n");
        t.write("cache/off/commands/no.md", "# No");
        t.write(
            "acct/plugins/installed_plugins.json",
            &format!(
                r#"{{"version":2,"plugins":{{"on@m":[{{"scope":"user","installPath":"{}"}}],"off@m":[{{"installPath":"{}"}}]}}}}"#,
                on.display(),
                off.display()
            ),
        );
        t.write("acct/settings.json", r#"{"enabledPlugins":{"on@m":true,"off@m":false}}"#);
        let v = scan(None, &t.0.join("acct"));
        assert_eq!(find(&v, "on:go").unwrap().description, "Go");
        assert_eq!(find(&v, "on:sk").unwrap().kind, Kind::Skill);
        assert!(find(&v, "off:no").is_none());
        t.write("acct/settings.json", "{bad");
        assert_eq!(scan(None, &t.0.join("acct")).len(), 27);
    }

    #[test]
    fn project_beats_account_and_description_is_one_short_line() {
        let t = Tmp::new("dup");
        t.write("p/.claude/commands/Zed.md", "---\ndescription: project\n---\n");
        t.write("acct/commands/Zed.md", "---\ndescription: account\n---\n");
        t.write("acct/commands/compact.md", "mine");
        t.write("acct/commands/long.md", &format!("---\ndescription: a\n\n  b\n---\n{}", "x".repeat(300)));
        t.write("acct/commands/wide.md", &format!("{}  \n\n{}", "é".repeat(150), "tail"));
        let v = scan(Some(&t.0.join("p")), &t.0.join("acct"));
        assert_eq!(v.iter().filter(|c| c.name == "Zed").count(), 1);
        assert_eq!(find(&v, "Zed").unwrap().description, "project");
        assert_eq!(find(&v, "compact").unwrap().kind, Kind::Builtin);
        assert_eq!(find(&v, "wide").unwrap().description.chars().count(), 100);
        assert_eq!(one_line("a \n\t b  c"), "a b c");
        assert!(v.windows(2).all(|w| w[0].name.to_ascii_lowercase() <= w[1].name.to_ascii_lowercase()));
        assert_eq!(commands(Some(&t.0.join("p")), &t.0.join("acct")).len(), v.len());
    }
}
