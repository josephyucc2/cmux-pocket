# cmux Pocket web client

## 目的
Desktop browser (Chrome/Edge on Windows, over Tailscale) client that mirrors the Mac's cmux terminals.
UI is zh-TW only, desktop only. It speaks the same WebSocket protocol as the Android app and coexists with the phone.

## Architecture
- The gateway (crates/cmux-pocket-gateway) peeks each incoming connection: a plain HTTP GET is answered from the
  web/ files embedded at compile time; a WebSocket upgrade goes to the normal protocol handler. Same port (8090).
- Embedded files are listed in the files table in `crates/cmux-pocket-gateway/src/web.rs` (one line per file;
  add a line when adding a file). Served: `/` -> index.html, `/web/<name>` for index.html, style.css, app.js, term.js, input.js, chat.js, chatlogic.js, markdown.js.
- No build step, no CDN, system fonts only. CSP is strict (script/style `'self'`): no inline script/style/handlers.

| file | role |
|---|---|
| app.js | screens (login/main), WebSocket + RPC, sidebar, surface select/replay, wheel/paste, reconnect, `window.__pocket` (test hook: `view`, `state`) |
| term.js | `GridEngine` (port of RenderGridStateEngine.applyFrameInternal), `TerminalView` (canvas), `cellWidth` |
| input.js | `encodeKey` (port of TerminalKeyEncoder.kt), `attachInput` (keydown/input/composition/paste on a hidden textarea) |
| chat.js | `createChat`: Claude chat view (port of android chat/ChatController.kt): per-surface state, chat.history + chat.update, rows, tool cards, permission card, composer, slash menu, mode/model selects, file download, new-session dialog |
| chatlogic.js | pure helpers ported from ChatLogic.kt / NewClaudeSessionDialog.kt / SurfaceAgentStatus.kt (buildChatRows, dropMatched, downloadablePath, toolLabel, slashMatches, classifyClaudeStartError, ...) |
| markdown.js | `renderMarkdown(text, {pathOf})` -> DocumentFragment. Builds every node itself (createElement/textContent), never innerHTML; only http/https links (target _blank, rel noopener noreferrer); images never load; `pathOf` turns code spans into `a.file-link[data-path]` |

## Protocol used
auth -> `mobile.events.subscribe` (terminal.render_grid, workspace.tree, mobile.sync.delta) -> `mobile.workspace.list`
-> `mobile.client.visibility` -> `mobile.surface.focus` + `mobile.terminal.replay` (single flight) ;
`mobile.terminal.input`, `mobile.terminal.scroll` (only when no local scrollback), `diagnostics.stats` every 20 s as liveness.
Reconnect backoff 1,2,4,8,15 s (max), reset after auth_ok. No auto-reconnect after auth_error or logout.
- **No viewport report**: the client never sends `mobile.terminal.viewport` / `terminal.viewport` (it would reflow the Mac and the phone). The host grid is rendered as-is and scaled/scrolled in the browser.
- **Token**: typed once, kept only in localStorage `cmuxPocket.token`; never in the bundle, URL or logs; "登出 / 清除密鑰" removes it. A wrong token is also removed. `cmuxPocket.lastSurface` (not secret) remembers the selected tab.

## Chat view (phase 2)
- Per surface a 「對話 | 終端」 switch in the top bar. Default: chat when `agent_kind === 'claude'` and not dead (like Android after 0c7ad42), else terminal. Only an explicit pick is stored, in localStorage `cmuxPocket.viewModes` ({surface id: 'chat'|'terminal'}).
- The gateway keeps one chat watch per connection: chat.js tracks the one live surface (`liveSid`); any switch (A -> B, hide, reconnect) drops the previous surface's live flag, so showing it again re-runs chat.history with its cursor (Android bind). A switch also clears that surface's old menu card until it is re-read. In chat view no terminal replay is fetched and frames are ignored; switching to 終端 replays. A newly created Claude tab opens in chat for this page session only (in-memory, not stored as a pick). Thumbnail blob: URLs are revoked when their row is dropped or rebuilt.
- Chat view sends `mobile.client.visibility` with `view:"chat"` (the gateway then pauses terminal frames for this connection and polls the transcript); leaving it sends `chat.unwatch`; back to terminal = visibility `view:"terminal"` + replay.
- Loading: `chat.history` (with `after` = the last cursor, retried every 3 s), then the gateway pushes `chat.update` events (same shape) while the watch is live. A reconnect drops the watch, so the next show re-runs chat.history with the cursor. Rows are rebuilt with `buildChatRows`; DOM nodes are cached per row key + JSON signature, so only changed rows re-render. Only the newest 100 rows are in the DOM; 「顯示較早的…」 adds 100 more (the gateway's history is a tail: ~8 MB / 3000 items).
- Rows: user bubble (pending until the transcript echoes it, `dropMatched`), assistant Markdown, narration, compact summary (collapsed), thinking (collapsed `<details>`), tools (one collapsed `<details>` per tool: label like Android's toolLabel, input / diff / result inside). Images: `file.read` with `max_px` (or `chat.image` by ref; an empty or failed read falls back to the transcript copy) -> blob: URL. File links (code spans / chips that pass `downloadablePath`) download through `file.read` with `download:true` in 512 KB chunks (size + mtime_ns checked), saved via a blob: `<a download>`.
- Status at the top from the surface's agent state: 工作中 / 等你回應 / 閒置 / 已結束.
- Menus: the card follows Android: on a change to needs_input (or a screen read that finds one) it polls `chat.prompt` every 2 s; options are buttons -> `chat.answer {key, prompt_id}`; a body over 12 lines must be expanded first; `-32602` = refused (menu changed), re-read. While a card is up the composer is disabled. Checkbox (multi-select) menus come back as no prompt from the gateway -> 「請切到終端」 (same as Android).
- Composer: Enter sends, Shift+Enter newline, nothing is sent while composing (`isComposing` / keyCode 229 / compositionstart..end). Send = `chat.prompt` (refuse when a menu is up or the input box is not ready), `mobile.terminal.input` text, 250 ms, `\r` as key — Android's deliver(). While working: 停止（Esc） sends `\x1b`, 立即送出 sends Ctrl+X, Ctrl+S (Claude Code chat:sendNow) like Android. "/" opens the menu from `chat.commands` (fallback: built-ins); arrows / Tab / Enter pick, Esc clears.
- Mode select -> `chat.mode.get/set` (manual / accept_edits / plan / auto; `-32041` marks a mode unsupported). Model / effort selects -> `chat.model.set` (45 s). All input-driving calls for a surface go through one promise chain (Android's inputMutex).
- 「＋ 新增 Claude 對話」 (sidebar): dialog like NewClaudeSessionDialog.kt: account chips 主帳號/b/c/d (`account` only sent when not main; last successful choice in `cmuxPocket.claudeAccount`), folder + candidates (recent in `cmuxPocket.recentFolders`, then cwd of the selected tab / its workspace / others), optional first message; `mobile.surface.create {launch:"claude"}` with a 15 s timeout; errors mapped like Android (找不到資料夾 / 要寫完整路徑 / 沒有及時回應 / 還沒連上 Mac / 無法啟動 Claude：…). On success it selects the new tab in chat view.

## Run the mock
`cargo run -p cmux-pocket-gateway --example web_mock` then open http://127.0.0.1:18190/ , token `mock-token`
(env `WEB_MOCK_PORT`, `WEB_MOCK_TOKEN`). Phase 2 adds tab「#4 Claude 關卡編輯器」 (ws-main): a fake Claude session with a ~175-item fake zh-TW transcript under `$TMPDIR/cmux-web-mock-<pid>/claude/projects/-mock-project/` (thinking, Read/Bash/Edit/failed tools, rich Markdown, a pasted image, a hostile-text message), project files `docs/level-design.md`, `assets/boss.png`, `src/LevelEditor.ts`, a custom command `deploy-test`, mode cycling via Shift+Tab screens, and a fake Claude loop: text + `\r` appends the prompt and a reply ("收到：…"); a prompt containing 權限 or 選單 shows a Bash permission menu (needs_input) that digits 1/2/3 answer; Esc while working -> idle. Plain tab「android-app」 has a cwd (second candidate folder). The tree poller updates agent_state every 2-10 s, so status changes lag in the mock. Never point the web client dev work at the live gateway (8090) or brew (8088).

## Test
- `cargo test -p cmux-pocket-gateway --test web_static_tests`
- `node --test 'web/tests/*.test.mjs'` (node 25 does not accept a bare directory): term, input, chatlogic (Android ChatLogic cases), markdown (hostile input: <script>, <img onerror>, javascript:/data: links, tag allowlist, source never uses HTML sinks, pathological input timing)
- End-to-end: `cargo build -p cmux-pocket-gateway --example web_mock && node web/tests/shots.mjs` starts the mock and headless Chrome itself (CDP on 9339, temp profile, killed at the end), prints one PASS/FAIL line per check (login, bad token, sidebar, styles/CJK, local scrollback, alt-screen host scroll, typing, 注音 composition sent once, Ctrl+C/Up/Shift+Tab, paste, live updates, no viewport RPC, reconnect, logout, and phase 2: chat by default for the Claude tab, history + visibility view chat, status, Markdown, thinking collapsed, hostile text, pasted image, history paging, tool card expand, file download, IME Enter not sending, Shift+Enter, send + live append, permission menu -> chat.answer, mode set, slash menu, view switch remembered, new-session dialog with error + success) and writes `web/shots/*.png` (gitignored; phase 2 = 10b-19). The web files are embedded with include_bytes!: rebuild the example after editing web/ before running it. It records outgoing RPCs via `window.__sent` (auth frame excluded). Add new checks there in later phases.

## Deploy
Rebuild/install the gateway binary (web/ is embedded). Tailscale Serve already proxies 8090.

## Phase 1 delivered
Login, sidebar with workspaces/surfaces/agent badges, terminal view with local scrollback + host scroll,
keyboard + Chinese IME input, right-click paste, auto-reconnect, visibility reporting.

## Phase 2 delivered
Chat view (history, live updates, Markdown, tool cards, thinking, images, downloads), permission menus with buttons, composer (IME-safe, stop, send now, slash menu), mode / model / effort selects, per-surface 對話/終端 switch, new Claude session dialog with accounts; mock Claude session; unit tests for chatlogic + markdown.

## Known gaps
- No deflate compression (auth sends no `compression`).
- No text selection / copy.
- The mock emits only full frames, so delta/need_replay paths are covered by unit tests only.
- The hidden textarea sits at the terminal's bottom-left, so the IME candidate window does not follow the cursor.
- No usage page / notifications / workspace+tab create (plain terminal) / close / rename (phase 3).
- Chat: no attachments (Android's file.upload of pictures/files), no MCP sheet, no copy buttons on replies, no tap-to-download on plain-text paths (only code spans, link targets and chips), no diff side-by-side view. Multi-select menus need the terminal (gateway returns no prompt for them, same as Android).
- The model select cannot succeed in the mock (`chat.model.set` types /model and waits for a screen the mock never draws; the error toast is shown).
- Markdown: no setext headings, no lazy list continuation, link text cannot contain "]", nesting deeper than 12 levels falls back to text.
- No compression; whole history replays on reconnect only from the cursor (fine), but the visible-rows cap (100 + pages) is client-side only.
