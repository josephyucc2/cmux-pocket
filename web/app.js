import { TerminalView } from './term.js';
import { attachInput } from './input.js';
import { createChat } from './chat.js';
import { defaultChatMode } from './chatlogic.js';

const TOKEN_KEY = 'cmuxPocket.token';
const LAST_KEY = 'cmuxPocket.lastSurface';
const VIEW_KEY = 'cmuxPocket.viewModes'; // surface id -> 'chat' | 'terminal', only what the user picked
const $ = (id) => document.getElementById(id);
const uuid = () => crypto.randomUUID();

const clientId = sessionStorage.getItem('cmuxPocket.clientId') || 'web-' + uuid();
sessionStorage.setItem('cmuxPocket.clientId', clientId);

const view = new TerminalView($('term'));
const state = { status: 'idle', selected: null, workspaces: [], view: 'terminal' };
window.__pocket = { get view() { return view; }, get state() { return state; }, get chat() { return chat; } };

let ws = null, authed = false, stopped = true; // stopped: no auto-reconnect (login screen / auth error)
let attempt = 0, retryTimer = 0, pingTimer = 0;
let seq = 0;
const pending = new Map();
let replayInFlight = null; // surface id

// ---------- RPC ----------
function rpc(method, params = {}, timeoutMs = 10000) {
  return new Promise((resolve, reject) => {
    if (!ws || ws.readyState !== WebSocket.OPEN) return reject(new Error('not connected'));
    const id = String(++seq);
    const timer = setTimeout(() => { pending.delete(id); reject(new Error('timeout')); }, timeoutMs);
    pending.set(id, { resolve, reject, timer });
    ws.send(JSON.stringify({ id, method, params }));
  });
}
function failPending() {
  for (const p of pending.values()) { clearTimeout(p.timer); p.reject(new Error('disconnected')); }
  pending.clear();
}

// ---------- screens / status ----------
function showLogin(msg) {
  $('main').classList.add('hidden');
  $('login').classList.remove('hidden');
  $('login-error').textContent = msg || '';
  $('login-error').classList.toggle('hidden', !msg);
  $('token').value = '';
  $('token').focus();
}
function showMain() {
  $('login').classList.add('hidden');
  $('main').classList.remove('hidden');
  view.fit();
}
function setStatus(s) {
  state.status = s;
  const map = {
    connecting: ['warn', '連線中…'],
    connected: ['ok', '已連線'],
    reconnecting: ['warn', '重新連線中（第 ' + attempt + ' 次）…'],
    disconnected: ['bad', '已中斷'],
  };
  const [cls, text] = map[s] || ['', ''];
  $('conn-dot').className = 'dot ' + cls;
  $('conn-text').textContent = text;
}
function toast(text) {
  const t = $('toast');
  t.textContent = text;
  t.classList.remove('hidden');
  clearTimeout(toast.t);
  toast.t = setTimeout(() => t.classList.add('hidden'), 3000);
}
function updatePill() {
  const n = view.scrollOffset;
  $('pill').classList.toggle('hidden', !(n > 0));
  if (n > 0) $('pill').textContent = '↑ 已往上捲 ' + n + ' 行 · 點此回到最新';
}

// ---------- connection ----------
function connect() {
  const token = localStorage.getItem(TOKEN_KEY);
  if (!token) return showLogin();
  stopped = false;
  clearTimeout(retryTimer);
  setStatus(attempt === 0 ? 'connecting' : 'reconnecting');
  const sock = new WebSocket((location.protocol === 'https:' ? 'wss' : 'ws') + '://' + location.host + '/');
  ws = sock;
  authed = false;
  sock.onopen = () => sock.send(JSON.stringify({ type: 'auth', token, client_id: clientId }));
  sock.onmessage = (ev) => { if (sock === ws && typeof ev.data === 'string') onMessage(ev.data); };
  sock.onclose = () => {
    if (sock !== ws) return;
    authed = false;
    replayInFlight = null;
    failPending();
    chat.disconnected();
    if (stopped) return;
    attempt++;
    setStatus('reconnecting');
    retryTimer = setTimeout(connect, Math.min(1000 * 2 ** (attempt - 1), 15000));
  };
  sock.onerror = () => {}; // onclose follows
}

function onMessage(raw) {
  let m;
  try { m = JSON.parse(raw); } catch { return; }
  if (m.type === 'auth_ok') return bootstrap();
  if (m.type === 'auth_error') {
    stopped = true;
    localStorage.removeItem(TOKEN_KEY);
    showLogin('密鑰錯誤，請重新輸入');
    setStatus('disconnected');
    return;
  }
  if (m.id !== undefined && pending.has(String(m.id))) {
    const p = pending.get(String(m.id));
    pending.delete(String(m.id));
    clearTimeout(p.timer);
    if (m.error) p.reject(Object.assign(new Error(m.error.message || 'rpc error'), { code: m.error.code }));
    else p.resolve(m.result);
    return;
  }
  if (m.event === 'terminal.render_grid') return onFrame(m.data);
  if (m.event === 'chat.update') return chat.onUpdate(m.data);
  if (m.event === 'workspace.tree') {
    if (m.data && Array.isArray(m.data.workspaces)) setWorkspaces(m.data.workspaces);
  } else if (m.event === 'mobile.sync.delta') {
    refreshWorkspaces().catch(() => {});
  }
}

async function bootstrap() {
  const sock = ws;
  try {
    await rpc('mobile.events.subscribe', { topics: ['terminal.render_grid', 'workspace.tree', 'mobile.sync.delta'], stream_id: uuid() });
    await refreshWorkspaces();
    if (sock !== ws) return;
    authed = true;
    attempt = 0;
    setStatus('connected');
    showMain();
    if (!state.selected) {
      const last = localStorage.getItem(LAST_KEY);
      if (last && findSurface(last)) state.selected = last;
    }
    sendVisibility();
    if (state.selected) await selectSurface(state.selected);
    else renderAll();
  } catch {
    if (sock === ws) sock.close();
  }
  clearInterval(pingTimer);
  pingTimer = setInterval(() => {
    if (!authed) return;
    const sock2 = ws;
    rpc('diagnostics.stats').catch(() => { if (sock2 === ws) sock2.close(); });
  }, 20000);
}

function sendVisibility() {
  // view 'chat' pauses terminal frames for this connection and lets the gateway poll the transcript.
  rpc('mobile.client.visibility', { visible: !document.hidden, view: state.selected && state.view === 'chat' ? 'chat' : 'terminal', surface_id: state.selected }).catch(() => {});
}
document.addEventListener('visibilitychange', () => { if (authed) sendVisibility(); });

// ---------- workspaces / sidebar ----------
async function refreshWorkspaces() {
  const r = await rpc('mobile.workspace.list');
  setWorkspaces((r && r.workspaces) || []);
}
function setWorkspaces(list) {
  state.workspaces = list;
  if (state.selected && !findSurface(state.selected)) {
    state.selected = null;
    view.reset();
    applyView();
  }
  renderAll();
  chat.refresh();
}
function findSurface(id) {
  for (const w of state.workspaces) for (const s of w.surfaces || []) if (s.id === id) return s;
  return null;
}
function surfLabel(s) {
  const t = s.title && s.title.trim() ? s.title : (s.type === 'terminal' ? 'Terminal' : s.type);
  return '#' + (s.tab_index + 1) + ' ' + t;
}
function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}
function renderAll() {
  const side = $('sidebar');
  side.replaceChildren();
  const list = [...state.workspaces].sort((a, b) => (a.order ?? 0) - (b.order ?? 0));
  for (const w of list) {
    const head = el('div', 'ws-head');
    if (w.active_on_host) head.append(el('span', 'mark', '●'));
    head.append(el('span', '', w.name || w.key || ''));
    side.append(head);
    for (const s of w.surfaces || []) {
      const row = el('div', 'surf' + (s.id === state.selected ? ' sel' : '') + (s.dead ? ' dead' : ''));
      row.append(el('span', 'name', surfLabel(s)));
      const waiting = s.agent_state === 'needs_input' || s.attention;
      if (waiting || s.agent_state === 'working') {
        const b = el('span', 'badge');
        b.append(el('span', 'dot ' + (waiting ? 'bad' : 'warn')), document.createTextNode(waiting ? '需要回應' : '執行中'));
        row.append(b);
      }
      row.onclick = () => selectSurface(s.id).catch(() => {});
      side.append(row);
    }
  }
  const sel = state.selected && findSurface(state.selected);
  $('surface-title').textContent = sel ? surfLabel(sel) : '';
  $('empty').classList.toggle('hidden', !!sel);
  $('view-switch').classList.toggle('hidden', !sel);
  $('view-chat').classList.toggle('on', state.view === 'chat');
  $('view-term').classList.toggle('on', state.view !== 'chat');
  updatePill();
}

// ---------- surface / frames ----------
// A new Claude tab opens in chat for this page session only: not a pick, so it is not stored (Android chatModes).
const forcedViews = new Map();
function viewModes() { try { return JSON.parse(localStorage.getItem(VIEW_KEY) || '{}') || {}; } catch { return {}; } }
// Claude surfaces open in chat (like Android after 0c7ad42) unless the user picked otherwise.
function viewOf(id) {
  const picked = viewModes()[id];
  if (picked === 'chat' || picked === 'terminal') return picked;
  if (forcedViews.has(id)) return forcedViews.get(id);
  const s = findSurface(id);
  return s && defaultChatMode(s) ? 'chat' : 'terminal';
}
function setView(v) {
  if (!state.selected || v === state.view) return;
  const m = viewModes();
  m[state.selected] = v;
  localStorage.setItem(VIEW_KEY, JSON.stringify(m));
  state.view = v;
  applyView();
  renderAll();
  sendVisibility();
  if (v === 'terminal' && authed) replay(state.selected).catch(() => {});
}
function applyView() {
  if (state.selected && state.view === 'chat') {
    if (authed) chat.show(state.selected);
  } else {
    if (chat.current) chat.hide(authed);
    if (state.selected) $('kbd').focus();
  }
}
$('view-chat').onclick = () => setView('chat');
$('view-term').onclick = () => setView('terminal');

async function selectSurface(id, forceView) {
  if (forceView) {
    await refreshWorkspaces().catch(() => {});
    forcedViews.set(id, forceView);
  }
  state.selected = id;
  state.view = viewOf(id);
  localStorage.setItem(LAST_KEY, id);
  view.reset();
  renderAll();
  applyView();
  sendVisibility();
  await rpc('mobile.surface.focus', { surface_id: id, client_id: clientId });
  // In chat view the grid is not shown; setView('terminal') replays it on the switch.
  if (state.view !== 'chat') await replay(id);
}
async function replay(id) {
  if (replayInFlight === id) return; // single flight
  replayInFlight = id;
  try {
    const frame = await rpc('mobile.terminal.replay', { surface_id: id, client_id: clientId, max_scrollback_rows: 500, anchor: 'screen' });
    if (frame && state.selected === id) onFrame(frame);
  } finally {
    if (replayInFlight === id) replayInFlight = null;
  }
}
function onFrame(f) {
  if (!f || f.surface_id !== state.selected || state.view === 'chat') return; // chat view: replayed on the switch to 終端
  if (view.applyFrame(f) === 'need_replay') replay(f.surface_id).catch(() => {});
  updatePill();
}

// ---------- input ----------
attachInput($('kbd'), {
  send(text, kind) {
    if (!authed || !state.selected) return;
    view.scrollToBottom();
    updatePill();
    rpc('mobile.terminal.input', { surface_id: state.selected, text, input_kind: kind, client_id: clientId }).catch(() => {});
  },
});
$('term').addEventListener('mousedown', () => setTimeout(() => $('kbd').focus(), 0));
$('pill').onclick = () => { view.scrollToBottom(); updatePill(); $('kbd').focus(); };

// wheel: local scrollback first, otherwise coalesced host scroll like Android's scrollTerminal
let wheelAcc = 0, hostAcc = 0, hostBusy = false, hostPos = { col: 0, row: 0 };
$('term').addEventListener('wheel', (ev) => {
  ev.preventDefault();
  if (!state.selected) return;
  let lines = ev.deltaMode === 1 ? -ev.deltaY : ev.deltaMode === 2 ? -ev.deltaY * view.engine.rows : -ev.deltaY / 40;
  wheelAcc += lines;
  const n = Math.trunc(wheelAcc);
  if (!n) return;
  wheelAcc -= n;
  if (view.scrollLines(n)) return updatePill();
  hostPos = view.cellAt(ev.clientX, ev.clientY);
  hostAcc += n;
  flushHostScroll();
}, { passive: false });
async function flushHostScroll() {
  if (hostBusy || !hostAcc || !authed || !state.selected) return;
  hostBusy = true;
  const delta = hostAcc;
  hostAcc = 0;
  try {
    await rpc('mobile.terminal.scroll', { surface_id: state.selected, delta_lines: delta, col: hostPos.col, row: hostPos.row, client_id: clientId });
  } catch {}
  hostBusy = false;
  flushHostScroll();
}

$('term').addEventListener('contextmenu', async (ev) => {
  ev.preventDefault();
  if (!authed || !state.selected) return;
  try {
    const text = (await navigator.clipboard.readText()).replace(/\r\n/g, '\n');
    if (text) {
      view.scrollToBottom();
      updatePill();
      rpc('mobile.terminal.input', { surface_id: state.selected, text, input_kind: 'text', client_id: clientId }).catch(() => {});
    }
  } catch {
    toast('無法讀取剪貼簿，請改用 Ctrl+Shift+V');
  }
});

window.addEventListener('resize', () => view.fit());

const chat = createChat({
  rpc, clientId, findSurface, toast,
  selectSurface,
  getWorkspaces: () => state.workspaces,
  getSelected: () => state.selected,
});

// ---------- login / logout ----------
$('login-form').addEventListener('submit', (ev) => {
  ev.preventDefault();
  const t = $('token').value.trim();
  if (!t) return;
  localStorage.setItem(TOKEN_KEY, t);
  $('token').value = '';
  attempt = 0;
  connect();
});
$('logout').onclick = () => {
  if (!confirm('確定要登出並清除這個瀏覽器上的密鑰嗎？')) return;
  stopped = true;
  localStorage.removeItem(TOKEN_KEY);
  localStorage.removeItem(LAST_KEY);
  clearTimeout(retryTimer);
  clearInterval(pingTimer);
  state.selected = null;
  state.workspaces = [];
  view.reset();
  chat.reset();
  const old = ws;
  ws = null;
  authed = false;
  failPending();
  if (old) old.close();
  setStatus('disconnected');
  showLogin();
};

if (localStorage.getItem(TOKEN_KEY)) connect(); else showLogin();
