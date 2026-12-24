// Artifacts: the claude.ai pages Claude published, as listed and pinned by the gateway (artifacts.list / artifacts.pin).
// Pure helpers first; no DOM at import time. Titles are untrusted: textContent only.
import { agoText } from './usage.js';

const URL_RULE = /^https:\/\/claude[.]ai\/artifact\/[A-Za-z0-9]{10,40}$/;
export const isArtifactUrl = (u) => typeof u === 'string' && URL_RULE.test(u);

/** null when the reply has no list; entries with a bad url are dropped. */
export function parseArtifacts(root) {
  if (!root || !Array.isArray(root.artifacts)) return null;
  return {
    items: root.artifacts.filter((a) => a && isArtifactUrl(a.url)).map((a) => ({
      url: a.url, title: typeof a.title === 'string' && a.title ? a.title : a.url,
      updatedAt: typeof a.updated_at === 'string' ? a.updated_at : null, worker: a.source === 'worker',
    })),
    pins: (Array.isArray(root.pins) ? root.pins : []).filter(isArtifactUrl),
    scanning: root.scanning === true,
  };
}
export function filterArtifacts(items, query) {
  const q = query.trim().toLowerCase();
  return q ? items.filter((a) => a.title.toLowerCase().includes(q)) : items;
}
/** Pinned entries in pin order. */
export const pinnedArtifacts = (data) => (data ? data.pins.map((url) => data.items.find((a) => a.url === url) || { url, title: url }) : []);
export function relativeTime(iso, now) {
  const t = Date.parse(iso || '');
  if (!Number.isFinite(t)) return '';
  return now - t < 60000 ? '剛剛' : agoText(t / 1000, now) + '前';
}
export function pinErrorText(e) {
  const msg = (e && e.message) || String(e);
  if (msg === 'too many pins') return '釘選太多了（上限 100 個），請先取消幾個';
  if (msg === 'invalid artifact url') return '這不是有效的 Artifact 網址';
  return '釘選失敗：' + msg;
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}
function link(cls, url) {
  const a = el('a', cls);
  a.href = url;
  a.target = '_blank';
  a.rel = 'noopener noreferrer';
  return a;
}

/** Panel #artifacts, the pinned rows in the sidebar, and every button.artifact-pin on the page. deps: rpc, toast. */
export function createArtifacts({ rpc, toast }) {
  const $ = (id) => document.getElementById(id);
  let data = null, failure = '', seq = 0, timer = 0;
  const open = () => !$('artifacts').classList.contains('hidden');

  // Chat rows are cached, so pin state is painted onto existing buttons rather than rendered into them.
  function paint(root) {
    for (const b of root.querySelectorAll('button.artifact-pin')) {
      const on = !!data && data.pins.includes(b.dataset.artifact);
      b.classList.toggle('hidden', !data); // old gateway: nothing to pin with
      b.setAttribute('aria-pressed', String(on));
      b.title = on ? '取消釘選' : '釘選到側欄';
      b.setAttribute('aria-label', b.title);
    }
  }

  function renderSide() {
    $('artifact-pins').replaceChildren(...pinnedArtifacts(data).map((a) => {
      const row = link('side-item a-quick', a.url);
      row.title = a.title;
      row.append(el('span', 'a-title', a.title));
      return row;
    }));
  }

  function card(a, now) {
    const row = el('div', 'a-row');
    const main = link('a-link', a.url);
    const meta = el('span', 'a-meta');
    meta.append(el('span', '', relativeTime(a.updatedAt, now)));
    if (a.worker) meta.append(el('span', 'ntag', 'worker 帳號'));
    main.append(el('span', 'a-title', a.title), meta);
    const pin = el('button', 'artifact-pin');
    pin.type = 'button';
    pin.dataset.artifact = a.url;
    row.append(main, pin);
    return row;
  }

  function renderList() {
    if (!open()) return;
    const body = $('artifacts-body');
    const focused = body.contains(document.activeElement) ? document.activeElement.dataset.artifact : null;
    const out = [];
    if (failure) out.push(el('div', 'u-bad', failure));
    if (data) {
      if (data.scanning) out.push(el('div', 'muted a-scanning', '掃描中…'));
      const query = $('artifacts-q').value;
      const items = filterArtifacts(data.items, query);
      const now = Date.now();
      out.push(...items.map((a) => card(a, now)));
      if (!items.length && !data.scanning) out.push(el('div', 'muted', query.trim() ? '沒有符合的 Artifact' : '還沒有 Artifact'));
    } else if (!failure) out.push(el('div', 'muted', '讀取中…'));
    body.replaceChildren(...out);
    paint(body);
    if (focused) body.querySelector('button[data-artifact="' + focused + '"]')?.focus();
  }

  function render() {
    renderSide();
    renderList();
    paint(document);
  }

  async function load() {
    clearTimeout(timer);
    const n = ++seq; // an older reply must not undo a newer one (pin while a poll is in flight)
    try {
      const next = parseArtifacts(await rpc('artifacts.list'));
      if (n !== seq) return;
      if (next) data = next;
      failure = next ? '' : '讀取失敗';
    } catch (e) {
      if (n !== seq) return;
      const old = e && e.code === -32601;
      if (old) data = null;
      failure = old ? '這個閘道版本還不支援 Artifact，請更新閘道' : '讀取失敗';
    }
    render();
    clearTimeout(timer);
    if (data && data.scanning && open()) timer = setTimeout(load, 2000);
  }

  async function toggle(url, title) {
    if (!data || !isArtifactUrl(url)) return;
    try {
      await rpc('artifacts.pin', { url, pinned: !data.pins.includes(url), ...(title ? { title } : {}) });
    } catch (e) { toast(pinErrorText(e)); }
    await load();
  }
  document.addEventListener('click', (ev) => {
    const b = ev.target.closest('button.artifact-pin');
    if (b) toggle(b.dataset.artifact, b.dataset.title);
  });

  function hide() { $('artifacts').classList.add('hidden'); clearTimeout(timer); }
  $('artifacts-close').onclick = hide;
  $('artifacts-q').oninput = renderList;

  return {
    load, hide, paint,
    show() { $('artifacts').classList.remove('hidden'); renderList(); load(); },
    reset() { seq++; data = null; failure = ''; $('artifacts-q').value = ''; hide(); render(); },
  };
}
