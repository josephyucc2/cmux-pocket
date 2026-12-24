// Safe Markdown -> DOM for untrusted chat text. Only createElement/createTextNode/textContent:
// raw HTML in the source is never parsed. Scanning is linear: failed closer searches are cached.

const FENCE = /^ {0,3}(`{3,}|~{3,})[ \t]*([^\s`]*)/;
const FENCE_END = /^ {0,3}(`{3,}|~{3,})[ \t]*$/;
const HEAD = /^ {0,3}(#{1,6})(?:[ \t]+(.*))?$/;
const LI = /^( *)([-*+]|\d{1,9}[.)])[ \t]+(.*)$/;
const SPECIAL = /[\\`*_~\[!<hH]/g;
const ESCAPABLE = /[!-\/:-@\[-`{-~]/;
const URL_TAIL = ".,;:!?)]}'\"*_~。，、；：！？）」』”’";
const MAX_DEPTH = 12;

const indentOf = (l) => l.length - l.trimStart().length;
const isWord = (ch) => !!ch && /[\p{L}\p{N}]/u.test(ch);
const isHr = (l) => {
  if (!/^ {0,3}[-*_]/.test(l)) return false;
  const s = l.replace(/[ \t]+/g, '');
  return s.length >= 3 && s === s[0].repeat(s.length);
};
const isFence = (l) => {
  const m = FENCE.exec(l);
  return m && !(m[1][0] === '`' && l.indexOf('`', m[0].length) >= 0) ? m : null;
};
// "http(s)://" followed by an ASCII, non-space char (CJK text right after a URL is not part of it)
const bareStart = (s, i) => {
  const h = s.substr(i, 9);
  const m = /^https?:\/\//i.exec(h);
  return !!m && h.length > m[0].length && !/[\s<>]/.test(h[m[0].length]) && h.charCodeAt(m[0].length) < 128;
};

function splitRow(line) {
  let s = line.trim();
  if (s[0] === '|') s = s.slice(1);
  if (s.endsWith('|') && !s.endsWith('\\|')) s = s.slice(0, -1);
  const out = [];
  let cur = '';
  for (let k = 0; k < s.length; k++) {
    const ch = s[k];
    if (ch === '\\' && s[k + 1] === '|') { cur += '|'; k++; }
    else if (ch === '|') { out.push(cur.trim()); cur = ''; }
    else cur += ch;
  }
  out.push(cur.trim());
  return out;
}
const isTableAt = (lines, i) => {
  if (!lines[i].includes('|') || i + 1 >= lines.length || !lines[i + 1].includes('|')) return false;
  const sep = splitRow(lines[i + 1]);
  return sep.every((c) => /^:?-+:?$/.test(c)) && sep.length === splitRow(lines[i]).length;
};
const startsBlock = (lines, i) =>
  isFence(lines[i]) || HEAD.test(lines[i]) || isHr(lines[i]) || /^ {0,3}>/.test(lines[i]) ||
  LI.test(lines[i]) || isTableAt(lines, i);

function fileLink(doc, path, line) {
  const a = doc.createElement('a');
  a.className = 'file-link';
  a.setAttribute('href', '#');
  a.setAttribute('data-path', path);
  if (line) a.setAttribute('data-line', String(line));
  return a;
}
// "src/a.ts:12:5" -> 12
const lineOf = (raw) => { const m = /(?::(\d+)(?::\d+)?|#L(\d+)(?:-L?\d+)?)\s*$/.exec(raw); return m ? +(m[1] ?? m[2]) : null; };

// Text with the paths that scan() finds turned into file links (a.file-link[data-path][data-line]).
function appendLinked(doc, parent, text, scan) {
  let at = 0;
  for (const h of scan ? scan(text) : []) {
    if (h.start > at) parent.appendChild(doc.createTextNode(text.slice(at, h.start)));
    const a = fileLink(doc, h.path, h.line);
    a.appendChild(doc.createTextNode(text.slice(h.start, h.end)));
    parent.appendChild(a);
    at = h.end;
  }
  if (at < text.length) parent.appendChild(doc.createTextNode(text.slice(at)));
}
export function linkifyText(text, { doc = globalThis.document, scan } = {}) {
  const frag = doc.createDocumentFragment();
  appendLinked(doc, frag, String(text ?? ''), scan);
  return frag;
}

function inline(src, parent, ctx, inA = false, depth = 0) {
  const doc = ctx.doc;
  const len = src.length;
  const fail = {}; // closer-search key -> smallest start index that already failed
  const nextCache = {};
  let buf = '';
  const flush = () => {
    if (!buf) return;
    buf.split('\n').forEach((p, k) => {
      if (k) parent.appendChild(doc.createElement('br'));
      if (p) appendLinked(doc, parent, p, inA ? null : ctx.scan);
    });
    buf = '';
  };
  // indexOf with a cache; callers only ask with non-decreasing "from"
  const nx = (ch, from) => {
    const c = nextCache[ch];
    if (c && from >= c.from && (c.idx === -1 || c.idx >= from)) return c.idx;
    const idx = src.indexOf(ch, from);
    nextCache[ch] = { from, idx };
    return idx;
  };
  const runEnd = (c, j) => { while (src[j] === c) j++; return j; };
  const findClose = (c, m, from) => {
    const key = c + m;
    if (key in fail && from >= fail[key]) return -1;
    let j = from;
    while ((j = src.indexOf(c, j)) !== -1) {
      const e = runEnd(c, j);
      const r = e - j;
      if (m === 1 ? r === 1 : r >= m) {
        const p = j + (m === 1 ? 0 : r - m);
        if (p > from && !/\s/.test(src[p - 1]) && !(c === '_' && isWord(src[p + m]))) return p;
      }
      j = e;
    }
    fail[key] = Math.min(fail[key] ?? Infinity, from);
    return -1;
  };
  const findTick = (n, from) => {
    const key = '`' + n;
    if (key in fail && from >= fail[key]) return -1;
    let j = from;
    while ((j = src.indexOf('`', j)) !== -1) {
      const e = runEnd('`', j);
      if (e - j === n) return j;
      j = e;
    }
    fail[key] = Math.min(fail[key] ?? Infinity, from);
    return -1;
  };
  const tryLink = (i) => {
    const cb = nx(']', i + 1);
    if (cb < 0 || cb - i > 1000 || src[cb + 1] !== '(') return null;
    let cp = nx(')', cb + 2);
    // Balanced parentheses belong to the URL: "(javascript:alert(1))" must not leave a stray ")".
    const opens = (s) => s.split('(').length - s.split(')').length;
    while (cp >= 0 && cp - cb <= 2000 && opens(src.slice(cb + 2, cp)) > 0) cp = nx(')', cp + 1);
    if (cp < 0 || cp - cb > 2000) return null;
    let url = src.slice(cb + 2, cp).trim();
    const sp = url.search(/\s/);
    if (sp > 0) url = url.slice(0, sp); // drop optional "title"
    if (url[0] === '<' && url.endsWith('>')) url = url.slice(1, -1);
    return { label: src.slice(i + 1, cb), url, end: cp + 1 };
  };
  const mkLink = (url, fill) => {
    flush();
    const a = doc.createElement('a');
    a.setAttribute('href', url);
    a.setAttribute('target', '_blank');
    a.setAttribute('rel', 'noopener noreferrer');
    fill(a);
    parent.appendChild(a);
    const artifact = ctx.artifactOf && ctx.artifactOf(url);
    if (typeof artifact !== 'string') return;
    // Stateless on purpose: the owner paints pinned / not pinned onto it.
    const pin = doc.createElement('button');
    pin.className = 'artifact-pin';
    pin.setAttribute('type', 'button');
    pin.setAttribute('data-artifact', artifact);
    if (a.textContent !== url) pin.setAttribute('data-title', a.textContent);
    parent.appendChild(pin);
  };
  const bareUrl = (url) => mkLink(url, (a) => a.appendChild(doc.createTextNode(url)));

  let i = 0;
  while (i < len) {
    SPECIAL.lastIndex = i;
    const sm = SPECIAL.exec(src);
    if (!sm) { buf += src.slice(i); break; }
    if (sm.index > i) buf += src.slice(i, sm.index);
    i = sm.index;
    const c = src[i];

    if (c === '\\') {
      if (ESCAPABLE.test(src[i + 1] || '')) { buf += src[i + 1]; i += 2; } else { buf += c; i++; }
    } else if (c === '`') {
      const e = runEnd(c, i);
      const q = findTick(e - i, e);
      if (q < 0) { buf += src.slice(i, e); i = e; continue; }
      let content = src.slice(e, q).replace(/\n/g, ' ');
      if (content.length > 1 && content[0] === ' ' && content.endsWith(' ') && content.trim()) content = content.slice(1, -1);
      flush();
      const path = ctx.pathOf && ctx.pathOf(content);
      const code = doc.createElement('code');
      code.textContent = content;
      if (typeof path === 'string' && !inA) {
        const a = fileLink(doc, path, lineOf(content));
        a.appendChild(code);
        parent.appendChild(a);
      } else parent.appendChild(code);
      i = q + (e - i);
    } else if (c === '*' || c === '_' || c === '~') {
      const e = runEnd(c, i);
      const n = e - i;
      const m = c === '~' ? (n === 2 ? 2 : 0) : n <= 3 ? n : 0;
      let q = -1;
      if (m && depth < MAX_DEPTH && e < len && !/\s/.test(src[e]) && !(c === '_' && isWord(src[i - 1]))) q = findClose(c, m, e);
      if (q < 0) { buf += src.slice(i, e); i = e; continue; }
      flush();
      const outer = doc.createElement(c === '~' ? 'del' : m === 1 ? 'em' : 'strong');
      parent.appendChild(outer);
      let target = outer;
      if (m === 3) { target = doc.createElement('em'); outer.appendChild(target); }
      inline(src.slice(e, q), target, ctx, inA, depth + 1);
      i = q + m;
    } else if (c === '[' || (c === '!' && src[i + 1] === '[')) {
      const img = c === '!';
      const L = inA && !img ? null : tryLink(img ? i + 1 : i);
      if (!L) { buf += c; i++; continue; }
      i = L.end;
      if (img) { buf += '[圖片：' + L.label + ']'; continue; }
      if (/^https?:/i.test(L.url)) {
        mkLink(L.url, (a) => inline(L.label, a, ctx, true, depth + 1));
        continue;
      }
      flush();
      const path = ctx.pathOf && ctx.pathOf(L.url);
      if (typeof path === 'string') {
        const a = fileLink(doc, path, lineOf(L.url));
        inline(L.label, a, ctx, true, depth + 1);
        parent.appendChild(a);
      } else inline(L.label, parent, ctx, inA, depth + 1);
    } else if (c === '<') {
      const gt = nx('>', i + 1);
      const inner = gt > 0 && gt - i < 2000 ? src.slice(i + 1, gt) : '';
      if (!inA && /^https?:\/\/[^\s<>]+$/i.test(inner)) { bareUrl(inner); i = gt + 1; }
      else { buf += c; i++; }
    } else if ((c === 'h' || c === 'H') && !inA && !/[A-Za-z0-9]/.test(src[i - 1] || '') && bareStart(src, i)) {
      let e = i;
      while (e < len && !/[\s<>]/.test(src[e]) && src.charCodeAt(e) < 128) e++;
      while (e > i && URL_TAIL.includes(src[e - 1])) e--;
      bareUrl(src.slice(i, e));
      i = e;
    } else { buf += c; i++; }
  }
  flush();
}

function list(lines, i, parent, ctx) {
  const n = lines.length;
  const first = LI.exec(lines[i]);
  const base = first[1].length;
  const ordered = /\d/.test(first[2][0]);
  const listEl = ctx.doc.createElement(ordered ? 'ol' : 'ul');
  const start = parseInt(first[2], 10);
  if (ordered && start !== 1) listEl.setAttribute('start', String(start));
  parent.appendChild(listEl);
  const sibling = (l) => {
    const m = LI.exec(l);
    return m && m[1].length >= base && m[1].length <= base + 1 && /\d/.test(m[2][0]) === ordered ? m : null;
  };
  while (i < n) {
    const m = sibling(lines[i]);
    if (!m) break;
    const cIndent = m[1].length + m[2].length + 1;
    const body = [m[3]];
    let j = i + 1;
    while (j < n) {
      const l = lines[j];
      if (!l.trim()) {
        let k = j;
        while (k < n && !lines[k].trim()) k++;
        if (k < n && indentOf(lines[k]) > base) { body.push(''); j = k; continue; }
        break;
      }
      const ind = indentOf(l);
      if (ind <= base) break;
      body.push(l.slice(Math.min(ind, cIndent)));
      j++;
    }
    const li = ctx.doc.createElement('li');
    listEl.appendChild(li);
    blocks(body, li, ctx, true, ctx.depth + 1);
    i = j;
    let k = i;
    while (k < n && !lines[k].trim()) k++;
    if (k > i && k < n) { if (sibling(lines[k])) i = k; else break; }
  }
  return i;
}

function table(lines, i, parent, ctx) {
  const doc = ctx.doc;
  const head = splitRow(lines[i]);
  const aligns = splitRow(lines[i + 1]).map((c) => (c[0] === ':' ? (c.endsWith(':') ? 'center' : 'left') : c.endsWith(':') ? 'right' : ''));
  const t = doc.createElement('table');
  const row = (cells, tag, section) => {
    const tr = doc.createElement('tr');
    section.appendChild(tr);
    head.forEach((_, k) => {
      const cell = doc.createElement(tag);
      if (aligns[k]) cell.setAttribute('align', aligns[k]);
      inline(cells[k] || '', cell, ctx);
      tr.appendChild(cell);
    });
  };
  const thead = doc.createElement('thead');
  const tbody = doc.createElement('tbody');
  t.appendChild(thead);
  t.appendChild(tbody);
  row(head, 'th', thead);
  i += 2;
  while (i < lines.length && lines[i].trim() && lines[i].includes('|')) row(splitRow(lines[i++]), 'td', tbody);
  parent.appendChild(t);
  return i;
}

function blocks(lines, parent, ctx, tight = false, depth = 0) {
  const doc = ctx.doc;
  const n = lines.length;
  let i = 0;
  while (i < n) {
    const line = lines[i];
    if (!line.trim()) { i++; continue; }
    if (depth >= MAX_DEPTH) {
      // pathological nesting: stop recursing, show the rest as plain text
      const p = doc.createElement('p');
      p.textContent = lines.slice(i).join('\n');
      parent.appendChild(p);
      return;
    }
    let m;
    if ((m = isFence(line))) {
      const body = [];
      i++;
      while (i < n) {
        const e = FENCE_END.exec(lines[i]);
        if (e && e[1][0] === m[1][0] && e[1].length >= m[1].length) { i++; break; }
        body.push(lines[i++]);
      }
      const pre = doc.createElement('pre');
      const code = doc.createElement('code');
      const lang = m[2].toLowerCase().replace(/[^a-z0-9_+-]/g, '');
      if (lang) code.className = 'lang-' + lang;
      code.textContent = body.join('\n');
      pre.appendChild(code);
      parent.appendChild(pre);
    } else if ((m = HEAD.exec(line))) {
      let t = (m[2] || '').trimEnd();
      let e = t.length;
      while (e > 0 && t[e - 1] === '#') e--;
      if (e < t.length && (e === 0 || /\s/.test(t[e - 1]))) t = t.slice(0, e).trimEnd();
      const h = doc.createElement('h' + m[1].length);
      inline(t, h, ctx);
      parent.appendChild(h);
      i++;
    } else if (isHr(line)) {
      parent.appendChild(doc.createElement('hr'));
      i++;
    } else if (/^ {0,3}>/.test(line)) {
      const q = [];
      while (i < n && /^ {0,3}>/.test(lines[i])) q.push(lines[i++].replace(/^ {0,3}> ?/, ''));
      const bq = doc.createElement('blockquote');
      parent.appendChild(bq);
      blocks(q, bq, ctx, false, depth + 1);
    } else if (LI.test(line)) {
      i = list(lines, i, parent, { ...ctx, depth });
    } else if (isTableAt(lines, i)) {
      i = table(lines, i, parent, ctx);
    } else {
      const p = [line.trim()];
      i++;
      while (i < n && lines[i].trim() && !startsBlock(lines, i)) p.push(lines[i++].trim());
      // tight list item: first paragraph goes straight into the <li>
      const host = tight && parent.childNodes.length === 0 ? parent : doc.createElement('p');
      inline(p.join('\n'), host, ctx);
      if (host !== parent) parent.appendChild(host);
    }
  }
}

export function renderMarkdown(text, opts = {}) {
  const doc = opts.doc || globalThis.document;
  const frag = doc.createDocumentFragment();
  const lines = String(text ?? '').split(/\r?\n/).map((l) => l.replace(/^\t+/, (t) => '    '.repeat(t.length)));
  blocks(lines, frag, { doc, pathOf: opts.pathOf, scan: opts.scan, artifactOf: opts.artifactOf });
  return frag;
}
