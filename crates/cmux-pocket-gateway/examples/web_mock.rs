//! Dev-only harness for the web client: the real gateway over a mock cmux backend.
//! Run: cargo run -p cmux-pocket-gateway --example web_mock   (never talks to the real cmux)

use cmux_pocket_cmux::{ClaudeSession, CmuxBackend, MockCmuxBackend, SurfaceAgentLifecycle};
use cmux_pocket_gateway::{dispatch::clipboard::ClipboardCommands, CmuxGateway};
use base64::Engine;
use cmux_pocket_protocol::workspace::agent_lifecycle;
use cmux_pocket_protocol::{display_cell_width, RenderGridFrame};
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

fn spans(rows: &[(usize, usize, &str)]) -> Vec<Value> {
    rows.iter()
        .map(|(row, style, text)| {
            json!({"row": row, "column": 0, "style_id": style, "text": text, "cell_width": display_cell_width(text)})
        })
        .collect()
}

fn rich_frame() -> RenderGridFrame {
    let styles = json!([
        {"id":0,"foreground":"#D4D4D4","background":"#1E1E1E"},
        {"id":1,"foreground":"#CD3131","background":"#1E1E1E"},
        {"id":2,"foreground":"#0DBC79","background":"#1E1E1E"},
        {"id":3,"foreground":"#FF8800","background":"#003366"},
        {"id":4,"foreground":"#D4D4D4","background":"#1E1E1E","bold":true},
        {"id":5,"foreground":"#D4D4D4","background":"#1E1E1E","italic":true},
        {"id":6,"foreground":"#D4D4D4","background":"#1E1E1E","underline":true},
        {"id":7,"foreground":"#D4D4D4","background":"#1E1E1E","inverse":true}
    ]);
    let rows = spans(&[
        (0, 4, "cmux web mock: styles"),
        (1, 1, "red 16-color"),
        (2, 2, "green 16-color"),
        (3, 3, "truecolor #FF8800 on #003366"),
        (4, 4, "bold"),
        (5, 5, "italic"),
        (6, 6, "underline"),
        (7, 7, "inverse"),
        (9, 0, "繁體中文測試：你好，世界 😀 end"),
        (11, 0, "scroll up with the wheel: 250 lines of history"),
        (12, 0, "see src/not-claude.ts:3 for details"),
        (13, 2, "❯ "),
    ]);
    // Scrollback rows are indexed oldest-first.
    let scrollback: Vec<Value> = (0..250)
        .map(|i| {
            let t = format!("history line {:03}", i + 1);
            json!({"row": i, "column": 0, "style_id": 0, "text": t, "cell_width": t.len()})
        })
        .collect();
    serde_json::from_value(json!({
        "format": "cmux.render-grid.v1", "surface_id": "surf-main-1", "state_seq": 1,
        "render_epoch": "web-mock-rich", "render_revision": 1,
        "columns": 80, "rows": 24, "full": true,
        "cursor": {"row": 13, "column": 2, "visible": true, "style": "block", "blinking": false},
        "styles": styles, "row_spans": rows, "active_screen": "primary",
        "terminal_background": "#1E1E1E", "terminal_foreground": "#D4D4D4",
        "history_rows": 250, "row_space_revision": 1,
        "scrollback_rows": 250, "scrollback_spans": scrollback
    }))
    .expect("rich frame")
}

fn alternate_frame() -> RenderGridFrame {
    serde_json::from_value(json!({
        "format": "cmux.render-grid.v1", "surface_id": "surf-main-3", "state_seq": 1,
        "render_epoch": "web-mock-alt", "render_revision": 1,
        "columns": 80, "rows": 24, "full": true,
        "cursor": {"row": 0, "column": 0, "visible": false, "style": "block", "blinking": false},
        "styles": [{"id":0,"foreground":"#D4D4D4","background":"#1E1E1E"},{"id":1,"foreground":"#1E1E1E","background":"#D4D4D4"}],
        "row_spans": spans(&[(0, 1, " alternate screen (vim-like): wheel is sent to the host "), (2, 0, "no local scrollback here")]),
        "active_screen": "alternate", "history_rows": 0, "row_space_revision": 1
    }))
    .expect("alternate frame")
}

// ---- fake Claude session: a transcript the real chat code reads, plus a scripted "Claude" ----

const CLAUDE_UUID: &str = "11111111-2222-4333-8444-555555555555";
const SESSION_ID: &str = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
/// 1x1 PNG.
const PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

fn iso(secs: u64) -> String {
    // Howard Hinnant's civil-from-days.
    let (days, rem) = (secs / 86400, secs % 86400);
    let z = days + 719468;
    let (era, doe) = (z / 146097, z % 146097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + (m <= 2) as u64;
    format!("{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}.000Z", rem / 3600, rem % 3600 / 60, rem % 60)
}

struct Transcript {
    path: PathBuf,
    clock: u64,
}

impl Transcript {
    fn add(&mut self, mut line: Value) {
        use std::io::Write;
        self.clock += 20;
        line["uuid"] = json!(uuid::Uuid::new_v4().to_string());
        line["timestamp"] = json!(iso(self.clock));
        line["sessionId"] = json!(SESSION_ID);
        line["isSidechain"] = json!(false);
        let mut f = std::fs::OpenOptions::new().create(true).append(true).open(&self.path).expect("transcript");
        writeln!(f, "{line}").expect("write transcript");
    }

    fn user(&mut self, text: &str) {
        self.add(json!({"type":"user","origin":{"kind":"human"},"message":{"role":"user","content":text}}));
    }

    fn assistant(&mut self, blocks: Vec<Value>) {
        self.add(json!({"type":"assistant","effort":"high","message":{"role":"assistant","model":"claude-opus-5-5","content":blocks}}));
    }

    fn result(&mut self, tool_id: &str, text: &str, is_error: bool) {
        self.add(json!({"type":"user","message":{"role":"user","content":[
            {"type":"tool_result","tool_use_id":tool_id,"content":text,"is_error":is_error}]}}));
    }
}

fn thinking(t: &str) -> Value {
    json!({"type":"thinking","thinking":t,"signature":"mock"})
}
fn text(t: &str) -> Value {
    json!({"type":"text","text":t})
}
fn tool(id: &str, name: &str, input: Value) -> Value {
    json!({"type":"tool_use","id":id,"name":name,"input":input})
}

/// Byte index where `s` reaches `cols` display columns (or its end).
fn split_at_cols(s: &str, cols: usize) -> usize {
    let mut w = 0;
    for (i, c) in s.char_indices() {
        w += display_cell_width(&c.to_string());
        if w > cols {
            return i;
        }
    }
    s.len()
}

/// Two path-bearing rows near the top of every fake Claude screen; the long one is hard-wrapped at column 80
/// (next row starts at column 0, no indent) the way a real terminal wraps it.
fn preview_rows(project: &Path) -> String {
    let long = format!("  → {}/docs/wrap/this-is-a-deliberately-long-directory-name/another-long-segment-name/wrapped-sample.txt", project.display());
    // The mock's tmp dir makes it ~170 columns, so it takes three rows.
    let (mut rest, mut rows) = (long.as_str(), Vec::new());
    while !rest.is_empty() {
        let at = split_at_cols(rest, 80);
        rows.push(&rest[..at]);
        rest = &rest[at..];
    }
    format!("  已寫入 src/preview-sample.ts:12 (relative)\n{}", rows.join("\n"))
}

fn idle_screen(hint: &str, project: &Path) -> String {
    let rule = "─".repeat(80);
    format!("● 準備好了，請說明下一步。\n{}\n\n{rule}\n❯ \n{rule}\n  {hint}", preview_rows(project))
}

/// Terminal grid for a Claude-surface screen text (rows clipped to 80 columns), so the web terminal view shows it.
fn screen_frame(surface_id: &str, text: &str) -> RenderGridFrame {
    let lines: Vec<&str> = text.lines().take(24).collect();
    let rows: Vec<Value> = lines
        .iter()
        .enumerate()
        .filter(|(_, l)| !l.is_empty())
        .map(|(i, l)| {
            let l = &l[..split_at_cols(l, 80)];
            json!({"row": i, "column": 0, "style_id": 0, "text": l, "cell_width": display_cell_width(l)})
        })
        .collect();
    let cursor = lines.iter().position(|l| l.starts_with("❯ ")).unwrap_or(0);
    serde_json::from_value(json!({
        "format": "cmux.render-grid.v1", "surface_id": surface_id, "state_seq": 1,
        "render_epoch": "web-mock-claude", "render_revision": 1,
        "columns": 80, "rows": 24, "full": true,
        "cursor": {"row": cursor, "column": 2, "visible": true, "style": "block", "blinking": false},
        "styles": [{"id":0,"foreground":"#D4D4D4","background":"#1E1E1E"}], "row_spans": rows, "active_screen": "primary",
        "terminal_background": "#1E1E1E", "terminal_foreground": "#D4D4D4"
    }))
    .expect("screen frame")
}

fn show_screen(backend: &MockCmuxBackend, surface_id: &str, text: &str) {
    backend.set_screen_text(surface_id, text);
    backend.set_frame_override(surface_id, Some(screen_frame(surface_id, text)));
}

fn permission_screen(project: &Path) -> String {
    format!(
        "{}\n{}\n Bash command\n\n   rm -rf build/sprite-cache\n   刪除暫存的 sprite 快取\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. Yes, and don't ask again for rm commands in\n      {}\n   3. No, and tell Claude what to do differently (esc)\n\n Esc to cancel · Tab to amend",
        preview_rows(project),
        "─".repeat(140), // wider than the longest line, or menu.rs finds no top border
        project.display()
    )
}

const RICH_REPLY: &str = r##"## 關卡編輯器 v2 規劃

我把 `docs/level-design.md` 讀完了，重點如下：

- 地圖資料
  - 每個關卡是一份 JSON，含 tilemap、敵人出生點、檢查點
  - Boss 房獨立成一張圖，貼圖放在 `assets/boss.png`
- 編輯流程
  1. 載入 sprite atlas
  2. 拖曳圖塊到格子上
     1. 按住 Shift 可以連續刷
     2. 按 Ctrl+Z 復原
  3. 儲存並回寫 atlas 索引

### 範例程式

```ts
export interface BossPhase {
  hpThreshold: number; // 血量低於此百分比時進入下一階段
  pattern: 'sweep' | 'summon' | 'rage';
}

export function nextPhase(hp: number, phases: BossPhase[]): BossPhase | undefined {
  return phases.find((p) => hp <= p.hpThreshold);
}
```

### 比較

| 方案 | 優點 | 缺點 |
| --- | --- | --- |
| 單一大圖集 | draw call 最少 | 載入較慢 |
| 每關一張圖集 | 載入快 | 切關有閃爍 |

參考文件：https://docs.example.com/level-editor （範例網址）。
"##;

const HOSTILE_REPLY: &str = r##"這則訊息是安全測試，請不要被嚇到。下面是刻意放進來的惡意字串，網頁客戶端必須把它們當成純文字顯示，不能執行：

<script>alert(1)</script>

<img src=x onerror=alert(1)>

[點我](javascript:alert(1))

如果你看到了彈出視窗，代表客戶端有 XSS 漏洞；只看到原始文字就是正常的。"##;

fn seed_history(t: &mut Transcript, project: &Path) {
    let asks = ["幫我加一個 Boss 血條 UI", "sprite atlas 打包後少了一張圖", "關卡存檔格式要不要加版本號", "檢查點重生位置偏了", "想做一個圖塊刷子工具", "撞擊判定在斜坡上會卡住", "把關卡編輯器的快捷鍵整理一下", "Boss 第二階段的彈幕太密了"];
    let answers = ["已經在 `src/LevelEditor.ts` 加上血條元件，血量變化會平滑補間", "原因是 atlas 設定的最大尺寸太小，調成 2048 後就完整了", "建議加上 `version` 欄位，讀檔時依版本做遷移", "重生點改成取最近檢查點的 tile 中心，不再用玩家座標", "刷子工具支援 1x1 到 5x5，Shift 連續刷", "斜坡改用 one-way 平台的判定，不再取整數格", "快捷鍵已整理成表格放進文件", "彈幕間隔從 0.1 秒調到 0.25 秒"];
    for i in 0..45 {
        t.user(&format!("{}（第 {} 輪）", asks[i % 8], i + 1));
        let mut blocks = vec![thinking(&format!("第 {} 輪：先確認現有程式再決定怎麼改。", i + 1))];
        if i % 4 == 0 {
            let id = format!("toolu_hist{i}");
            blocks.push(tool(&id, "Read", json!({"file_path": project.join("src/LevelEditor.ts")})));
            t.assistant(blocks);
            t.result(&id, "export class LevelEditor {\n  load(path: string) {}\n  save() {}\n}", false);
            blocks = vec![];
        }
        blocks.push(text(&format!("{}。第 {} 輪的重點：\n\n- 改動集中在編輯器模組\n- 已用 `npm test` 驗證", answers[i % 8], i + 1)));
        t.assistant(blocks);
    }
}

fn seed_latest(t: &mut Transcript, project: &Path) {
    let doc = project.join("docs/level-design.md");
    t.user("請讀 docs/level-design.md，然後幫我把 Boss 房的圖集打包起來並修正型別錯誤");
    t.assistant(vec![
        thinking("使用者要我先讀設計文件。接著要打包 Boss 房的圖集，所以得先看 atlas 腳本有沒有現成的指令。\n\n打包完再跑型別檢查，若失敗就修。"),
        tool("toolu_read1", "Read", json!({"file_path": doc})),
    ]);
    t.result("toolu_read1", "# 關卡設計\n\n## Boss 房\n- 三個階段\n- 貼圖：assets/boss.png\n\n## 圖集\n每關一張圖集，最大 2048。", false);
    t.assistant(vec![
        text("文件讀完了，開始打包圖集。"),
        tool("toolu_bash1", "Bash", json!({"description":"打包 Boss 房的 sprite atlas","command":"npm run atlas -- --room boss"})),
    ]);
    t.result("toolu_bash1", "> atlas --room boss\n讀取 12 張貼圖\n合併為 boss-room.png (1024x1024)\n輸出 boss-room.json\n完成，共耗時 0.8s", false);
    t.assistant(vec![tool("toolu_edit1", "Edit", json!({
        "file_path": project.join("src/LevelEditor.ts"),
        "old_string": "  load(path: string) {}",
        "new_string": "  load(path: string): LevelData {\n    return JSON.parse(readFileSync(path, 'utf8'));\n  }"
    }))]);
    t.result("toolu_edit1", "The file src/LevelEditor.ts has been updated.", false);
    t.assistant(vec![tool("toolu_bash2", "Bash", json!({"description":"型別檢查","command":"npm run typecheck"}))]);
    t.result("toolu_bash2", "Exit code 2\nsrc/LevelEditor.ts(3,12): error TS2304: Cannot find name 'readFileSync'.", true);
    t.assistant(vec![text(RICH_REPLY)]);
    t.add(json!({"type":"user","origin":{"kind":"human"},"message":{"role":"user","content":[
        {"type":"image","source":{"type":"base64","media_type":"image/png","data":PNG_B64}},
        {"type":"text","text":"[Image #1] 這是 Boss 目前的貼圖，幫我看看尺寸對不對"}]}}));
    t.assistant(vec![text("貼圖是 1x1 的佔位圖，正式版要換成 256x256。")]);
    t.user("再做一個 XSS 安全測試，用純文字回我");
    t.assistant(vec![text(HOSTILE_REPLY)]);

    // File-preview turn: 6 transcript items (user, Read call, result, Bash call, result, final text with plain paths).
    let p = project.display();
    t.user(&format!("請看 {p}/docs/notes.md 還有 {p}/src/preview-sample.ts:12 ，順便看 docs/notes.md"));
    t.assistant(vec![tool("toolu_prev1", "Read", json!({"file_path": project.join("src/preview-sample.ts")}))]);
    t.result("toolu_prev1", &format!("// preview sample\nconfig: {p}/data/config.json"), false);
    t.assistant(vec![tool("toolu_prev2", "Bash", json!({"description":"看 log 大小","command": format!("ls -l {p}/logs/big.log")}))]);
    t.result("toolu_prev2", &format!("-rw-r--r--  1 me  staff  1500000 Dec 19 10:00 {p}/logs/big.log\n{p}/docs/My Docs/spaced name.md"), false);
    t.assistant(vec![text(&format!("檔案都整理好了：\n\n- 程式：{p}/src/preview-sample.ts:12:5\n- 文件：{p}/docs/notes.md\n- 設計：{p}/docs/設計文件-關卡.md\n- 設定：請打開{p}/data/config.json。\n- 圖片：{p}/assets/pixel.png\n- SVG：{p}/assets/evil.svg\n- 影片：{p}/media/clip.webm\n- 影片 mp4：{p}/media/clip.mp4\n- 音訊：{p}/media/tone.mp3\n- 大 log：{p}/logs/big.log\n- 二進位：{p}/bin/blob.bin\n- 有空格：{p}/docs/My Docs/spaced name.md and then 還有 {p}/docs/Application Support/app/config.toml#L1。\n- 太大：{p}/media/huge.mp4\n- 不存在：{p}/docs/missing-file.txt\n\n相對路徑也可以：`src/preview-sample.ts:12`，或直接寫 docs/notes.md 也行。\n\n不是路徑：https://example.com/a/b.html 、/clear 、feat/chat-tab 。"))]);
}

const ANDROID_UUID: &str = "22222222-3333-4444-8555-666666666666";

fn now_secs() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs()
}

/// The collector state file the gateway polls; rewritten every 5 s so it never goes stale (60 s).
struct NeedsMe {
    path: PathBuf,
    items: Mutex<Vec<Value>>,
}

impl NeedsMe {
    fn write(&self) {
        let items = self.items.lock().unwrap().clone();
        let body = json!({"version": 1, "updatedAt": iso(now_secs()), "items": items});
        let tmp = self.path.with_extension("tmp"); // rename: the gateway never reads a half-written file
        std::fs::write(&tmp, body.to_string()).expect("needs-me tmp");
        std::fs::rename(&tmp, &self.path).expect("needs-me state");
    }

    fn set_waiting(&self, on: bool) {
        let mut items = self.items.lock().unwrap();
        items.retain(|i| i["category"] != "waiting");
        if on {
            // Backdated: the gateway alerts "waiting" only once it is >= 180 s old, so it fires on its next 5 s tick.
            items.push(need("waiting", "等你回覆", "cmux-main", Some(CLAUDE_UUID), "Claude 關卡編輯器", "Bash 權限：rm -rf build/sprite-cache", now_secs() - 185));
        }
        drop(items);
        self.write();
    }
}

fn need(category: &str, label: &str, ws: &str, surface_uuid: Option<&str>, surface: &str, summary: &str, since: u64) -> Value {
    json!({"category": category, "label": label, "workspace": {"id": null, "title": ws},
        "surface": {"id": surface_uuid, "title": surface}, "since": iso(since), "summary": summary})
}

const CLAUDE_QUOTA: &str = r##"#!/bin/sh
P=42
for a in "$@"; do [ "$a" = "--fresh" ] && { sleep 1; P=43; }; done
NOW=$(date +%s)
cat <<EOF
{"main":{"at":$NOW,"source":"live","usage":{"five_hour":{"pct":$P,"resets_at":"@H2@"},"seven_day":{"pct":18,"resets_at":"@D3@"},"weekly_scoped":{"Fable":{"pct":9,"resets_at":"@D3@"}}}},
"b":{"at":$NOW,"source":"stale","note":"rate limited","usage":{"five_hour":{"pct":94,"resets_at":"@H1@"},"seven_day":{"pct":61,"resets_at":"@D3@"}}},
"c":{"at":$NOW,"source":"live","usage":{"five_hour":{"pct":83,"resets_at":"@H2@"},"seven_day":{"pct":30,"resets_at":"@D3@"}}},
"d":{"at":$NOW,"source":"none","note":"尚未登入","usage":null}}
EOF
"##;

const CODEX_QUOTA: &str = r##"#!/bin/sh
NOW=$(date +%s)
cat <<EOF
{"codex":{"at":$NOW,"source":"session","plan":"team","usage":{"five_hour":{"pct":5,"resets_at":"@H2@"},"seven_day":{"pct":12,"resets_at":"@D3@"}}}}
EOF
"##;

/// Fake quota scripts (reset times baked in at startup) and a fake $HOME so no real email/burn data is read.
fn write_usage_fixtures(tmp: &Path, home: &Path) -> (PathBuf, PathBuf) {
    use std::os::unix::fs::PermissionsExt;
    let now = now_secs();
    let fill = |s: &str| {
        s.replace("@H1@", &iso(now + 3600)).replace("@H2@", &iso(now + 7200)).replace("@D3@", &iso(now + 3 * 86400))
    };
    let script = |name: &str, body: &str| {
        let p = tmp.join(name);
        std::fs::write(&p, fill(body)).unwrap();
        std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
        p
    };
    // b and c share a login on purpose (the client shows a "same login" warning); d has none.
    for (rel, email) in [(".claude.json", "main@example.com"), (".claude-b/.claude.json", "shared@example.com"), (".claude-c/.claude.json", "shared@example.com")] {
        let p = home.join(rel);
        std::fs::create_dir_all(p.parent().unwrap()).unwrap();
        std::fs::write(p, json!({"oauthAccount": {"emailAddress": email}}).to_string()).unwrap();
    }
    std::fs::create_dir_all(home.join(".config/claude-quota")).unwrap();
    std::fs::write(home.join(".config/claude-quota/burn.json"), json!({"until": iso(now + 3 * 86400)}).to_string()).unwrap();
    (script("claude-quota.sh", CLAUDE_QUOTA), script("codex-quota.sh", CODEX_QUOTA))
}

/// Transcripts with artifacts under the fake HOME: the main account's and one worker account's.
fn write_artifact_fixtures(home: &Path) {
    let url = |id: &str| format!("https://claude.ai/artifact/{id}");
    // Claude Code stores some tool results as JSON text inside a tool_result block.
    let as_text = |day: u32, v: Value| {
        json!({"type":"user","timestamp":format!("2026-11-{day}T10:00:00.000Z"),"message":{"role":"user","content":[
            {"type":"tool_result","tool_use_id":"toolu_a","content":[{"type":"text","text":v.to_string()}]}]}})
    };
    let published = |day: u32, id: &str, title: &str| {
        json!({"type":"user","timestamp":format!("2026-11-{day}T10:00:00.000Z"),"toolUseResult":{"url":url(id),"title":title}})
    };
    let main = [
        json!({"type":"user","timestamp":"2026-11-28T23:41:00.000Z","toolUseResult":{"artifacts":[
            {"title":"共編 UX 提案","url":url("TvHjfGudSVj9Kzh58uZn5p"),"updatedAt":"2026-11-28T23:40:44Z"}]}}),
        as_text(27, json!({"title":"<untrusted-document-fb727d1ad954>開會時怎麼用情境盤點表</untrusted-document-fb727d1ad954>",
            "url":url("8eEnrxVLz91CTy8NyQCYyf"),"version":3})),
        published(25, "HostileImgTitle0000001", "<img src=x onerror=window.__xss=1>惡意標題"),
        published(24, "HostileRtlTitle0000001", "安全\u{202E}gnp.exe"),
        published(23, "HostileLongTitle000001", &"長".repeat(1700)),
        json!({"type":"user","timestamp":"2026-11-22T10:00:00.000Z","toolUseResult":{"url":url("UntitledArtifact000001")}}),
    ];
    let worker = [published(26, "WorkerArtifact00000001", "worker 產的報告")];
    for (account, lines) in [(".claude", &main[..]), (".claude-b", &worker[..])] {
        let dir = home.join(account).join("projects/-mock-artifacts");
        std::fs::create_dir_all(&dir).expect("artifact dir");
        let text: String = lines.iter().map(|l| format!("{l}\n")).collect();
        std::fs::write(dir.join("artifacts.jsonl"), text).expect("artifact transcript");
    }
}

/// Fake pbcopy / osascript: each call appends one JSON line to clipboard-calls.jsonl next to the scripts.
/// pbcopy: {"cmd":"pbcopy","stdin_b64":"<base64 of stdin>"}; osascript: {"cmd":"osascript","argv_b64":["<base64 of each arg>",..]}.
/// Base64 keeps CJK text and quotes safe in plain sh; decode with Buffer.from(s,'base64').toString().
const FAKE_PBCOPY: &str = r##"#!/bin/sh
printf '{"cmd":"pbcopy","stdin_b64":"%s"}\n' "$(base64 | tr -d '\n')" >> "$(dirname "$0")/clipboard-calls.jsonl"
"##;
const FAKE_OSASCRIPT: &str = r##"#!/bin/sh
list=""
for a in "$@"; do list="$list${list:+,}\"$(printf %s "$a" | base64 | tr -d '\n')\""; done
printf '{"cmd":"osascript","argv_b64":[%s]}\n' "$list" >> "$(dirname "$0")/clipboard-calls.jsonl"
"##;

fn write_fake_clipboard(tmp: &Path) -> ClipboardCommands {
    use std::os::unix::fs::PermissionsExt;
    let make = |name: &str, body: &str| {
        let p = tmp.join(name);
        std::fs::write(&p, body).unwrap();
        std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
        p
    };
    ClipboardCommands { pbcopy: make("fake-pbcopy.sh", FAKE_PBCOPY), osascript: make("fake-osascript.sh", FAKE_OSASCRIPT) }
}

/// Builds the project dir, the Claude config dir and the Claude surface; returns the surface id.
async fn setup_claude(backend: &MockCmuxBackend, tmp: &Path) -> (String, PathBuf, PathBuf) {
    let project = tmp.join("project");
    for d in ["docs", "assets", "src", "logs", "data", "media", "bin", "docs/wrap/this-is-a-deliberately-long-directory-name/another-long-segment-name"] {
        std::fs::create_dir_all(project.join(d)).expect("project dir");
    }
    std::fs::write(project.join("docs/level-design.md"), "# 關卡設計\n\n## Boss 房\n\n- 三個階段：掃擊、召喚、狂暴\n- 貼圖：`assets/boss.png`\n\n## 圖集\n\n每關一張圖集，最大 2048x2048。\n").unwrap();
    std::fs::write(project.join("assets/boss.png"), base64::engine::general_purpose::STANDARD.decode(PNG_B64).unwrap()).unwrap();
    std::fs::write(project.join("src/LevelEditor.ts"), "export class LevelEditor {\n  load(path: string) {}\n  save() {}\n}\n").unwrap();

    // Files for the web client's file-preview tests (docs/missing-file.txt must stay absent).
    let w = |rel: &str, bytes: &[u8]| std::fs::write(project.join(rel), bytes).unwrap();
    w("src/preview-sample.ts", "// preview sample\n// Small TypeScript file used by the web client preview tests.\n\nexport interface Player {\n  name: string;\n  hp: number;\n  position: { x: number; y: number };\n}\n\nconst GRAVITY = 9.8;\n\n// TARGET LINE 12\nexport function applyGravity(p: Player, dt: number): Player {\n  return { ...p, position: { x: p.position.x, y: p.position.y - GRAVITY * dt } };\n}\n\nexport function heal(p: Player, amount: number): Player {\n  return { ...p, hp: Math.min(100, p.hp + amount) };\n}\n\nexport class Party {\n  private members: Player[] = [];\n\n  add(p: Player): void {\n    this.members.push(p);\n  }\n\n  alive(): Player[] {\n    return this.members.filter((m) => m.hp > 0);\n  }\n\n  totalHp(): number {\n    return this.members.reduce((sum, m) => sum + m.hp, 0);\n  }\n}\n\nexport const demo = new Party();\ndemo.add({ name: '勇者', hp: 80, position: { x: 0, y: 10 } });\ndemo.add({ name: '法師', hp: 55, position: { x: 2, y: 10 } });\nconsole.log(demo.totalHp());\n".as_bytes());
    let big: String = (1..=25000).map(|n| format!("log line {n:06} 2026-12-19 10:00:00 INFO job finished ok 完成\n")).collect();
    w("logs/big.log", big.as_bytes());
    w("docs/notes.md", "# 預覽筆記\n\n- 第一項\n- 第二項，有 **粗體** 字\n\n```ts\nconst answer = 42;\n```\n".as_bytes());
    w("data/config.json", br#"{"name":"mock","version":"1.0","items":[1,2,3],"nested":{"a":true}}"#);
    w("assets/pixel.png", include_bytes!("../../../web/tests/fixtures/sample.png"));
    w("assets/evil.svg", br##"<svg xmlns="http://www.w3.org/2000/svg" width="200" height="100"><rect width="200" height="100" fill="#3a7"/><script>window.__svgRan = true; document.title = 'PWNED';</script></svg>"##);
    w("media/clip.webm", include_bytes!("../../../web/tests/fixtures/sample.webm"));
    w("media/clip.mp4", include_bytes!("../../../web/tests/fixtures/sample.mp4"));
    w("media/tone.mp3", include_bytes!("../../../web/tests/fixtures/sample.mp3"));
    w("bin/blob.bin", &(0..1024).map(|i| (i % 256) as u8).collect::<Vec<u8>>());
    w("docs/設計文件-關卡.md", "# 關卡設計文件\n\n這是中文檔名的測試。\n".as_bytes());
    // Paths with spaces, and a sparse 101 MB file (over the gateway's 100 MB limit: "too large", 下載 disabled).
    std::fs::create_dir_all(project.join("docs/My Docs")).unwrap();
    std::fs::create_dir_all(project.join("docs/Application Support/app")).unwrap();
    w("docs/My Docs/spaced name.md", "# 有空格的檔名\n".as_bytes());
    w("docs/Application Support/app/config.toml", b"name = \"spaced\"\n");
    std::fs::File::create(project.join("media/huge.mp4")).unwrap().set_len(101 << 20).unwrap();
    w("docs/wrap/this-is-a-deliberately-long-directory-name/another-long-segment-name/wrapped-sample.txt", b"wrapped path ok\n");

    let cfg = tmp.join("claude");
    std::fs::create_dir_all(cfg.join("projects/-mock-project")).unwrap();
    std::fs::create_dir_all(cfg.join("commands")).unwrap();
    std::fs::write(cfg.join("settings.json"), r#"{"model":"opus[1m]"}"#).unwrap();
    std::fs::create_dir_all(cfg.join("cache/model-catalog")).unwrap();
    std::fs::write(cfg.join("cache/model-catalog/mock-cc.json"), include_str!("../tests/fixtures/model-catalog-cc.json")).unwrap();
    std::fs::write(cfg.join("commands/deploy-test.md"), "---\ndescription: 部署到測試環境\n---\n把目前的建置部署到測試環境。\n").unwrap();
    let path = cfg.join(format!("projects/-mock-project/{SESSION_ID}.jsonl"));
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs();
    let mut t = Transcript { path: path.clone(), clock: now - 4 * 3600 };
    seed_history(&mut t, &project);
    seed_latest(&mut t, &project);

    let surface = backend
        .create_surface("ws-main", Some("Claude 關卡編輯器"), Some("terminal"), project.to_str(), None)
        .await
        .expect("claude surface");
    backend.set_surface_uuid(&surface.id, CLAUDE_UUID);
    set_life(backend, agent_lifecycle::IDLE);
    backend.set_claude_session(CLAUDE_UUID, Some(ClaudeSession {
        session_id: SESSION_ID.into(),
        transcript_path: path.to_string_lossy().into(),
        cwd: project.to_str().map(String::from),
        launch_working_directory: project.to_str().map(String::from),
    }));
    // Starts in accept_edits; each Shift+Tab shows the next screen.
    let hints = ["⏸ plan mode on", "⏵⏵ auto mode on", "⏸ manual mode on", "⏵⏵ accept edits on"];
    backend.set_shift_tab_screens(hints.iter().map(|h| idle_screen(&format!("{h} (shift+tab to cycle)"), &project)).collect());
    show_screen(backend, &surface.id, &idle_screen("⏵⏵ accept edits on (shift+tab to cycle)", &project));
    (surface.id, project, path)
}

fn set_life(backend: &MockCmuxBackend, state: &'static str) {
    backend.set_agent_lifecycles(vec![SurfaceAgentLifecycle {
        surface_uuid: CLAUDE_UUID.into(),
        state,
        agent_kind: Some("claude".into()),
        session_id: Some(SESSION_ID.into()),
    }]);
}

enum Phase {
    Idle,
    /// Replies at the deadline; the draft is what was typed.
    Working(Instant, String),
    /// Waiting for a digit; holds the screen to restore.
    Menu(String),
}

/// Reacts to what the gateway types into the Claude surface. The tree poller picks up lifecycle
/// changes within its 2 s (10 s when nothing is watched) interval, so agent_state lags by that.
async fn fake_claude(backend: Arc<MockCmuxBackend>, gateway: Arc<CmuxGateway>, needs: Arc<NeedsMe>, surface: String, project: PathBuf, path: PathBuf) {
    let completed = |reply: String| {
        let (gateway, surface) = (gateway.clone(), surface.clone());
        async move {
            let body: String = reply.chars().take(60).collect();
            gateway
                .broadcast_event("agent.session.completed", json!({"event_id": uuid::Uuid::new_v4().to_string(), "workspace_id": "ws-main",
                    "surface_id": surface, "agent_kind": "claude", "category": "turn-complete", "body": body, "content_update": false}))
                .await;
        }
    };
    let mut t = Transcript { path, clock: SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs() };
    let (mut seen, mut draft, mut phase) = (0usize, String::new(), Phase::Idle);
    loop {
        tokio::time::sleep(Duration::from_millis(150)).await;
        let inputs = backend.sent_inputs();
        for (sid, input) in inputs.iter().skip(seen) {
            if *sid != surface {
                continue;
            }
            phase = match (std::mem::replace(&mut phase, Phase::Idle), input.as_str()) {
                (Phase::Menu(saved), d @ ("1" | "2" | "3")) => {
                    show_screen(&backend, &surface, &saved);
                    let reply = if d == "3" {
                        t.result("toolu_menu", "The user doesn't want to proceed with this tool use. The tool use was rejected.", true);
                        "好的，我不會刪除快取。要換個方式清理嗎？"
                    } else {
                        t.result("toolu_menu", "已刪除 build/sprite-cache", false);
                        "快取已清掉，下次打包會重新產生圖集。"
                    };
                    t.assistant(vec![text(reply)]);
                    set_life(&backend, agent_lifecycle::IDLE);
                    needs.set_waiting(false);
                    completed(reply.to_string()).await;
                    Phase::Idle
                }
                (p @ Phase::Menu(_), _) => p,
                (Phase::Working(..), "\x1b") => {
                    set_life(&backend, agent_lifecycle::IDLE);
                    Phase::Idle
                }
                (p @ Phase::Working(..), _) => p,
                // `/model` shows in the input box, then echoes with its reply above it.
                (Phase::Idle, "\r") if draft.starts_with("/model ") => {
                    let d = std::mem::take(&mut draft);
                    let boxed = format!("{}\n❯ {d}\n", "─".repeat(80));
                    let done = format!("❯ {d}\n  ⎿  Set model to `{}` and saved as your default for new sessions\n{}\n❯ \n", &d[7..], "─".repeat(80));
                    let screen = backend.read_screen_text(&surface, 120).await.unwrap_or_default();
                    show_screen(&backend, &surface, &screen.replace(&boxed, &done));
                    Phase::Idle
                }
                (Phase::Idle, s) if draft.is_empty() && s.starts_with("/model ") => {
                    draft.push_str(s);
                    let screen = backend.read_screen_text(&surface, 120).await.unwrap_or_default();
                    show_screen(&backend, &surface, &screen.replace("❯ \n", &format!("❯ {s}\n")));
                    Phase::Idle
                }
                (Phase::Idle, "\r") if !draft.trim().is_empty() => {
                    let d = std::mem::take(&mut draft);
                    t.user(&d);
                    set_life(&backend, agent_lifecycle::WORKING);
                    Phase::Working(Instant::now() + Duration::from_millis(800), d)
                }
                (Phase::Idle, s) => {
                    if !s.starts_with('\x1b') && s != "\r" {
                        draft.push_str(s);
                    }
                    Phase::Idle
                }
            };
        }
        seen = inputs.len();
        if matches!(&phase, Phase::Working(at, _) if Instant::now() >= *at) {
            let Phase::Working(_, d) = std::mem::replace(&mut phase, Phase::Idle) else { unreachable!() };
            if d.contains("權限") || d.contains("選單") {
                t.assistant(vec![
                    thinking("要清掉暫存的 sprite 快取，這個指令會刪檔，需要使用者同意。"),
                    tool("toolu_menu", "Bash", json!({"description":"刪除暫存的 sprite 快取","command":"rm -rf build/sprite-cache"})),
                ]);
                let saved = backend.read_screen_text(&surface, 120).await.unwrap_or_default();
                show_screen(&backend, &surface, &permission_screen(&project));
                set_life(&backend, agent_lifecycle::NEEDS_INPUT);
                needs.set_waiting(true);
                phase = Phase::Menu(saved);
            } else {
                let short: String = d.chars().take(40).collect();
                let reply = if d == "給我 artifact 連結" {
                    "做好了：[開會時怎麼用情境盤點表](https://claude.ai/artifact/8eEnrxVLz91CTy8NyQCYyf)".to_string()
                } else {
                    format!("收到：{short}\n\n- 我會先檢查 `src/LevelEditor.ts`\n- 再回報結果")
                };
                t.assistant(vec![thinking("先理解需求，再回覆。"), text(&reply)]);
                set_life(&backend, agent_lifecycle::IDLE);
                completed(reply).await;
            }
        }
    }
}

fn main() {
    let tmp = std::env::temp_dir().join(format!("cmux-web-mock-{}", std::process::id()));
    std::fs::create_dir_all(&tmp).expect("temp dir");
    // Before any thread exists: the gateway reads emails/burn.json/thumbnail cache through $HOME.
    let home = tmp.join("home");
    std::fs::create_dir_all(&home).expect("fake home");
    std::env::set_var("HOME", &home);
    tokio::runtime::Builder::new_multi_thread().enable_all().build().expect("runtime").block_on(run(tmp, home));
}

async fn run(tmp: PathBuf, home: PathBuf) {
    let port: u16 = std::env::var("WEB_MOCK_PORT").ok().and_then(|p| p.parse().ok()).unwrap_or(18190);
    let token = std::env::var("WEB_MOCK_TOKEN").unwrap_or_else(|_| "mock-token".into());
    let missing = tmp.join("no-such-command");
    let (quota, codex_quota) = write_usage_fixtures(&tmp, &home);
    write_artifact_fixtures(&home);

    let backend = Arc::new(MockCmuxBackend::new());
    backend.set_frame_override("surf-main-1", Some(rich_frame()));
    backend.set_frame_override("surf-main-3", Some(alternate_frame()));

    let (claude_id, project, transcript) = setup_claude(&backend, &tmp).await;
    // A second candidate folder for the new-session dialog.
    let android_dir = tmp.join("android-app");
    std::fs::create_dir_all(&android_dir).expect("android dir");
    let android = backend
        .create_surface("ws-android", Some("android-app"), Some("terminal"), android_dir.to_str(), None)
        .await
        .expect("android surface");
    backend.set_surface_uuid(&android.id, ANDROID_UUID);

    let now = now_secs();
    let needs = Arc::new(NeedsMe {
        path: tmp.join("needs-me.json"),
        items: Mutex::new(vec![
            need("long", "跑太久", "android-dev", Some(ANDROID_UUID), "android-app", "Gradle 建置已執行 25 分鐘", now - 1500),
            json!({"category": "stuck", "label": "卡住", "kind": "worker", "cwd": "/Users/dev/worker-a",
                "workspace": {"id": null, "title": "/Users/dev/worker-a"}, "surface": {"id": null, "title": "worker-a"},
                "since": iso(now - 180), "summary": "等待鎖定 3 分鐘"}),
            need("done", "做完待看", "cmux-main", Some(CLAUDE_UUID), "Claude 關卡編輯器", "圖集已打包完成", now - 1200),
        ]),
    });
    needs.write();
    let n = needs.clone();
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(5)).await;
            n.write();
        }
    });

    let gateway = Arc::new(
        CmuxGateway::new("127.0.0.1", port, &token, backend.clone())
            .expect("gateway")
            .with_uploads_root(tmp.join("uploads"))
            .with_clipboard_commands(write_fake_clipboard(&tmp))
            .with_updates_dir(tmp.join("updates"))
            .with_needs_me_state(needs.path.clone())
            .with_needs_me_command(missing.clone())
            .with_quota_command(quota)
            .with_codex_quota_command(codex_quota),
    );
    tokio::spawn(fake_claude(backend.clone(), gateway.clone(), needs.clone(), claude_id.clone(), project.clone(), transcript));
    let listener = gateway.start().await.expect("bind");

    let live = backend.clone();
    tokio::spawn(async move {
        let mut n = 0u64;
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            n += 1;
            let _ = live
                .send_input("surf-android-2", &format!("I/ActivityManager: tick {n}\r"))
                .await;
        }
    });

    println!("claude surface: {claude_id}  project: {}", project.display());
    println!("needs-me state: {}", needs.path.display());
    println!("uploads dir: {}", tmp.join("uploads").display());
    println!("clipboard calls: {}", tmp.join("clipboard-calls.jsonl").display());
    println!("web mock: http://127.0.0.1:{port}/  token: {token}  (Ctrl+C to stop)");
    tokio::select! {
        _ = gateway.clone().run_with_listener(listener) => {}
        _ = tokio::signal::ctrl_c() => {}
    }
    gateway.stop().await;
    let _ = std::fs::remove_dir_all(&tmp);
}
