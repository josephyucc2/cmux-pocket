// Usage page (port of android usage/UsageLogic.kt + UsageSheet.kt). Pure helpers first; no DOM at import time.
export const FRESH_THROTTLE_MS = 60000; // gateway: a second fresh within 60 s is a normal (cached) read

export const usageLevel = (pct) => (pct >= 95 ? 'crit' : pct >= 80 ? 'warn' : 'calm');
/** Floor, so 79.9 never shows as "80%" next to a calm bar. */
export const pctText = (pct) => Math.floor(pct) + '%';
export const barFraction = (pct) => Math.max(0, Math.min(1, pct / 100));

const two = (n) => String(n).padStart(2, '0');
export function parseInstant(iso) {
  if (!iso || typeof iso !== 'string') return null;
  const t = Date.parse(iso);
  return Number.isFinite(t) ? t : null;
}
/** "12/08 23:00" in local time; null when missing or unparsable. */
export function localTime(iso) {
  const t = parseInstant(iso);
  if (t === null) return null;
  const d = new Date(t);
  return two(d.getMonth() + 1) + '/' + two(d.getDate()) + ' ' + two(d.getHours()) + ':' + two(d.getMinutes());
}
/** "2h02m" until resetsAt (ms); null once it has passed. */
export function remainingText(resetsAt, now) {
  if (!(resetsAt > now)) return null;
  const mins = Math.floor((resetsAt - now) / 60000);
  if (mins >= 1440) return Math.floor(mins / 1440) + 'd' + Math.floor((mins % 1440) / 60) + 'h';
  if (mins >= 60) return Math.floor(mins / 60) + 'h' + two(mins % 60) + 'm';
  return mins + 'm';
}
/** "5 分" / "2 小時" / "3 天" since at (epoch seconds); null when missing or non-positive. */
export function agoText(at, now) {
  if (typeof at !== 'number' || !(at > 0)) return null;
  const mins = Math.max(0, Math.floor((now - at * 1000) / 60000));
  if (mins < 60) return mins + ' 分';
  if (mins < 1440) return Math.floor(mins / 60) + ' 小時';
  return Math.floor(mins / 1440) + ' 天';
}
/** Aliases of the other accounts that share this account's email (case-insensitive, blanks ignored). */
export function sameLoginAliases(all, a) {
  const e = (a.email || '').trim().toLowerCase();
  if (!e) return [];
  return all.filter((x) => x !== a && (x.email || '').trim().toLowerCase() === e).map((x) => x.alias);
}
const str = (v) => (typeof v === 'string' ? v : null);
const num = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const win = (o) => (o && typeof o === 'object' && num(o.pct) !== null ? { pct: o.pct, resetsAt: str(o.resets_at) } : null);
export function parseUsage(root) {
  const o = root && typeof root === 'object' ? root : {};
  const accounts = (Array.isArray(o.accounts) ? o.accounts : []).filter((a) => a && typeof a === 'object').map((a) => ({
    alias: str(a.alias) || '', email: str(a.email), source: str(a.source) || '', note: str(a.note), plan: str(a.plan), at: num(a.at),
    fiveHour: win(a.five_hour), sevenDay: win(a.seven_day),
    scoped: (Array.isArray(a.scoped) ? a.scoped : []).map((s) => (str(s && s.name) && win(s) ? { name: s.name, win: win(s) } : null)).filter(Boolean),
  }));
  return { accounts, burnUntil: str(o.burn_until), error: str(o.error) };
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined && text !== null) e.textContent = text;
  return e;
}

/** The panel #usage. rpc(method, params, timeoutMs). Text from the gateway is only ever set as textContent. */
export function createUsage({ rpc, onClose }) {
  const $ = (id) => document.getElementById(id);
  let data = null, error = null, loading = false, loadedAt = Date.now(), lastFresh = 0, timer = 0, queue = Promise.resolve();
  let notice = '';

  // One request at a time: a slow poll cannot land after a newer fresh result.
  const load = (fresh) => (queue = queue.then(async () => {
    loading = true;
    render();
    try {
      data = parseUsage(await rpc('usage.accounts', { fresh }, 40000));
      loadedAt = Date.now();
      error = data.error;
    } catch (e) {
      error = e && e.message === 'not connected' ? '還沒連上 Mac' : e && e.message === 'timeout' ? '查詢逾時，請稍後再試' : (e && e.message) || String(e);
    } finally {
      loading = false;
      render();
    }
  }));

  function refresh() {
    if (loading) return;
    const now = Date.now();
    if (now - lastFresh < FRESH_THROTTLE_MS) {
      const s = Math.ceil((FRESH_THROTTLE_MS - (now - lastFresh)) / 1000);
      notice = '每 60 秒只能強制更新一次，這次顯示的是快取資料（' + s + ' 秒後可再強制更新）';
      load(false);
      return;
    }
    lastFresh = now;
    notice = '';
    load(true);
  }

  function bar(label, w, now) {
    const box = el('div', 'u-bar');
    const head = el('div', 'u-bar-head');
    head.append(el('span', '', label), el('b', '', pctText(w.pct)));
    const track = el('div', 'u-track');
    const fill = el('div', 'u-fill ' + usageLevel(w.pct));
    fill.style.width = (barFraction(w.pct) * 100).toFixed(1) + '%';
    track.append(fill);
    box.append(head, track);
    const t = parseInstant(w.resetsAt);
    if (t !== null) {
      const left = remainingText(t, now);
      box.append(el('div', 'u-reset', left === null ? localTime(w.resetsAt) + ' 已重置' : localTime(w.resetsAt) + ' 重置（還有 ' + left + '）'));
    }
    return box;
  }

  function card(all, a, now) {
    const c = el('div', 'u-card');
    c.dataset.alias = a.alias;
    c.append(el('div', 'u-alias', a.alias === 'main' ? 'main（主帳號）' : a.alias));
    if (a.email && a.email.trim()) c.append(el('div', 'u-sub', a.email));
    if (a.plan && a.plan.trim()) c.append(el('div', 'u-sub', a.plan));
    if (a.source === 'session') { const ago = agoText(a.at, now); if (ago) c.append(el('div', 'u-sub', '資料時間：' + ago + '前')); }
    const same = sameLoginAliases(all, a);
    if (same.length) c.append(el('div', 'u-warn', '和 ' + same.join('、') + ' 是同一個登入'));
    if (a.source === 'stale') c.append(el('div', 'u-bad', '這是舊資料（剛才沒查到最新的）'));
    if (a.source === 'none') c.append(el('div', 'u-bad', '查不到這個帳號的額度'));
    if (a.note && a.note.trim()) c.append(el('div', 'u-note', a.note));
    if (a.fiveHour) c.append(bar('5 小時', a.fiveHour, now));
    if (a.sevenDay) c.append(bar('每週', a.sevenDay, now));
    for (const s of a.scoped) c.append(bar(s.name, s.win, now));
    return c;
  }

  function render() {
    const body = $('usage-body');
    if (!body) return;
    $('usage-refresh').disabled = loading;
    $('usage-refresh').textContent = loading ? '更新中…' : '↻ 重新整理';
    const out = [];
    if (notice) out.push(el('div', 'u-notice', notice));
    if (data) {
      const burn = localTime(data.burnUntil);
      if (burn) out.push(el('div', 'u-warn', '衝刺模式到 ' + burn));
      if (!data.accounts.length) out.push(el('div', 'muted', '沒有帳號資料'));
      const grid = el('div', 'u-grid');
      for (const a of data.accounts) grid.append(card(data.accounts, a, loadedAt));
      out.push(grid);
      out.push(el('div', 'u-sub', '更新時間 ' + localTime(new Date(loadedAt).toISOString())));
    } else if (loading) out.push(el('div', 'muted', '讀取中…'));
    if (error) out.push(el('div', 'u-bad', error));
    body.replaceChildren(...out);
  }

  $('usage-refresh').onclick = refresh;
  $('usage-close').onclick = () => onClose();
  return {
    show() {
      $('usage').classList.remove('hidden');
      notice = '';
      load(false);
      clearInterval(timer);
      timer = setInterval(() => { if (!document.hidden) load(false); }, 60000);
    },
    hide() { $('usage').classList.add('hidden'); clearInterval(timer); timer = 0; },
    get open() { return !$('usage').classList.contains('hidden'); },
  };
}
