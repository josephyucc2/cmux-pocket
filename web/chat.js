// Claude chat view: history + chat.update, Markdown rows, permission menus, composer, mode/model, new-session dialog.
// Port of android chat/ChatController.kt (state per surface; only the shown surface is live).
import { renderMarkdown } from './markdown.js';
import {
  agentStatus, statusLabel, mergeChatItems, buildChatRows, dropMatched, composeMessage, canSendNow, composerButtons,
  downloadablePath, isImagePath, CHAT_IMAGE_PREFIX, realFilePath, toolLabel, modelLabel, MODEL_OPTIONS, EFFORTS,
  currentModelOption, modelOptionLabel, SLASH_COMMANDS, slashMatches, promptAnswerable, promptFoldKey,
  CLAUDE_ACCOUNTS, normalizeClaudeAccount, pushRecentFolder, claudeCwdCandidates, classifyClaudeStartError, startErrorText,
} from './chatlogic.js';

const $ = (id) => document.getElementById(id);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const RECENT_KEY = 'cmuxPocket.recentFolders';
const ACCOUNT_KEY = 'cmuxPocket.claudeAccount';
const MAX_ITEMS = 5000;
const PAGE_ROWS = 100;
const ECHO_MS = 2000;
const PENDING_TIMEOUT_MS = 5 * 60000;
const ANSWER_GRACE_MS = 15000;
const READ_CHUNK = 512 * 1024;
const INVALID_PARAMS = -32602;
const MODE_UNSUPPORTED = -32041;
// Claude Code's chat:sendNow chord, one key per call (cmux pastes longer text and drops control keys).
const SEND_NOW_KEYS = ['\x18', '\x13'];
const MODES = [['manual', '手動確認'], ['accept_edits', '自動接受編輯'], ['plan', '規劃模式'], ['auto', '自動模式']];

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}
const hasCjk = (s) => /[一-鿿]/.test(s || '');

export function createChat({ rpc, clientId, findSurface, toast, selectSurface, getWorkspaces, getSelected }) {
  const surfaces = new Map();
  let cur = null, gen = 0, promptTimer = 0, lastStatus = 'unknown';
  const chatOf = (sid) => {
    if (!surfaces.has(sid)) surfaces.set(sid, {
      items: [], cursor: null, sessionId: null, hasSession: false, loaded: false, pending: [], draft: '',
      model: null, effort: null, defaultModel: null, mode: null, unsupported: new Set(), commands: null,
      awaiting: false, prompt: null, promptKey: null, promptChanged: false, answering: false, answeredAt: 0,
      expanded: new Set(), promptOpen: new Set(), showRows: PAGE_ROWS, sending: false, sendingNow: false,
      stopping: false, modelBusy: false, busy: Promise.resolve(), live: 0,
    });
    return surfaces.get(sid);
  };
  const status = () => { const s = cur && findSurface(cur); return s ? agentStatus(s) : 'unknown'; };
  // One input lock per surface, like Android's inputMutex: sends, answers and mode/model changes never interleave.
  const locked = (s, fn) => { const run = s.busy.then(fn, fn); s.busy = run.catch(() => {}); return run; };
  const errCode = (e) => e && e.code;

  // ---------- show / hide ----------
  // The gateway watches one surface per connection: only liveSid has a watch (Android bind reloads on every switch).
  let liveSid = null;
  function show(sid) {
    const changed = sid !== cur;
    cur = sid;
    $('chat').classList.remove('hidden');
    if (changed) { list.replaceChildren(); dropNodes(); stickBottom = true; }
    if (liveSid !== sid && liveSid && surfaces.has(liveSid)) surfaces.get(liveSid).live = 0;
    liveSid = sid;
    const s = chatOf(sid);
    // A card left from an earlier visit is stale (Android clearPrompt on switch); needs_input below re-reads it.
    if (changed) clearPrompt(s);
    $('composer-input').value = s.draft;
    if (s.live !== gen + 1) {
      s.live = gen + 1;
      load(sid, gen);
      fetchCommands(sid);
      refreshMode(sid);
    }
    clearInterval(promptTimer);
    promptTimer = setInterval(() => { if (cur && followsPrompt(chatOf(cur))) readPrompt(cur); }, 2000);
    lastStatus = status();
    if (lastStatus === 'needs_input') { s.awaiting = true; readPrompt(sid); }
    render();
  }
  // Leaving the chat view: the gateway stops polling the transcript for this connection.
  function hide(connected) {
    if (cur && surfaces.has(cur)) surfaces.get(cur).live = 0;
    liveSid = null;
    const was = cur;
    cur = null;
    clearInterval(promptTimer);
    $('chat').classList.add('hidden');
    if (connected && was) rpc('chat.unwatch', {}).catch(() => {});
  }
  // A new connection has no watch: reload with the cursor on next show.
  function disconnected() { gen++; for (const s of surfaces.values()) s.live = 0; }
  function reset() { surfaces.clear(); cur = null; liveSid = null; gen++; clearInterval(promptTimer); list.replaceChildren(); dropNodes(); $('chat').classList.add('hidden'); }

  async function load(sid, g) {
    while (g === gen && cur === sid) {
      try {
        const s = chatOf(sid);
        const params = { surface_id: sid };
        if (s.cursor) params.after = s.cursor;
        const r = await rpc('chat.history', params, 10000);
        if (g === gen) applyHistory(sid, r);
        return;
      } catch { await sleep(3000); }
    }
  }
  function onUpdate(data) { if (data && data.surface_id === cur) applyHistory(cur, data); }

  function applyHistory(sid, r) {
    const s = chatOf(sid);
    const items = r.items || [];
    const same = (r.session_id ?? null) === s.sessionId;
    const old = new Set(s.items.map((i) => i.id));
    const fresh = r.reset && !same ? items : items.filter((i) => !old.has(i.id));
    s.items = mergeChatItems(s.items, items, !!r.reset).slice(-MAX_ITEMS);
    s.pending = r.reset && !same ? [] : dropMatched(s.pending, fresh);
    prunePending(s);
    if (!same) { s.model = null; s.effort = null; s.defaultModel = null; s.mode = null; s.unsupported = new Set(); }
    if (r.model) { s.model = r.model; s.effort = r.effort ?? null; }
    if (r.default_model) s.defaultModel = r.default_model;
    s.sessionId = r.session_id ?? null;
    s.hasSession = !!r.session_id;
    s.cursor = r.cursor ?? null;
    s.loaded = true;
    if (sid === cur) render();
  }
  function prunePending(s) { if (status() === 'idle') s.pending = s.pending.filter((p) => !p.sawUser); }

  async function fetchCommands(sid) {
    try {
      const r = await rpc('chat.commands', { surface_id: sid }, 10000);
      if (r && Array.isArray(r.commands) && r.commands.length) chatOf(sid).commands = r.commands;
    } catch {}
  }
  function refreshMode(sid) {
    const s = chatOf(sid);
    locked(s, async () => {
      try { s.mode = (await rpc('chat.mode.get', { surface_id: sid }, 5000))?.mode ?? null; } catch { s.mode = null; }
      if (sid === cur) renderHeader();
    });
  }

  // ---------- prompt (menu) ----------
  function clearPrompt(s) { s.awaiting = false; showPrompt(s, null); s.answering = false; }
  const withinGrace = (s) => s.answeredAt && Date.now() - s.answeredAt < ANSWER_GRACE_MS;
  const followsPrompt = (s) => status() === 'needs_input' || s.awaiting || s.prompt || withinGrace(s);
  function showPrompt(s, prompt, refused = false) {
    s.promptKey = promptFoldKey(s.prompt, s.promptKey, prompt, refused);
    if (refused || prompt?.prompt_id !== s.prompt?.prompt_id) s.promptChanged = refused && !!prompt;
    s.prompt = prompt;
  }
  async function readPrompt(sid, afterAnswer = false, refused = false) {
    const s = chatOf(sid);
    let prompt = null, ready = false;
    try {
      const r = await rpc('chat.prompt', { surface_id: sid }, 5000);
      prompt = r?.prompt || null;
      ready = r?.input_ready === true;
    } catch { prompt = s.prompt; ready = false; } // a failed read says nothing: keep the card
    if (sid !== cur || (s.answering && !afterAnswer)) return;
    s.awaiting = !!prompt || (!ready && (status() === 'needs_input' || withinGrace(s)));
    showPrompt(s, prompt, refused);
    s.answering = false;
    if (refused && !prompt) toast('選單已變動，請再看一次');
    render();
  }
  function answer(opt) {
    const sid = cur, s = chatOf(sid);
    if (s.answering || !s.awaiting) return;
    s.answering = true; s.promptChanged = false; s.answeredAt = Date.now();
    const promptId = s.prompt?.prompt_id;
    render();
    locked(s, async () => {
      let refused = false;
      try {
        const p = { surface_id: sid, key: opt.key };
        if (promptId) p.prompt_id = promptId;
        await rpc('chat.answer', p, 5000);
        await sleep(500);
      } catch (e) {
        refused = errCode(e) === INVALID_PARAMS;
        if (!refused) toast('沒有收到回應，請確認對話框是否還在');
      }
      await readPrompt(sid, true, refused);
    });
  }

  // ---------- sending ----------
  async function sendInput(sid, text, kind) {
    await rpc('mobile.terminal.input', { surface_id: sid, text, input_kind: kind, client_id: clientId }, 5000);
  }
  // Whether the screen shows the ordinary input box; otherwise tells the user why, ending with kept.
  async function inputReady(sid, s, kept) {
    let r;
    try { r = await rpc('chat.prompt', { surface_id: sid }, 5000); } catch { toast('無法確認終端狀態，' + kept); return false; }
    if (r?.prompt) { s.awaiting = true; showPrompt(s, r.prompt); render(); toast('Claude 正在等你選擇，' + kept); return false; }
    if (r?.input_ready !== true) { toast('終端現在不是輸入狀態，' + kept + '，請到終端確認'); return false; }
    return true;
  }
  function send() {
    const sid = cur, s = chatOf(sid);
    const draft = s.draft;
    if (!draft.trim() || s.awaiting || s.sending) return;
    const message = composeMessage(draft, []);
    s.sending = true;
    renderComposer();
    locked(s, async () => {
      try {
        if (!(await inputReady(sid, s, '訊息還沒送出'))) return;
        try { await sendInput(sid, message, 'text'); } catch { toast('送出失敗，訊息還在輸入框'); return; }
        await sleep(250);
        let enterFailed = false;
        try { await sendInput(sid, '\r', 'key'); } catch { enterFailed = true; }
        if (s.draft === draft) { s.draft = ''; if (sid === cur) $('composer-input').value = ''; }
        if (enterFailed) { toast('文字已送到終端，但沒有按到 Enter，請到終端確認'); return; }
        const pend = { text: message, queued: sid === cur && status() === 'working', sawUser: false };
        s.pending.push(pend);
        stickBottom = true;
        expirePending(sid, s, pend);
      } finally {
        s.sending = false;
        if (sid === cur) render();
      }
    });
  }
  async function expirePending(sid, s, pend) {
    await sleep(ECHO_MS);
    pend.queued = true;
    if (sid === cur) render();
    await sleep(PENDING_TIMEOUT_MS - ECHO_MS);
    // A long tool run keeps Claude Code's queue closed; only expire once the agent is idle.
    while (s.pending.includes(pend) && sid === cur && status() !== 'idle') await sleep(30000);
    s.pending = s.pending.filter((p) => p !== pend);
    if (sid === cur) render();
  }
  function stop() {
    const sid = cur, s = chatOf(sid);
    if (s.stopping) return; // one Esc per click run
    s.stopping = true;
    locked(s, async () => {
      try { await sendInput(sid, '\x1b', 'key'); } catch { toast('停止失敗'); } finally { s.stopping = false; }
    });
  }
  // Not Escape: that kills a running command.
  function sendNow() {
    const sid = cur, s = chatOf(sid);
    if (s.sendingNow) return;
    const waiting = [...s.pending];
    s.sendingNow = true;
    renderComposer();
    (async () => {
      try {
        const pressed = await locked(s, async () => {
          if (!(await inputReady(sid, s, '訊息仍在排隊中')) || !s.pending.some((p) => waiting.includes(p))) return false;
          try { for (const k of SEND_NOW_KEYS) await sendInput(sid, k, 'key'); } catch { toast('立即送出失敗，訊息仍在排隊中'); return false; }
          return true;
        });
        if (!pressed) return;
        for (let left = 10000; left > 0 && s.pending.some((p) => waiting.includes(p)); left -= 250) await sleep(250);
        if (sid === cur && s.pending.some((p) => waiting.includes(p))) toast('Claude 還沒收下訊息，仍在排隊中');
      } finally { s.sendingNow = false; if (sid === cur) renderComposer(); }
    })();
  }

  // ---------- mode / model ----------
  function setMode(mode) {
    const sid = cur, s = chatOf(sid);
    if (s.mode === mode) return;
    locked(s, async () => {
      try { s.mode = (await rpc('chat.mode.set', { surface_id: sid, mode }, 20000))?.mode ?? mode; }
      catch (e) {
        s.mode = null;
        if (errCode(e) === MODE_UNSUPPORTED) s.unsupported.add(mode);
        toast(hasCjk(e.message) ? e.message : '切換模式失敗，請到終端確認');
      }
      if (sid === cur) renderHeader();
    });
  }
  function setModel(model, effort) {
    const sid = cur, s = chatOf(sid);
    if (s.modelBusy || (!model && !effort)) return;
    s.modelBusy = true;
    renderHeader();
    locked(s, async () => {
      try {
        const p = { surface_id: sid };
        if (model) p.model = model;
        if (effort) p.effort = effort;
        const r = await rpc('chat.model.set', p, 45000);
        if (r?.model) { s.model = r.model; if (model) s.defaultModel = model; }
        if (r?.effort || effort) s.effort = r?.effort || effort;
        toast('已切換模型');
      } catch (e) { toast(e.message && e.message !== 'timeout' ? e.message : '切換模型失敗'); }
      finally { s.modelBusy = false; if (sid === cur) renderHeader(); }
    });
  }

  // ---------- files ----------
  async function readChunks(method, key, value, opts = {}) {
    const sid = cur;
    const parts = [];
    let done = 0, size = -1, mtime, mime = null;
    for (;;) {
      const p = { surface_id: sid, [key]: value, offset: done, length: READ_CHUNK, ...opts.extra };
      const r = await rpc(method, p, 60000);
      if (typeof r?.size !== 'number') throw new Error('bad reply');
      // Pieces of a file that changed between reads would not belong together.
      if (size >= 0 && (r.size !== size || (mtime != null && r.mtime_ns != mtime))) throw new Error('檔案在下載途中變動了');
      if (size < 0) { mtime = r.mtime_ns; mime = r.mime || null; }
      size = r.size;
      if (done >= size) break;
      const bin = atob(r.data_base64 || '');
      if (!bin.length || done + bin.length > size) throw new Error('bad chunk');
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      parts.push(bytes);
      done += bytes.length;
      opts.progress?.(done, size);
    }
    return new Blob(parts, { type: mime || 'application/octet-stream' });
  }
  // Like Android readFile: the original file first (thumbnail via max_px), else the copy inside the transcript.
  async function readImage(path) {
    const nonEmpty = (b) => { if (!b.size) throw new Error('empty image'); return b; };
    if (!path.startsWith(CHAT_IMAGE_PREFIX)) return nonEmpty(await readChunks('file.read', 'path', path, { extra: { max_px: 640 } }));
    const [ref, file] = path.slice(CHAT_IMAGE_PREFIX.length).split('|');
    if (file) try { return nonEmpty(await readChunks('file.read', 'path', file, { extra: { max_px: 640 } })); } catch {}
    return nonEmpty(await readChunks('chat.image', 'ref', ref));
  }
  let downloading = false;
  async function download(path) {
    if (downloading) return toast('另一個檔案正在下載');
    downloading = true;
    const name = realFilePath(path).split('/').pop() || 'image';
    const bar = $('download');
    bar.textContent = '下載中：' + name;
    bar.classList.remove('hidden');
    try {
      let blob;
      const file = realFilePath(path);
      const ref = path.startsWith(CHAT_IMAGE_PREFIX) ? path.slice(CHAT_IMAGE_PREFIX.length).split('|')[0] : null;
      const progress = (d, n) => { bar.textContent = '下載中：' + name + '（' + Math.floor((d * 100) / n) + '%）'; };
      if (!file) blob = await readChunks('chat.image', 'ref', ref);
      else {
        try { blob = await readChunks('file.read', 'path', file, { extra: { download: true }, progress }); }
        catch (e) { if (!ref) throw e; blob = await readChunks('chat.image', 'ref', ref); } // the copy in the transcript
      }
      const url = URL.createObjectURL(blob);
      const a = el('a');
      a.href = url;
      a.download = name;
      document.body.append(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 60000);
      bar.textContent = '已下載：' + name;
    } catch (e) {
      const m = String(e.message || '');
      bar.textContent = '下載失敗：' + name + '（' + (/too large/.test(m) ? '檔案太大' : /not accessible|not found/.test(m) ? '無法讀取這個檔案' : hasCjk(m) ? m : '請再試一次') + '）';
    } finally {
      downloading = false;
      setTimeout(() => bar.classList.add('hidden'), 4000);
    }
  }

  // ---------- rendering ----------
  const list = $('chat-list');
  const nodeCache = new Map(); // row key -> {sig, node}
  // Thumbnails hold blob: URLs; free them whenever a row node is dropped or rebuilt.
  const revokeThumbs = (node) => node.querySelectorAll('.thumb img').forEach((i) => { if (i.src.startsWith('blob:')) URL.revokeObjectURL(i.src); });
  function dropNodes() { for (const c of nodeCache.values()) revokeThumbs(c.node); nodeCache.clear(); }
  let stickBottom = true;
  list.addEventListener('scroll', () => { stickBottom = list.scrollHeight - list.scrollTop - list.clientHeight < 60; });
  list.addEventListener('click', (ev) => {
    const a = ev.target.closest('a.file-link, button.file-chip');
    if (a && a.dataset.path) { ev.preventDefault(); download(a.dataset.path); }
  });

  function thumb(path) {
    const box = el('button', 'thumb file-chip');
    box.type = 'button';
    box.title = '下載 ' + (realFilePath(path).split('/').pop() || '圖片');
    box.dataset.path = path;
    const img = el('img');
    img.alt = '圖片';
    box.append(img);
    readImage(path).then((b) => { if (box.isConnected) img.src = URL.createObjectURL(b); }, () => { box.replaceChildren(el('span', 'muted small', '無法載入：' + (realFilePath(path).split('/').pop() || '圖片'))); });
    return box;
  }
  function files(paths) {
    if (!paths || !paths.length) return null;
    const wrap = el('div', 'files');
    for (const p of paths) {
      if (isImagePath(p)) { wrap.append(thumb(p)); continue; }
      const b = el('button', 'file-chip', '📄 ' + p.split('/').pop());
      b.type = 'button';
      b.title = '下載 ' + p;
      b.dataset.path = p;
      wrap.append(b);
    }
    return wrap;
  }
  function toolCard(t, s) {
    const d = el('details', 'tool ' + t.state);
    d.open = s.expanded.has(t.id);
    d.addEventListener('toggle', () => { d.open ? s.expanded.add(t.id) : s.expanded.delete(t.id); });
    const sum = el('summary');
    const icon = { done: '✓', failed: '✗', running: '…', waiting: '?', stopped: '■' }[t.state] || '·';
    sum.append(el('span', 'tool-icon', icon), el('span', 'tool-label', toolLabel(t)));
    if (t.diff) sum.append(el('span', 'diff-stat', '+' + t.diff.add + ' −' + t.diff.del));
    d.append(sum);
    const body = el('div', 'tool-body');
    if (t.diff && t.diff.lines?.length) {
      body.append(el('div', 'tool-head', t.input || ''));
      const pre = el('pre', 'diff');
      for (const line of t.diff.lines) {
        const c = line === '@' ? 'skip' : line[0] === '+' ? 'add' : line[0] === '-' ? 'del' : '';
        pre.append(el('span', c, (line === '@' ? '⋯' : line) + '\n'));
      }
      if (t.diff.more) pre.append(el('span', 'skip', '（還有 ' + t.diff.more + ' 行）'));
      body.append(pre);
    } else if (t.input) {
      body.append(el('div', 'tool-head', '輸入'), el('pre', '', t.input));
    }
    if (t.result != null) body.append(el('div', 'tool-head', t.state === 'failed' ? '錯誤' : '結果' + (t.resultLines ? '（' + t.resultLines + ' 行）' : '')), el('pre', t.state === 'failed' ? 'err' : '', t.result));
    d.append(body);
    return d;
  }
  function markdown(text) {
    const md = el('div', 'md');
    md.append(renderMarkdown(text, { pathOf: downloadablePath }));
    return md;
  }
  function rowNode(row, s) {
    const wrap = el('div', 'row ' + row.type + (row.pending ? ' pending' : ''));
    if (row.type === 'user') {
      const b = el('div', 'bubble');
      if (row.text) b.append(el('div', 'user-text', row.text));
      const f = files(row.files);
      if (f) b.append(f);
      if (row.pending) b.append(el('div', 'muted small', '等待 Claude 收下…'));
      wrap.append(b);
    } else if (row.type === 'assistant' || row.type === 'narration') {
      if (row.type === 'narration') wrap.append(el('span', 'tag', '· 摘要'));
      wrap.append(markdown(row.markdown));
      const f = files(row.files);
      if (f) wrap.append(f);
    } else if (row.type === 'summary') {
      const d = el('details', 'summary-card');
      d.append(el('summary', '', '對話已壓縮，以下是 Claude 接續用的摘要'), markdown(row.markdown));
      wrap.append(d);
    } else if (row.type === 'thinking') {
      const d = el('details', 'thinking');
      d.append(el('summary', '', row.seconds ? '思考了 ' + row.seconds + ' 秒' : '思考過程'));
      if (row.text) d.append(el('div', 'thinking-text', row.text));
      wrap.append(d);
    } else if (row.type === 'tools') {
      for (const t of row.tools) wrap.append(toolCard(t, s));
      const f = files(row.files);
      if (f) wrap.append(f);
    }
    return wrap;
  }

  function render() {
    if (!cur) return;
    const s = chatOf(cur);
    renderHeader();
    const rows = buildChatRows(s.items, status(), s.pending.map((p) => p.text));
    const empty = $('chat-empty');
    empty.classList.toggle('hidden', s.loaded && (s.hasSession || rows.length > 0));
    empty.textContent = !s.loaded ? '載入對話中…' : '這個分頁目前沒有 Claude 對話，可切到「終端」查看';
    const start = Math.max(0, rows.length - s.showRows);
    const nodes = [];
    if (start > 0) {
      const more = el('button', 'more', '顯示較早的 ' + Math.min(PAGE_ROWS, start) + ' 則（還有 ' + start + ' 則）');
      more.type = 'button';
      more.id = 'chat-more';
      more.onclick = () => {
        const h = list.scrollHeight, top = list.scrollTop;
        s.showRows += PAGE_ROWS;
        stickBottom = false;
        render();
        list.scrollTop = top + (list.scrollHeight - h); // keep the reader's place
      };
      nodes.push(more);
    }
    const seen = new Set();
    for (const row of rows.slice(start)) {
      const sig = JSON.stringify(row);
      let c = nodeCache.get(row.key);
      if (!c || c.sig !== sig) { if (c) revokeThumbs(c.node); c = { sig, node: rowNode(row, s) }; nodeCache.set(row.key, c); }
      seen.add(row.key);
      nodes.push(c.node);
    }
    for (const [k, c] of nodeCache) if (!seen.has(k)) { revokeThumbs(c.node); nodeCache.delete(k); }
    const top = list.scrollTop;
    list.replaceChildren(...nodes);
    list.scrollTop = stickBottom ? list.scrollHeight : top;
    renderPrompt(s);
    renderComposer();
  }

  function options(select, first, entries) {
    select.replaceChildren();
    if (first) { const o = el('option', '', first); o.value = ''; select.append(o); }
    for (const [v, t, disabled] of entries) { const o = el('option', '', t); o.value = v; o.disabled = !!disabled; select.append(o); }
  }
  function renderHeader() {
    if (!cur) return;
    const s = chatOf(cur);
    const st = status();
    $('chat-status').className = 'chat-status ' + st;
    $('chat-status-text').textContent = statusLabel(st) || '狀態未知';
    $('chat-model').textContent = s.model ? modelLabel(s.model) + (s.effort ? ' · ' + s.effort : '') : '';
    for (const id of ['chat-mode', 'chat-model-select', 'chat-effort']) $(id).classList.toggle('hidden', !s.hasSession);
    options($('chat-mode'), s.mode ? null : '模式：讀不到', MODES.map(([v, t]) => [v, '模式：' + t + (s.unsupported.has(v) ? '（不支援）' : ''), s.unsupported.has(v)]));
    $('chat-mode').value = s.mode || '';
    const cm = currentModelOption(s.model, s.defaultModel);
    options($('chat-model-select'), s.modelBusy ? '切換中…' : '模型…', MODEL_OPTIONS.map((m) => [m, modelOptionLabel(m) + (m === cm ? ' ✓' : '')]));
    options($('chat-effort'), '思考強度…', EFFORTS.map((e) => [e, e + (e === s.effort ? ' ✓' : '')]));
    $('chat-model-select').disabled = $('chat-effort').disabled = s.modelBusy;
  }

  function renderPrompt(s) {
    const card = $('chat-prompt');
    card.classList.toggle('hidden', !s.awaiting);
    if (!s.awaiting) return card.replaceChildren();
    if (!s.prompt) {
      return card.replaceChildren(el('div', 'prompt-q', 'Claude 在等你回應，但讀不到選單內容'), el('div', 'muted', '請切到「終端」處理（多選題目前也要到終端）。'));
    }
    const p = s.prompt;
    const nodes = [];
    if (s.promptChanged) nodes.push(el('div', 'prompt-warn', '選單已變動，請再看一次'));
    const open = s.promptOpen.has(s.promptKey);
    if (p.body) {
      const long = !promptAnswerable(p.body, false);
      nodes.push(el('pre', 'prompt-body' + (long && !open ? ' folded' : ''), p.body));
      if (long && !open) {
        const b = el('button', 'link', '展開全文（看完才能選）');
        b.type = 'button';
        b.onclick = () => { s.promptOpen.add(s.promptKey); renderPrompt(s); };
        nodes.push(b);
      }
    }
    nodes.push(el('div', 'prompt-q', p.question || '請選擇'));
    const opts = el('div', 'prompt-opts');
    const answerable = promptAnswerable(p.body || '', open);
    for (const o of p.options || []) {
      const b = el('button', 'opt', o.key + '. ' + o.label);
      b.type = 'button';
      b.disabled = s.answering || !answerable;
      b.onclick = () => answer(o);
      opts.append(b);
    }
    nodes.push(opts);
    card.replaceChildren(...nodes);
  }

  function renderComposer() {
    if (!cur) return;
    const s = chatOf(cur);
    const st = status();
    const ta = $('composer-input');
    ta.disabled = s.awaiting;
    ta.placeholder = s.awaiting ? '請先回應上面的選單' : '輸入訊息：Enter 送出、Shift+Enter 換行、輸入 / 看指令';
    const mode = composerButtons(st === 'working', s.draft, 0);
    $('composer-stop').classList.toggle('hidden', mode === 'send');
    $('composer-send').classList.toggle('hidden', mode === 'stop');
    $('composer-send').disabled = s.awaiting || s.sending || !s.draft.trim();
    $('composer-send').textContent = s.sending ? '送出中…' : mode === 'stop_and_send' ? '排入佇列' : '送出';
    $('composer-now').classList.toggle('hidden', !canSendNow(st, s.awaiting, s.pending.map((p) => p.queued)));
    $('composer-now').disabled = s.sendingNow;
    renderSlash();
  }

  // ---------- composer / slash menu ----------
  let slashSel = 0;
  const slashList = () => (cur ? slashMatches(chatOf(cur).draft, chatOf(cur).commands || SLASH_COMMANDS).slice(0, 8) : []);
  function renderSlash() {
    const menu = $('slash-menu');
    const m = slashList();
    menu.classList.toggle('hidden', !m.length);
    if (!m.length) return menu.replaceChildren();
    slashSel = Math.min(slashSel, m.length - 1);
    menu.replaceChildren(...m.map((c, i) => {
      const r = el('div', 'slash-item' + (i === slashSel ? ' sel' : ''));
      r.append(el('span', 'slash-name', '/' + c.name), el('span', 'muted', c.description || ''));
      r.onmousedown = (ev) => { ev.preventDefault(); pickSlash(c); };
      return r;
    }));
  }
  function pickSlash(c) {
    chatOf(cur).draft = '/' + c.name + ' ';
    $('composer-input').value = chatOf(cur).draft;
    slashSel = 0;
    renderComposer();
  }
  const ta = $('composer-input');
  let composing = false;
  ta.addEventListener('compositionstart', () => { composing = true; });
  ta.addEventListener('compositionend', () => { composing = false; if (cur) { chatOf(cur).draft = ta.value; renderComposer(); } });
  ta.addEventListener('input', () => { if (!cur) return; chatOf(cur).draft = ta.value; if (!composing) { slashSel = 0; renderComposer(); } });
  ta.addEventListener('keydown', (ev) => {
    if (!cur) return;
    // Enter that confirms an IME candidate must never send.
    if (ev.isComposing || composing || ev.keyCode === 229) return;
    const m = slashList();
    if (m.length) {
      if (ev.key === 'ArrowDown' || ev.key === 'ArrowUp') { ev.preventDefault(); slashSel = (slashSel + (ev.key === 'ArrowDown' ? 1 : m.length - 1)) % m.length; return renderSlash(); }
      if (ev.key === 'Tab' || (ev.key === 'Enter' && !ev.shiftKey && chatOf(cur).draft.trim() !== '/' + m[slashSel].name)) { ev.preventDefault(); return pickSlash(m[slashSel]); }
      if (ev.key === 'Escape') { ev.preventDefault(); chatOf(cur).draft = ''; ta.value = ''; return renderComposer(); }
    }
    if (ev.key === 'Enter' && !ev.shiftKey && !ev.ctrlKey && !ev.altKey && !ev.metaKey) { ev.preventDefault(); send(); }
  });
  $('composer-send').onclick = send;
  $('composer-stop').onclick = stop;
  $('composer-now').onclick = sendNow;
  $('chat-mode').onchange = (ev) => { if (cur && ev.target.value) setMode(ev.target.value); };
  $('chat-model-select').onchange = (ev) => { if (cur && ev.target.value) setModel(ev.target.value, null); };
  $('chat-effort').onchange = (ev) => { if (cur && ev.target.value) setModel(null, ev.target.value); };

  // ---------- new Claude session dialog (android ui/NewClaudeSessionDialog.kt) ----------
  const dlg = $('new-claude');
  let account = 'main', busy = false;
  function recent() { try { const r = JSON.parse(localStorage.getItem(RECENT_KEY) || '[]'); return Array.isArray(r) ? r.filter((x) => typeof x === 'string') : []; } catch { return []; } }
  function targetWorkspace() {
    const ws = getWorkspaces();
    const sel = getSelected();
    return ws.find((w) => sel && (w.surfaces || []).some((x) => x.id === sel)) || ws.find((w) => w.active_on_host) || ws[0] || null;
  }
  const candidates = () => { const w = targetWorkspace(); return claudeCwdCandidates(getWorkspaces(), w && (w.key || w.id), getSelected(), recent()); };
  function renderAccounts() {
    $('nc-accounts').replaceChildren(...CLAUDE_ACCOUNTS.map((a) => {
      const b = el('button', 'chip' + (a === account ? ' on' : ''), a === 'main' ? '主帳號' : a);
      b.type = 'button';
      b.setAttribute('aria-pressed', String(a === account));
      b.dataset.account = a;
      b.onclick = () => { account = a; renderAccounts(); };
      return b;
    }));
  }
  function renderCandidates() {
    const c = candidates();
    const v = $('nc-folder').value.trim();
    $('nc-recent-label').classList.toggle('hidden', !c.length);
    $('nc-candidates').replaceChildren(...c.map((p) => {
      const b = el('button', 'cand' + (p === v ? ' on' : ''), p);
      b.type = 'button';
      b.title = p;
      b.onclick = () => { $('nc-folder').value = p; setErr(null); renderCandidates(); };
      return b;
    }));
  }
  const setErr = (t) => { $('nc-error').textContent = t || ''; $('nc-error').classList.toggle('hidden', !t); };
  const setBusy = (b) => { busy = b; $('nc-start').disabled = b; $('nc-start').textContent = b ? '啟動中…' : '開始'; };
  function openNew() {
    const w = targetWorkspace();
    if (!w) return toast('還沒連上 Mac');
    account = normalizeClaudeAccount(localStorage.getItem(ACCOUNT_KEY));
    $('nc-desc').textContent = '在「' + (w.name || w.key || '') + '」中新增分頁並啟動 Claude';
    $('nc-folder').value = candidates()[0] || '';
    $('nc-prompt').value = '';
    setErr(null);
    setBusy(false);
    renderAccounts();
    renderCandidates();
    dlg.showModal();
    $('nc-folder').focus();
  }
  $('nc-folder').addEventListener('input', () => { setErr(null); renderCandidates(); });
  $('nc-cancel').onclick = () => dlg.close();
  $('nc-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const cwd = $('nc-folder').value.trim();
    const w = targetWorkspace();
    if (!cwd || busy) return;
    if (!w) return setErr(startErrorText(classifyClaudeStartError('not connected')));
    setBusy(true);
    setErr(null);
    const prompt = $('nc-prompt').value.trim();
    const key = w.key || w.id;
    const params = { workspace_key: key, workspace_id: key, type: 'terminal', cwd, launch: 'claude', mutation_id: crypto.randomUUID() };
    if (prompt) params.prompt = prompt;
    if (account !== 'main') params.account = account;
    let r;
    try {
      // The gateway creates the tab and refreshes the tree before replying: up to ~9 s.
      r = await rpc('mobile.surface.create', params, 15000);
    } catch (e) {
      setBusy(false);
      return setErr(startErrorText(classifyClaudeStartError(e.message)));
    }
    // The tab exists now: never invite a retry (a second tab) from here on.
    localStorage.setItem(RECENT_KEY, JSON.stringify(pushRecentFolder(recent(), cwd)));
    localStorage.setItem(ACCOUNT_KEY, account);
    setBusy(false);
    dlg.close();
    toast('Claude 分頁已建立');
    if (r?.surface?.id) selectSurface(r.surface.id, 'chat').catch(() => {});
  });
  $('new-claude-btn').onclick = openNew;

  function refresh() {
    if (!cur) return;
    const s = chatOf(cur);
    const st = status(), was = lastStatus;
    lastStatus = st;
    prunePending(s);
    // Only a change of state counts: the agent state lags the screen, so repeating it would re-open an answered card.
    if (st === 'needs_input' && was !== 'needs_input') { s.awaiting = true; showPrompt(s, null); readPrompt(cur); }
    // A multi-question dialog reads as "working" between pages, so a card that is up waits for a screen read.
    else if (st !== 'needs_input' && was === 'needs_input' && (s.awaiting || s.prompt)) readPrompt(cur);
    render();
  }

  // items(): test hook for shots.mjs (ids of the shown surface's items).
  return { show, hide, onUpdate, disconnected, reset, refresh, get current() { return cur; }, items: () => (cur ? chatOf(cur).items.map((i) => i.id) : []) };
}
