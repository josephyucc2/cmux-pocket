# cmux Pocket web client

## 目的
Desktop browser (Chrome/Edge on Windows, over Tailscale) client that mirrors the Mac's cmux terminals.
UI is zh-TW only, desktop only. It speaks the same WebSocket protocol as the Android app and coexists with the phone.

## Architecture
- The gateway (crates/cmux-pocket-gateway) peeks each incoming connection: a plain HTTP GET is answered from the
  web/ files embedded at compile time; a WebSocket upgrade goes to the normal protocol handler. Same port (8090).
- Embedded files are listed in the files table in `crates/cmux-pocket-gateway/src/web.rs` (one line per file;
  add a line when adding a file). Served: `/` -> index.html, `/web/<name>` for index.html, style.css, app.js, term.js, input.js.
- No build step, no CDN, system fonts only. CSP is strict (script/style `'self'`): no inline script/style/handlers.

| file | role |
|---|---|
| app.js | screens (login/main), WebSocket + RPC, sidebar, surface select/replay, wheel/paste, reconnect, `window.__pocket` (test hook: `view`, `state`) |
| term.js | `GridEngine` (port of RenderGridStateEngine.applyFrameInternal), `TerminalView` (canvas), `cellWidth` |
| input.js | `encodeKey` (port of TerminalKeyEncoder.kt), `attachInput` (keydown/input/composition/paste on a hidden textarea) |

## Protocol used
auth -> `mobile.events.subscribe` (terminal.render_grid, workspace.tree, mobile.sync.delta) -> `mobile.workspace.list`
-> `mobile.client.visibility` -> `mobile.surface.focus` + `mobile.terminal.replay` (single flight) ;
`mobile.terminal.input`, `mobile.terminal.scroll` (only when no local scrollback), `diagnostics.stats` every 20 s as liveness.
Reconnect backoff 1,2,4,8,15 s (max), reset after auth_ok. No auto-reconnect after auth_error or logout.
- **No viewport report**: the client never sends `mobile.terminal.viewport` / `terminal.viewport` (it would reflow the Mac and the phone). The host grid is rendered as-is and scaled/scrolled in the browser.
- **Token**: typed once, kept only in localStorage `cmuxPocket.token`; never in the bundle, URL or logs; "登出 / 清除密鑰" removes it. A wrong token is also removed. `cmuxPocket.lastSurface` (not secret) remembers the selected tab.

## Run the mock
`cargo run -p cmux-pocket-gateway --example web_mock` then open http://127.0.0.1:18190/ , token `mock-token`
(env `WEB_MOCK_PORT`, `WEB_MOCK_TOKEN`). Never point the web client dev work at the live gateway (8090) or brew (8088).

## Test
- `cargo test -p cmux-pocket-gateway --test web_static_tests`
- `node --test 'web/tests/*.test.mjs'` (node 25 does not accept a bare directory)
- End-to-end: `cargo build -p cmux-pocket-gateway --example web_mock && node web/tests/shots.mjs` starts the mock and headless Chrome itself (CDP on 9339, temp profile, killed at the end), prints one PASS/FAIL line per check (login, bad token, sidebar, styles/CJK, local scrollback, alt-screen host scroll, typing, 注音 composition sent once, Ctrl+C/Up/Shift+Tab, paste, live updates, no viewport RPC, reconnect, logout) and writes `web/shots/*.png` (gitignored). It records outgoing RPCs via `window.__sent` (auth frame excluded). Add new checks there in later phases.

## Deploy
Rebuild/install the gateway binary (web/ is embedded). Tailscale Serve already proxies 8090.

## Phase 1 delivered
Login, sidebar with workspaces/surfaces/agent badges, terminal view with local scrollback + host scroll,
keyboard + Chinese IME input, right-click paste, auto-reconnect, visibility reporting.

## Known gaps
- No deflate compression (auth sends no `compression`).
- No text selection / copy.
- The mock emits only full frames, so delta/need_replay paths are covered by unit tests only.
- The hidden textarea sits at the terminal's bottom-left, so the IME candidate window does not follow the cursor.
- No chat / usage / notifications / create / close / rename (phases 2-3).
