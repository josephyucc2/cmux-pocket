//! The models `/model` can switch to, from the catalog Claude Code itself caches at
//! `<config_dir>/cache/model-catalog/*-cc.json`, so new models show up without a gateway release.

use parking_lot::Mutex;
use serde::Serialize;
use serde_json::Value;
use std::collections::BTreeMap;
use std::io::Read;
use std::path::{Path, PathBuf};

use super::slash::{is_level, EFFORTS, MODELS};

const MAX_BYTES: u64 = 1 << 20;
const ALIASES: [&str; 4] = ["opus", "sonnet", "haiku", "fable"];

/// Newest catalog ever seen per config dir, see [load].
static SEEN: Mutex<BTreeMap<PathBuf, Catalog>> = parking_lot::const_mutex(BTreeMap::new());

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Model {
    pub id: String,
    pub name: String,
    pub description: String,
    /// "main" or "overflow".
    pub section: String,
    /// Effort ids; empty for a model without effort levels.
    pub efforts: Vec<String>,
    pub default_effort: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Catalog {
    pub models: Vec<Model>,
    pub fetched_at: u64,
}

/// Claude Code's cache file; its shape is not ours, so anything unexpected is skipped.
pub fn parse(text: &str) -> Option<Catalog> {
    let v: Value = serde_json::from_str(text).ok()?;
    let fetched_at = v["fetchedAt"].as_u64()?;
    let models: Vec<Model> = v["catalog"]["config"]["models"]
        .as_array()?
        .iter()
        .filter_map(|m| {
            let id = m["id"].as_str().filter(|id| valid_model(id))?;
            let section = m["section"].as_str().filter(|s| matches!(*s, "main" | "overflow"))?;
            if m["disabled"].as_bool() == Some(true) {
                return None;
            }
            let efforts = m["thinking"]["effort_options"].as_array().into_iter().flatten();
            Some(Model {
                id: id.to_string(),
                name: m["name"].as_str().unwrap_or(id).to_string(),
                description: m["description"].as_str().unwrap_or("").to_string(),
                section: section.to_string(),
                efforts: efforts.filter_map(|e| e["id"].as_str().filter(|e| is_level(e))).map(str::to_string).collect(),
                default_effort: m["runtime"]["default_effort"].as_str().map(str::to_string),
            })
        })
        .collect();
    (!models.is_empty()).then_some(Catalog { models, fetched_at })
}

fn read_capped(path: &Path) -> Option<String> {
    // Not following symlinks, and before opening: opening a FIFO would block.
    if !std::fs::symlink_metadata(path).ok()?.is_file() {
        return None;
    }
    let mut text = String::new();
    std::fs::File::open(path).ok()?.take(MAX_BYTES + 1).read_to_string(&mut text).ok()?;
    (text.len() as u64 <= MAX_BYTES).then_some(text)
}

fn load_disk(config_dir: &Path) -> Option<Catalog> {
    let dir = config_dir.join("cache/model-catalog");
    if !std::fs::symlink_metadata(&dir).ok()?.is_dir() {
        return None;
    }
    std::fs::read_dir(dir)
        .ok()?
        .flatten()
        // "-cc.badges.json" does not end with this.
        .filter(|e| e.file_name().to_string_lossy().ends_with("-cc.json"))
        .filter_map(|e| parse(&read_capped(&e.path())?))
        .max_by_key(|c| c.fetched_at)
}

/// The newest catalog of a config dir. Long-running old Claude Code processes were seen writing
/// their old in-memory catalog back over a newer file (`fetchedAt` goes backwards, new models
/// vanish), so the newest one ever seen is kept.
/// shortcut: memory only, a gateway restart while the file is stale shows the stale list until Claude Code refetches.
pub fn load(config_dir: &Path) -> Option<Catalog> {
    let disk = load_disk(config_dir);
    let mut seen = SEEN.lock();
    if let Some(c) = disk {
        if seen.get(config_dir).is_none_or(|old| old.fetched_at <= c.fetched_at) {
            seen.insert(config_dir.to_path_buf(), c);
        }
    }
    seen.get(config_dir).cloned()
}

fn digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

/// An alias or a full `claude-<family>-<version>[-<date>]` id, either with an optional `[1m]`.
/// Nothing else is ever typed after `/model `.
pub fn valid_model(model: &str) -> bool {
    let base = model.strip_suffix("[1m]").unwrap_or(model);
    if ALIASES.contains(&base) {
        return true;
    }
    let Some(rest) = base.strip_prefix("claude-") else {
        return false;
    };
    let mut parts = rest.split('-');
    let family = parts.next().unwrap_or("");
    let version: Vec<&str> = parts.collect();
    !family.is_empty()
        && family.bytes().all(|b| b.is_ascii_lowercase())
        && (1..=3).contains(&version.len())
        && version.iter().all(|p| digits(p))
        && version.get(2).is_none_or(|date| date.len() == 8)
}

/// Transcripts carry dated ids.
fn undated(id: &str) -> &str {
    match id.rsplit_once('-') {
        Some((head, date)) if date.len() == 8 && digits(date) => head,
        _ => id,
    }
}

/// Whether `/model model` + `/effort effort` may be typed. Without `model`, the effort is for one
/// of `current`.
pub fn check(models: &[Model], model: Option<&str>, effort: Option<&str>, current: &[&str]) -> Result<(), &'static str> {
    let base = |m: &str| m.strip_suffix("[1m]").unwrap_or(m).to_string();
    if let Some(m) = model {
        if !valid_model(m) || !(MODELS.contains(&m) || models.iter().any(|c| c.id == base(m))) {
            return Err("這個模型不在這個帳號的模型清單裡");
        }
    }
    let Some(effort) = effort else {
        return Ok(());
    };
    let wanted: Vec<String> = model.map_or_else(|| current.to_vec(), |m| vec![m]).into_iter().map(base).collect();
    let mut matched = models
        .iter()
        .filter(|c| {
            wanted.iter().any(|w| {
                undated(&c.id) == undated(w) || (ALIASES.contains(&w.as_str()) && c.id.starts_with(&format!("claude-{w}-")))
            })
        })
        .peekable();
    let ok = match matched.peek() {
        Some(_) => matched.any(|c| c.efforts.iter().any(|e| e == effort)),
        None => EFFORTS.contains(&effort),
    };
    if ok {
        Ok(())
    } else {
        Err("這個模型不支援這個思考強度")
    }
}

/// The alias list, for a Mac without a catalog.
pub fn fallback() -> Vec<Model> {
    MODELS
        .iter()
        .map(|&id| {
            let (family, wide) = match id.strip_suffix("[1m]") {
                Some(family) => (family, " (1M)"),
                None => (id, ""),
            };
            Model {
                id: id.to_string(),
                name: format!("{}{}{wide}", family[..1].to_uppercase(), &family[1..]),
                description: String::new(),
                section: "main".to_string(),
                efforts: EFFORTS.iter().map(|e| e.to_string()).collect(),
                default_effort: None,
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    const FIXTURE: &str = include_str!("../../tests/fixtures/model-catalog-cc.json");

    fn catalog(fetched_at: u64, id: &str) -> String {
        serde_json::json!({"fetchedAt": fetched_at, "catalog": {"config": {"models": [{"id": id, "section": "main"}]}}}).to_string()
    }

    fn scratch(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("cmux-pocket-models-{}-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("cache/model-catalog")).unwrap();
        dir
    }

    #[test]
    fn parses_the_recorded_catalog() {
        let c = parse(FIXTURE).unwrap();
        assert_eq!(c.models.len(), 14);
        let get = |id: &str| c.models.iter().find(|m| m.id == id);
        assert!(get("claude-sonnet-4-6").is_none(), "disabled");
        assert!(get("claude-haiku-4-5-20251001").unwrap().efforts.is_empty());
        assert!(!get("claude-opus-4-6").unwrap().efforts.iter().any(|e| e == "xhigh"));
        let opus = get("claude-opus-5-6").unwrap();
        assert_eq!((opus.name.as_str(), opus.section.as_str(), opus.default_effort.as_deref()), ("Opus 5.6", "main", Some("medium")));
        assert_eq!(get("claude-fable-5-1").unwrap().section, "overflow");
    }

    #[test]
    fn junk_oversized_and_missing_input_give_nothing() {
        for junk in ["", "{", "[]", "null", r#"{"fetchedAt":1}"#, r#"{"fetchedAt":1,"catalog":{"config":{"models":[1,{},{"id":"x\n","section":"main"}]}}}"#] {
            assert_eq!(parse(junk), None, "{junk}");
        }
        assert_eq!(parse(&catalog(1, "claude-opus-5-6").replace("fetchedAt", "at")), None);
        let dir = scratch("junk");
        assert_eq!(load(&dir.join("nowhere")), None);
        let big = catalog(1, "claude-opus-5-6") + &" ".repeat(MAX_BYTES as usize);
        std::fs::write(dir.join("cache/model-catalog/a-cc.json"), big).unwrap();
        assert_eq!(load(&dir), None);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn newest_file_wins_and_memory_outlives_a_rollback() {
        let dir = scratch("newest");
        let put = |name: &str, text: String| std::fs::write(dir.join("cache/model-catalog").join(name), text).unwrap();
        put("a-cc.json", catalog(5, "claude-opus-5-5"));
        put("b-cc.json", catalog(9, "claude-opus-5-6"));
        put("b-cc.badges.json", catalog(99, "claude-opus-4-6"));
        assert_eq!(load(&dir).unwrap().models[0].id, "claude-opus-5-6");
        put("b-cc.json", catalog(3, "claude-opus-4-6"));
        let kept = load(&dir).unwrap();
        assert_eq!((kept.fetched_at, kept.models[0].id.as_str()), (9, "claude-opus-5-6"));
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(load(&dir).unwrap().fetched_at, 9);
    }

    #[cfg(unix)]
    #[test]
    fn symlinks_are_not_followed() {
        use std::os::unix::fs::symlink;
        let outside = scratch("outside");
        let real = outside.join("cache/model-catalog");
        std::fs::write(real.join("a-cc.json"), catalog(99, "claude-opus-5-6")).unwrap();

        let dir = scratch("linked-file");
        symlink(real.join("a-cc.json"), dir.join("cache/model-catalog/a-cc.json")).unwrap();
        assert_eq!(load(&dir), None);
        std::fs::write(dir.join("cache/model-catalog/b-cc.json"), catalog(1, "claude-opus-5-5")).unwrap();
        assert_eq!(load(&dir).unwrap().fetched_at, 1);

        let linked = scratch("linked-dir");
        std::fs::remove_dir(linked.join("cache/model-catalog")).unwrap();
        symlink(&real, linked.join("cache/model-catalog")).unwrap();
        assert_eq!(load(&linked), None);

        for d in [outside, dir, linked] {
            std::fs::remove_dir_all(d).unwrap();
        }
    }

    #[test]
    fn fallback_is_the_alias_list() {
        let f = fallback();
        assert_eq!(f.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(), MODELS);
        assert_eq!((f[0].name.as_str(), f[4].name.as_str()), ("Opus", "Opus (1M)"));
        assert_eq!(f[0].efforts, EFFORTS);
    }

    #[test]
    fn model_names() {
        for good in ["opus", "fable", "sonnet[1m]", "claude-opus-5", "claude-opus-5-6", "claude-opus-5-6[1m]", "claude-haiku-4-5-20251001", "claude-sonnet-5-20251001"] {
            assert!(valid_model(good), "{good}");
        }
        for bad in [
            "", "gpt", "claude-opus-5-6; rm", "claude-opus-5-6\n", "\u{1b}", "claude-opus-5-6\u{1b}", "claude-opus-5-6[2m]", "claude-Opus-5",
            "claude-opus-", "claude-opus", "claude--5", "claude-opus-\u{0665}", "claude-opus-5-6-1", "claude-opus-5-6-20251001-1",
        ] {
            assert!(!valid_model(bad), "{bad:?}");
        }
    }

    #[test]
    fn checks_against_the_catalog() {
        let m = parse(FIXTURE).unwrap().models;
        let ok = |model: Option<&str>, effort: Option<&str>, current: &[&str]| check(&m, model, effort, current).is_ok();
        assert!(!ok(Some("claude-opus-9-9"), None, &[]));
        assert!(!ok(Some("haiku[1m]"), None, &[]));
        for good in ["claude-opus-5-6", "claude-opus-5-6[1m]", "opus", "opus[1m]", "haiku"] {
            assert!(ok(Some(good), None, &[]), "{good}");
        }
        assert!(ok(Some("opus"), Some("xhigh"), &[]));
        assert!(!ok(Some("claude-opus-4-6"), Some("xhigh"), &[]));
        assert!(!ok(Some("claude-haiku-4-5-20251001"), Some("low"), &[]));
        assert!(!ok(None, Some("low"), &["claude-haiku-4-5"]));
        assert!(!ok(None, Some("xhigh"), &["claude-opus-4-6-20260101"]));
        // Just switched: the transcript still names the old model, settings.json the new one.
        assert!(ok(None, Some("xhigh"), &["claude-opus-4-6", "claude-opus-5-6[1m]"]));
        assert!(ok(None, Some("max"), &["claude-unknown-1"]));
        assert!(!ok(None, Some("turbo"), &[]));
        assert!(check(&[], Some("claude-opus-5-6"), None, &[]).is_err());
        assert!(check(&[], Some("sonnet"), Some("max"), &[]).is_ok());
    }
}
