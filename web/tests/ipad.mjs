// Dev-only: tap-driven iPad check (touch, not click) in WebKit and Chromium, portrait + landscape.
// Run: cargo build -p cmux-pocket-gateway --example web_mock && node web/tests/ipad.mjs
// Needs playwright-core (not a repo dependency). Point PW_CORE at a playwright / playwright-core folder, e.g.
//   PW_CORE=$(python3 -c "import playwright,os;print(os.path.dirname(playwright.__file__))")/driver/package node web/tests/ipad.mjs
// or "npm i --prefix /tmp/pw playwright-core" + PW_CORE=/tmp/pw/node_modules/playwright-core. If the pinned browser
// revision is missing, the newest ~/Library/Caches/ms-playwright/webkit-*/pw_run.sh (and chromium-*) is used.
// Writes web/shots/ipad-<engine>-<orientation>-<step>.png (WebKit only). Never contacts 8088/8090: own mock on a free port.
import { spawn } from "node:child_process";
import { createServer } from "node:net";
import { createRequire } from "node:module";
import { mkdirSync, readdirSync, existsSync } from "node:fs";
import { homedir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const shots = join(root, "web", "shots");
mkdirSync(shots, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const require = createRequire(import.meta.url);
const pw = require(process.env.PW_CORE || "playwright-core");
const cache = join(homedir(), "Library/Caches/ms-playwright");
const newest = (prefix, rel) => {
  try { return readdirSync(cache).filter((d) => d.startsWith(prefix + "-")).sort().reverse().map((d) => join(cache, d, rel)).find(existsSync); } catch { return undefined; }
};
const launch = async (type) => {
  try { return await pw[type].launch(); } catch (e) {
    const exe = type === "webkit" ? newest("webkit", "pw_run.sh") : newest("chromium", "chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing");
    if (!exe) throw e;
    return pw[type].launch({ executablePath: exe });
  }
};

const port = await new Promise((res) => { const s = createServer(); s.listen(0, "127.0.0.1", () => { const p = s.address().port; s.close(() => res(p)); }); });
const URL0 = "http://127.0.0.1:" + port + "/";
const mock = spawn(join(root, "target/debug/examples/web_mock"), [], { env: { ...process.env, CMUX_POCKET_NO_LAUNCHD: "1", WEB_MOCK_PORT: String(port) }, stdio: "ignore" });
const browsers = [];
const killAll = async () => { try { mock.kill("SIGKILL"); } catch {} for (const b of browsers) await b.close().catch(() => {}); };
const hardStop = setTimeout(async () => { console.error("overall timeout"); await killAll(); process.exit(2); }, 240000);
const checks = [];
try {
  const end = Date.now() + 15000;
  for (;;) { try { if ((await fetch(URL0)).ok) break; } catch {} if (Date.now() > end) throw new Error("mock did not start"); await sleep(200); }

  const state = (page) => page.evaluate(() => ({
    sel: __pocket.state.selected, view: __pocket.state.view,
    emptyHidden: document.getElementById("empty").classList.contains("hidden"),
    title: document.getElementById("surface-title").textContent,
    chat: !document.getElementById("chat").classList.contains("hidden"),
    term: !!document.getElementById("term").offsetParent,
  }));
  const waitState = async (page, want, ms = 6000) => {
    const t = Date.now() + ms; let s;
    for (;;) {
      s = await state(page);
      if (s.emptyHidden && s.title && (want.id ? s.sel === want.id : s.sel) && (want.chat ? s.chat : !s.chat && s.term)) return { ok: true, s };
      if (Date.now() > t) return { ok: false, s };
      await sleep(100);
    }
  };

  for (const engine of ["webkit", "chromium"]) {
    const browser = await launch(engine); browsers.push(browser);
    for (const orient of ["portrait", "landscape"]) {
      const { defaultBrowserType, ...dev } = pw.devices[orient === "portrait" ? "iPad Pro 11" : "iPad Pro 11 landscape"];
      const ctx = await browser.newContext(dev);
      const page = await ctx.newPage();
      const tag = engine + "/" + orient;
      const errors = [];
      page.on("pageerror", (e) => errors.push(String(e)));
      const shot = (name) => engine === "webkit" ? page.screenshot({ path: join(shots, "ipad-" + engine + "-" + orient + "-" + name + ".png") }) : null;
      const step = async (name, want, act) => {
        let tapErr = null;
        try { await act(); } catch (e) { tapErr = String(e.message || e).split("\n")[0]; }
        const r = await waitState(page, want);
        await shot(name);
        checks.push({ name: tag + " " + name, ok: r.ok && !tapErr, detail: tapErr ? "tap failed: " + tapErr : JSON.stringify(r.s) });
        return r.s;
      };

      await page.goto(URL0);
      await page.fill("#token", "mock-token");
      await page.tap("#login-form button[type=submit]");
      await page.waitForSelector("#sidebar .surf", { timeout: 8000 });
      const ids = await page.evaluate(() => {
        const all = __pocket.state.workspaces.flatMap((w) => (w.surfaces || []).map((s) => ({ id: s.id, claude: s.agent_kind === "claude", dead: !!s.dead })));
        return { claude: all.find((s) => s.claude && !s.dead)?.id, term: all.find((s) => !s.claude && !s.dead)?.id };
      });
      const row = (id) => page.locator('.surf[data-id="' + id + '"]');
      await step("claude-row", { id: ids.claude, chat: true }, () => row(ids.claude).tap({ timeout: 4000 }));
      await step("terminal-row", { id: ids.term }, () => row(ids.term).tap({ timeout: 4000 }));
      await step("claude-row-again", { id: ids.claude, chat: true }, () => row(ids.claude).tap({ timeout: 4000 }));
      const before = (await state(page)).sel;
      await step("new-claude", { chat: true }, async () => {
        await page.locator("#new-claude-btn").tap({ timeout: 4000 });
        await page.locator("#nc-start").tap({ timeout: 4000 });
        await page.waitForFunction((b) => __pocket.state.selected && __pocket.state.selected !== b, before, { timeout: 8000 });
      });
      // workspace "＋" (new terminal tab): on a touch screen it must be reachable without hover
      const before2 = (await state(page)).sel;
      await step("workspace-plus", { chat: false }, async () => {
        await page.locator('.ws-head .act[title="新增終端分頁"]').first().tap({ timeout: 4000 });
        await page.waitForFunction((b) => __pocket.state.selected && __pocket.state.selected !== b, before2, { timeout: 8000 });
      });
      // touch has no hover: actions of the selected row stay reachable; an unknown id must not leave a stale selection
      const touch = await page.evaluate(() => matchMedia("(hover: none)").matches);
      const acts = await page.evaluate(() => { const a = document.querySelector(".surf.sel .acts"); return a ? getComputedStyle(a).opacity + "/" + getComputedStyle(a).pointerEvents : null; });
      if (touch) checks.push({ name: tag + " selected row actions visible without hover", ok: acts === "1/auto", detail: String(acts) });
      const keep = (await state(page)).sel;
      await page.evaluate(() => __pocket.selectSurface("no-such-surface")); await sleep(500);
      const s2 = await state(page);
      checks.push({ name: tag + " unknown id keeps the current tab", ok: s2.sel === keep && s2.emptyHidden, detail: JSON.stringify(s2) });
      checks.push({ name: tag + " no page errors", ok: errors.length === 0, detail: errors.join(" | ") });
      await ctx.close();
    }
    await browser.close();
  }
} finally {
  clearTimeout(hardStop);
  await killAll();
}
let bad = 0;
for (const c of checks) { if (!c.ok) bad++; console.log((c.ok ? "ok   " : "FAIL ") + c.name + (c.ok ? "" : "  " + c.detail)); }
console.log(bad ? bad + " of " + checks.length + " checks failed" : "all " + checks.length + " checks passed");
process.exit(bad ? 1 : 0);
