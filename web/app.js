import { TerminalView } from './term.js';
import { attachInput } from './input.js';
import { createMacClipboard } from './macclip.js';
import { uploadFile, UPLOAD_LIMIT, transferFiles, shellQuote, uploadError } from './files.js';
import { createChat } from './chat.js';
import { createPreview } from './preview.js';
import { defaultChatMode } from './chatlogic.js';
import { icon } from './icons.js';
import { initDialog, confirmDialog, promptDialog } from './dialog.js';
import { createUsage } from './usage.js';
import { createNeedsMe, NOTIF_KINDS } from './needsme.js';
import { createArtifacts } from './artifacts.js';
import { loadSettings, saveSettings, zoomStep } from './settings.js';

const TOKEN_KEY = 'cmuxPocket.token';
const LAST_KEY = 'cmuxPocket.lastSurface';
const VIEW_KEY = 'cmuxPocket.viewModes'; // surface id -> 'chat' | 'terminal', only what the user picked
const $ = (id) => document.getElementById(id);
const uuid = () => crypto.randomUUID();

const clientId = sessionStorage.getItem('cmuxPocket.clientId') || 'web-' + uuid();
sessionStorage.setItem('cmuxPocket.clientId', clientId);

const view = new TerminalView($('term'));
let settings = loadSettings();
view.setZoom(settings.zoom);
const state = { status: 'idle', selected: null, workspaces: [], view: 'terminal', compression: null, binaryFrames: 0 };
window.__pocket = {
  get view() { return view; }, get state() { return state; }, get chat() { return chat; },
  get needs() { return needs; }, get settings() { return settings; }, get preview() { return preview; },
  selectSurface: (id) => selectSurface(id),
};
// Compression Streams 'deflate' is zlib, what the gateway sends (session.rs encode).
const canInflate = (() => { try { new DecompressionStream('deflate'); return true; } catch { return false; } })();
const inflate = (buf) => new Response(new Blob([buf]).stream().pipeThrough(new DecompressionStream('deflate'))).text();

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
  sock.binaryType = 'arraybuffer';
  sock.onopen = () => sock.send(JSON.stringify({ type: 'auth', token, client_id: clientId, ...(canInflate ? { compression: 'deflate' } : {}) }));
  // One chain keeps the order of text and (async-inflated) binary frames.
  let inbox = Promise.resolve();
  sock.onmessage = (ev) => {
    const d = ev.data;
    inbox = inbox.then(async () => {
      let text = d;
      if (typeof d !== 'string') { state.binaryFrames++; text = await inflate(d); }
      if (sock === ws) onMessage(text);
    }).catch(() => {});
  };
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
  if (m.type === 'auth_ok') { state.compression = m.compression || null; return bootstrap(); }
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
  if (m.event === 'agent.session.completed') return needs.onCompletion(m.data);
  if (m.event === 'needsMe.changed') return needs.onChanged(m.data);
  if (m.event === 'needsMe.alert') return needs.onAlert(m.data);
  if (m.event === 'workspace.tree') {
    if (m.data && Array.isArray(m.data.workspaces)) setWorkspaces(m.data.workspaces);
    // A mutation echo (ours: already refreshed after the reply) or someone else's create/rename/close.
    else if (m.data && m.data.action && !ownMutations.has(m.data.mutation_id)) refreshWorkspaces().catch(() => {});
  } else if (m.event === 'mobile.sync.delta') {
    refreshWorkspaces().catch(() => {});
  }
}

async function bootstrap() {
  const sock = ws;
  try {
    await rpc('mobile.events.subscribe', { topics: ['terminal.render_grid', 'workspace.tree', 'mobile.sync.delta', 'agent.session.completed', 'needsMe.changed', 'needsMe.alert'], stream_id: uuid() });
    await refreshWorkspaces();
    needs.load();
    artifacts.load();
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
    head.append(el('span', 'ws-name', w.name || w.key || ''));
    head.append(icon('chevron'));
    head.append(actions([['＋', '新增終端分頁', () => newTab(w)], ['✎', '重新命名工作區', () => renameWorkspace(w)], ['✕', '關閉工作區', () => closeWorkspace(w)]]));
    side.append(head);
    for (const s of w.surfaces || []) {
      const row = el('div', 'surf' + (s.id === state.selected ? ' sel' : '') + (s.dead ? ' dead' : ''));
      row.dataset.id = s.id;
      row.append(icon(s.agent_kind === 'claude' ? 'code' : 'terminal'), el('span', 'name', surfLabel(s)));
      const waiting = s.agent_state === 'needs_input' || s.attention;
      if (waiting || s.agent_state === 'working') {
        const b = el('span', 'badge');
        b.title = waiting ? '需要回應' : '執行中';
        b.append(el('span', 'dot ' + (waiting ? 'bad' : 'warn')), el('span', 'badge-text', b.title));
        row.append(b);
      }
      const nm = needs.categoryOf(s.surface_uuid);
      if (nm) row.append(el('span', 'ntag ' + nm[0], nm[1]));
      row.append(actions([['✎', '重新命名分頁', () => renameTab(s, w)], ['✕', '關閉分頁', () => closeTab(s, w)]]));
      row.onclick = () => selectSurface(s.id).catch(() => {});
      side.append(row);
    }
  }
  const nb = needs.badge();
  $('needs-badge').textContent = nb || '';
  $('needs-badge').classList.toggle('hidden', !nb);
  const sel = state.selected && findSurface(state.selected);
  $('surface-title').textContent = sel ? surfLabel(sel) : '';
  $('empty').classList.toggle('hidden', !!sel);
  $('view-switch').classList.toggle('hidden', !sel);
  $('view-chat').classList.toggle('on', state.view === 'chat');
  $('view-term').classList.toggle('on', state.view !== 'chat');
  $('zoom-fit').classList.toggle('hidden', !sel || state.view === 'chat');
  $('zoom-fit').classList.toggle('on', !!(settings.zoom && settings.zoom.fit));
  $('zoom-fit').textContent = (settings.zoom && settings.zoom.fit ? '✓ 符合視窗' : '符合視窗') + ' · ' + view.fontSize + 'px';
  updatePill();
}
function actions(list) {
  const box = el('span', 'acts');
  for (const [icon, label, fn] of list) {
    const b = el('button', 'act', icon);
    b.type = 'button';
    b.title = label;
    b.setAttribute('aria-label', label);
    b.onclick = (ev) => { ev.stopPropagation(); fn(); };
    box.append(b);
  }
  return box;
}

// ---------- workspace / tab management (mobile.workspace.* / mobile.surface.*, like CmuxWebSocketClient.kt) ----------
const ownMutations = new Set();
const busy = new Set(); // one mutation per target at a time (no double submit)
function mutationError(what, e) {
  const msg = e && e.message;
  if (msg === 'not connected') return '還沒連上 Mac，' + what + '沒有送出';
  if (msg === 'timeout') return 'Mac 沒有及時回應，請稍後確認' + what + '有沒有完成';
  if (msg === 'disconnected') return '連線中斷了，請確認' + what + '有沒有完成';
  return what + '失敗：' + (msg || e);
}
async function mutate(key, what, method, params, timeoutMs = 10000) {
  if (busy.has(key)) return null;
  busy.add(key);
  const mutation_id = uuid();
  ownMutations.add(mutation_id);
  if (ownMutations.size > 50) ownMutations.delete(ownMutations.values().next().value);
  try {
    const r = await rpc(method, { ...params, mutation_id }, timeoutMs);
    if (r && r.status === 'error') throw new Error('Mac 上找不到它（可能已經關閉）');
    await refreshWorkspaces().catch(() => {});
    return r || {};
  } catch (e) {
    toast(mutationError(what, e));
    refreshWorkspaces().catch(() => {});
    return null;
  } finally {
    busy.delete(key);
  }
}
const wsKey = (w) => w.key || w.id;
async function newWorkspace() {
  const name = await promptDialog({ title: '新增工作區', body: '名稱可以留空，Mac 會自動命名。', ok: '建立' });
  if (name === null) return;
  const r = await mutate('ws:new', '建立工作區', 'mobile.workspace.create', { ...(name ? { name } : {}), initial_surface: { type: 'terminal' } });
  const first = r && r.workspace && state.workspaces.find((w) => w.id === r.workspace.id)?.surfaces?.[0];
  if (first) selectSurface(first.id).catch(() => {});
  else if (r) toast('已建立工作區「' + ((r.workspace && r.workspace.name) || name) + '」');
}
async function renameWorkspace(w) {
  const name = await promptDialog({ title: '重新命名工作區', value: w.name || '', ok: '儲存' });
  if (name === null || name === (w.name || '')) return;
  if (!name) return toast('名稱不能是空的');
  await mutate('ws:' + w.id, '重新命名工作區', 'mobile.workspace.rename', { workspace_key: wsKey(w), workspace_id: wsKey(w), name, title: name });
}
async function closeWorkspace(w) {
  const n = (w.surfaces || []).length;
  const ok = await confirmDialog({
    title: '關閉工作區？', danger: true, ok: '關閉工作區',
    body: '工作區「' + (w.name || wsKey(w)) + '」裡的 ' + n + ' 個分頁會全部關閉，裡面正在執行的程式都會被結束，無法復原。',
  });
  if (ok) await mutate('ws:' + w.id, '關閉工作區', 'mobile.workspace.close', { workspace_key: wsKey(w), workspace_id: wsKey(w) });
}
async function newTab(w) {
  // The gateway refreshes the cmux tree before it replies (up to ~9 s); a short timeout would invite a second tab.
  const r = await mutate('tab:new:' + w.id, '新增分頁', 'mobile.surface.create', { workspace_key: wsKey(w), workspace_id: wsKey(w), type: 'terminal' }, 15000);
  if (r && r.surface && r.surface.id) selectSurface(r.surface.id).catch(() => {});
}
async function renameTab(s, w) {
  const name = await promptDialog({ title: '重新命名分頁', value: s.title || '', ok: '儲存' });
  if (name === null || name === (s.title || '')) return;
  if (!name) return toast('名稱不能是空的');
  await mutate('tab:' + s.id, '重新命名分頁', 'mobile.surface.rename', { surface_id: s.id, title: name, workspace_key: wsKey(w) });
}
async function closeTab(s, w) {
  const running = s.agent_state === 'working' ? '還在執行中，' : '';
  const ok = await confirmDialog({
    title: '關閉分頁？', danger: true, ok: '關閉分頁',
    body: '「' + surfLabel(s) + '」' + running + '裡面正在執行的程式會被結束，無法復原。',
  });
  if (ok) await mutate('tab:' + s.id, '關閉分頁', 'mobile.surface.close', { surface_id: s.id, workspace_key: wsKey(w) });
}
$('new-ws-btn').onclick = () => newWorkspace();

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
  return s && defaultChatMode(s) && settings.claudeView === 'chat' ? 'chat' : 'terminal';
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
  // A just-created tab may not be in state.workspaces yet: renderAll would not find it and #empty would stay.
  if (forceView || !findSurface(id)) await refreshWorkspaces().catch(() => {});
  if (!findSurface(id)) return; // vanished (closed on the Mac): keep the current view instead of a stale selection
  if (forceView) forcedViews.set(id, forceView);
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
  placeKbd();
}
// The IME candidate window opens at the textarea: keep it on the terminal cursor.
function placeKbd() {
  if (state.view === 'chat' || !state.selected) return;
  const c = view.cursorRect(), w = $('termwrap').getBoundingClientRect(), k = $('kbd').style;
  k.left = Math.round(c.left - w.left) + 'px';
  k.top = Math.round(c.top - w.top) + 'px';
  k.height = Math.round(c.height) + 'px';
  k.fontSize = view.fontSize + 'px';
}
$('kbd').addEventListener('compositionstart', placeKbd);

// ---------- input ----------
attachInput($('kbd'), {
  send(text, kind) {
    if (!authed || !state.selected) return;
    view.scrollToBottom();
    updatePill();
    rpc('mobile.terminal.input', { surface_id: state.selected, text, input_kind: kind, client_id: clientId }).catch(() => {});
  },
  onFiles: (files) => uploadToTerminal(files),
});

// ---------- upload files into the terminal (paste / drop): type the paths, no Enter ----------
let termBusy = false;
async function uploadToTerminal(files) {
  const sid = state.selected;
  if (!authed || !sid || state.view === 'chat') return;
  if (termBusy) return toast('還在上傳，請稍候');
  termBusy = true;
  const bar = $('term-upload'), paths = [];
  try {
    for (const [i, f] of files.entries()) {
      const tag = '（' + (i + 1) + '/' + files.length + '）';
      bar.textContent = '上傳中 ' + f.name + ' 0%' + tag;
      bar.classList.remove('hidden');
      try {
        if (f.size > UPLOAD_LIMIT) throw new Error('超過 200 MB');
        paths.push(await uploadFile(rpc, sid, f, { progress: (d, n) => { bar.textContent = '上傳中 ' + f.name + ' ' + Math.round(n ? (d / n) * 100 : 100) + '%' + tag; } }));
      } catch (e) { toast('上傳失敗：' + f.name + '（' + uploadError(e) + '）'); }
    }
    if (paths.length) rpc('mobile.terminal.input', { surface_id: sid, text: paths.map(shellQuote).join(' ') + ' ', input_kind: 'text', client_id: clientId }).catch(() => {});
  } finally {
    termBusy = false;
    bar.classList.add('hidden');
    if (state.selected && !document.querySelector('dialog[open]')) $('kbd').focus();
  }
}
// Drop on the terminal (the chat view handles its own drops; #chat sits inside #termwrap).
{
  const tw = $('termwrap'), ov = $('term-drop');
  const ok = (ev) => authed && state.selected && state.view !== 'chat' && !ev.target.closest('#chat') && [...(ev.dataTransfer?.types || [])].includes('Files');
  let depth = 0;
  tw.addEventListener('dragenter', (ev) => { if (ok(ev)) { depth++; ov.classList.remove('hidden'); } });
  tw.addEventListener('dragover', (ev) => { if (ok(ev)) ev.preventDefault(); });
  tw.addEventListener('dragleave', (ev) => { if (ok(ev) && --depth <= 0) { depth = 0; ov.classList.add('hidden'); } });
  tw.addEventListener('drop', (ev) => {
    depth = 0; ov.classList.add('hidden');
    if (!ok(ev)) return;
    ev.preventDefault();
    const files = transferFiles(ev.dataTransfer);
    if (files.length) uploadToTerminal(files);
  });
}
createMacClipboard({
  rpc, toast,
  // file.upload needs a surface id but not a Claude session: fall back to any surface
  getSid: () => state.selected || ((state.workspaces.flatMap((w) => w.surfaces || [])[0] || {}).id || null),
});
$('term').addEventListener('mousedown', () => setTimeout(() => { if (!preview.isOpen()) $('kbd').focus(); }, 0));
// Ctrl+click on a path in the grid opens the preview; file.read needs a Claude session on the tab.
view.onPathClick = ({ path, line }) => {
  const sid = state.selected, s = sid && findSurface(sid);
  if (!s || s.agent_kind !== 'claude') return toast('這個分頁不能預覽檔案');
  preview.open({ path, line, sid });
};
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

// Copy: Ctrl+Shift+C or right-click with a selection (Ctrl+C stays interrupt).
async function copySelection() {
  const text = view.selectionText();
  if (!text) return false;
  try {
    await navigator.clipboard.writeText(text);
    toast('已複製 ' + text.length + ' 個字元');
  } catch {
    toast('無法寫入剪貼簿');
  }
  view.clearSelection();
  return true;
}
$('kbd').addEventListener('keydown', (ev) => {
  if (ev.ctrlKey && ev.shiftKey && !ev.altKey && (ev.key === 'C' || ev.key === 'c')) { ev.preventDefault(); copySelection(); }
});
// Zoom only changes the local font size; it never reports a viewport.
function applyZoom(z) {
  settings.zoom = z;
  saveSettings(settings);
  view.setZoom(settings.zoom);
  renderAll();
  placeKbd();
}
document.addEventListener('keydown', (ev) => {
  if (!ev.ctrlKey || ev.altKey || ev.metaKey || !state.selected || state.view === 'chat' || document.querySelector('dialog[open]') || preview.isOpen()) return;
  if ($('main').classList.contains('hidden')) return;
  if (ev.key === '=' || ev.key === '+') applyZoom(zoomStep(view.fontSize, 1));
  else if (ev.key === '-' && !ev.shiftKey) applyZoom(zoomStep(view.fontSize, -1));
  else if (ev.key === '0') applyZoom(null);
  else return;
  ev.preventDefault();
}, true);
$('zoom-fit').onclick = () => { applyZoom(settings.zoom && settings.zoom.fit ? null : { fit: true }); $('kbd').focus(); };

$('term').addEventListener('contextmenu', async (ev) => {
  ev.preventDefault();
  if (!authed || !state.selected) return;
  if (await copySelection()) return;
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

window.addEventListener('resize', () => { view.fit(); placeKbd(); });

const preview = createPreview({ rpc, toast });
const artifacts = createArtifacts({ rpc, toast });
const chat = createChat({
  rpc, clientId, findSurface, toast, preview, artifacts,
  selectSurface,
  getWorkspaces: () => state.workspaces,
  getSelected: () => state.selected,
});
initDialog();

const usage = createUsage({ rpc, onClose: () => usage.hide() });
$('usage-btn').onclick = () => { needs.hide(); artifacts.hide(); usage.show(); };
const needs = createNeedsMe({
  rpc, toast,
  settings: () => settings,
  findByUuid(uuid) {
    for (const w of state.workspaces) for (const s of w.surfaces || []) if (s.surface_uuid === uuid) return s.id;
    return null;
  },
  labelOf(id) {
    for (const w of state.workspaces) for (const s of w.surfaces || []) if (s.id === id) return (w.name || '') + ' › ' + surfLabel(s);
    return null;
  },
  select: (id) => { usage.hide(); needs.hide(); artifacts.hide(); selectSurface(id).catch(() => {}); },
  selected: () => state.selected,
  onChange: () => renderAll(),
});
$('needs-btn').onclick = () => { usage.hide(); artifacts.hide(); needs.show(); };
$('artifacts-btn').prepend(icon('artifact'));
$('artifacts-btn').onclick = () => { usage.hide(); needs.hide(); artifacts.show(); };

// ---------- settings ----------
function notifyStateText() {
  if (typeof Notification !== 'function' || !window.isSecureContext) return '這個瀏覽器（或非 https 頁面）不支援通知';
  if (Notification.permission === 'denied') return '瀏覽器封鎖了這個網站的通知：請在網址列左邊的網站設定裡允許';
  if (!settings.notify) return '關閉中';
  return Notification.permission === 'granted' ? '已開啟' : '尚未取得權限';
}
function renderSettings() {
  $('set-notify').checked = settings.notify && typeof Notification === 'function' && Notification.permission === 'granted';
  $('set-notify-state').textContent = notifyStateText();
  const kinds = $('set-kinds');
  kinds.replaceChildren(...NOTIF_KINDS.map(([k, label]) => {
    const l = el('label', 'check');
    const c = el('input');
    c.type = 'checkbox';
    c.dataset.kind = k;
    c.checked = settings.kinds[k];
    c.disabled = !$('set-notify').checked;
    c.onchange = () => { settings.kinds[k] = c.checked; saveSettings(settings); };
    l.append(c, document.createTextNode(' ' + label));
    return l;
  }));
  $('set-visible').checked = settings.whileVisible;
  $('set-visible').disabled = !$('set-notify').checked;
  const font = $('set-font');
  if (!font.options.length) {
    font.append(new Option('自動', 'auto'), new Option('符合視窗', 'fit'));
    for (let s = 8; s <= 32; s += 2) font.append(new Option(s + ' px', String(s)));
  }
  const z = settings.zoom;
  const v = !z ? 'auto' : z.fit ? 'fit' : String(z.size);
  if (![...font.options].some((o) => o.value === v)) font.append(new Option(v + ' px', v));
  font.value = v;
  $('set-claude-view').value = settings.claudeView;
}
$('settings-btn').onclick = () => { renderSettings(); $('settings').showModal(); };
$('set-notify').onchange = async () => {
  const box = $('set-notify');
  if (box.checked) {
    // Permission is asked here only, from the user's click (never on page load).
    let p = typeof Notification === 'function' && window.isSecureContext ? Notification.permission : 'denied';
    if (p === 'default') { try { p = await Notification.requestPermission(); } catch { p = 'denied'; } }
    settings.notify = p === 'granted';
    if (!settings.notify) toast('沒有取得通知權限');
  } else settings.notify = false;
  saveSettings(settings);
  renderSettings();
};
$('set-visible').onchange = () => { settings.whileVisible = $('set-visible').checked; saveSettings(settings); };
$('set-font').onchange = () => {
  const v = $('set-font').value;
  applyZoom(v === 'auto' ? null : v === 'fit' ? { fit: true } : { size: Number(v) });
};
$('set-claude-view').onchange = () => { settings.claudeView = $('set-claude-view').value; saveSettings(settings); };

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
$('logout').onclick = async () => {
  $('settings').close();
  if (!(await confirmDialog({ title: '登出？', body: '會清除這個瀏覽器上的閘道密鑰，下次要重新輸入。', ok: '登出 / 清除密鑰', danger: true }))) return;
  stopped = true;
  localStorage.removeItem(TOKEN_KEY);
  localStorage.removeItem(LAST_KEY);
  clearTimeout(retryTimer);
  clearInterval(pingTimer);
  state.selected = null;
  state.workspaces = [];
  view.reset();
  chat.reset();
  usage.hide();
  needs.hide();
  artifacts.reset();
  const old = ws;
  ws = null;
  authed = false;
  failPending();
  if (old) old.close();
  setStatus('disconnected');
  showLogin();
};

if (localStorage.getItem(TOKEN_KEY)) connect(); else showLogin();
