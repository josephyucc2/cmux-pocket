// Dev-only end-to-end check: mock gateway + headless Chrome over CDP. Writes web/shots/*.png.
// Run: cargo build -p cmux-pocket-gateway --example web_mock && node web/tests/shots.mjs
import { spawn } from "node:child_process";
import { mkdtempSync, mkdirSync, writeFileSync, rmSync, readFileSync } from "node:fs";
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
// The mock's fake pbcopy / osascript append base64 JSON lines here (see examples/web_mock.rs).
function readClipLog() {
  try {
    const f = join(tmpdir(), "cmux-web-mock-" + mock.pid, "clipboard-calls.jsonl");
    const calls = readFileSync(f, "utf8").trim().split("\n").map((l) => JSON.parse(l));
    const dec = (s) => Buffer.from(s, "base64").toString();
    const text = calls.find((c) => c.cmd === "pbcopy");
    const img = calls.find((c) => c.cmd === "osascript");
    const argv = img ? img.argv_b64.map(dec) : [];
    const last = argv.at(-1) || "";
    const ok = !!text && dec(text.stdin_b64) === "你好 Mac\n第二行" && /\/uploads\/\S+\.png$/.test(last) && !argv.slice(0, -1).some((a) => a.includes(last));
    return { ok, n: calls.length, text: text && dec(text.stdin_b64), argv };
  } catch (e) { return { ok: false, error: String(e) }; }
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
  let n = 0; const waits = new Map(); const errors = globalThis.__errors = [];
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
  // Layout regression: page never scrolls, no horizontal scrollbar, composer + footer fully on screen.
  const layoutAt = async (w, h, composer) => {
    await cdp("Emulation.setDeviceMetricsOverride", { width: w, height: h, deviceScaleFactor: 1, mobile: false });
    await sleep(400);
    return js("(() => { const se = document.scrollingElement, b = (id) => { const r = document.getElementById(id).getBoundingClientRect(); return [r.left, r.top, r.right, r.bottom]; }; return {w: innerWidth, h: innerHeight, sh: se.scrollHeight, sw: se.scrollWidth" + (composer ? ", c: b('composer'), f: b('chat-head')" : "") + "}; })()");
  };
  const inside = (b, r) => b[0] >= 0 && b[1] >= 0 && b[2] <= r.w && b[3] <= r.h && b[3] > b[1];
  const layoutOk = (r, composer) => r.sh <= r.h && r.sw <= r.w && (!composer || (inside(r.c, r) && inside(r.f, r)));
  const resetSize = () => cdp("Emulation.setDeviceMetricsOverride", { width: 1400, height: 900, deviceScaleFactor: 1, mobile: false });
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
  // layout: a long typed path never gives the page a scrollbar (the grid scrolls inside #term)
  await cdp("Input.insertText", { text: "ls /Users/someone/Desktop/" + "very-long-folder-name/".repeat(14) + "file.txt" });
  await until(gridText + ".includes('very-long-folder-name')");
  for (const [w, h] of [[1366, 768], [1920, 1080]]) { const r = await layoutAt(w, h, false); check("terminal " + w + "x" + h + ": no page scroll / horizontal scrollbar", layoutOk(r, false), r); }
  await resetSize();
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
  check("tool / thinking runs collapse into one closed summary line each", await js("(() => { const l = document.getElementById('chat-list'); const g = [...l.querySelectorAll('details.tgroup')]; const loose = [...l.querySelectorAll('details.tool, details.thinking')].filter(d => !d.closest('details.tgroup')); const adj = g.some(x => x.nextElementSibling && x.nextElementSibling.matches('details.tgroup')); return g.length > 0 && !loose.length && !adj && g.every(x => !x.open) && g.some(x => /執行了|讀了|修改了/.test(x.querySelector('summary').textContent)); })()"), await js("[...document.querySelectorAll('#chat-list details.tgroup > summary')].slice(-6).map(s => s.textContent)"));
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
  await js("(() => { const d = [...document.querySelectorAll('#chat-list details.tool')].reverse().find(x => /執行指令|修改檔案/.test(x.textContent)); const g = d.closest('details.tgroup'); g.querySelector(':scope > summary').click(); d.querySelector('summary').click(); d.scrollIntoView({block: 'center'}); return g.open; })()");
  check("tool card expands", await until("[...document.querySelectorAll('#chat-list details.tool[open] .tool-body pre')].some(p => p.textContent.length > 0)"));
  await sleep(200);
  await shot("11-chat-tool-expanded");
  // ---------- file preview (click a path -> in-page preview + download) ----------
  await js("window.__downloads = []; window.__blobs = {}; window.__oc = URL.createObjectURL; URL.createObjectURL = (b) => { const u = window.__oc.call(URL, b); window.__blobs[u] = b; return u; }; HTMLAnchorElement.prototype.click = function () { if (this.download) window.__downloads.push({name: this.download, href: this.href}); }; true");
  await js("window.__rev = []; const r0 = URL.revokeObjectURL; URL.revokeObjectURL = function (u) { window.__rev.push(u); return r0.call(URL, u); }; true");
  const pvOpen = "!document.getElementById('preview').classList.contains('hidden')";
  const pvShut = "document.getElementById('preview').classList.contains('hidden')";
  const reads = () => js(sentFor(".filter(m=>m.method==='file.read').length"));
  const readsOf = (name) => js(sentFor(".filter(m=>m.method==='file.read' && m.params.path.endsWith(" + JSON.stringify(name) + ")).map(m=>[m.params.offset,m.params.length,m.params.download])"));
  const linkSel = (end, line) => "[...document.querySelectorAll('#chat-list a.file-link')].filter(a => a.dataset.path.endsWith(" + JSON.stringify(end) + ")" + (line ? " && a.dataset.line===" + JSON.stringify(String(line)) : "") + ").pop()";
  const clickLink = (end, line) => js("(() => { const a = " + linkSel(end, line) + "; a.scrollIntoView({block: 'center'}); a.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true})); return true; })()");
  const closeEsc = async () => { await key("Escape", "Escape", 27); return until(pvShut); };
  const pvText = (id) => js("document.getElementById('" + id + "').textContent");
  const chatTop = () => js("document.getElementById('chat-list').scrollTop");
  const project = (await js("(" + linkSel("/src/preview-sample.ts") + ").dataset.path")).replace("/src/preview-sample.ts", "");

  // plain-text paths are links in assistant text, the user bubble and tool cards; URLs / commands are not
  const links = await js("(() => { const p = [...document.querySelectorAll('#chat-list a.file-link')].map(a => [a.dataset.path, a.dataset.line || null, a.textContent]); const u = [...document.querySelectorAll('#chat-list .row.user a.file-link')].map(a => a.dataset.path); const t = [...document.querySelectorAll('#chat-list details.tool a.file-link')].map(a => a.dataset.path); return {p, u, t}; })()");
  const has = (end, line) => links.p.some(([p, l]) => p.endsWith(end) && (line === undefined || l === String(line)));
  check("plain-text paths in assistant text are links (:line, CJK, glued CJK, relative)", has("/src/preview-sample.ts", 12) && has("/docs/設計文件-關卡.md") && has("/data/config.json") && has("/logs/big.log") && has("/media/clip.webm") && links.p.some(([p, l, t]) => p === "src/preview-sample.ts" && l === "12") && links.p.some(([p]) => p === "docs/notes.md") && links.p.some(([p, , t]) => p.endsWith("/src/preview-sample.ts") && t.endsWith(":12:5")), links.p.slice(-20));
  const spMd = project + "/docs/My Docs/spaced name.md", spToml = project + "/docs/Application Support/app/config.toml";
  check("paths with spaces link as one path in chat text and tool cards; prose after them is not swallowed", links.p.some(([p, , t]) => p === spMd && t === spMd) && links.p.some(([p, l, t]) => p === spToml && l === "1" && t.endsWith("/config.toml#L1")) && links.t.includes(spMd) && !links.p.some(([p]) => /and then|還有/.test(p)), links.p.filter(([p]) => /Docs|Support|then/.test(p)));
  check("URLs, /clear and feat/chat-tab are not links", !links.p.some(([p]) => /example\.com|^\/clear$|feat\/chat-tab/.test(p)));
  check("paths in the user bubble and in tool card input + output are links", links.u.some((p) => p.endsWith("/docs/notes.md")) && links.u.some((p) => p.endsWith("/src/preview-sample.ts")) && links.t.some((p) => p.endsWith("/data/config.json")) && links.t.some((p) => p.endsWith("/logs/big.log")), links);

  // text file, scrolled/highlighted line, header, chat scroll kept
  await js("{ const l = document.getElementById('chat-list'); l.scrollTop = l.scrollHeight; } true");
  await clickLink("/src/preview-sample.ts", 12);
  const top0 = await chatTop();
  check("click opens the preview (no download)", await until(pvOpen + " && document.querySelectorAll('#pv-body .pv-lines').length===1") && (await js("window.__downloads.length")) === 0, await js("document.getElementById('preview').className + ' | ' + document.getElementById('pv-body').textContent.slice(0, 200) + ' | ' + document.getElementById('pv-name').textContent"));  const pv1 = await js("(() => { const h = document.querySelector('#pv-body .pv-hl'), b = document.getElementById('pv-body'), l = document.querySelector('#pv-body .pv-lines').textContent.split('\\n'); const hr = h && h.getBoundingClientRect(), br = b.getBoundingClientRect(); return {line: h && h.dataset.line, text: l[11], visible: !!hr && hr.top >= br.top && hr.bottom <= br.bottom, gutter: document.querySelector('#pv-body .pv-gutter').textContent.split('\\n').slice(0, 3), name: document.getElementById('pv-name').textContent, path: document.getElementById('pv-path').textContent, size: document.getElementById('pv-size').textContent, dl: document.getElementById('pv-download').textContent, close: !!document.getElementById('pv-close'), copy: !!document.getElementById('pv-copy')}; })()");
  check("text preview: line numbers, :12 highlighted + visible, header name/path/size/下載/✕", pv1.line === "12" && pv1.text === "// TARGET LINE 12" && pv1.visible && pv1.gutter.join() === "1,2,3" && pv1.name === "preview-sample.ts" && pv1.path.endsWith("/src/preview-sample.ts") && /^\d+(\.\d)? (B|KB)$/.test(pv1.size) && pv1.dl === "下載" && pv1.close && pv1.copy, pv1);
  check("text preview read with download:true, offset/length (first 1 MB only)", JSON.stringify(await readsOf("preview-sample.ts")) === JSON.stringify([[0, 1048576, true]]), await readsOf("preview-sample.ts"));
  await shot("31-preview-text");
  // copy path
  await js("window.__clip.length = 0; true");
  await js("document.getElementById('pv-copy').click(); true");
  check("copy path button copies the full path", await until("window.__clip.length===1 && window.__clip[0].endsWith('/src/preview-sample.ts') && window.__clip[0].startsWith('/')"), await js("window.__clip"));
  // key presses while the panel is up must not reach the terminal / composer
  const inBefore = await js(sent + ".filter(m=>m.method==='mobile.terminal.input').length");
  await key("x", "KeyX", 88, 0, "x");
  check("typing while the preview is up sends nothing", (await js(sent + ".filter(m=>m.method==='mobile.terminal.input').length")) === inBefore);
  // download from the preview: reuses the loaded file (no second file.read)
  const rBefore = await reads();
  await js("window.__downloads.length = 0; document.getElementById('pv-download').click(); true");
  check("下載 = one download, reusing the loaded blob (no second read)", await until("window.__downloads.length===1 && window.__downloads[0].name==='preview-sample.ts'") && (await reads()) === rBefore && (await js("window.__blobs[window.__downloads[0].href].text()")).includes("TARGET LINE 12"), { rBefore, now: await reads() });
  // close: Esc, blob URLs revoked, chat scroll untouched
  check("Esc closes the preview", await closeEsc());
  check("chat scroll position kept", (await chatTop()) === top0, [top0, await chatTop()]);

  // markdown: rendered, 原始碼 toggle
  await clickLink("/docs/notes.md");
  check("md renders (heading, bold, code) with a 原始碼 toggle", await until(pvOpen + " && !!document.querySelector('#pv-body .pv-md h1')") && (await pvText("pv-body")).includes("預覽筆記") && (await js("!!document.querySelector('#pv-body .pv-md strong') && !!document.querySelector('#pv-body .pv-md pre code') && !document.getElementById('pv-raw').classList.contains('hidden')")));
  await shot("32-preview-md");
  await js("document.getElementById('pv-raw').click(); true");
  check("原始碼 shows the markdown source with line numbers", await until("!!document.querySelector('#pv-body .pv-lines') && document.querySelector('#pv-body .pv-lines').textContent.startsWith('# 預覽筆記') && document.getElementById('pv-raw').getAttribute('aria-pressed')==='true'"));
  await js("document.getElementById('pv-raw').click(); true");
  check("toggle back to rendered", await until("!!document.querySelector('#pv-body .pv-md h1')"));
  // a file link inside the preview opens that file
  await closeEsc();

  // json pretty-printed
  await clickLink("/data/config.json");
  check("json pretty-printed", await until(pvOpen + " && document.querySelector('#pv-body .pv-lines') && document.querySelector('#pv-body .pv-lines').textContent.includes('  \"name\": \"mock\"')") && (await js("document.querySelector('#pv-body .pv-lines').textContent.split('\\n').length")) > 5);
  await js("document.getElementById('pv-raw').click(); true");
  check("json 原始碼 = the original single line", await until("document.querySelector('#pv-body .pv-lines').textContent.trim().startsWith('{\"name\":\"mock\"')"));
  await closeEsc();

  // CJK file name
  await clickLink("/docs/設計文件-關卡.md");
  check("CJK file name opens (md rendered)", await until(pvOpen + " && document.querySelector('#pv-body .pv-md h1') && document.querySelector('#pv-body .pv-md h1').textContent==='關卡設計文件' && document.getElementById('pv-name').textContent==='設計文件-關卡.md'"));
  await closeEsc();

  // big log: only the first 1 MB, one request, banner
  await clickLink("/logs/big.log");
  check("big log: truncated banner, first MB only", await until(pvOpen + " && !document.getElementById('pv-banner').classList.contains('hidden')") && (await pvText("pv-banner")).includes("只顯示前 1 MB") && (await js("(() => { const t = document.querySelector('#pv-body .pv-lines').textContent; return t.startsWith('log line 000001') && !t.includes('log line 025000') && t.length > 500000 && t.length < 1100000; })()")), await pvText("pv-banner"));
  check("big log read = a single 1 MB request", JSON.stringify(await readsOf("big.log")) === JSON.stringify([[0, 1048576, true]]), await readsOf("big.log"));
  await shot("33-preview-big-log");
  // :line far down scrolls there
  await js("__pocket.preview.open({path: " + JSON.stringify(project + "/logs/big.log") + ", line: 500, sid: __pocket.state.selected}); true");
  check("line 500 scrolls to the highlighted line", await until("!!document.querySelector('#pv-body .pv-hl')") && await js("(() => { const h = document.querySelector('#pv-body .pv-hl').getBoundingClientRect(), b = document.getElementById('pv-body'); const br = b.getBoundingClientRect(); return b.scrollTop > 1000 && h.top >= br.top && h.bottom <= br.bottom; })()"));
  // download of a cut-off file fetches the whole file
  await js("window.__downloads.length = 0; document.getElementById('pv-download').click(); true");
  check("下載 on a truncated log fetches the whole 1.6 MB", await until("window.__downloads.length===1 && window.__downloads[0].name==='big.log'", 15000) && (await js("window.__blobs[window.__downloads[0].href].size")) === 1600000, await js("window.__downloads"));
  await closeEsc();

  // image: full size fit-to-panel, click toggles 100 %
  await clickLink("/assets/pixel.png");
  check("image: loads, fit to panel", await until(pvOpen + " && (() => { const i = document.querySelector('#pv-body img.pv-img'); return i && i.complete && i.naturalWidth===96 && i.src.startsWith('blob:'); })()"));
  await js("document.querySelector('#pv-body img.pv-img').click(); true");
  check("image click toggles 100 %", await js("document.querySelector('#pv-body img.pv-img').classList.contains('actual')") && (await js("document.querySelector('#pv-body img.pv-img').click(), !document.querySelector('#pv-body img.pv-img').classList.contains('actual')")));
  await shot("34-preview-image");
  const urlsN = await js("__pocket.preview.urls.length");
  check("closing revokes every preview blob URL", await closeEsc() && (await js("__pocket.preview.urls.length")) === urlsN && await js("__pocket.preview.urls.length > 0 && __pocket.preview.urls.every(r => r.revoked && window.__rev.includes(r.url))"));
  // chat thumbnail (image inside the transcript) opens full size too
  await js("(() => { const t = [...document.querySelectorAll('#chat-list .thumb')].pop(); t.scrollIntoView({block: 'center'}); t.click(); return true; })()");
  check("image thumbnail opens the preview", await until(pvOpen + " && (() => { const i = document.querySelector('#pv-body img.pv-img'); return i && i.complete && i.naturalWidth>0; })()"));
  await closeEsc();

  // svg: shown as an image (script never runs), source as text
  await js("window.__svgRan = undefined; true");
  await clickLink("/assets/evil.svg");
  check("svg shown through <img src=blob:>", await until(pvOpen + " && (() => { const i = document.querySelector('#pv-body img.pv-img'); return i && i.complete && i.naturalWidth>0 && i.src.startsWith('blob:'); })()"));
  await js("document.getElementById('pv-raw').click(); true");
  check("svg source is text, script not executed, no script element", await until("!!document.querySelector('#pv-body .pv-lines') && document.querySelector('#pv-body .pv-lines').textContent.includes('<script>')") && (await js("window.__svgRan === undefined && document.title !== 'PWNED' && document.querySelectorAll('#preview script, #preview svg, #preview iframe, #preview object').length === 0")));
  await shot("35-preview-svg-source");
  await closeEsc();

  // video (webm + mp4) and audio: loaded into a blob, played from blob: URL
  await clickLink("/media/clip.webm");
  check("webm video: progress then <video src=blob:> with metadata", await until(pvOpen + " && (() => { const v = document.querySelector('#pv-body video'); return v && v.src.startsWith('blob:') && v.controls && (v.readyState >= 1 || v.duration > 0); })()", 15000), await js("(() => { const v = document.querySelector('#pv-body video'); return v && [v.readyState, v.duration, v.error && v.error.code]; })()"));
  await js("document.querySelector('#pv-body video').scrollIntoView(); true");
  await sleep(700);
  await shot("36-preview-video");
  await closeEsc();
  await clickLink("/media/clip.mp4");
  const mp4Reads = (await readsOf("clip.mp4")).length;
  check("mp4 video loads (video/mp4 blob)", await until("(() => { const v = document.querySelector('#pv-body video'); return v && v.src.startsWith('blob:') && (v.readyState >= 1 || v.duration > 0); })()", 15000), await js("(() => { const v = document.querySelector('#pv-body video'); return v && [v.readyState, v.duration, v.error && v.error.code]; })()"));
  await closeEsc();
  await clickLink("/media/tone.mp3");
  check("mp3 audio: <audio controls> from blob, has duration", await until("(() => { const a = document.querySelector('#pv-body audio'); return a && a.src.startsWith('blob:') && a.controls && (a.readyState >= 1 || a.duration > 0); })()", 15000), await js("(() => { const a = document.querySelector('#pv-body audio'); return a && [a.readyState, a.duration, a.error && a.error.code]; })()"));
  await shot("37-preview-audio");
  await closeEsc();
  // 下載 while a video is still loading: disabled, no second fetch, no download; enabled once loaded
  await js("window.__downloads.length = 0; true");
  const offWhileLoading = await js("(() => { const a = " + linkSel("/media/clip.mp4") + "; a.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true})); const b = document.getElementById('pv-download'); const off = b.disabled; b.click(); return off; })()");
  check("下載 is disabled while a video loads and clicking it starts nothing", offWhileLoading === true);
  check("after the load 下載 is enabled again", await until("!!document.querySelector('#pv-body video') && !document.getElementById('pv-download').disabled", 15000));
  await sleep(300);
  check("loading + early 下載 click = one fetch, no download", (await readsOf("clip.mp4")).length === 2 * mp4Reads && (await js("window.__downloads.length")) === 0, [mp4Reads, await readsOf("clip.mp4"), await js("window.__downloads")]);
  await closeEsc();
  // a file over the gateway limit: error text, 下載 disabled
  await clickLink("/media/huge.mp4");
  check("too-large file: error shown, 下載 disabled", await until(pvOpen + " && !!document.querySelector('#pv-body .pv-note') && document.querySelector('#pv-body .pv-note').textContent.includes('太大') && document.getElementById('pv-download').disabled"), await pvText("pv-body"));
  await shot("40-preview-too-large");
  await closeEsc();
  // a path with spaces opens as one file
  await clickLink("/docs/My Docs/spaced name.md");
  check("path with spaces opens the right file", await until(pvOpen + " && document.getElementById('pv-name').textContent==='spaced name.md' && !!document.querySelector('#pv-body .pv-md h1') && document.querySelector('#pv-body .pv-md h1').textContent==='有空格的檔名'"), await pvText("pv-name"));
  await shot("41-preview-spaced-path");
  await closeEsc();
  // closing while a video loads cancels it: no blob URL is created afterwards
  await clickLink("/media/clip.webm");
  await js("document.getElementById('pv-close').click(); true");
  const urlsAfter = await js("__pocket.preview.urls.length");
  await sleep(1200);
  check("closing during load cancels it (nothing created, nothing left)", (await js("__pocket.preview.urls.length")) === urlsAfter && await js(pvShut + " && !document.querySelector('#pv-body video') && __pocket.preview.urls.every(r => r.revoked)"));

  // binary + error cases
  await clickLink("/bin/blob.bin");
  check("binary file: no preview, 下載 offered", await until(pvOpen + " && document.querySelector('#pv-body .pv-note') && document.querySelector('#pv-body .pv-note').textContent.includes('無法預覽這種檔案')") && await js("!document.getElementById('pv-download').disabled && !document.querySelector('#pv-body .pv-lines')"));
  await shot("38-preview-binary");
  await js("window.__downloads.length = 0; document.getElementById('pv-download').click(); true");
  check("binary 下載 works (already loaded, 1 download)", await until("window.__downloads.length===1 && window.__downloads[0].name==='blob.bin'") && (await js("window.__blobs[window.__downloads[0].href].size")) === 1024);
  await closeEsc();
  await clickLink("/docs/missing-file.txt");
  check("gateway error shown in Chinese in the panel", await until(pvOpen + " && document.querySelector('#pv-body .pv-note') && document.querySelector('#pv-body .pv-note').textContent.includes('讀不到這個檔案')"), await pvText("pv-body"));
  // click outside closes, ✕ closes
  await js("document.getElementById('preview').dispatchEvent(new MouseEvent('mousedown', {bubbles: true})); true");
  check("click outside closes", await until(pvShut));
  await clickLink("/docs/notes.md");
  await until(pvOpen);
  await js("document.getElementById('pv-close').click(); true");
  check("✕ closes", await until(pvShut));
  // relative path + code span :line
  await clickLink("src/preview-sample.ts", 12);
  check("cwd-relative path resolves (code span with :12)", await until(pvOpen + " && !!document.querySelector('#pv-body .pv-hl[data-line=\"12\"]')"));
  await closeEsc();
  // a file chip (md / image chips under a message) opens the preview as well
  const chip = await js("(() => { const c = document.querySelector('#chat-list button.file-chip:not(.thumb)'); if (!c) return null; c.scrollIntoView({block: 'center'}); c.click(); return c.dataset.path; })()");
  check("file chip opens the preview", chip !== null && await until(pvOpen), chip);
  await closeEsc();
  await shot("10b-chat-view");
  for (const [w, h] of [[1366, 768], [1920, 1080]]) { const r = await layoutAt(w, h, true); check("chat " + w + "x" + h + ": composer + footer on screen, page never scrolls, no horizontal scrollbar", layoutOk(r, true), r); }
  await resetSize();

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

  // model picker: the catalog from chat.models (the native popup is not in screenshots, so the select is shown as a list)
  await until("document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  const modelSel = "document.getElementById('chat-model-select')";
  const ticked = "([..." + modelSel + ".options].find(o => o.textContent.endsWith(' ✓'))?.value)";
  check("model select lists the catalog", await until("[..." + modelSel + ".children].some(o => o.tagName==='OPTION' && o.textContent.startsWith('Opus 5.6'))", 10000), await js(modelSel + ".textContent"));
  check("older models sit under 更多模型", await js("!!" + modelSel + ".querySelector('optgroup[label=\"更多模型\"]')?.textContent.includes('Opus 4.6')"));
  check("deprecated Sonnet 4.6 is not offered", await js("![..." + modelSel + ".options].some(o => o.textContent.includes('Sonnet 4.6'))"));
  check("the closed label is not a second row, and still shows", await js(modelSel + ".options[0].hidden && " + modelSel + ".selectedIndex===0 && " + modelSel + ".options[0].textContent==='Opus 5.5' && " + modelSel + ".offsetWidth>50"));
  check("✓ on the transcript's model", (await js(ticked)) === "claude-opus-5-5", await js(ticked));
  const efforts = await js("[...document.getElementById('chat-effort').options].filter(o => o.value).map(o => o.textContent.replace(' ✓', '')).join()");
  check("effort select lists the model's levels", efforts === "Low,Medium,High,Extra,Max", efforts);
  await js("{ const s = " + modelSel + "; s.size = 18; Object.assign(s.style, {position: 'fixed', left: '50%', bottom: '80px', width: '280px', maxWidth: 'none', fieldSizing: 'fixed', zIndex: '1000', background: 'var(--raised)', border: '1px solid var(--on-variant)'}); } true");
  await shot("62-model-dropdown");
  await js("{ const s = " + modelSel + "; s.removeAttribute('size'); s.removeAttribute('style'); s.value = 'claude-opus-5-6'; s.dispatchEvent(new Event('change')); } true");
  check("catalog id sent with chat.model.set", await until(sentFor(".some(m=>m.method==='chat.model.set' && m.params.model==='claude-opus-5-6')")));
  check("✓ moves to the picked model", await until(ticked + "==='claude-opus-5-6'", 15000), await js(ticked));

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

  // ---------- file preview from the terminal grid (Ctrl+click) ----------
  check("claude terminal grid shows the path rows", await until("__pocket.view.engine.hasBaseline && __pocket.view.engine.grid.some(r => r.map(c => c.ch).join('').includes('preview-sample.ts:12'))", 10000));
  const findCell = (needle) => js("(() => { const v = __pocket.view, e = v.engine; for (let r = 0; r < e.rows; r++) { const idx = [], str = []; e.grid[r].forEach((c, i) => { if (c.ch !== '') { idx.push(i); str.push(c.ch); } }); const k = str.join('').indexOf(" + JSON.stringify(needle) + "); if (k >= 0) return {row: r, col: idx[k]}; } return null; })()");
  const ctrlClick = async (p) => {
    await cdp("Input.dispatchMouseEvent", { type: "mousePressed", x: p.x, y: p.y, button: "left", buttons: 1, clickCount: 1, modifiers: 2 });
    await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", x: p.x, y: p.y, button: "left", buttons: 0, clickCount: 1, modifiers: 2 });
  };
  const rel = await findCell("src/preview-sample.ts");
  await ctrlClick(await cell(rel.row, rel.col + 6));
  check("Ctrl+click on a cwd-relative path (:12) opens the preview at line 12", await until(pvOpen + " && !!document.querySelector('#pv-body .pv-hl[data-line=\"12\"]') && document.getElementById('pv-name').textContent==='preview-sample.ts'", 10000));
  check("Ctrl+click leaves no text selected (header size text)", (await js("String(getSelection())")) === "", await js("String(getSelection())"));
  await shot("39-terminal-ctrl-click");
  const fs0 = await js("__pocket.view.fontSize");
  await key("=", "Equal", 187, 2);
  await key("-", "Minus", 189, 2);
  check("Ctrl+= / Ctrl+- with the preview open do not zoom the terminal behind it", (await js("__pocket.view.fontSize")) === fs0 && await js(pvOpen), [fs0, await js("__pocket.view.fontSize")]);
  await closeEsc();
  // the long path wraps at column 80: both rows open the same file
  const wrapA = await findCell("→ /");
  for (const [row, col, label] of [[wrapA.row, wrapA.col + 20, "first row"], [wrapA.row + 1, 4, "second row"], [wrapA.row + 2, 4, "last row"]]) {
    await ctrlClick(await cell(row, col));
    check("Ctrl+click on the wrapped path (" + label + ") opens wrapped-sample.txt", await until(pvOpen + " && document.getElementById('pv-name').textContent==='wrapped-sample.txt' && !!document.querySelector('#pv-body .pv-lines') && document.querySelector('#pv-body .pv-lines').textContent.includes('wrapped path ok')", 10000), await js("document.getElementById('pv-name').textContent + ' | ' + document.getElementById('pv-body').textContent.slice(0, 80)"));
    await closeEsc();
  }
  // plain click / drag stays selection and opens nothing
  const nOpen = await js("__pocket.preview.urls.length");
  const p2 = await cell(rel.row, rel.col + 6);
  await cdp("Input.dispatchMouseEvent", { type: "mousePressed", x: p2.x, y: p2.y, button: "left", buttons: 1, clickCount: 1 });
  await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", x: p2.x, y: p2.y, button: "left", buttons: 0, clickCount: 1 });
  await drag(await cell(rel.row, rel.col), await cell(rel.row, rel.col + 10));
  check("plain click / drag over a path still selects, no preview", (await js(pvShut)) && (await js("__pocket.view.hasSelection && __pocket.view.selectionText()==='src/preview'")), await js("__pocket.view.selectionText()"));
  await js("__pocket.view.clearSelection(); true");
  // no Claude session on the tab -> toast
  await clickSurf("#1 zsh");
  await until("__pocket.view.engine.grid.some(r => r.map(c => c.ch).join('').includes('src/not-claude.ts'))");
  const nc = await findCell("src/not-claude.ts");
  await ctrlClick(await cell(nc.row, nc.col + 5));
  check("Ctrl+click on a tab without a Claude session -> toast, no preview", await until("document.getElementById('toast').textContent==='這個分頁不能預覽檔案' && !document.getElementById('toast').classList.contains('hidden')") && (await js(pvShut)));
  await clickSurf("Claude 關卡編輯器");
  await until("__pocket.state.view==='terminal'");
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
  check("needs-me badge + sidebar tags", await until("document.getElementById('needs-badge').textContent==='1' && [...document.querySelectorAll('.surf')].some(r => r.textContent.includes('android-app') && r.querySelector('.ntag.long')) && [...document.querySelectorAll('.surf')].some(r => r.textContent.includes('Claude 關卡編輯器')) && !document.querySelector('.ntag.done')", 10000), await js("[document.getElementById('needs-badge').textContent, [...document.querySelectorAll('.ntag')].map(t => t.textContent)]"));
  await js("document.getElementById('needs-btn').click(); true");
  check("待我處理 list grouped", await until("[...document.querySelectorAll('#needs .n-group')].map(h => h.textContent.replace(/（.*/, '')).join(',')==='卡住,跑太久'") && await js("document.getElementById('needs-body').textContent.includes('/Users/dev/worker-a')"), await js("document.getElementById('needs-body').textContent"));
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


  // ---------- phase 5: attachments, paste, drop, terminal paste, Mac clipboard ----------
  await clickSurf("Claude 關卡編輯器");
  await until("__pocket.state.selected===" + JSON.stringify(claudeId));
  if (await js("document.getElementById('chat').classList.contains('hidden')")) await js("document.getElementById('view-chat').click(); true");
  await until("!document.getElementById('chat').classList.contains('hidden') && __pocket.chat.current===" + JSON.stringify(claudeId));
  // a real PNG made in the page (canvas), offered under Chrome's clipboard name "image.png"
  await js("(async () => { const c = document.createElement('canvas'); c.width = 64; c.height = 48; const g = c.getContext('2d'); g.fillStyle = '#e33'; g.fillRect(0, 0, 64, 48); g.fillStyle = '#3e3'; g.fillRect(16, 12, 32, 24); window.__png = await new Promise((r) => c.toBlob(r, 'image/png')); return true; })()");
  const chips = "[...document.querySelectorAll('#attachments .att')]";
  const chipBy = (re) => chips + ".find(c => " + re + ".test(c.querySelector('.att-name').textContent))";
  const uploads = (name) => sent + ".filter(m => m.method==='file.upload' && m.params.name===" + JSON.stringify(name) + ")";
  // picker (multiple, any type)
  await js("(() => { const inp = document.getElementById('composer-file'); const dt = new DataTransfer(); dt.items.add(new File(['給 Claude 的說明\\n'], '說明 文件.txt', {type: 'text/plain'})); inp.files = dt.files; inp.dispatchEvent(new Event('change', {bubbles: true})); return true; })()");
  check("picker: chip uploads and is done", await until("(() => { const c = " + chipBy("/說明 文件\\.txt/") + "; return c && c.dataset.status==='done' && c.querySelector('.att-icon') && /B/.test(c.querySelector('.att-sub').textContent); })()", 10000) && await js(uploads("說明 文件.txt") + ".length===1"), await js(chips + ".map(c => [c.dataset.status, c.textContent])"));
  await shot("40-attach-picker");
  // drag and drop onto the chat view
  await js("(() => { const dt = new DataTransfer(); dt.items.add(new File([window.__png], 'boss-art.png', {type: 'image/png'})); window.__dt = dt; document.getElementById('chat-list').dispatchEvent(new DragEvent('dragenter', {bubbles: true, cancelable: true, dataTransfer: dt})); document.getElementById('chat-list').dispatchEvent(new DragEvent('dragover', {bubbles: true, cancelable: true, dataTransfer: dt})); return true; })()");
  check("drag over chat shows the drop overlay", await until("!document.getElementById('chat-drop').classList.contains('hidden')"));
  await shot("41-drop-overlay");
  await js("(() => { document.getElementById('chat-list').dispatchEvent(new DragEvent('drop', {bubbles: true, cancelable: true, dataTransfer: window.__dt})); return true; })()");
  check("drop attaches an image chip with a blob thumbnail", await until("(() => { const c = " + chipBy("/boss-art\\.png/") + "; return c && c.dataset.status==='done' && c.querySelector('img.att-thumb').src.startsWith('blob:'); })()", 10000) && await js("document.getElementById('chat-drop').classList.contains('hidden')"));
  // clipboard screenshot pasted into the composer
  await js("(() => { const ta = document.getElementById('composer-input'); ta.focus(); const dt = new DataTransfer(); dt.items.add(new File([window.__png], 'image.png', {type: 'image/png'})); ta.dispatchEvent(new ClipboardEvent('paste', {bubbles: true, cancelable: true, clipboardData: dt})); return true; })()");
  check("pasted screenshot -> 貼上-YYYYMMDD-HHMMSS.png chip", await until("(() => { const c = " + chipBy("/^貼上-\\d{8}-\\d{6}\\.png$/") + "; return c && c.dataset.status==='done' && c.querySelector('img.att-thumb'); })()", 10000) && await js(sent + ".some(m => m.method==='file.upload' && /^貼上-\\d{8}-\\d{6}\\.png$/.test(m.params.name))"), await js(chips + ".map(c => c.textContent)"));
  await js("(() => { const ta = document.getElementById('composer-input'); const dt = new DataTransfer(); dt.setData('text/plain', 'x'); return ta.dispatchEvent(new ClipboardEvent('paste', {bubbles: true, cancelable: true, clipboardData: dt})); })()").then((notPrevented) => check("plain text paste in the composer is left to the browser", notPrevented === true));
  await shot("42-attach-chips");
  // a big video: progress chip, send disabled while it runs
  await js("(() => { const inp = document.getElementById('composer-file'); const dt = new DataTransfer(); dt.items.add(new File([new Uint8Array(40 << 20)], 'demo.mp4', {type: 'video/mp4'})); inp.files = dt.files; inp.dispatchEvent(new Event('change', {bubbles: true})); document.getElementById('composer-input').value = '請看附件'; document.getElementById('composer-input').dispatchEvent(new Event('input', {bubbles: true})); return true; })()");
  check("video upload shows progress and blocks send", await until("(() => { const c = " + chipBy("/demo\\.mp4/") + "; const p = c && c.querySelector('progress'); return c && c.dataset.status==='uploading' && c.querySelector('.att-icon') && p && p.value > 0 && document.getElementById('composer-send').disabled; })()", 10000), await js(chips + ".map(c => [c.dataset.status, c.textContent])"));
  await shot("43-video-progress");
  check("video upload finishes in 1 MB chunks", await until(chipBy("/demo\\.mp4/") + "?.dataset.status==='done'", 60000) && await js(uploads("demo.mp4") + ".length===40 && " + uploads("demo.mp4") + ".slice(1).every(m => typeof m.params.path==='string')"));
  // over the limit: refused with 超過 200 MB, removable
  await js("(() => { const inp = document.getElementById('composer-file'); const dt = new DataTransfer(); dt.items.add(new File([new Blob(Array(201).fill(new Uint8Array(1 << 20)))], '太大的影片.mov', {type: 'video/quicktime'})); inp.files = dt.files; inp.dispatchEvent(new Event('change', {bubbles: true})); return true; })()");
  check("too large -> 超過 200 MB, nothing uploaded", await until("(() => { const c = " + chipBy("/太大的影片/") + "; return c && c.dataset.status==='error' && c.classList.contains('error') && c.textContent.includes('超過 200 MB'); })()") && await js(uploads("太大的影片.mov") + ".length===0"));
  await shot("44-too-large");
  await js("(() => { " + chipBy("/太大的影片/") + ".querySelector('.att-x').click(); return true; })()");
  check("✕ removes the chip", await until("!" + chipBy("/太大的影片/")));
  // send: text + one absolute path per line; the bubble shows image thumbnails
  const sendAt = await js(sent + ".length");
  await js("document.getElementById('composer-send').click(); true");
  check("send types text + uploaded paths", await until(sent + ".slice(" + sendAt + ").some(m => m.method==='mobile.terminal.input' && m.params.input_kind==='text' && /^請看附件\\n(\\/\\S*\\/uploads\\/\\S+\\n?){4}$/.test(m.params.text))", 10000), await js(sent + ".slice(" + sendAt + ").filter(m => m.method==='mobile.terminal.input').map(m => m.params.text)"));
  check("chips cleared after send", await until("document.querySelectorAll('#attachments .att').length===0 && document.getElementById('attachments').classList.contains('hidden')"));
  const bubble = "[...document.querySelectorAll('#chat-list .row.user')].reverse().find(e => e.textContent.includes('請看附件'))";
  check("echoed user bubble shows both images as thumbnails, paths round-trip", await until("(() => { const b = " + bubble + "; if (!b || b.classList.contains('pending')) return false; const imgs = [...b.querySelectorAll('.thumb img')]; return imgs.length===2 && imgs.every(i => i.complete && i.naturalWidth===64) && !/\\.png/.test(b.querySelector('.bubble') ? b.querySelector('.bubble').textContent.replace(/[^\\n]*\\.(txt|mp4)/g, '') : '') && b.textContent.includes('demo.mp4'); })()", 20000), await js("(() => { const b = " + bubble + "; return b && [b.className, b.textContent.slice(0, 300), b.querySelectorAll('.thumb img').length]; })()"));
  await js("(() => { const b = " + bubble + "; b.scrollIntoView({block: 'center'}); return true; })()");
  await sleep(300);
  await shot("45-sent-bubble");
  // terminal: pasted / dropped files are uploaded and their path typed (no Enter)
  await clickSurf("android-app");
  await until("__pocket.state.view==='terminal' && document.getElementById('chat').classList.contains('hidden')");
  const termSid = await js("__pocket.state.selected");
  const typed = (since) => sent + ".slice(" + since + ").filter(m => m.method==='mobile.terminal.input' && m.params.surface_id===" + JSON.stringify(termSid) + ")";
  let t0 = await js(sent + ".length");
  await js("(() => { const k = document.getElementById('kbd'); k.focus(); const dt = new DataTransfer(); dt.items.add(new File([window.__png], 'image.png', {type: 'image/png'})); k.dispatchEvent(new ClipboardEvent('paste', {bubbles: true, cancelable: true, clipboardData: dt})); return true; })()");
  check("terminal paste of an image types its upload path + space", await until(typed(t0) + ".some(m => m.params.input_kind==='text' && /^\\/\\S*\\/uploads\\/\\S*貼上-\\d{8}-\\d{6}\\.png $/.test(m.params.text))", 10000) && await js(typed(t0) + ".every(m => !m.params.text.includes('\\r'))"), await js(typed(t0) + ".map(m => m.params)"));
  t0 = await js(sent + ".length");
  await key("v", "KeyV", 86, 2);
  await sleep(600);
  check("Ctrl+V without a file still sends ^V once", await js(typed(t0) + ".filter(m => m.params.text==='\\x16' && m.params.input_kind==='key').length===1 && " + typed(t0) + ".length===1"), await js(typed(t0) + ".map(m => m.params)"));
  t0 = await js(sent + ".length");
  await js("(() => { const dt = new DataTransfer(); dt.items.add(new File(['a'], 'notes.txt', {type: 'text/plain'})); dt.items.add(new File(['b'], 'crash log.txt', {type: 'text/plain'})); window.__dt = dt; const t = document.getElementById('term'); t.dispatchEvent(new DragEvent('dragenter', {bubbles: true, cancelable: true, dataTransfer: dt})); t.dispatchEvent(new DragEvent('dragover', {bubbles: true, cancelable: true, dataTransfer: dt})); return true; })()");
  check("drag over the terminal shows its overlay", await until("!document.getElementById('term-drop').classList.contains('hidden')"));
  await shot("46-term-drop");
  await js("(() => { document.getElementById('term').dispatchEvent(new DragEvent('drop', {bubbles: true, cancelable: true, dataTransfer: window.__dt})); return true; })()");
  check("terminal drop types both paths, space separated", await until(typed(t0) + ".some(m => /^\\S*\\/uploads\\/\\S*notes\\.txt \\S*\\/uploads\\/\\S*crash_log\\.txt $/.test(m.params.text))", 10000) && await js("document.getElementById('term-drop').classList.contains('hidden')"), await js(typed(t0) + ".map(m => m.params.text)"));
  await shot("47-term-typed");
  // Mac clipboard dialog: text, then an image
  await js("document.getElementById('macclip-btn').click(); true");
  check("Mac clipboard dialog opens", await until("document.getElementById('macclip').open"));
  await js("(() => { document.getElementById('mc-text').value = '你好 Mac\\n第二行'; document.getElementById('mc-send-text').click(); return true; })()");
  check("text -> host.clipboard.set {text}", await until("document.getElementById('mc-status').textContent.includes('已複製到 Mac 剪貼簿')", 10000) && await js(sent + ".some(m => m.method==='host.clipboard.set' && m.params.text==='你好 Mac\\n第二行' && !('path' in m.params))"));
  await shot("48-macclip-text");
  await js("(() => { const z = document.getElementById('mc-drop'); z.focus(); const dt = new DataTransfer(); dt.items.add(new File([window.__png], 'image.png', {type: 'image/png'})); z.dispatchEvent(new ClipboardEvent('paste', {bubbles: true, cancelable: true, clipboardData: dt})); return true; })()");
  check("image -> upload + host.clipboard.set {path}", await until("document.getElementById('mc-status').textContent.includes('已複製到 Mac 剪貼簿') && " + sent + ".some(m => m.method==='host.clipboard.set' && /\\/uploads\\/\\S+\\.png$/.test(m.params.path || ''))", 10000) && await js("!!document.querySelector('#mc-drop img')"));
  await shot("49-macclip-image");
  const clipCalls = readClipLog();
  check("fake pbcopy / osascript got the text on stdin and the path as an argument", clipCalls.ok, clipCalls);
  await js("document.getElementById('mc-close').click(); true");
  check("dialog closes", await until("!document.getElementById('macclip').open"));

  // ---------- artifacts: panel, search, hostile titles, pins, chat pin button (leaves no pins behind) ----------
  {
  const aUrl = (id) => "https://claude.ai/artifact/" + id;
  const [aUx, aPlan, aXss] = [aUrl("TvHjfGudSVj9Kzh58uZn5p"), aUrl("8eEnrxVLz91CTy8NyQCYyf"), aUrl("HostileImgTitle0000001")];
  const xssTitle = "<img src=x onerror=window.__xss=1>惡意標題";
  const aRows = "document.querySelectorAll('#artifacts .a-row').length";
  const aTitles = (sel) => "[...document.querySelectorAll('" + sel + " .a-title')].map(e => e.textContent)";
  const pinned = aTitles("#artifact-pins");
  const noInject = "window.__xss===undefined && !document.querySelector('#artifacts img, #artifact-pins img')";
  const star = (scope, url) => "[...document.querySelectorAll('" + scope + " button.artifact-pin')].filter(b => b.dataset.artifact===" + JSON.stringify(url) + ").at(-1)";
  const press = (scope, url) => js("(() => { " + star(scope, url) + ".click(); return true; })()");
  const pressed = (scope, url, on) => until(star(scope, url) + "?.getAttribute('aria-pressed')===" + JSON.stringify(String(on)));
  const search = (q) => js("(() => { const i = document.getElementById('artifacts-q'); i.value = " + JSON.stringify(q) + "; i.dispatchEvent(new Event('input', {bubbles: true})); return true; })()");
  const linkAttrs = (sel) => js("[...document.querySelectorAll('" + sel + "')].map(a => [a.getAttribute('href'), a.target, a.rel])");

  await js("document.getElementById('artifacts-btn').click(); true");
  check("artifact panel lists the fixtures", await until(aRows + "===6 && !document.querySelector('#artifacts .a-scanning')", 20000), await js(aTitles("#artifacts")));
  const titles = await js(aTitles("#artifacts"));
  check("artifacts newest first, untrusted titles literal and cleaned", titles.slice(0, 5).join("|") === ["共編 UX 提案", "開會時怎麼用情境盤點表", "worker 產的報告", xssTitle, "安全gnp.exe"].join("|") && titles[5]?.startsWith("長") && titles[5].length <= 121, titles);
  check("only the worker artifact is tagged", await js("[...document.querySelectorAll('#artifacts .a-row')].map(r => r.textContent.includes('worker 帳號')).join()==='false,false,true,false,false,false'"));
  check("hostile title renders as text: no script, no <img>", await js(noInject));
  const links = await linkAttrs("#artifacts a.a-link");
  check("artifact rows are real new-tab links", links.length === 6 && links[0][0] === aUx && links.every(([h, t, r]) => h.startsWith(aUrl("")) && t === "_blank" && r === "noopener noreferrer"), links);
  await shot("63-artifacts-hostile");
  await search("worker");
  check("artifact search filters by title, case-insensitive", await until(aRows + "===1") && (await js(aTitles("#artifacts") + "[0]")) === "worker 產的報告");
  await search("提案");
  await until(aRows + "===1");
  await shot("63-artifacts-search");
  await search("沒有這個標題");
  check("artifact search empty state", await until(aRows + "===0 && document.getElementById('artifacts-body').textContent.includes('沒有符合的 Artifact')"));
  await search("");
  await until(aRows + "===6");

  check("no pins initially", await js("document.querySelectorAll('#artifact-pins a').length===0"));
  await press("#artifacts", aXss);
  await pressed("#artifacts", aXss, true);
  await press("#artifacts", aUx);
  check("pin -> sidebar rows in pin order", await until(pinned + ".join('|')===" + JSON.stringify(xssTitle + "|共編 UX 提案")) && await pressed("#artifacts", aUx, true) && await js(noInject), await js(pinned));
  const quick = await linkAttrs("#artifact-pins a");
  check("pinned rows are new-tab links", quick.length === 2 && quick[1][0] === aUx && quick.every(([, t, r]) => t === "_blank" && r === "noopener noreferrer"), quick);
  await shot("63-artifacts-panel");
  await press("#artifacts", aXss);
  await pressed("#artifacts", aXss, false);
  await press("#artifacts", aUx);
  check("unpin -> sidebar rows gone", await until("document.querySelectorAll('#artifact-pins a').length===0") && await pressed("#artifacts", aUx, false) && await js(sent + ".filter(m => m.method==='artifacts.pin').map(m => m.params.pinned).join()==='true,true,false,false'"), await js(sent + ".filter(m => m.method==='artifacts.pin').map(m => m.params)"));
  await js("document.getElementById('artifacts-close').click(); true");

  await clickSurf("Claude 關卡編輯器");
  await until("!document.getElementById('chat').classList.contains('hidden') && __pocket.chat.current===" + JSON.stringify(claudeId) + " && !document.getElementById('composer-input').disabled", 15000);
  await js("(() => { const ta = document.getElementById('composer-input'); ta.value = '給我 artifact 連結'; ta.dispatchEvent(new Event('input', {bubbles: true})); document.getElementById('composer-send').click(); return true; })()");
  check("chat artifact link gets an unpinned pin button", await until(star("#chat-list", aPlan) + " && !" + star("#chat-list", aPlan) + ".classList.contains('hidden')", 20000) && await pressed("#chat-list", aPlan, false));
  check("chat pin button is a 32px target", await js("(() => { const r = " + star("#chat-list", aPlan) + ".getBoundingClientRect(); return r.width >= 32 && r.height >= 32; })()"));
  await press("#chat-list", aPlan);
  check("chat pin button pins", await pressed("#chat-list", aPlan, true) && await until(pinned + ".join()==='開會時怎麼用情境盤點表'"), await js(pinned));
  await js("(() => { " + star("#chat-list", aPlan) + ".scrollIntoView({block: 'center'}); return true; })()");
  await sleep(300);
  await shot("63-artifacts-chat");
  await js("document.getElementById('artifacts-btn').click(); true");
  await shot("63-artifacts-sidebar");
  await pressed("#artifacts", aPlan, true);
  await press("#artifacts", aPlan);
  check("unpin in the panel repaints the cached chat row", await pressed("#chat-list", aPlan, false) && await until("document.querySelectorAll('#artifact-pins a').length===0"));
  await js("document.getElementById('artifacts-close').click(); true");
  // Many pins: the pinned rows scroll, the footer buttons under them stay on screen. A second client does the pinning.
  const peer = new WebSocket("ws://127.0.0.1:" + PORT + "/");
  await new Promise((r, j) => { peer.onopen = r; peer.onerror = j; });
  const replies = new Map();
  peer.onmessage = (ev) => { const m = JSON.parse(ev.data); replies.get(m.id || m.type)?.(m); };
  const call = (id, frame) => new Promise((r) => { replies.set(id, r); peer.send(JSON.stringify(frame)); });
  await call("auth_ok", { type: "auth", token: "mock-token" });
  const pinMany = (on) => Promise.all(Array.from({ length: 30 }, (_, i) => call("p" + i, { id: "p" + i, method: "artifacts.pin", params: { url: aUrl("ManyPinsArtifact" + i), pinned: on, title: "釘選項目 " + i } })));
  const reload = async (rows) => { await js("document.getElementById('artifacts-btn').click(); document.getElementById('artifacts-close').click(); true"); return until("document.querySelectorAll('#artifact-pins a').length===" + rows); };
  await pinMany(true);
  check("30 pins show in the sidebar", await reload(30));
  await layoutAt(1366, 768, false);
  const many = await js("(() => { const p = document.getElementById('artifact-pins'), b = document.getElementById('settings-btn'), r = b.getBoundingClientRect(); return {bottom: r.bottom, h: innerHeight, page: document.scrollingElement.scrollHeight, hit: b.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)), client: p.clientHeight, scroll: p.scrollHeight}; })()");
  check("30 pins at 1366x768: 設定 stays on screen, pins scroll", many.bottom <= many.h && many.page <= many.h && many.hit && many.scroll > many.client, many);
  await shot("63-artifacts-many-pins");
  await resetSize();
  await pinMany(false);
  await reload(0);
  peer.close();

  await clickSurf("android-app");
  await until("__pocket.state.view==='terminal' && document.getElementById('chat').classList.contains('hidden')");
  }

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
  check("driver", false, String(e && e.stack || e).slice(0, 600) + " | page errors: " + JSON.stringify(globalThis.__errors || []));
} finally {
  clearTimeout(hardStop);
  killAll();
  await sleep(300);
  try { rmSync(userDir, { recursive: true, force: true }); } catch {}
}
for (const c of checks) console.log((c.ok ? "PASS " : "FAIL ") + c.name + (c.ok || c.detail === undefined ? "" : "  " + JSON.stringify(c.detail)));
process.exit(checks.every((c) => c.ok) ? 0 : 1);
