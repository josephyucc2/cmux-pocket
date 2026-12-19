// In-page file preview (text / image / video / audio) with a download button. File content is untrusted:
// only textContent, <img>/<video>/<audio> on blob: URLs; nothing is ever turned into HTML.
import { renderMarkdown } from './markdown.js';
import { downloadablePath, realFilePath } from './chatlogic.js';
import { readChunks, loadFile, saveBlob } from './files.js';

export const TEXT_LIMIT = 1 << 20; // only the first 1 MB of a text file is read
const LINE_H = 20; // px, must match .pv-gutter / .pv-lines line-height in style.css
const MIME = {
  png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', gif: 'image/gif', webp: 'image/webp', bmp: 'image/bmp', svg: 'image/svg+xml', ico: 'image/x-icon',
  mp4: 'video/mp4', m4v: 'video/mp4', mov: 'video/quicktime', webm: 'video/webm',
  mp3: 'audio/mpeg', wav: 'audio/wav', m4a: 'audio/mp4', ogg: 'audio/ogg',
};
const TEXT_EXT = new Set(('md markdown txt log json csv tsv yaml yml toml xml html htm css scss js mjs cjs ts tsx jsx py rs kt kts swift go java c h cpp hpp cc cs rb php sh zsh bash ini cfg conf ' +
  'lua sql gradle properties plist diff patch').split(' '));
const DOTLESS = new Set('Makefile Dockerfile Gemfile Rakefile Procfile Jenkinsfile Vagrantfile LICENSE README CHANGELOG'.split(' '));

const extOf = (name) => { const i = name.lastIndexOf('.'); return i > 0 ? name.slice(i + 1).toLowerCase() : ''; };
/** image | video | audio | pdf | text (known by name) | auto (unknown: text only if it decodes as UTF-8 without NUL). */
export function kindOf(name) {
  const ext = extOf(name);
  const mime = MIME[ext] || '';
  if (mime.startsWith('image/')) return 'image';
  if (mime.startsWith('video/')) return 'video';
  if (mime.startsWith('audio/')) return 'audio';
  if (ext === 'pdf') return 'pdf';
  return TEXT_EXT.has(ext) || DOTLESS.has(name) ? 'text' : 'auto';
}
export const mimeOf = (name) => MIME[extOf(name)] || 'application/octet-stream';
export function formatSize(n) {
  if (!(n >= 0)) return '';
  const u = ['B', 'KB', 'MB', 'GB'];
  let i = 0;
  while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
  return (i ? n.toFixed(n >= 100 ? 0 : 1) : String(n)) + ' ' + u[i];
}
/** UTF-8 text, or null for binary (NUL byte / invalid UTF-8). truncated: the end may cut a character in half. */
export function decodeText(bytes, truncated = false) {
  if (bytes.includes(0)) return null;
  for (let cut = 0; cut <= (truncated ? 3 : 0); cut++) {
    try { return new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(0, bytes.length - cut)); } catch {}
  }
  return null;
}
export function prettyJson(text) {
  try { return JSON.stringify(JSON.parse(text), null, 2); } catch { return null; }
}
export const lineCount = (t) => (t.match(/\n/g) || []).length + (t.length && !t.endsWith('\n') ? 1 : 0) || 1;
/** Errors that a retry cannot fix: 下載 stays disabled after them. */
export const isFatalError = (e) => /too large|not accessible|not found/.test(String((e && e.message) || e || ''));
/** Gateway / transport error -> a sentence for the panel. */
export function errorText(e) {
  const m = String((e && e.message) || e || '');
  if (/too large/.test(m)) return '檔案太大（上限 100 MB），無法預覽，也無法下載';
  if (/not accessible|not found/.test(m)) return '讀不到這個檔案：它可能不存在、在這個對話的資料夾之外，或是隱藏檔';
  if (/changed|變動/.test(m)) return '檔案在讀取途中變動了，請再開一次';
  if (/timeout|not connected/.test(m)) return '連線中斷或逾時，請再試一次';
  return /[一-鿿]/.test(m) ? m : '讀取失敗，請再試一次';
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}

export function createPreview({ rpc, toast }) {
  const $ = (id) => document.getElementById(id);
  const root = $('preview'), panel = $('pv'), body = $('pv-body');
  const urls = []; // every blob: URL ever made here: {url, revoked} (test hook)
  let cur = null, gen = 0, returnTo = null;
  const isOpen = () => !root.classList.contains('hidden');
  const stale = (c) => c !== cur;

  function blobUrl(c, blob) {
    const rec = { url: URL.createObjectURL(blob), revoked: false };
    urls.push(rec);
    c.urls.push(rec);
    return rec.url;
  }
  function freeContent(c) {
    for (const m of body.querySelectorAll('video, audio')) { m.pause(); m.removeAttribute('src'); m.load(); }
    for (const rec of c ? c.urls : []) { URL.revokeObjectURL(rec.url); rec.revoked = true; }
  }

  function note(text) { body.replaceChildren(el('div', 'pv-note', text)); }
  function progress(done, size) {
    $('pv-load').classList.remove('hidden');
    const pct = size ? Math.floor((done * 100) / size) : 0;
    $('pv-prog').value = pct;
    $('pv-pct').textContent = pct + '%（' + formatSize(done) + ' / ' + formatSize(size) + '）';
  }
  function meta(c, r) {
    c.size = r.size;
    if (r.path) { c.fullPath = r.path; $('pv-path').textContent = r.path; }
    $('pv-size').textContent = formatSize(r.size);
  }

  function open({ path, line = null, sid }) {
    if (cur) freeContent(cur);
    const file = realFilePath(path);
    const name = (file || 'image.png').split('/').pop() || file;
    const c = cur = { g: ++gen, path, file, sid, line: line > 0 ? line : null, name, kind: kindOf(name), urls: [], blob: null, complete: false, text: null, truncated: false, view: 'rich', size: null, fullPath: file, downloading: false };
    if (!returnTo) returnTo = document.activeElement;
    $('pv-name').textContent = name;
    $('pv-name').title = name;
    $('pv-path').textContent = file || '（對話裡的圖片）';
    $('pv-size').textContent = '';
    $('pv-banner').classList.add('hidden');
    $('pv-raw').classList.add('hidden');
    $('pv-load').classList.add('hidden');
    // Off while loading: 下載 reuses the finished load instead of starting a second fetch.
    $('pv-download').disabled = true;
    $('pv-download').textContent = '下載';
    root.classList.remove('hidden');
    panel.focus();
    if (!sid) { note('這個分頁不能預覽檔案'); return c; }
    note('載入中…');
    load(c).then(() => { c.loaded = true; }, (e) => { if (!stale(c) && e.message !== 'cancelled') { note(errorText(e)); c.loaded = !isFatalError(e); } })
      .finally(() => { if (!stale(c) && !c.downloading) $('pv-download').disabled = !c.loaded; });
    return c;
  }

  async function load(c) {
    const cancelled = () => stale(c);
    if (c.kind === 'pdf') {
      const r = await readChunks(rpc, c.sid, 'file.read', 'path', c.file, { extra: { download: true }, limit: 1, cancelled });
      if (stale(c)) return;
      meta(c, r);
      return note('PDF 目前不能在這裡預覽，請用「下載」');
    }
    if (c.kind === 'text' || c.kind === 'auto') {
      const r = await readChunks(rpc, c.sid, 'file.read', 'path', c.file, { extra: { download: true }, limit: TEXT_LIMIT, chunk: TEXT_LIMIT, cancelled });
      if (stale(c)) return;
      meta(c, r);
      c.truncated = r.truncated;
      if (!r.truncated) { c.blob = r.blob; c.complete = true; }
      c.text = decodeText(new Uint8Array(await r.blob.arrayBuffer()), r.truncated);
      if (stale(c)) return;
      if (c.text == null) return note('無法預覽這種檔案，請用「下載」');
      c.pretty = c.truncated ? null : (extOf(c.name) === 'json' ? prettyJson(c.text) : null);
      c.rich = extOf(c.name) === 'md' || extOf(c.name) === 'markdown' || !!c.pretty;
      if (c.line && c.rich) c.view = 'raw';
      return render(c);
    }
    // image / video / audio: the whole file
    const r = await loadFile(rpc, c.sid, c.path, { chunk: TEXT_LIMIT, cancelled, progress: (d, n) => { if (!stale(c)) progress(d, n); } });
    if (stale(c)) return;
    $('pv-load').classList.add('hidden');
    meta(c, r);
    c.blob = r.blob;
    c.complete = true;
    if (extOf(c.name) === 'svg') c.rich = true; // image first, 原始碼 shows the text
    render(c);
  }

  function codeView(c, text, line) {
    const wrap = el('div', 'pv-code');
    const n = lineCount(text);
    const gut = el('pre', 'pv-gutter', Array.from({ length: n }, (_, i) => i + 1).join('\n'));
    wrap.append(gut, el('pre', 'pv-lines', text));
    body.replaceChildren(wrap);
    if (line >= 1 && line <= n) {
      const hl = el('div', 'pv-hl');
      hl.style.top = (line - 1) * LINE_H + 'px';
      hl.dataset.line = String(line);
      wrap.append(hl);
      body.scrollTop = Math.max(0, (line - 1) * LINE_H - body.clientHeight / 3);
    }
  }

  function render(c) {
    freeContent({ urls: [] }); // pause media of the previous view only (URLs live until close)
    const raw = c.view === 'raw';
    const toggle = $('pv-raw');
    toggle.classList.toggle('hidden', !c.rich);
    toggle.setAttribute('aria-pressed', String(raw));
    $('pv-banner').classList.toggle('hidden', !c.truncated);
    if (c.truncated) $('pv-banner').textContent = '只顯示前 1 MB（檔案共 ' + formatSize(c.size) + '）';
    if (c.kind === 'image' && !raw) {
      const img = el('img', 'pv-img');
      img.alt = c.name;
      img.title = '點一下切換 100 % / 符合視窗';
      img.onclick = () => img.classList.toggle('actual');
      img.onerror = () => note('這張圖片無法顯示');
      img.src = c.url || (c.url = blobUrl(c, new Blob([c.blob], { type: mimeOf(c.name) })));
      return body.replaceChildren(img);
    }
    if (c.kind === 'video' || c.kind === 'audio') {
      const m = el(c.kind, 'pv-media');
      m.controls = true;
      m.preload = 'metadata';
      m.onerror = () => note('這個瀏覽器播不了這種格式，請用「下載」');
      m.src = c.url || (c.url = blobUrl(c, new Blob([c.blob], { type: mimeOf(c.name) })));
      return body.replaceChildren(m);
    }
    if (c.text == null) return note('無法預覽這種檔案，請用「下載」');
    if (!raw && (extOf(c.name) === 'md' || extOf(c.name) === 'markdown')) {
      const md = el('div', 'md pv-md');
      md.append(renderMarkdown(c.text, { pathOf: downloadablePath }));
      return body.replaceChildren(md);
    }
    if (!raw && c.pretty) return codeView(c, c.pretty, null);
    codeView(c, c.text, c.line);
  }

  async function toggleRaw() {
    const c = cur;
    if (!c || !c.rich) return;
    c.view = c.view === 'raw' ? 'rich' : 'raw';
    if (c.view === 'raw' && c.text == null && c.blob) {
      const bytes = new Uint8Array(await c.blob.slice(0, TEXT_LIMIT).arrayBuffer());
      c.truncated = c.blob.size > TEXT_LIMIT;
      c.text = decodeText(bytes, c.truncated) ?? '（不是文字）';
    }
    if (!stale(c)) render(c);
  }

  async function download() {
    const c = cur;
    if (!c || c.downloading || !c.sid) return;
    const btn = $('pv-download');
    c.downloading = true;
    btn.disabled = true;
    btn.textContent = '下載中…';
    try {
      // Reuse what the preview already read; only a cut-off text file or a PDF needs the whole file.
      const blob = c.complete && c.blob ? c.blob : (await loadFile(rpc, c.sid, c.path, { chunk: TEXT_LIMIT, progress: (d, n) => { if (c === cur) btn.textContent = '下載中 ' + Math.floor((d * 100) / n) + '%'; } })).blob;
      saveBlob(blob, c.name);
      if (c === cur) btn.textContent = '已下載';
    } catch (e) {
      toast('下載失敗：' + errorText(e));
      if (c === cur) btn.textContent = '下載';
    } finally {
      c.downloading = false;
      if (c === cur) { btn.disabled = false; setTimeout(() => { if (c === cur && !c.downloading) btn.textContent = '下載'; }, 3000); }
    }
  }

  function close() {
    if (!isOpen()) return;
    const c = cur;
    cur = null;
    freeContent(c);
    body.replaceChildren();
    root.classList.add('hidden');
    const back = returnTo;
    returnTo = null;
    if (back && back.isConnected && back.focus) back.focus();
  }

  $('pv-close').onclick = close;
  $('pv-download').onclick = download;
  $('pv-raw').onclick = toggleRaw;
  $('pv-copy').onclick = async () => {
    try { await navigator.clipboard.writeText((cur && (cur.fullPath || cur.file)) || ''); toast('已複製路徑'); } catch { toast('無法複製，請手動選取路徑'); }
  };
  // mousedown (not click): a text selection that ends outside the panel must not close it.
  root.addEventListener('mousedown', (ev) => { if (ev.target === root) close(); });
  body.addEventListener('click', (ev) => {
    const a = ev.target.closest('a.file-link');
    if (!a || !a.dataset.path || !cur) return;
    ev.preventDefault();
    open({ path: a.dataset.path, line: +a.dataset.line || null, sid: cur.sid });
  });
  // Capture phase: Esc closes, and nothing typed while the panel is up reaches the terminal / composer behind it.
  window.addEventListener('keydown', (ev) => {
    if (!isOpen()) return;
    if (ev.key === 'Escape') { ev.preventDefault(); ev.stopImmediatePropagation(); close(); return; }
    if (!panel.contains(ev.target)) { ev.stopImmediatePropagation(); if (!ev.ctrlKey && !ev.metaKey) ev.preventDefault(); panel.focus(); }
  }, true);

  return { open, close, isOpen, urls, get current() { return cur; } };
}
