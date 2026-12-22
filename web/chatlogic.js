// Pure helpers for the Claude chat view (no DOM). Ported from android/.../chat/ChatLogic.kt and friends.
// Items are the gateway's JSON objects as-is (snake_case: tool_id, prompt_id, agent_state ...).

const KNOWN_KINDS = new Set(['user', 'text', 'thinking', 'narration', 'tool', 'tool_result', 'compactSummary']);
const SINGLE_KINDS = new Set(['user', 'text', 'narration', 'compactSummary']);
// Tools whose results are content listings, not artifacts worth previewing.
const LISTING_TOOLS = new Set(['read', 'grep', 'glob', 'ls']);
const lines = (s) => s.split(/\r\n|\n|\r/); // Kotlin lines()

// ---- agent status ----
export function agentStatus(surface) {
  if (surface?.dead) return 'dead';
  const s = (surface?.agent_state ?? '').trim().toLowerCase().replace(/-/g, '_');
  if (['working', 'busy', 'launching'].includes(s)) return 'working';
  if (['needs_input', 'needsinput', 'waiting'].includes(s)) return 'needs_input';
  if (['idle', 'ended', 'done'].includes(s)) return 'idle';
  return surface?.attention ? 'needs_input' : 'unknown';
}
export const defaultChatMode = (surface) => surface?.agent_kind === 'claude' && agentStatus(surface) !== 'dead';
export const statusLabel = (status) =>
  ({ working: '工作中', needs_input: '等你回應', idle: '閒置', dead: '已結束' })[status] ?? '';

// ---- history merge / pending ----
/** Dedupes by id keeping order; a repeated id replaces the earlier item in place. */
export function mergeChatItems(current, incoming, reset) {
  const out = new Map();
  if (!reset) for (const it of current) out.set(it.id, it);
  for (const it of incoming) out.set(it.id, it);
  return [...out.values()];
}

/** pending: [{text, queued, sawUser}] (mutated: sawUser). fresh = items new since the last read. */
export function dropMatched(pending, fresh) {
  const left = pending.slice();
  for (const item of fresh.filter((i) => i.kind === 'user')) {
    const hit = left.findIndex((p) => promptMatches(p.text, item.text ?? ''));
    if (hit >= 0) left.splice(hit, 1);
    else left.forEach((p) => { p.sawUser = true; });
  }
  return left;
}

/** Once the agent is idle again after a newer user message, an unmatched prompt was consumed anyway. */
export const prunePending = (pending, status) => (status === 'idle' ? pending.filter((p) => !p.sawUser) : pending);

// ---- prompts / uploads ----
const UPLOAD_PATH_RE = /(?<=^|\s)\/\S*\/uploads\/\S+\.[A-Za-z0-9]+(?=\s|$)/g;
const IMAGE_TAG_RE = /\[Image #\d+]/g;

/** Moves uploaded image paths out of a prompt's text: {text without them, paths}. */
export function splitUploadImages(text) {
  const paths = (text.match(UPLOAD_PATH_RE) ?? []).filter(isImagePath);
  if (!paths.length) return { text, paths };
  const clean = text.replace(UPLOAD_PATH_RE, (m) => (isImagePath(m) ? '' : m));
  return { text: lines(clean).map((l) => l.trimEnd()).filter(Boolean).join('\n').trim(), paths };
}

/** Claude Code swaps attached image paths for "[Image #N]" plus an image block, so paths, tags and whitespace are dropped. */
export const normalizePrompt = (text) => text.replace(UPLOAD_PATH_RE, '').replace(IMAGE_TAG_RE, '').replace(/\s+/g, '');

export function promptMatches(sent, seen) {
  const a = normalizePrompt(sent);
  const b = normalizePrompt(seen);
  if (!a) return true;
  return !!b && (a.includes(b) || b.includes(a));
}

export const composeMessage = (text, paths) =>
  [...(text.trimEnd().trim() ? [text.trimEnd()] : []), ...paths].join('\n');

export const canSendNow = (status, awaitingChoice, queued) =>
  status === 'working' && !awaitingChoice && queued.some(Boolean);

// ---- attachments (chips: {status: 'uploading'|'done'|'error', done, size, path}) ----
export const attachmentPaths = (atts) => atts.filter((a) => a.status === 'done').map((a) => a.path);
export const anyUploading = (atts) => atts.some((a) => a.status === 'uploading');
/** Text or a finished attachment, and nothing still uploading. */
export const canSend = (draft, atts, { awaiting = false, sending = false } = {}) =>
  !awaiting && !sending && !anyUploading(atts) && (!!draft.trim() || atts.some((a) => a.status === 'done'));
export const uploadPercent = (a) => (a.size > 0 ? Math.min(100, Math.floor((a.done / a.size) * 100)) : 0);
/** Chips left after a send: the sent ones go, anything attached meanwhile stays. */
export const withoutSent = (atts, sentIds) => atts.filter((a) => !sentIds.includes(a.id));

/** attachments: a count or an array. */
export function composerButtons(working, text, attachments) {
  const n = Array.isArray(attachments) ? attachments.length : attachments;
  if (!working) return 'send';
  return !text.trim() && !n ? 'stop' : 'stop_and_send';
}

// ---- images / file paths ----
export const CHAT_IMAGE_PREFIX = 'chat-image:';
export const chatImagePath = (img) => CHAT_IMAGE_PREFIX + img.ref + '|' + (img.path ?? '');
export const isImagePath = (p) => p.startsWith(CHAT_IMAGE_PREFIX) || /\.(png|jpe?g|gif|webp)$/i.test(p);
export const isMarkdownPath = (p) => p.toLowerCase().endsWith('.md');
/** The file on the Mac behind path; empty for an image that only exists inside the transcript. */
export function realFilePath(path) {
  if (!path.startsWith(CHAT_IMAGE_PREFIX)) return path;
  const i = path.indexOf('|');
  return i < 0 ? '' : path.slice(i + 1);
}

const FILE_EXT = /\.(png|jpe?g|gif|webp|md)$/i;
const URL_RE = /[A-Za-z][A-Za-z0-9+.-]*:\/\/[^\s)\]>"'`]*/g;
// Spaces are allowed inside backticks, quotes and markdown link targets.
const QUOTED_RE = /`([^`\n]+)`|"([^"\n]+)"|'([^'\n]+)'|\]\(([^)\n]+)\)/g;
const TOKEN_RE = /[^\s,，。、；;:：（）()「」"'`<>|\[\]！？!?{}《》【】“”‘’]+/g;
const CJK_PREFIX = /^[\u{3400}-\u{9fff}\u{3040}-\u{30ff}]+(?=[/~])/u;
const LINE_SUFFIX = /:\d+(?::\d+)?$/;
// A file name with an extension: short, ASCII, at least one letter ("v1.2" is a version, not a file).
const NAME_EXT = /[^/]\.(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{1,10}$/;
const ROOTED_DIR = /^(~|\/[^/\s]+)\//;
const blank = (m) => ' '.repeat(m.length);

function acceptPath(raw, bare) {
  let t = raw.trim();
  if (bare) t = t.replace(CJK_PREFIX, '').replace(/^\*+(?=[^*/.])/, '').replace(/(?<=[^*/])\*+$/, '');
  t = t.replace(LINE_SUFFIX, '').replace(/\.+$/, '');
  if (t.includes('*') || t.includes('://') || !FILE_EXT.test(t)) return null;
  const base = t.slice(t.lastIndexOf('/') + 1);
  return base.slice(0, base.lastIndexOf('.')) ? t : null;
}

// Markdown link target: "<a b.md>", 'a.md "title"', "a.md#section" all mean a.md.
function linkTarget(raw) {
  const t = raw.trim();
  const bare = t.startsWith('<') ? t.slice(1).split('>')[0] : t.replace(/\s+("[^"]*"|'[^']*')$/, '');
  return bare.split('#')[0];
}

export function detectFilePaths(text, maxImages, maxDocs) {
  const clean = text.replace(URL_RE, blank);
  const found = [];
  let rest = clean;
  for (const m of clean.matchAll(QUOTED_RE)) {
    const content = m[4] != null ? linkTarget(m[4]) : (m[1] ?? m[2] ?? m[3]);
    const path = acceptPath(content, false);
    if (!path) continue;
    found.push([m.index, path]);
    rest = rest.slice(0, m.index) + blank(m[0]) + rest.slice(m.index + m[0].length);
  }
  for (const m of rest.matchAll(TOKEN_RE)) {
    const p = acceptPath(m[0], true);
    if (p) found.push([m.index, p]);
  }
  let images = 0;
  let docs = 0;
  const out = new Set();
  for (const [, p] of found.sort((a, b) => a[0] - b[0])) {
    if (out.has(p)) continue;
    if (isImagePath(p)) { if (images >= maxImages) continue; images++; } else { if (docs >= maxDocs) continue; docs++; }
    out.add(p);
  }
  return [...out];
}

// Rows are rebuilt on every update while Claude works; rescanning the whole history would stall the UI.
const pathCache = new Map();
function cachedFilePaths(text, maxImages, maxDocs) {
  const key = maxImages + ',' + maxDocs + ',' + text;
  let v = pathCache.get(key);
  if (v) pathCache.delete(key); else v = detectFilePaths(text, maxImages, maxDocs);
  pathCache.set(key, v); // re-insert = most recently used
  if (pathCache.size > 600) pathCache.delete(pathCache.keys().next().value);
  return v;
}

/**
 * raw (a code span, a link target, a word) as a file path worth offering for download, without a trailing
 * ":line": a path under "/" or "~/", or anything ending in name.ext. Null for URLs, globs, commands, hidden
 * files and names without an extension ("feat/chat-tab" is a branch).
 */
export function downloadablePath(raw) {
  const t = raw.trim().replace(HASH_LINE, '').replace(LINE_SUFFIX, '').replace(/\.+$/, '');
  if (!t || t.endsWith('/') || '-@'.includes(t[0]) || /[*:<>|"`$={}\n]/.test(t)) return null;
  // Spaces only inside a rooted path: "/Users/me/My File.zip" yes, "cd a/b.sh" and "/loop 5m" no.
  if (/\s/.test(t) && !ROOTED_DIR.test(t)) return null;
  const parts = t.split('/').filter(Boolean);
  // Hidden files and folders are never served.
  if (parts.some((p) => p.startsWith('.') && p !== '.' && p !== '..')) return null;
  const rooted = t.startsWith('/') || t.startsWith('~/');
  // "/clear" is a slash command, not a file in the root directory.
  return (rooted ? parts.length > 1 || t.includes('.') : NAME_EXT.test(t)) ? t : null;
}

// ---- plain-text paths (click to preview) ----
// Extensions that are safe to link when a bare "name.ext" (no folder) shows up in prose.
const BARE_EXT = new Set(('md markdown txt log json csv tsv yaml yml toml xml html htm css scss js mjs cjs ts tsx jsx py rs kt kts swift go java c h cpp hpp cc cs rb php sh zsh bash ini cfg conf lua sql ' +
  'png jpg jpeg gif webp bmp svg ico pdf mp4 m4v mov webm mp3 wav m4a ogg zip').split(' '));
const DOTLESS = /^(Makefile|Dockerfile|Gemfile|Rakefile|Procfile|Jenkinsfile|Vagrantfile|LICENSE|README|CHANGELOG)$/;
const FRAMEWORK_JS = /^(node|next|nuxt|vue|react|express|three|d3|chart|p5|pixi|ember|angular|socket|alpine|nest|deno|bun)\.js$/i;
const HOST_DIR = /^[a-z0-9-]+\.(com|org|net|io|dev|app|ai|co|tw|cn|jp)$/i;
const CJK_RUN = /^[\u{3400}-\u{9fff}\u{3040}-\u{30ff}]+/u;
const LINE_AFTER = /^(?::(\d+)(?::(\d+))?|#L(\d+)(?:-L?\d+)?)/;
const HASH_LINE = /#L\d+(?:-L?\d+)?$/;
// Like TOKEN_RE, but () and （） stay inside: "/Users/a/檔案（一）.md".
const PTOKEN_RE = /[^\s,，。、；;:：「」"'`<>|\[\]！？!?{}《》【】“”‘’]+/g;
// Words that end a directory name containing spaces ("/Users/a/b.ts and then ..." is not one path).
const PROSE_WORD = /^(and|or|the|is|are|was|to|in|of|then|see|at|for|with|a|an|on|it|as|by|from|but|if|not|also|here|there)$/i;
const MAX_SPACED_WORDS = 6;

// One whitespace/punctuation-delimited token -> {from, to} (offsets inside the token) of its path, or null.
function pathInToken(tok) {
  if (tok.length > 500) return null; // not prose (base64 blob, minified line); also keeps the scan linear
  let from = 0;
  while (tok[from] === '*') from++;
  const lead = CJK_RUN.exec(tok.slice(from));
  if (lead) {
    const rest = tok.slice(from + lead[0].length);
    // Prose glued to the path ("請看/Users/a.ts", "修改了src/a.ts") is cut off; a CJK folder ("關卡/設計.md") is kept.
    if (/^(~\/|\/[\x21-\x7e]|[A-Za-z0-9_.][^/]*\/)/.test(rest)) from += lead[0].length;
  }
  const s = tok.slice(from).replace(/[.*]+$/, '');
  if (!s || s.includes('*') || s.includes('://') || '-@'.includes(s[0])) return null;
  const rooted = s.startsWith('/') || s.startsWith('~/');
  // The path ends at the last ".ext" that is followed by nothing or by non-ASCII (CJK text glued to it): "a.test.ts已修改".
  let end = -1;
  for (const m of s.matchAll(/\.[A-Za-z0-9]{1,10}/g)) {
    const e = m.index + m[0].length;
    if (/[A-Za-z]/.test(m[0]) && !s.slice(e).includes('/') && (e === s.length || s.charCodeAt(e) > 127)) end = e;
  }
  const slash = s.includes('/');
  if (end < 0) {
    // Folder-less names like Makefile only count when a folder is given.
    if (!(slash && DOTLESS.test(s.slice(s.lastIndexOf('/') + 1)))) return null;
    end = s.length;
  }
  const p = s.slice(0, end);
  const parts = p.split('/').filter(Boolean);
  const base = parts[parts.length - 1] || '';
  if (!base || base.startsWith('.') || (base.includes('.') && !base.slice(0, base.lastIndexOf('.')))) return null;
  if (parts.some((x) => x.startsWith('.') && x !== '.' && x !== '..')) return null; // hidden files are never served
  if (!rooted) {
    if (slash ? HOST_DIR.test(parts[0]) : !BARE_EXT.has(base.slice(base.lastIndexOf('.') + 1).toLowerCase()) || FRAMEWORK_JS.test(base)) return null;
  }
  return { from, to: from + end };
}

/**
 * Paths in plain text: [{start, end, path, line, col}] where start..end covers the path and an optional
 * ":line[:col]" (what the user sees as the link) and path is without the suffix. Absolute, "~/" and relative
 * paths with an extension (relative: a folder or a well-known extension, so "e.g." / "Node.js" are not files).
 * Not paths: URLs, slash commands, "feat/chat-tab", hidden files.
 */
export function scanPaths(text) {
  const out = [];
  if (!text || !/[./]/.test(text)) return out;
  const clean = text.replace(URL_RE, blank);
  const push = (tok, at) => {
    const r = pathInToken(tok.replace(HASH_LINE, ''));
    if (!r) return false;
    const start = at + r.from;
    const end = at + r.to;
    const hit = { start, end, path: text.slice(start, end), line: null, col: null };
    const suffix = LINE_AFTER.exec(clean.slice(end));
    if (suffix) { hit.line = +(suffix[1] ?? suffix[3]); hit.col = suffix[2] ? +suffix[2] : null; hit.end = end + suffix[0].length; }
    out.push(hit);
    return true;
  };
  const toks = [...clean.matchAll(PTOKEN_RE)];
  for (let i = 0; i < toks.length; i++) {
    const m = toks[i];
    const tok = m[0];
    if (!/[()（）]/.test(tok)) {
      if (push(tok, m.index)) continue;
    } else {
      // Brackets belong to the path only when it has a folder; "(see a.ts)" and "a.ts(12)" are prose around it.
      let from = 0, to = tok.length;
      while (/[(（]/.test(tok[from] ?? '')) from++;
      for (;;) {
        const s = tok.slice(from, to), c = s[s.length - 1];
        if (c === '.' || ((c === ')' || c === '）') && (s.match(/[)）]/g) || []).length > (s.match(/[(（]/g) || []).length)) to--;
        else break;
      }
      if (tok.includes('/') && push(tok.slice(from, to), m.index + from)) continue;
      let any = false;
      for (const sub of tok.matchAll(TOKEN_RE)) any = push(sub[0], m.index + sub.index) || any;
      if (any) continue;
    }
    // "/Users/me/Library/Application Support/x/config.toml": a rooted path may hold single spaces between words.
    if (!ROOTED_DIR.test(tok.replace(CJK_PREFIX, ''))) continue;
    let prev = m;
    for (let j = i + 1; j < toks.length && j <= i + MAX_SPACED_WORDS; j++) {
      const n = toks[j];
      if (n.index !== prev.index + prev[0].length + 1 || clean[prev.index + prev[0].length] !== ' ' || PROSE_WORD.test(n[0]) || /^[(（]/.test(n[0])) break;
      prev = n;
      const joined = clean.slice(m.index, n.index + n[0].length);
      const r = pathInToken(joined.replace(HASH_LINE, ''));
      if (r && r.to > tok.length && joined.slice(r.from, r.to).split('/').every((seg) => seg.split(' ').length <= 2)) {
        push(joined, m.index);
        i = j;
        break;
      }
    }
  }
  return out;
}

/**
 * The path under a terminal cell. rows: arrays of cells ({ch, width}); line/col: the clicked cell. A row whose last
 * cell is filled hard-wraps onto the next row (which may be indented), so rows are joined before scanning.
 * -> {path, line, col} | null.
 */
export function pathAtCell(rows, line, col, columns = rows[line] ? rows[line].length : 0) {
  // A full row only continues onto the next one when its last word looks like a path (a "─────" rule does not).
  const filled = (r) => {
    const row = rows[r];
    if (!row) return false;
    let c = Math.min(columns, row.length) - 1;
    while (c > 0 && row[c].width === 0) c--; // second half of a wide character
    if (c < 0 || row[c].ch === ' ' || row[c].ch === '') return false;
    let w = '';
    for (let i = c; i >= 0 && row[i].ch !== ' '; i--) w = row[i].ch + w;
    // A word that fills (nearly) the whole row is a long file name cut in the middle, even without a "/".
    return w.includes('/') || (w.length >= columns - 8 && /^[\w.\-@+~%()（）\p{Script=Han}]+$/u.test(w) && /[A-Za-z0-9]/.test(w));
  };
  let first = line, last = line;
  while (first > 0 && line - first < 6 && filled(first - 1)) first--;
  while (last + 1 < rows.length && last - line < 6 && filled(last)) last++;
  let s = '', at = -1;
  for (let r = first; r <= last; r++) {
    const row = rows[r] || [];
    let c = 0;
    if (r > first) while (c < 8 && row[c] && row[c].ch === ' ') c++; // continuation indent
    for (; c < columns && c < row.length; c++) {
      if (r === line && c <= col) at = row[c].ch === '' ? s.length - 1 : s.length + row[c].ch.length - 1; // last character at or before the click
      s += row[c].ch;
    }
  }
  const hit = scanPaths(s).find((h) => h.start <= at && at < h.end);
  return hit ? { path: hit.path, line: hit.line, col: hit.col } : null;
}

// ---- rows ----
export function buildChatRows(items, status, pending) {
  const known = items.filter((i) => KNOWN_KINDS.has(i.kind));
  const results = new Map();
  for (const i of known) if (i.kind === 'tool_result' && i.tool_id != null) results.set(i.tool_id, i);
  // A block is a single user/text/narration/summary item or a run of thinking/tool/tool_result items.
  const blocks = [];
  for (const item of known) {
    const last = blocks[blocks.length - 1];
    if (SINGLE_KINDS.has(item.kind) || !last || SINGLE_KINDS.has(last[0].kind)) blocks.push([item]);
    else last.push(item);
  }
  const rows = [];
  blocks.forEach((group, index) => {
    const block = group[0];
    const text = block.text ?? '';
    if (block.kind === 'compactSummary') { rows.push({ type: 'summary', key: block.id + '#summary', markdown: text, timestamp: block.timestamp ?? null }); return; }
    if (block.kind === 'narration') { rows.push({ type: 'narration', key: block.id + '#narration', markdown: text }); return; }
    if (block.kind === 'user') { rows.push(userRow(block.id + '#user', text, (block.images ?? []).map(chatImagePath))); return; }
    if (block.kind === 'text') { rows.push({ type: 'assistant', key: block.id + '#text', markdown: text, files: cachedFilePaths(text, 12, 3) }); return; }
    const isLast = index === blocks.length - 1;
    const thinking = group.filter((i) => i.kind === 'thinking');
    if (thinking.length) {
      const secs = thinking.map((i) => i.seconds).filter((s) => s != null);
      rows.push({
        type: 'thinking', key: thinking[0].id + '#thinking',
        seconds: secs.length ? secs.reduce((a, b) => a + b, 0) : null,
        text: thinking.map((i) => i.text).filter((t) => t && t.trim()).join('\n\n'),
      });
    }
    const toolItems = group.filter((i) => i.kind === 'tool');
    if (!toolItems.length) return;
    const tools = toolItems.map((item) => {
      const result = item.tool_id != null ? results.get(item.tool_id) : undefined;
      const state = result ? (result.ok === false ? 'failed' : 'done')
        : isLast && status === 'working' ? 'running'
        : isLast && status === 'needs_input' ? 'waiting' : 'stopped';
      return {
        id: item.tool_id ?? item.id, name: item.name ?? '', summary: item.summary ?? '', input: item.input ?? '',
        state, result: result?.text ?? null, resultLines: result?.lines ?? 0, diff: item.diff ?? null,
      };
    });
    // The newest tool keeps its own line until the segment ends, whatever its state, so rows do not jump.
    const split = isLast && tools.length > 1;
    const listing = tools.filter((t) => !LISTING_TOOLS.has(t.name.toLowerCase())).map((t) => t.result).filter((r) => r != null).join('\n');
    // All files stay on the first row, so previews do not move when the newest tool is merged.
    rows.push({ type: 'tools', key: toolItems[0].id + '#tools', tools: split ? tools.slice(0, -1) : tools, files: cachedFilePaths(listing, 6, 2) });
    if (split) rows.push({ type: 'tools', key: toolItems[0].id + '#last', tools: [tools[tools.length - 1]], files: [] });
  });
  pending.forEach((text, i) => rows.push(userRow('pending:' + i, text, [], true)));
  return rows;
}

function userRow(key, text, images, pending = false) {
  const { text: clean, paths } = splitUploadImages(text);
  return { type: 'user', key, text: clean, pending, files: [...new Set([...paths, ...images])] };
}

export function toolLabel(tool) {
  const prefix = {
    read: '讀取檔案：', edit: '修改檔案：', multiedit: '修改檔案：', write: '修改檔案：', bash: '執行指令：', repl: '執行腳本：',
  }[tool.name.toLowerCase()] ?? '';
  const detail = (tool.summary ?? '').trim() ? tool.summary : tool.name;
  if (tool.state === 'running') return prefix ? '正在' + prefix + detail : '正在執行：' + detail;
  if (tool.state === 'waiting') return '等你許可：' + (prefix || tool.name).replace(/：+$/, '');
  return prefix + detail;
}

// ---- tool groups (web: one summary line per run of tool / thinking rows) ----
const TOOL_PHRASE = {
  bash: ['執行了', '個指令'], repl: ['執行了', '段腳本'], read: ['讀了', '個檔案'], edit: ['修改了', '個檔案'], multiedit: ['修改了', '個檔案'],
  write: ['寫了', '個檔案'], grep: ['搜尋了', '次'], glob: ['找了', '次檔案'], webfetch: ['讀了', '個網頁'], websearch: ['搜尋了', '次網路'],
  task: ['派了', '個子代理'], agent: ['派了', '個子代理'], todowrite: ['更新了', '次待辦'],
};
/** Consecutive tools / thinking rows become one {type:'group', key, rows}; other rows pass through. */
export function groupToolRows(rows) {
  const out = [];
  for (const r of rows) {
    if (r.type !== 'tools' && r.type !== 'thinking') { out.push(r); continue; }
    const last = out[out.length - 1];
    if (last && last.type === 'group') last.rows.push(r);
    else out.push({ type: 'group', key: r.key + '#group', rows: [r] });
  }
  return out;
}
/** "執行了 2 個指令、讀了 3 個檔案" (+ 進行中 / 等你許可 / n 個失敗); thinking only when there is no tool. */
export function groupSummary(rows) {
  const counts = new Map();
  let thinking = false, seconds = 0, failed = 0, running = false, waiting = false;
  for (const r of rows) {
    if (r.type === 'thinking') { thinking = true; seconds += r.seconds || 0; continue; }
    for (const t of r.tools || []) {
      const name = (t.name || '').toLowerCase();
      const k = TOOL_PHRASE[name] ? name : (t.name || '').startsWith('mcp__') ? t.name.split('__')[1] : t.name || '工具';
      const phrase = TOOL_PHRASE[k] || TOOL_PHRASE[name];
      const id = phrase ? phrase.join('') : 'other:' + k;
      const c = counts.get(id) || { phrase, k, n: 0 };
      c.n++;
      counts.set(id, c);
      if (t.state === 'failed') failed++;
      if (t.state === 'running') running = true;
      if (t.state === 'waiting') waiting = true;
    }
  }
  const parts = [...counts.values()].map((c) => (c.phrase ? c.phrase[0] + ' ' + c.n + ' ' + c.phrase[1] : '用了 ' + c.k + ' ' + c.n + ' 次'));
  if (!parts.length) parts.push(thinking && seconds ? '思考了 ' + seconds + ' 秒' : '思考過程');
  const tail = [waiting ? '等你許可' : running ? '進行中' : '', failed ? failed + ' 個失敗' : ''].filter(Boolean);
  return parts.join('、') + (tail.length ? '（' + tail.join('，') + '）' : '');
}

// ---- permission cards ----
export const PROMPT_BODY_LINES = 12;
/** A permission card whose body is folded must be expanded (read in full) before its options can be chosen. */
export const promptAnswerable = (body, expanded) => expanded || lines(body).length <= PROMPT_BODY_LINES;

const squash = (s) => s.replace(/\s+/g, '');
/** The key a card's fold state is kept under: the prompt id, or after a refused answer the old key while question and body read the same. */
export function promptFoldKey(old, oldKey, next, refused) {
  if (!next) return null;
  const same = old && next.prompt_id === old.prompt_id;
  const sameText = old && squash(next.question) === squash(old.question) && squash(next.body ?? '') === squash(old.body ?? '');
  return oldKey != null && (same || (refused && sameText)) ? oldKey : next.prompt_id;
}

// ---- models ----
const MODEL_RE = /^claude-(?:([a-z]+)-(\d+)(?:-(\d{1,2}))?|(\d+)(?:-(\d{1,2}))?-([a-z]+))(?:-\d{8})?(?:\[.*])?$/;
const cap = (s) => s.charAt(0).toUpperCase() + s.slice(1);
/** claude-opus-5-5 -> "Opus 5.5", also the old claude-3-5-sonnet-20241022 order; unknown ids stay as they are. */
export function modelLabel(id) {
  const g = MODEL_RE.exec(id);
  if (!g) return id;
  const [name, major, minor] = g[1] ? [g[1], g[2], g[3]] : [g[6], g[4], g[5]];
  return cap(name) + ' ' + major + (minor ? '.' + minor : '');
}

const MODEL_ALIASES = ['opus', 'sonnet', 'haiku', 'fable'];
const ONE_M = '[1m]';
const ONE_M_MODELS = ['opus', 'sonnet'];
/** Effort ids offered when the current model is not in a catalog; a catalog model lists its own. */
export const EFFORTS = ['low', 'medium', 'high', 'xhigh', 'max'];
const EFFORT_LABELS = { low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra', max: 'Max' };
export const effortLabel = (id) => EFFORT_LABELS[id] ?? id;
// The alias list below is what a Mac without a model catalog (or an old gateway) gets.
export const MODEL_OPTIONS = ['opus', 'opus[1m]', 'sonnet', 'haiku', 'fable'];
const noOneM = (s) => (s.endsWith(ONE_M) ? s.slice(0, -ONE_M.length) : s);

/** claude-sonnet-5-5 -> "sonnet", claude-opus-5-5[1m] -> "opus[1m]"; null for an id that is none of the four. */
export function modelAlias(id) {
  if (typeof id !== 'string') return null;
  const a = MODEL_ALIASES.find((x) => id.toLowerCase().includes(x));
  if (!a) return null;
  return id.endsWith(ONE_M) && ONE_M_MODELS.includes(a) ? a + ONE_M : a;
}

/** The model row to check; null = unknown (1M-ness of opus/sonnet cannot be read without a matching default). */
export function currentModelOption(model, defaultModel) {
  const alias = modelAlias(model);
  if (!alias) return null;
  const base = noOneM(alias);
  if (!ONE_M_MODELS.includes(base)) return base;
  return defaultModel && noOneM(defaultModel) === base ? defaultModel : null;
}
export const modelOptionLabel = (alias) => cap(noOneM(alias)) + (alias.endsWith(ONE_M) ? '（1M）' : '');

// A transcript may name a model with the 1M tag or a release date the catalog id lacks, and the other way round.
const catalogKey = (id) => noOneM(id).replace(/-\d{8}$/, '');
/** The chat.models entry id stands for, or null. */
export const currentModel = (models, id) => (id ? models.find((m) => catalogKey(m.id) === catalogKey(id)) : null) ?? null;

// ---- slash menu ----
// shortcut: Claude Code's built-in commands typed by hand; fallback for gateways without chat.commands.
export const SLASH_COMMANDS = [
  ['add-dir', '新增可存取的工作目錄'], ['agents', '管理子 agent'], ['clear', '清除對話，從頭開始'],
  ['compact', '壓縮對話只留摘要，可附上要保留的重點'], ['config', '開啟設定'], ['context', '顯示 context 用量'],
  ['copy', '把 Claude 上一則回覆複製到 Mac 剪貼簿'], ['cost', '顯示這次對話的花費與時間'],
  ['doctor', '檢查 Claude Code 的安裝與設定'], ['effort', '設定思考強度'], ['export', '匯出對話'],
  ['help', '說明與所有指令'], ['hooks', '管理 hook'], ['init', '產生這個專案的 CLAUDE.md'],
  ['mcp', '管理 MCP 伺服器'], ['memory', '編輯 CLAUDE.md 記憶檔'], ['model', '切換模型'],
  ['permissions', '管理工具權限規則'], ['plugin', '管理外掛'], ['release-notes', '看版本更新內容'],
  ['resume', '接續之前的對話'], ['review', '審查 pull request'], ['rewind', '倒回先前的對話或程式碼'],
  ['security-review', '對目前分支的修改做安全審查'], ['status', '顯示版本、模型與帳號'],
  ['statusline', '設定狀態列'], ['usage', '顯示方案用量與額度'],
].map(([name, description]) => ({ name, description }));

/** The "/" menu for draft: names starting with what follows the slash, then names containing it. */
export function slashMatches(draft, commands = SLASH_COMMANDS) {
  if (!draft.startsWith('/') || /\s/.test(draft)) return [];
  const q = draft.slice(1).toLowerCase();
  const starts = (c) => c.name.toLowerCase().startsWith(q);
  return [...commands.filter(starts), ...commands.filter((c) => !starts(c) && c.name.toLowerCase().includes(q))];
}

// ---- new Claude session ----
export const CLAUDE_ACCOUNTS = ['main', 'b', 'c', 'd'];
export const normalizeClaudeAccount = (raw) => (CLAUDE_ACCOUNTS.includes(raw) ? raw : 'main');

function normalizeCwd(raw) {
  const t = (raw ?? '').trim();
  if (!t) return null;
  return t.length > 1 ? t.replace(/\/+$/, '') || '/' : t;
}

/** Newest first, normalized, no duplicates, capped. */
export function pushRecentFolder(recent, folder, max = 10) {
  const f = normalizeCwd(folder);
  if (!f) return recent;
  return [...new Set([f, ...recent.map(normalizeCwd).filter(Boolean)])].slice(0, max);
}

/** Folders to offer: recent, then selected tab, rest of the active workspace, other workspaces. */
export function claudeCwdCandidates(workspaces, activeWorkspaceKey, selectedSurfaceId, recent = []) {
  const surf = (w) => w.surfaces ?? [];
  const isActive = (w) => (w.key ?? w.id) === activeWorkspaceKey;
  const ordered = [
    ...workspaces.flatMap(surf).filter((s) => s.id === selectedSurfaceId),
    ...workspaces.filter(isActive).flatMap(surf),
    ...workspaces.filter((w) => !isActive(w)).flatMap(surf),
  ];
  const cwds = [...recent, ...ordered.map((s) => s.cwd).filter((c) => c != null)];
  return [...new Set(cwds.map(normalizeCwd).filter(Boolean))];
}

// Wording (ours or the gateway's) that says "no answer in time" rather than "refused".
const NO_ANSWER = ['timed out', 'timeout', 'no response', 'no reply', 'no answer', 'did not respond', "didn't respond", 'not responding', 'unresponsive'];

/** message: gateway error text ("RPC Error: {json}" or plain) or a JS Error / its message. */
export function classifyClaudeStartError(message) {
  const text = String((typeof message === 'string' ? message : message?.message) ?? '').trim();
  let msg = text;
  if (text.startsWith('RPC Error:')) {
    try { msg = JSON.parse(text.slice('RPC Error:'.length).trim()).message ?? text; } catch { msg = text; }
  }
  const low = msg.toLowerCase();
  if (msg.startsWith('Working directory not found:')) return { kind: 'not_found', detail: msg.slice('Working directory not found:'.length).trim() };
  if (msg.startsWith('Working directory must be an absolute path')) return { kind: 'not_absolute', detail: '' };
  if (NO_ANSWER.some((s) => low.includes(s))) return { kind: 'timeout', detail: '' };
  if (low.includes('not connected') || low.includes('disconnected')) return { kind: 'not_connected', detail: '' };
  return { kind: 'other', detail: msg };
}

/** err: a classifyClaudeStartError result, or a raw message / Error (classified first). */
export function startErrorText(err) {
  const e = err && typeof err === 'object' && 'kind' in err ? err : classifyClaudeStartError(err);
  switch (e.kind) {
    case 'not_found': return '找不到資料夾：' + e.detail;
    case 'not_absolute': return '資料夾要寫完整路徑（以 / 或 ~ 開頭）';
    case 'timeout': return 'Mac 沒有及時回應，但分頁可能已經建立了。請先查看分頁清單，再決定是否重試。';
    case 'not_connected': return '還沒連上 Mac';
    default: return '無法啟動 Claude：' + e.detail;
  }
}
