import test from 'node:test';
import assert from 'node:assert/strict';
import { scanPaths, pathAtCell } from '../chatlogic.js';
import { kindOf, mimeOf, formatSize, decodeText, prettyJson, lineCount, errorText } from '../preview.js';
import { renderMarkdown, linkifyText } from '../markdown.js';

const paths = (s) => scanPaths(s).map((h) => h.path);
const lines = (s) => scanPaths(s).map((h) => [h.path, h.line, h.col]);

test('scanPaths: absolute, ~/ and relative paths with :line / :line:col', () => {
  assert.deepEqual(lines('改了 /Users/me/proj/src/a.ts:12:5 和 ~/notes/todo.md。'), [['/Users/me/proj/src/a.ts', 12, 5], ['~/notes/todo.md', null, null]]);
  assert.deepEqual(lines('see src/app/main.ts:42 and ./docs/a.md and ../x/b.json'), [['src/app/main.ts', 42, null], ['./docs/a.md', null, null], ['../x/b.json', null, null]]);
  assert.deepEqual(lines('(/tmp/a.log:7)'), [['/tmp/a.log', 7, null]]);
  assert.deepEqual(lines('/tmp/a.log: error'), [['/tmp/a.log', null, null]]);
  assert.deepEqual(lines('file /a/b.test.ts.'), [['/a/b.test.ts', null, null]]);
  // offsets cover the path and its :line suffix
  const t = '看 /a/b.ts:3:4 吧';
  const [h] = scanPaths(t);
  assert.equal(t.slice(h.start, h.end), '/a/b.ts:3:4');
});

test('scanPaths: CJK in names and glued to the path', () => {
  assert.deepEqual(paths('設計：/Users/me/docs/設計文件-關卡.md'), ['/Users/me/docs/設計文件-關卡.md']);
  assert.deepEqual(paths('請打開/Users/me/data/config.json。'), ['/Users/me/data/config.json']);
  assert.deepEqual(paths('已更新/Users/me/a.ts已修改'), ['/Users/me/a.ts']);
  assert.deepEqual(paths('修改了src/a.ts然後'), ['src/a.ts']);
  assert.deepEqual(paths('看 關卡/設計.md'), ['關卡/設計.md']);
  assert.deepEqual(paths('「/Users/me/關卡設計.md」'), ['/Users/me/關卡設計.md']);
  assert.deepEqual(paths('（~/a/b.png）'), ['~/a/b.png']);
});

test('scanPaths: bare names only with a well-known extension', () => {
  assert.deepEqual(paths('改 LevelEditor.ts 和 README.md'), ['LevelEditor.ts', 'README.md']);
  assert.deepEqual(paths('e.g. foo, i.e. bar, Node.js, v1.2.3, 3.14, a.b'), []);
  assert.deepEqual(paths('see Makefile'), []); // a folder-less dotless name is just a word
  assert.deepEqual(paths('/Users/me/proj/Makefile'), ['/Users/me/proj/Makefile']);
});

test('scanPaths: things that are not paths', () => {
  for (const s of [
    'https://example.com/a/b.html', 'http://x.io/a.png?x=1', 'file:///a/b.ts', 'example.com/a/b.html',
    '/clear', '/loop 5m', '/usr/bin', '/Users/me/project', 'feat/chat-tab', 'and/or', 'a/b', 'w/o', '1/2',
    '.gitignore', '~/.zshrc', '/Users/me/.claude/a.md', 'src/.hidden/a.ts', '*.ts', 'src/**/*.ts', '@types/node', '-a/b.ts',
    'user@host.com', '', '...', 'a.', 'v1.2',
  ]) assert.deepEqual(paths(s), [], JSON.stringify(s));
  assert.equal(paths('x'.repeat(2000) + '.ts').length, 0); // not prose
});

// rows of cells from strings; wide chars take two cells like the engine's grid
const wide = (cp) => cp >= 0x2e80 && cp <= 0xa4cf;
function rows(strs, cols = 80) {
  return strs.map((s) => {
    const r = [];
    for (const g of s) {
      if (wide(g.codePointAt(0))) { r.push({ ch: g, width: 2 }, { ch: '', width: 0 }); } else r.push({ ch: g, width: 1 });
    }
    while (r.length < cols) r.push({ ch: ' ', width: 1 });
    return r;
  });
}
const at = (g, line, col, cols = 80) => pathAtCell(g, line, col, cols);

test('pathAtCell: a path under the cursor, line suffix, nothing elsewhere', () => {
  const g = rows(['  已寫入 src/preview-sample.ts:12 (relative)', '', 'plain words']);
  const hit = at(g, 0, 12);
  assert.deepEqual(hit, { path: 'src/preview-sample.ts', line: 12, col: null });
  assert.equal(at(g, 0, 2), null); // on the CJK text
  assert.equal(at(g, 0, 60), null); // blank cell past the text
  assert.equal(at(g, 2, 3), null);
  assert.deepEqual(at(g, 0, 31), { path: 'src/preview-sample.ts', line: 12, col: null }); // on ":12"
  assert.equal(at(g, 0, 33), null); // the space after it
});

test('pathAtCell: wide characters share the click', () => {
  const g = rows(['設計：/a/b/關卡.md 好']);
  assert.equal(at(g, 0, 7)?.path, '/a/b/關卡.md');
  assert.equal(at(g, 0, 11)?.path, '/a/b/關卡.md'); // second cell of 關
});

test('pathAtCell: a path hard-wrapped at the last column joins the next row (also when indented)', () => {
  const full = '  → /Users/me/proj/docs/wrap/this-is-a-deliberately-long-directory-name/another-long-segment-name/wrapped-sample.txt';
  const a = full.slice(0, 80), b = full.slice(80);
  for (const indent of ['', '  ']) {
    const g = rows([a, indent + b, 'next line']);
    const want = full.trim().slice(2).trim();
    assert.equal(at(g, 0, 10)?.path, want, 'click on the first row');
    assert.equal(at(g, 1, indent.length + 3)?.path, want, 'click on the continuation row');
    assert.equal(at(g, 2, 3), null);
  }
  // not wrapped: rows that merely end near the edge do not join
  const g2 = rows(['x'.repeat(40) + ' /a/b.ts', '/c/d.md']);
  assert.equal(at(g2, 0, 42)?.path, '/a/b.ts');
  assert.equal(at(g2, 1, 2)?.path, '/c/d.md');
});

test('pathAtCell: a full-width rule above does not become part of the path', () => {
  const g = rows(['─'.repeat(80), '/Users/me/a.ts:3']);
  assert.deepEqual(at(g, 1, 5), { path: '/Users/me/a.ts', line: 3, col: null });
});

test('scanPaths: rooted paths with single spaces between segments', () => {
  const a = '/Users/me/Library/Application Support/cmux-pocket-chat/config.toml';
  assert.deepEqual(paths('設定在 ' + a + ' 裡'), [a]);
  assert.deepEqual(paths('看 /Users/a/My Docs/b.ts:12 吧'), ['/Users/a/My Docs/b.ts']);
  assert.deepEqual(lines('/Users/a/My Docs/b.ts:12:3'), [['/Users/a/My Docs/b.ts', 12, 3]]);
  assert.deepEqual(paths('~/My Notes/todo list.md'), ['~/My Notes/todo list.md']);
  assert.deepEqual(paths('請看/Users/a/My Docs/b.ts'), ['/Users/a/My Docs/b.ts']);
  const t = 'x /Users/a/My Docs/b.ts end';
  const [h] = scanPaths(t);
  assert.equal(t.slice(h.start, h.end), '/Users/a/My Docs/b.ts');
  // two paths in one line stay two
  assert.deepEqual(paths('/Users/a/b.ts /Users/c d/e.md'), ['/Users/a/b.ts', '/Users/c d/e.md']);
});

test('scanPaths: prose after / around a path is not swallowed', () => {
  assert.deepEqual(paths('/Users/a/b.ts and then'), ['/Users/a/b.ts']);
  assert.deepEqual(paths('/Users/a/b.ts and then c.md'), ['/Users/a/b.ts', 'c.md']);
  assert.deepEqual(paths('/Users/a/b.ts, c.md'), ['/Users/a/b.ts', 'c.md']);
  assert.deepEqual(paths('open /Users/a and read b.ts'), ['b.ts']);
  assert.deepEqual(paths('run /loop 5m foo.md'), ['foo.md']);
  assert.deepEqual(paths('/Users/a is the dir, see foo.ts'), ['foo.ts']);
  assert.deepEqual(paths('/Users/a/dir (see b.ts)'), ['b.ts']);
  assert.deepEqual(paths('/Users/a/one two three four.ts'), ['four.ts']); // too many words: no guess
  assert.deepEqual(paths('cd src/My Docs/b.ts'), ['Docs/b.ts']); // relative paths keep splitting at spaces
});

test('scanPaths: () and （） inside a path, #L12 / #L12-L20 suffix', () => {
  assert.deepEqual(paths('/Users/a/檔案（一）.md'), ['/Users/a/檔案（一）.md']);
  assert.deepEqual(paths('see /Users/a/app(1)/b(copy).png now'), ['/Users/a/app(1)/b(copy).png']);
  assert.deepEqual(paths('(/Users/a/b.ts)'), ['/Users/a/b.ts']);
  assert.deepEqual(paths('（/Users/a/檔案（一）.md）'), ['/Users/a/檔案（一）.md']);
  assert.deepEqual(paths('/Users/a/b.ts(12)'), ['/Users/a/b.ts']);
  assert.deepEqual(paths('(a.ts)'), ['a.ts']);
  assert.deepEqual(lines('/Users/a/b.ts#L12'), [['/Users/a/b.ts', 12, null]]);
  assert.deepEqual(lines('src/a.ts#L12-L20 ok'), [['src/a.ts', 12, null]]);
  const t = '去 /Users/a/b.ts#L12-L20。';
  const [h] = scanPaths(t);
  assert.equal(t.slice(h.start, h.end), '/Users/a/b.ts#L12-L20');
});

test('pathAtCell: spaces in a path, and a long file name wrapped without "/"', () => {
  const sp = '/Users/me/Library/Application Support/cmux/config.toml';
  const g = rows(['  → ' + sp + ' ok']);
  assert.equal(at(g, 0, 10)?.path, sp);
  assert.equal(at(g, 0, 40)?.path, sp);
  const name = 'a-very-long-file-name-without-any-slash-' + 'x'.repeat(40);
  const first = '  ' + name.slice(0, 78), rest = name.slice(78) + '.ts';
  const g2 = rows(['see', first, rest, 'next']);
  assert.equal(at(g2, 2, 3)?.path, name + '.ts');
  assert.equal(at(g2, 1, 5)?.path, name + '.ts');
  // a short word at the end of a full row does not join the next row
  const g3 = rows(['y'.repeat(70) + ' implement', 'ation.ts']);
  assert.equal(at(g3, 1, 2)?.path, 'ation.ts');
});

test('kindOf / mimeOf / formatSize', () => {
  const k = (n) => kindOf(n);
  assert.deepEqual(['a.PNG', 'a.svg', 'a.ico', 'a.bmp'].map(k), ['image', 'image', 'image', 'image']);
  assert.deepEqual(['a.mp4', 'a.m4v', 'a.mov', 'a.webm'].map(k), ['video', 'video', 'video', 'video']);
  assert.deepEqual(['a.mp3', 'a.wav', 'a.m4a', 'a.ogg'].map(k), ['audio', 'audio', 'audio', 'audio']);
  assert.equal(k('a.pdf'), 'pdf');
  assert.deepEqual(['a.ts', 'a.md', 'a.log', 'Makefile', 'Dockerfile', 'x.yml', 'a.rs'].map(k), Array(7).fill('text'));
  assert.deepEqual(['a.bin', 'a.dat', 'noext', '.env', 'a.zip'].map(k), Array(5).fill('auto'));
  assert.equal(mimeOf('x.mov'), 'video/quicktime');
  assert.equal(mimeOf('x.svg'), 'image/svg+xml');
  assert.equal(mimeOf('x.bin'), 'application/octet-stream');
  assert.deepEqual([0, 1023, 1024, 1536, 1048576, 100 * 1048576].map(formatSize), ['0 B', '1023 B', '1.0 KB', '1.5 KB', '1.0 MB', '100 MB']);
});

test('decodeText: UTF-8, NUL means binary, a cut multibyte tail is tolerated only when truncated', () => {
  const enc = (s) => new TextEncoder().encode(s);
  assert.equal(decodeText(enc('héllo 完成\n')), 'héllo 完成\n');
  assert.equal(decodeText(new Uint8Array([104, 0, 105])), null);
  assert.equal(decodeText(new Uint8Array([0xff, 0xfe, 0x41])), null);
  const cut = enc('ab完').subarray(0, 4); // "ab" + 2 of 3 bytes
  assert.equal(decodeText(cut, true), 'ab');
  assert.equal(decodeText(cut, false), null);
  assert.equal(decodeText(enc('')), '');
});

test('prettyJson / lineCount / errorText', () => {
  assert.equal(prettyJson('{"a":[1,2]}'), '{\n  "a": [\n    1,\n    2\n  ]\n}');
  assert.equal(prettyJson('{oops'), null);
  assert.deepEqual(['', 'a', 'a\n', 'a\nb', 'a\n\n', '\n'].map(lineCount), [1, 1, 1, 2, 2, 1]);
  assert.match(errorText(new Error('file not accessible')), /讀不到/);
  assert.match(errorText(new Error('file too large')), /太大/);
  assert.match(errorText(new Error('file changed')), /變動/);
  assert.match(errorText(new Error('timeout')), /逾時/);
  assert.match(errorText(new Error('檔案在下載途中變動了')), /變動/);
  assert.match(errorText(new Error('weird')), /讀取失敗/);
});

// --- markdown / plain-text linking, with the same tiny fake DOM as markdown.test.mjs ---
const text = (t) => ({ nodeType: 3, text: t, get textContent() { return this.text; } });
function element(tag) {
  return {
    nodeType: 1, tag, attrs: {}, childNodes: [],
    appendChild(c) { if (c.nodeType === 11) { this.childNodes.push(...c.childNodes); c.childNodes = []; } else this.childNodes.push(c); return c; },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; },
    set className(v) { this.attrs.class = v; },
    get textContent() { return this.childNodes.map((c) => c.textContent).join(''); },
    set textContent(v) { this.childNodes = [text(String(v))]; },
  };
}
const doc = { createElement: element, createTextNode: text, createDocumentFragment() { const f = element('#frag'); f.nodeType = 11; return f; } };
const links = (n) => n.childNodes.flatMap((c) => (c.nodeType === 1 ? [...(c.tag === 'a' && c.attrs['data-path'] ? [c] : []), ...links(c)] : []));
const info = (n) => links(n).map((a) => [a.attrs['data-path'], a.attrs['data-line'] ?? null, a.textContent]);

test('markdown links plain-text paths, code spans keep :line, links in links are not nested', () => {
  const pathOf = (raw) => (/\.\w+(:\d+)?$/.test(raw) ? raw.replace(/:\d+$/, '') : null);
  const f = renderMarkdown('- 程式：/a/b.ts:12:5\n- 看 `src/x.ts:9` 和 docs/n.md，**/c/d.json**\n- [說明 /e/f.md](/e/f.md)', { doc, pathOf, scan: scanPaths });
  assert.deepEqual(info(f), [['/a/b.ts', '12', '/a/b.ts:12:5'], ['src/x.ts', '9', 'src/x.ts:9'], ['docs/n.md', null, 'docs/n.md'], ['/c/d.json', null, '/c/d.json'], ['/e/f.md', null, '說明 /e/f.md']]);
  const plain = linkifyText('output: /tmp/o.log:3\nnot https://x.io/a.html', { doc, scan: scanPaths });
  assert.deepEqual(info(plain), [['/tmp/o.log', '3', '/tmp/o.log:3']]);
  assert.equal(plain.textContent, 'output: /tmp/o.log:3\nnot https://x.io/a.html');
});
