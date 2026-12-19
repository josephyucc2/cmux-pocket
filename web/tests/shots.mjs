// Dev-only end-to-end check: mock gateway + headless Chrome over CDP. Writes web/shots/*.png.
// Run: cargo build -p cmux-pocket-gateway --example web_mock && node web/tests/shots.mjs
import { spawn } from "node:child_process";
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const shots = join(root, "web", "shots");
mkdirSync(shots, { recursive: true });
const PORT = 18190, CDP = 9339, URL0 = "http://127.0.0.1:" + PORT + "/";
const CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const procs = [];
let mock = null;
const checks = [];
const check = (name, ok, detail) => { checks.push({ name, ok: !!ok, detail }); };

function startMock() {
  mock = spawn(join(root, "target/debug/examples/web_mock"), [], { env: { ...process.env, CMUX_POCKET_NO_LAUNCHD: "1" }, stdio: "ignore" });
  procs.push(mock);
}
async function waitHttp(url, ms = 15000) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const r = await fetch(url); if (r.ok) return; } catch {} await sleep(200); }
  throw new Error("timeout waiting " + url);
}
const killAll = () => { for (const p of procs) try { p.kill("SIGKILL"); } catch {} };
const hardStop = setTimeout(() => { console.error("overall timeout"); killAll(); process.exit(2); }, 480000);

const userDir = mkdtempSync(join(tmpdir(), "pocket-chrome-"));
try {
  startMock();
  await waitHttp(URL0);
  const chrome = spawn(CHROME, ["--headless=new", "--use-mock-keychain", "--no-first-run", "--disable-gpu", "--user-data-dir=" + userDir,
    "--remote-debugging-port=" + CDP, "--window-size=1400,900", "about:blank"], { stdio: "ignore" });
  procs.push(chrome);
  await waitHttp("http://127.0.0.1:" + CDP + "/json/version");
  const page = (await (await fetch("http://127.0.0.1:" + CDP + "/json/list")).json()).find((t) => t.type === "page");
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((r, j) => { ws.onopen = r; ws.onerror = j; });
  let n = 0; const waits = new Map(); const errors = [];
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && waits.has(m.id)) { waits.get(m.id)(m); waits.delete(m.id); }
    if (m.method === "Runtime.exceptionThrown") errors.push(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text);
    if (m.method === "Runtime.consoleAPICalled" && m.params.type === "error") errors.push(m.params.args.map((a) => a.value ?? a.description).join(" "));
    if (m.method === "Log.entryAdded" && m.params.entry.level === "error") errors.push(m.params.entry.text);
  };
  const cdp = (method, params = {}) => new Promise((r) => { const id = ++n; waits.set(id, r); ws.send(JSON.stringify({ id, method, params })); });
  const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + r.result.exceptionDetails.text); return r.result.result.value; };
  const until = async (expr, ms = 8000) => { const end = Date.now() + ms; while (Date.now() < end) { if (await js(expr)) return true; await sleep(100); } return false; };
  const shot = async (name) => { const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(shots, name + ".png"), Buffer.from(r.result.data, "base64")); };
  const gridText = "__pocket.view.engine.grid.map(r => r.map(c => c.ch).join('')).join('\\n')";
  const sent = "window.__sent";
  const key = async (k, code, vk, modifiers = 0, text) => {
    await cdp("Input.dispatchKeyEvent", { type: text ? "keyDown" : "rawKeyDown", key: k, code, windowsVirtualKeyCode: vk, modifiers, text });
    await cdp("Input.dispatchKeyEvent", { type: "keyUp", key: k, code, windowsVirtualKeyCode: vk, modifiers });
  };
  const clickSurf = (label) => js("(() => { const r = [...document.querySelectorAll('.surf')].find(e => e.textContent.includes(" + JSON.stringify(label) + ")); r.click(); return true; })()");

  await cdp("Page.enable"); await cdp("Runtime.enable"); await cdp("Log.enable");
  await cdp("Emulation.setDeviceMetricsOverride", { width: 1400, height: 900, deviceScaleFactor: 1, mobile: false });
  // Record outgoing RPCs (never the auth frame, so no token in the record).
  // Stub Notification before the app loads: proves permission is never asked on load, and records what is posted.
  await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__asked=0;window.__notes=[];window.Notification=class{constructor(t,o){this.title=t;this.body=o&&o.body;this.tag=o&&o.tag;this.closed=false;window.__notes.push(this);}close(){this.closed=true;}static async requestPermission(){window.__asked++;window.Notification.permission='granted';return 'granted';}};window.Notification.permission='default';" });
  await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__sent=[];const s=WebSocket.prototype.send;WebSocket.prototype.send=function(d){window.__ws=this;try{const m=JSON.parse(d);if(m.method)window.__sent.push({method:m.method,params:m.params});}catch{}return s.call(this,d);};" });
  await cdp("Page.navigate", { url: URL0 });
  await until("!!document.getElementById('token') && !document.getElementById('login').classList.contains('hidden')");
  await shot("01-login");

  await js("document.getElementById('token').value='wrong-token'; document.getElementById('login-form').requestSubmit(); true");
  check("bad token shows error", await until("document.getElementById('login-error').textContent.includes('密鑰錯誤')"));
  await shot("02-bad-token");

  await js("document.getElementById('token').value='mock-token'; document.getElementById('login-form').requestSubmit(); true");
  check("connects", await until("__pocket.state.status==='connected'"));
  check("sidebar lists surfaces", await until("document.querySelectorAll('.surf').length>=6"), await js("[...document.querySelectorAll('.surf')].map(e=>e.textContent).join(' | ')"));
  check("token not in URL", !(await js("location.href")).includes("mock-token"));
  await shot("03-connected");

  await clickSurf("#1 zsh");
  check("showcase baseline", await until("__pocket.view.engine.hasBaseline && __pocket.view.engine.scrollback.length>=200"), await js("__pocket.view.engine.scrollback.length"));
  const g1 = await js(gridText);
  check("wide CJK rendered in grid", /繁|中文|你好/.test(g1));
  const attrs = await js("(() => { const f = __pocket.view.engine.grid.flat(); return {bold:f.some(c=>c.bold), italic:f.some(c=>c.italic), underline:f.some(c=>c.underline), inverse:f.some(c=>c.inverse), wide:f.some(c=>c.width===2), colors:new Set(f.map(c=>c.fg)).size}; })()");
  check("styles present", attrs.bold && attrs.italic && attrs.underline && attrs.inverse && attrs.wide && attrs.colors >= 4, attrs);
  await shot("04-showcase");

  const box = await js("(() => { const r = document.getElementById('term').getBoundingClientRect(); return {x:r.x+r.width/2, y:r.y+r.height/2}; })()");
  await cdp("Input.dispatchMouseEvent", { type: "mouseWheel", x: box.x, y: box.y, deltaX: 0, deltaY: -800 });
  check("local scrollback", await until("__pocket.view.scrollOffset>0"), await js("__pocket.view.scrollOffset"));
  await shot("05-scrollback");
  await js("document.getElementById('pill').click(); true");
  check("pill returns to bottom", await until("__pocket.view.scrollOffset===0"));

  // ---------- phase 3: deflate, selection copy, IME position, zoom ----------
  check("deflate negotiated, binary frames inflated", await js("__pocket.state.compression==='deflate' && __pocket.state.binaryFrames>0"), await js("[__pocket.state.compression, __pocket.state.binaryFrames]"));
  await js("window.__clip=[]; Object.defineProperty(navigator, 'clipboard', {configurable: true, value: {writeText: async (t) => { window.__clip.push(t); }, readText: async () => ''}}); true");
  const cell = async (row, col) => js("(() => { const v = __pocket.view, r = v.canvas.getBoundingClientRect(); return {x: r.left + (" + col + " + 0.5) * v.cw, y: r.top + (" + row + " + 0.5) * v.ch}; })()");
  const drag = async (a, b) => {
    await cdp("Input.dispatchMouseEvent", { type: "mousePressed", x: a.x, y: a.y, button: "left", buttons: 1, clickCount: 1 });
    await cdp("Input.dispatchMouseEvent", { type: "mouseMoved", x: (a.x + b.x) / 2, y: (a.y + b.y) / 2, button: "left", buttons: 1 });
    await cdp("Input.dispatchMouseEvent", { type: "mouseMoved", x: b.x, y: b.y, button: "left", buttons: 1 });
    await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", x: b.x, y: b.y, button: "left", buttons: 0, clickCount: 1 });
  };
  await drag(await cell(0, 0), await cell(0, 20));
  check("mouse drag selects terminal text", await js("__pocket.view.hasSelection && __pocket.view.selectionText()==='cmux web mock: styles'"), await js("__pocket.view.selectionText()"));
  await shot("22-selection");
  const c0 = await cell(0, 5);
  await cdp("Input.dispatchMouseEvent", { type: "mousePressed", x: c0.x, y: c0.y, button: "right", buttons: 2, clickCount: 1 });
  await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", x: c0.x, y: c0.y, button: "right", buttons: 0, clickCount: 1 });
  check("right-click copies the selection", await until("window.__clip.includes('cmux web mock: styles') && !__pocket.view.hasSelection"), await js("window.__clip"));
  await drag(await cell(1, 0), await cell(2, 4));
  await js("document.getElementById('kbd').focus(); true");
  const inN = sent + ".filter(m=>m.method==='mobile.terminal.input').length";
  const in0 = await js(inN);
  await key("C", "KeyC", 67, 10); // Ctrl+Shift+C
  check("Ctrl+Shift+C copies multi-row selection, sends nothing", await until("window.__clip.includes('red 16-color\\ngreen')") && (await js(inN)) === in0, await js("window.__clip"));
  await key("c", "KeyC", 67, 2); // Ctrl+C
  check("Ctrl+C still interrupts", await until(sent + ".slice(-3).some(m=>m.method==='mobile.terminal.input' && m.params.text==='\\x03')"));
  await cdp("Input.imeSetComposition", { text: "ㄘ", selectionStart: 1, selectionEnd: 1 });
  check("IME textarea sits on the terminal cursor", await js("(() => { const k = document.getElementById('kbd').getBoundingClientRect(), c = __pocket.view.cursorRect(); return Math.abs(k.top - c.top) < 2 && Math.abs(k.left - c.left) < 2 && __pocket.view.engine.cursor.row === 13; })()"), await js("[document.getElementById('kbd').getBoundingClientRect().toJSON(), __pocket.view.cursorRect()]"));
  await cdp("Input.insertText", { text: "測" });
  const f0 = await js("__pocket.view.fontSize");
  await key("=", "Equal", 187, 2); // Ctrl+=
  const f1 = await js("__pocket.view.fontSize");
  await key("-", "Minus", 189, 2); // Ctrl+-
  await key("-", "Minus", 189, 2);
  const f2 = await js("__pocket.view.fontSize");
  check("Ctrl+= / Ctrl+- zoom the font only", f1 === f0 + 1 && f2 === f0 - 1 && (await js("JSON.parse(localStorage.getItem('cmuxPocket.settings')).zoom.size")) === f0 - 1, { f0, f1, f2 });
  await js("document.getElementById('zoom-fit').click(); true");
  check("fit-to-window toggle", await until("__pocket.settings.zoom && __pocket.settings.zoom.fit && document.getElementById('zoom-fit').classList.contains('on') && __pocket.view.fontSize > " + f0), await js("__pocket.view.fontSize"));
  await shot("23-zoom-fit");
  await key("0", "Digit0", 48, 2); // Ctrl+0
  check("Ctrl+0 restores auto size", await until("__pocket.settings.zoom===null && __pocket.view.fontSize===" + f0));
  check("zoom / copy never report a viewport", !(await js(sent + ".some(m=>/viewport/.test(m.method))")));

  await clickSurf("#3 tests");
  await until("__pocket.view.engine.hasBaseline && __pocket.view.engine.activeScreen==='alternate'");
  await cdp("Input.dispatchMouseEvent", { type: "mouseWheel", x: box.x, y: box.y, deltaX: 0, deltaY: -400 });
  check("alt screen wheel goes to host", await until(sent + ".some(m=>m.method==='mobile.terminal.scroll' && m.params.delta_lines>0)"));

  await clickSurf("#2 Claude Code");
  await until("__pocket.view.engine.hasBaseline");
  await cdp("Input.dispatchMouseEvent", { type: "mousePressed", x: box.x, y: box.y, button: "left", clickCount: 1 });
  await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", x: box.x, y: box.y, button: "left", clickCount: 1 });
  check("textarea focused", await until("document.activeElement && document.activeElement.id==='kbd'"));
  for (const ch of "help") await key(ch, "Key" + ch.toUpperCase(), ch.toUpperCase().charCodeAt(0), 0, ch);
  await key("Enter", "Enter", 13, 0, "\r");
  check("typed command echoed by mock", await until(gridText + ".includes('Available commands')"));
  // 注音 composition: partial text must never be sent.
  await cdp("Input.imeSetComposition", { text: "ㄋ", selectionStart: 1, selectionEnd: 1 });
  await cdp("Input.imeSetComposition", { text: "ㄋㄧˇ", selectionStart: 3, selectionEnd: 3 });
  await cdp("Input.imeSetComposition", { text: "你", selectionStart: 1, selectionEnd: 1 });
  await cdp("Input.insertText", { text: "你好" });
  check("IME commit echoed", await until(gridText + ".includes('你好')"));
  const inputs = await js(sent + ".filter(m=>m.method==='mobile.terminal.input').map(m=>[m.params.text,m.params.input_kind])");
  check("IME sent once, no partial text", inputs.filter(([t]) => t === "你好").length === 1 && !inputs.some(([t]) => /[ㄋㄧˇ]/.test(t) || t === "你"), inputs);
  check("Enter sent as key \\r", inputs.some(([t, k]) => t === "\r" && k === "key"));
  await key("c", "KeyC", 67, 2); // Ctrl+C
  await key("ArrowUp", "ArrowUp", 38);
  await key("Tab", "Tab", 9, 8); // Shift+Tab
  const inputs2 = await js(sent + ".filter(m=>m.method==='mobile.terminal.input').map(m=>m.params.text)");
  check("Ctrl+C / Up / Shift+Tab", inputs2.includes("\x03") && inputs2.includes("\x1b[A") && inputs2.includes("\x1b[Z"), inputs2.slice(-3));
  await js("(() => { const dt = new DataTransfer(); dt.setData('text/plain', 'echo pasted\\r\\nline2'); document.getElementById('kbd').dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); return true; })()");
  check("paste sends text", await until(sent + ".some(m=>m.method==='mobile.terminal.input' && m.params.text==='echo pasted\\nline2' && m.params.input_kind==='text')"));
  await shot("06-typing-ime");

  await clickSurf("logcat");
  await until("__pocket.view.engine.hasBaseline");
  const s1 = await js("__pocket.view.engine.stateSeq");
  await sleep(2500);
  const s2 = await js("__pocket.view.engine.stateSeq");
  check("live updates", s2 > s1, { s1, s2 });
  await shot("07-live");


  // ---------- phase 2: Claude chat view ----------
  const rowsN = "document.querySelectorAll('#chat-list .row').length";
  const chatShown = "!document.getElementById('chat').classList.contains('hidden')";
  await clickSurf("Claude 關卡編輯器");
  check("claude surface opens in chat view", await until(chatShown + " && " + rowsN + " > 10", 12000), await js(rowsN));
  const claudeId = await js("__pocket.state.selected");
  const sentFor = (m) => sent + ".filter(x=>x.params && x.params.surface_id===" + JSON.stringify(claudeId) + ")" + m;
  check("chat.history + visibility view chat", await js(sentFor(".some(m=>m.method==='chat.history')")) && await js(sent + ".some(m=>m.method==='mobile.client.visibility' && m.params.view==='chat')"));
  check("agent status 閒置", await until("document.getElementById('chat-status-text').textContent==='閒置'", 12000), await js("document.getElementById('chat-status-text').textContent"));
  const md = await js("(() => { const l = document.getElementById('chat-list'); return {h: l.querySelectorAll('.md h1,.md h2,.md h3').length, td: l.querySelectorAll('.md table td').length, li: l.querySelectorAll('.md li').length, code: l.querySelectorAll('.md pre code').length, links: [...l.querySelectorAll('.md a[href^=\"http\"]')].map(a => [a.href, a.target, a.rel]), files: [...l.querySelectorAll('a.file-link')].map(a => a.dataset.path)}; })()");
  check("markdown: headings, list, table, code, https link, file links", md.h > 0 && md.td > 0 && md.li > 0 && md.code > 0 && md.links.some(([h, t, r]) => h.startsWith("https://") && t === "_blank" && r.includes("noopener")) && md.files.length > 0, md);
  check("thinking collapsed by default", await js("(() => { const d = [...document.querySelectorAll('#chat-list details.thinking')]; return d.length > 0 && d.every(x => !x.open); })()"));
  const hostile = await js("(() => { const l = document.getElementById('chat-list'); const all = [...l.querySelectorAll('*')]; return {script: l.querySelectorAll('script, iframe, object').length, onattr: all.some(e => [...e.attributes].some(a => /^on/i.test(a.name))), badHref: [...l.querySelectorAll('a[href]')].map(a => a.getAttribute('href')).filter(h => h !== '#' && !/^https?:/i.test(h)), foreignImg: [...l.querySelectorAll('img')].filter(i => i.getAttribute('src') && !i.src.startsWith('blob:')).length, text: l.textContent.includes('<script>alert(1)</script>') && l.textContent.includes('<img src=x onerror=alert(1)>') && l.textContent.includes('點我')}; })()");
  check("hostile markdown rendered as text", hostile.script === 0 && !hostile.onattr && hostile.badHref.length === 0 && hostile.foreignImg === 0 && hostile.text, hostile);
  await js("(() => { const r = [...document.querySelectorAll('#chat-list .row')].reverse().find(e => e.textContent.includes('alert(1)')); r.scrollIntoView({block: 'center'}); return true; })()");
  await sleep(200);
  await shot("12-hostile-markdown");
  check("pasted image loads via chat.image", await until("[...document.querySelectorAll('#chat-list .thumb img')].some(i => i.complete && i.naturalWidth > 0)", 8000) && await js(sentFor(".some(m=>m.method==='chat.image' || m.method==='file.read')")));
  // history paging: older rows behind a button
  const before = await js(rowsN);
  const hasMore = await js("!!document.getElementById('chat-more')");
  if (hasMore) await js("document.getElementById('chat-more').click(); true");
  check("history paging shows older rows", hasMore && (await js(rowsN)) > before, { before, after: await js(rowsN) });
  await js("{ const l = document.getElementById('chat-list'); l.scrollTop = l.scrollHeight; } true");
  // tool card expands
  await js("(() => { const d = [...document.querySelectorAll('#chat-list details.tool')].reverse().find(x => /執行指令|修改檔案/.test(x.textContent)); d.querySelector('summary').click(); d.scrollIntoView({block: 'center'}); return true; })()");
  check("tool card expands", await until("[...document.querySelectorAll('#chat-list details.tool[open] .tool-body pre')].some(p => p.textContent.length > 0)"));
  await sleep(200);
  await shot("11-chat-tool-expanded");
  // download a file link through file.read (download: true)
  await js("window.__downloads = []; window.__blobs = {}; window.__oc = URL.createObjectURL; URL.createObjectURL = (b) => { const u = window.__oc.call(URL, b); window.__blobs[u] = b; return u; }; HTMLAnchorElement.prototype.click = function () { if (this.download) window.__downloads.push({name: this.download, href: this.href}); }; true");
  await js("(() => { const a = [...document.querySelectorAll('#chat-list a.file-link')].find(x => x.dataset.path.endsWith('level-design.md')); a.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true})); return true; })()");
  check("file link downloads", await until("window.__downloads.some(d => d.name === 'level-design.md')") && (await js("window.__blobs[window.__downloads[0].href].text()")).length > 20 && await js(sentFor(".some(m=>m.method==='file.read' && m.params.download===true)")));
  await shot("10b-chat-view");

  // composer: IME composition must not send, Shift+Enter newline, Enter sends text then \r
  await js("document.getElementById('composer-input').focus(); true");
  const inputsN = async () => (await js(sentFor(".filter(m=>m.method==='mobile.terminal.input').length")));
  const n0 = await inputsN();
  await cdp("Input.imeSetComposition", { text: "ㄘㄜˋ", selectionStart: 3, selectionEnd: 3 });
  await cdp("Input.dispatchKeyEvent", { type: "rawKeyDown", key: "Enter", code: "Enter", windowsVirtualKeyCode: 229 });
  await cdp("Input.dispatchKeyEvent", { type: "keyUp", key: "Enter", code: "Enter", windowsVirtualKeyCode: 229 });
  await shot("13-composer-ime");
  await sleep(400);
  check("Enter while composing sends nothing", (await inputsN()) === n0 && !(await js(sent + ".some(m=>m.method==='chat.prompt' && false)")));
  await cdp("Input.insertText", { text: "測試" });
  await key("Enter", "Enter", 13, 8, "\r"); // Shift+Enter
  await cdp("Input.insertText", { text: "Boss 血量調高" });
  check("Shift+Enter adds a newline", (await js("document.getElementById('composer-input').value")) === "測試\nBoss 血量調高", await js("document.getElementById('composer-input').value"));
  await key("Enter", "Enter", 13, 0, "\r");
  check("Enter sends text then \\r", await until(sentFor(".some(m=>m.method==='mobile.terminal.input' && m.params.text==='測試\\nBoss 血量調高' && m.params.input_kind==='text')") + " && " + sentFor(".some(m=>m.method==='mobile.terminal.input' && m.params.text==='\\r' && m.params.input_kind==='key')"), 6000), await js(sentFor(".filter(m=>m.method==='mobile.terminal.input').map(m=>m.params.text)")));
  check("live append: user + reply", await until("(() => { const r = [...document.querySelectorAll('#chat-list .row')]; return r.some(e => e.classList.contains('user') && !e.classList.contains('pending') && e.textContent.includes('Boss 血量調高')) && r.some(e => e.classList.contains('assistant') && e.textContent.includes('收到')); })()", 15000));
  await shot("14-chat-live");

  // permission menu -> buttons -> chat.answer
  await until("document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  await js("document.getElementById('composer-input').focus(); true");
  await cdp("Input.insertText", { text: "請開權限選單" });
  await key("Enter", "Enter", 13, 0, "\r");
  check("menu prompt shows options", await until("!document.getElementById('chat-prompt').classList.contains('hidden') && document.querySelectorAll('#chat-prompt .opt').length >= 3", 20000), await js("document.getElementById('chat-prompt').textContent"));
  check("composer locked while menu waits", await js("document.getElementById('composer-input').disabled"));
  await shot("15-menu-prompt");
  await js("document.querySelector('#chat-prompt .opt').click(); true");
  check("chat.answer sent with prompt_id", await until(sentFor(".some(m=>m.method==='chat.answer' && m.params.key==='1' && typeof m.params.prompt_id==='string')")));
  check("menu closes after answer", await until("document.getElementById('chat-prompt').classList.contains('hidden') && !document.getElementById('composer-input').disabled", 15000));

  // mode selector
  await js("{ const sel = document.getElementById('chat-mode'); sel.value = 'plan'; sel.dispatchEvent(new Event('change')); } true");
  check("mode switch via chat.mode.set", await until(sentFor(".some(m=>m.method==='chat.mode.set' && m.params.mode==='plan')") + " && document.getElementById('chat-mode').value==='plan'", 15000), await js("document.getElementById('chat-mode').value"));
  // slash menu
  await js("document.getElementById('composer-input').focus(); true");
  await cdp("Input.insertText", { text: "/com" });
  check("slash menu from chat.commands", await until("!document.getElementById('slash-menu').classList.contains('hidden') && document.getElementById('slash-menu').textContent.includes('/compact')") && await js(sentFor(".some(m=>m.method==='chat.commands')")));
  await shot("16-slash-menu");
  await key("Escape", "Escape", 27);
  // per-surface view switch, remembered
  await js("document.getElementById('view-term').click(); true");
  check("switch to terminal + unwatch + replay", await until("document.getElementById('chat').classList.contains('hidden') && JSON.parse(localStorage.getItem('cmuxPocket.viewModes'))[" + JSON.stringify(claudeId) + "]==='terminal'") && await until(sent + ".some(m=>m.method==='chat.unwatch')") && await until(sentFor(".some(m=>m.method==='mobile.terminal.replay')")));
  await clickSurf("logcat");
  await clickSurf("Claude 關卡編輯器");
  check("terminal choice remembered", await until("__pocket.state.view==='terminal' && document.getElementById('chat').classList.contains('hidden')"));
  await js("document.getElementById('view-chat').click(); true");
  check("back to chat", await until(chatShown));
  check("pasted image still loads after re-render", await until("[...document.querySelectorAll('#chat-list .bubble .thumb img')].some(i => i.complete && i.naturalWidth > 0)", 8000), await js("[...document.querySelectorAll('#chat-list .bubble .thumb')].map(t => t.innerHTML.length + ':' + (t.querySelector('img')?.naturalWidth))"));

  // new Claude session dialog
  await js("document.getElementById('new-claude-btn').click(); true");
  check("new-session dialog with account chips", await until("document.getElementById('new-claude').open && [...document.querySelectorAll('#nc-accounts .chip')].map(c => c.textContent).join(',')==='主帳號,b,c,d'"));
  check("candidate folders", (await js("document.querySelectorAll('#nc-candidates .cand').length")) >= 2, await js("[...document.querySelectorAll('#nc-candidates .cand')].map(c => c.textContent)"));
  await js("document.querySelector('#nc-accounts [data-account=b]').click(); document.getElementById('nc-prompt').value = '幫我檢查第 3 關的碰撞'; true");
  await shot("17-new-session-dialog");
  await js("document.getElementById('nc-folder').value = '/no/such/dir'; document.getElementById('nc-form').requestSubmit(); true");
  check("gateway error shown", await until("document.getElementById('nc-error').textContent.includes('找不到資料夾')", 15000), await js("document.getElementById('nc-error').textContent"));
  await shot("18-new-session-error");
  await js("document.querySelector('#nc-candidates .cand').click(); document.getElementById('nc-form').requestSubmit(); true");
  check("surface.create launch claude account b", await until(sent + ".some(m=>m.method==='mobile.surface.create' && m.params.launch==='claude' && m.params.account==='b' && m.params.prompt==='幫我檢查第 3 關的碰撞' && !m.params.cwd.startsWith('/no/'))", 15000));
  check("dialog closes, new tab in chat view, account remembered", await until("!document.getElementById('new-claude').open && __pocket.state.selected!==" + JSON.stringify(claudeId) + " && __pocket.state.view==='chat' && localStorage.getItem('cmuxPocket.claudeAccount')==='b'", 15000));
  await shot("19-new-session-created");
  const newId = await js("__pocket.state.selected");
  check("forced chat view of the new tab not stored as a pick", await js("!(" + JSON.stringify(newId) + " in JSON.parse(localStorage.getItem('cmuxPocket.viewModes') || '{}'))"));

  // chat tab A -> chat tab B -> back to A: A must re-arm the gateway's (single) watch
  const histA = sentFor(".filter(m=>m.method==='chat.history').length");
  const h0 = await js(histA);
  const mark = await js(sent + ".length");
  await clickSurf("Claude 關卡編輯器");
  check("A->B->A re-sends chat.history for A", await until("__pocket.state.selected===" + JSON.stringify(claudeId) + " && " + histA + " > " + h0), { h0, h1: await js(histA) });
  check("no terminal replay while in chat view", await until(rowsN + " > 10") && !(await js(sent + ".slice(" + mark + ").some(m=>m.method==='mobile.terminal.replay')")));
  await until("document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  const replied = (t) => "[...document.querySelectorAll('#chat-list .row.assistant')].filter(e => e.textContent.includes(" + JSON.stringify(t) + ")).length";
  await js("document.getElementById('composer-input').focus(); true");
  await cdp("Input.insertText", { text: "回到A再測" });
  await key("Enter", "Enter", 13, 0, "\r");
  check("A->B->A live append on A", await until(replied("回到A再測") + " === 1", 15000));
  await shot("20-chat-after-switch-back");

  // reconnect while in chat view: the reply lands during the gap; nothing doubled or lost
  await until("document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  const ids0 = await js("__pocket.chat.items()");
  const histAfter = sentFor(".filter(m=>m.method==='chat.history' && m.params.after).length");
  const ha0 = await js(histAfter);
  await js("document.getElementById('composer-input').focus(); true");
  await cdp("Input.insertText", { text: "斷線時的回覆" });
  await key("Enter", "Enter", 13, 0, "\r");
  await until("[...document.querySelectorAll('#chat-list .row.pending')].some(e => e.textContent.includes('斷線時的回覆'))", 6000);
  await js("window.__ws.close(); true");
  check("chat reconnect reloads with the cursor", await until("__pocket.state.status==='connected' && __pocket.chat.current===" + JSON.stringify(claudeId) + " && " + histAfter + " > " + ha0, 20000));
  const noDupExpr = "(() => { const ids = __pocket.chat.items(); const users = [...document.querySelectorAll('#chat-list .row.user')].filter(e => e.textContent.includes('斷線時的回覆')); return new Set(ids).size === ids.length && " + JSON.stringify(ids0) + ".every(i => ids.includes(i)) && users.length === 1 && !users[0].classList.contains('pending') && " + replied("斷線時的回覆") + " === 1; })()";
  check("chat reconnect: no duplicated or lost items", await until(noDupExpr, 15000), await js("(() => { const ids = __pocket.chat.items(); return {n: ids.length, unique: new Set(ids).size, before: " + ids0.length + ", replies: " + replied("斷線時的回覆") + "}; })()"));
  await shot("21-chat-reconnected");

  // ---------- phase 3: usage page ----------
  check("permission never asked on load", (await js("window.__asked")) === 0);
  await js("document.getElementById('usage-btn').click(); true");
  check("usage page lists main/b/c/d/codex", await until("[...document.querySelectorAll('#usage .u-card')].map(c => c.dataset.alias).join(',')==='main,b,c,d,codex'", 15000), await js("document.getElementById('usage-body').textContent.slice(0, 300)"));
  const ut = await js("(() => { const t = (a) => document.querySelector('#usage .u-card[data-alias=' + a + ']').textContent; return {main: t('main'), b: t('b'), c: t('c'), d: t('d'), codex: t('codex'), crit: !!document.querySelector('.u-card[data-alias=b] .u-fill.warn') && !!document.querySelector('.u-card[data-alias=main] .u-fill.calm'), warn: !!document.querySelector('.u-card[data-alias=c] .u-fill.warn'), body: document.getElementById('usage-body').textContent}; })()");
  check("usage: %, reset times, stale / none / same login / burn", ut.main.includes("42%") && ut.main.includes("重置（還有") && ut.main.includes("Fable") && ut.b.includes("舊資料") && ut.b.includes("和 c 是同一個登入") && ut.d.includes("查不到") && ut.d.includes("尚未登入") && ut.codex.includes("team") && ut.crit && ut.warn && ut.body.includes("衝刺模式到"), ut);
  await shot("24-usage");
  await js("document.getElementById('usage-refresh').click(); true");
  check("refresh sends fresh:true", await until(sent + ".some(m=>m.method==='usage.accounts' && m.params.fresh===true)") && await until("document.querySelector('#usage .u-card[data-alias=main]').textContent.includes('43%')", 15000));
  await js("document.getElementById('usage-refresh').click(); true");
  check("second refresh within 60 s shows the throttle message", await until("document.querySelector('#usage .u-notice') && document.querySelector('#usage .u-notice').textContent.includes('每 60 秒只能強制更新一次')") && (await js(sent + ".filter(m=>m.method==='usage.accounts' && m.params.fresh===true).length")) === 1);
  await until("!document.getElementById('usage-refresh').disabled", 10000);
  await shot("25-usage-throttle");
  await js("document.getElementById('usage-close').click(); true");

  // ---------- phase 3: needs-me board + notifications ----------
  check("needs-me badge + sidebar tags", await until("document.getElementById('needs-badge').textContent==='1' && [...document.querySelectorAll('.surf')].some(r => r.textContent.includes('android-app') && r.querySelector('.ntag.long')) && [...document.querySelectorAll('.surf')].some(r => r.textContent.includes('Claude 關卡編輯器') && r.querySelector('.ntag.done'))", 10000), await js("[document.getElementById('needs-badge').textContent, [...document.querySelectorAll('.ntag')].map(t => t.textContent)]"));
  await js("document.getElementById('needs-btn').click(); true");
  check("待我處理 list grouped", await until("[...document.querySelectorAll('#needs .n-group')].map(h => h.textContent.replace(/（.*/, '')).join(',')==='卡住,做完待看,跑太久'") && await js("document.getElementById('needs-body').textContent.includes('/Users/dev/worker-a')"), await js("document.getElementById('needs-body').textContent"));
  await shot("26-needs");
  await js("[...document.querySelectorAll('#needs .n-item.go')].find(b => b.textContent.includes('android-app')).click(); true");
  check("needs-me row opens its tab", await until("document.getElementById('needs').classList.contains('hidden') && document.querySelector('.surf.sel') && document.querySelector('.surf.sel').textContent.includes('android-app')"));
  await js("document.getElementById('settings-btn').click(); true");
  await until("document.getElementById('settings').open");
  await js("document.getElementById('set-notify').click(); true");
  check("notification toggle asks permission once", await until("__pocket.settings.notify===true && window.__asked===1 && !document.querySelector('#set-kinds input[data-kind=waiting]').disabled"));
  await js("document.getElementById('set-visible').click(); true");
  await shot("30-settings");
  await js("document.getElementById('set-close').click(); true");
  await clickSurf("Claude 關卡編輯器");
  await until(chatShown + " && document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  await js("document.getElementById('composer-input').focus(); true");
  await cdp("Input.insertText", { text: "通知測試" });
  await key("Enter", "Enter", 13, 0, "\r");
  await sleep(300);
  await clickSurf("logcat");
  check("agent completion -> notification", await until("window.__notes.some(n => n.tag.startsWith('done:') && n.title.includes('Claude 關卡編輯器') && (n.body || '').includes('收到'))", 15000), await js("window.__notes.map(n => [n.title, n.body, n.tag])"));
  await js("window.__notes.find(n => n.tag.startsWith('done:')).onclick(); true");
  check("clicking the notification focuses that tab", await until("__pocket.state.selected===" + JSON.stringify(claudeId)));
  await until(chatShown + " && document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  await js("document.getElementById('composer-input').focus(); true");
  await cdp("Input.insertText", { text: "再開一次權限選單" });
  await key("Enter", "Enter", 13, 0, "\r");
  check("needs-me waiting alert -> notification", await until("window.__notes.some(n => n.tag.startsWith('needs:') && n.tag.includes('|waiting|') && n.title.startsWith('等你回覆 · ') && (n.body || '').includes('已等'))", 25000), await js("window.__notes.map(n => [n.title, n.body, n.tag])"));
  check("badge counts the waiting item", await until("document.getElementById('needs-badge').textContent==='2'", 10000));
  await shot("27-notification-alert");
  await until("document.querySelectorAll('#chat-prompt .opt').length >= 3", 10000);
  await js("document.querySelector('#chat-prompt .opt').click(); true");
  check("answered alert's notification is closed", await until("window.__notes.filter(n => n.tag.includes('|waiting|')).every(n => n.closed)", 25000));

  // ---------- phase 3: workspace / tab management ----------
  const askOpen = "document.getElementById('ask').open";
  const answer = async (value) => { await until(askOpen); if (value !== undefined) await js("document.getElementById('ask-input').value = " + JSON.stringify(value) + "; true"); await js("document.getElementById('ask-ok').click(); true"); };
  const head = (name) => "[...document.querySelectorAll('.ws-head')].find(h => h.querySelector('.ws-name').textContent===" + JSON.stringify(name) + ")";
  const actBtn = (rowExpr, label) => js("(() => { " + rowExpr.replace(/^/, "const r = ") + "; r.querySelector('.act[title=" + JSON.stringify(label) + "]').click(); return true; })()");
  await js("document.getElementById('new-ws-btn').click(); true");
  await answer("測試工作區");
  check("create workspace with mutation id", await until(sent + ".some(m=>m.method==='mobile.workspace.create' && m.params.name==='測試工作區' && typeof m.params.mutation_id==='string')") && await until("!!" + head("測試工作區"), 10000));
  await actBtn(head("測試工作區"), "新增終端分頁");
  check("new terminal tab in that workspace, selected", await until(sent + ".some(m=>m.method==='mobile.surface.create' && m.params.type==='terminal' && !m.params.launch && typeof m.params.mutation_id==='string')") && await until("(() => { const s = document.querySelector('.surf.sel'); return s && s.textContent.includes('#1 zsh') && __pocket.state.view==='terminal'; })()", 15000));
  await shot("28-tab-created");
  const selRow = "document.querySelector('.surf.sel')";
  await actBtn(selRow, "重新命名分頁");
  check("rename dialog prefilled", await until(askOpen + " && document.getElementById('ask-input').value==='zsh'"));
  await answer("建置機");
  check("rename tab", await until(sent + ".some(m=>m.method==='mobile.surface.rename' && m.params.title==='建置機')") && await until(selRow + " && " + selRow + ".textContent.includes('#1 建置機')", 10000));
  await actBtn(head("測試工作區"), "重新命名工作區");
  await answer("測試工作區2");
  check("rename workspace", await until("!!" + head("測試工作區2"), 10000) && await js(sent + ".some(m=>m.method==='mobile.workspace.rename' && m.params.name==='測試工作區2')"));
  await actBtn(selRow, "關閉分頁");
  check("close tab asks in an in-page dialog, process warning", await until(askOpen + " && document.getElementById('ask-body').textContent.includes('正在執行的程式會被結束') && document.getElementById('ask-ok').classList.contains('danger')"), await js("document.getElementById('ask-body').textContent"));
  await shot("29-close-confirm");
  await js("document.getElementById('ask-cancel').click(); true");
  await sleep(300);
  check("cancel sends nothing", !(await js(sent + ".some(m=>m.method==='mobile.surface.close')")) && await js(selRow + ".textContent.includes('建置機')"));
  await actBtn(selRow, "關閉分頁");
  await answer();
  check("close tab", await until(sent + ".some(m=>m.method==='mobile.surface.close' && typeof m.params.mutation_id==='string')") && await until("![...document.querySelectorAll('.surf')].some(r => r.textContent.includes('建置機')) && __pocket.state.selected===null", 10000));
  await actBtn(head("測試工作區2"), "關閉工作區");
  check("close workspace dialog names the tab count", await until(askOpen + " && document.getElementById('ask-body').textContent.includes('0 個分頁會全部關閉')"));
  await answer();
  check("close workspace", await until(sent + ".some(m=>m.method==='mobile.workspace.close')") && await until("!" + head("測試工作區2"), 10000));
  // settings: font + default Claude view
  await js("document.getElementById('settings-btn').click(); true");
  await js("{ const s = document.getElementById('set-claude-view'); s.value = 'terminal'; s.dispatchEvent(new Event('change')); const f = document.getElementById('set-font'); f.value = '16'; f.dispatchEvent(new Event('change')); } true");
  check("settings saved (font, Claude default view)", await js("(() => { const s = JSON.parse(localStorage.getItem('cmuxPocket.settings')); return s.claudeView==='terminal' && s.zoom.size===16 && __pocket.view.fontSize===16; })()"));
  await js("{ const s = document.getElementById('set-claude-view'); s.value = 'chat'; s.dispatchEvent(new Event('change')); const f = document.getElementById('set-font'); f.value = 'auto'; f.dispatchEvent(new Event('change')); document.getElementById('set-close').click(); } true");
  await clickSurf("logcat");

  check("never reports viewport", !(await js(sent + ".some(m=>/viewport/.test(m.method))")));
  mock.kill("SIGKILL");
  check("shows reconnecting", await until("__pocket.state.status==='reconnecting'"));
  await shot("08-reconnecting");
  startMock();
  check("reconnects + re-replays", await until("__pocket.state.status==='connected' && __pocket.view.engine.hasBaseline", 25000));
  await sleep(500);
  await shot("09-reconnected");

  await js("document.getElementById('settings-btn').click(); document.getElementById('logout').click(); true");
  await until("document.getElementById('ask').open");
  await js("document.getElementById('ask-ok').click(); true");
  check("logout clears token", await until("localStorage.getItem('cmuxPocket.token')===null && !document.getElementById('login').classList.contains('hidden')"));
  await shot("10-logout");
  check("no page errors", errors.length === 0, errors);
  ws.close();
} catch (e) {
  check("driver", false, String(e && e.stack || e));
} finally {
  clearTimeout(hardStop);
  killAll();
  await sleep(300);
  try { rmSync(userDir, { recursive: true, force: true }); } catch {}
}
for (const c of checks) console.log((c.ok ? "PASS " : "FAIL ") + c.name + (c.ok || c.detail === undefined ? "" : "  " + JSON.stringify(c.detail)));
process.exit(checks.every((c) => c.ok) ? 0 : 1);
