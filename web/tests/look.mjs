// Dev-only: screenshots of the main screens at 1366x768 and 1920x1080 for visual review (no checks).
// Run: cargo build -p cmux-pocket-gateway --example web_mock && node web/tests/look.mjs <prefix>   -> web/shots/<prefix>-<size>-<name>.png
import { spawn } from "node:child_process";
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const out = join(root, "web", "shots");
mkdirSync(out, { recursive: true });
const prefix = process.argv[2] || "look";
const PORT = 18190, CDP = 9340, URL0 = "http://127.0.0.1:" + PORT + "/";
const CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const procs = [];
const killAll = () => { for (const p of procs) try { p.kill("SIGKILL"); } catch {} };
const hardStop = setTimeout(() => { console.error("overall timeout"); killAll(); process.exit(2); }, 240000);
async function waitHttp(url, ms = 15000) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { if ((await fetch(url)).ok) return; } catch {} await sleep(200); }
  throw new Error("timeout waiting " + url);
}
const userDir = mkdtempSync(join(tmpdir(), "pocket-look-"));
try {
  procs.push(spawn(join(root, "target/debug/examples/web_mock"), [], { env: { ...process.env, CMUX_POCKET_NO_LAUNCHD: "1" }, stdio: "ignore" }));
  await waitHttp(URL0);
  procs.push(spawn(CHROME, ["--headless=new", "--use-mock-keychain", "--no-first-run", "--disable-gpu", "--user-data-dir=" + userDir,
    "--remote-debugging-port=" + CDP, "--window-size=1920,1080", "about:blank"], { stdio: "ignore" }));
  await waitHttp("http://127.0.0.1:" + CDP + "/json/version");
  const page = (await (await fetch("http://127.0.0.1:" + CDP + "/json/list")).json()).find((t) => t.type === "page");
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((r, j) => { ws.onopen = r; ws.onerror = j; });
  let n = 0; const waits = new Map();
  ws.onmessage = (ev) => { const m = JSON.parse(ev.data); if (m.id && waits.has(m.id)) { waits.get(m.id)(m); waits.delete(m.id); } };
  const cdp = (method, params = {}) => new Promise((r) => { const id = ++n; waits.set(id, r); ws.send(JSON.stringify({ id, method, params })); });
  const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + r.result.exceptionDetails.text); return r.result.result.value; };
  const until = async (expr, ms = 8000) => { const end = Date.now() + ms; while (Date.now() < end) { if (await js(expr)) return true; await sleep(100); } return false; };
  const sizes = [[1366, 768], [1920, 1080]];
  const both = async (name) => {
    for (const [w, h] of sizes) {
      await cdp("Emulation.setDeviceMetricsOverride", { width: w, height: h, deviceScaleFactor: 1, mobile: false });
      await sleep(250);
      const r = await cdp("Page.captureScreenshot", { format: "png" });
      writeFileSync(join(out, prefix + "-" + w + "-" + name + ".png"), Buffer.from(r.result.data, "base64"));
    }
  };
  const clickSurf = (label) => js("(() => { [...document.querySelectorAll('.surf')].find(e => e.textContent.includes(" + JSON.stringify(label) + ")).click(); return true; })()");
  await cdp("Page.enable"); await cdp("Runtime.enable");
  await cdp("Emulation.setDeviceMetricsOverride", { width: 1366, height: 768, deviceScaleFactor: 1, mobile: false });
  await cdp("Page.navigate", { url: URL0 });
  await until("!!document.getElementById('token') && !document.getElementById('login').classList.contains('hidden')");
  await both("login");
  await js("document.getElementById('token').value='mock-token'; document.getElementById('login-form').requestSubmit(); true");
  await until("__pocket.state.status==='connected' && document.querySelectorAll('.surf').length>=6");
  await clickSurf("#1 zsh");
  await until("__pocket.view.engine.hasBaseline", 8000);
  await sleep(500);
  await both("terminal");
  await clickSurf("Claude 關卡編輯器");
  await until("!document.getElementById('chat').classList.contains('hidden') && document.querySelectorAll('#chat-list .row').length > 10", 12000);
  await until("document.getElementById('chat-status-text').textContent==='閒置'", 12000);
  await sleep(800);
  await both("chat");
  // scroll up to a stretch with tools / thinking, expand one group or card
  await js("(() => { const d = [...document.querySelectorAll('#chat-list details.tool')].reverse().find(x => /執行指令|修改檔案/.test(x.textContent)); const g = d.closest('details.tgroup'); if (g) g.open = true; d.open = true; d.scrollIntoView({block: 'center'}); return true; })()");
  await sleep(300);
  await both("chat-tools");
  await js("(() => { const l = document.getElementById('chat-list'); l.scrollTop = l.scrollHeight / 2; return true; })()");
  await sleep(300);
  await both("chat-middle");
  // attachments
  await js("(async () => { const c = document.createElement('canvas'); c.width = 64; c.height = 48; const g = c.getContext('2d'); g.fillStyle = '#e33'; g.fillRect(0, 0, 64, 48); const png = await new Promise((r) => c.toBlob(r, 'image/png')); const inp = document.getElementById('composer-file'); const dt = new DataTransfer(); dt.items.add(new File(['說明'], '說明 文件.txt', {type: 'text/plain'})); dt.items.add(new File([png], 'boss-art.png', {type: 'image/png'})); inp.files = dt.files; inp.dispatchEvent(new Event('change', {bubbles: true})); const ta = document.getElementById('composer-input'); ta.value = '請看附件'; ta.dispatchEvent(new Event('input', {bubbles: true})); return true; })()");
  await until("[...document.querySelectorAll('#attachments .att')].every(a => a.dataset.status === 'done')", 10000);
  await both("composer-attachments");
  await js("(() => { for (const x of document.querySelectorAll('#attachments .att-x')) x.click(); const ta = document.getElementById('composer-input'); ta.value = '/'; ta.dispatchEvent(new Event('input', {bubbles: true})); return true; })()");
  await sleep(300);
  await both("slash-menu");
  await js("(() => { const ta = document.getElementById('composer-input'); ta.value = ''; ta.dispatchEvent(new Event('input', {bubbles: true})); ta.focus(); return true; })()");
  // permission prompt
  await cdp("Input.insertText", { text: "請開權限選單" });
  await cdp("Input.dispatchKeyEvent", { type: "keyDown", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13, text: "\r" });
  await cdp("Input.dispatchKeyEvent", { type: "keyUp", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 });
  await until("!document.getElementById('chat-prompt').classList.contains('hidden') && document.querySelectorAll('#chat-prompt .opt').length >= 3", 20000);
  await sleep(300);
  await both("permission");
  await js("document.querySelector('#chat-prompt .opt').click(); true");
  await until("document.getElementById('chat-prompt').classList.contains('hidden')", 15000);
  // preview panel
  await js("(() => { const a = [...document.querySelectorAll('#chat-list a.file-link')].find(a => a.dataset.path.endsWith('/src/preview-sample.ts')); a.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true})); return true; })()");
  await until("!document.getElementById('preview').classList.contains('hidden') && !!document.querySelector('.pv-lines')", 8000);
  await both("preview");
  await js("document.getElementById('pv-close').click(); true");
  // dialogs
  await js("document.getElementById('new-claude-btn').click(); true");
  await until("document.getElementById('new-claude').open");
  await both("dialog-new-claude");
  await js("document.getElementById('nc-cancel').click(); document.getElementById('settings-btn').click(); true");
  await until("document.getElementById('settings').open");
  await both("dialog-settings");
  await js("document.getElementById('set-close').click(); document.getElementById('usage-btn').click(); true");
  await sleep(1500);
  await both("usage");
  await js("document.getElementById('usage-close').click(); document.getElementById('needs-btn').click(); true");
  await sleep(800);
  await both("needs");
  ws.close();
  console.log("ok");
} catch (e) {
  console.error(String(e && e.stack || e));
  process.exitCode = 1;
} finally {
  clearTimeout(hardStop);
  killAll();
  await sleep(300);
  try { rmSync(userDir, { recursive: true, force: true }); } catch {}
}
