import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { renderMarkdown } from '../markdown.js';

// --- tiny fake DOM ---
const text = (t) => ({ nodeType: 3, text: t, get textContent() { return this.text; } });
function element(tag) {
  return {
    nodeType: 1, tag, attrs: {}, childNodes: [],
    appendChild(c) {
      if (c.nodeType === 11) { this.childNodes.push(...c.childNodes); c.childNodes = []; } else this.childNodes.push(c);
      return c;
    },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; },
    get className() { return this.attrs.class ?? ''; },
    set className(v) { this.attrs.class = v; },
    get textContent() { return this.childNodes.map((c) => c.textContent).join(''); },
    set textContent(v) { this.childNodes = [text(String(v))]; },
  };
}
const doc = {
  createElement: element,
  createTextNode: text,
  createDocumentFragment() { const f = element('#frag'); f.nodeType = 11; return f; },
};
const esc = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
const ser = (n) => n.nodeType === 3 ? esc(n.text)
  : (n.nodeType === 11 ? '' : '<' + n.tag + Object.entries(n.attrs).map(([k, v]) => ' ' + k + '="' + esc(v) + '"').join('') + '>') +
    n.childNodes.map(ser).join('') + (n.nodeType === 11 ? '' : '</' + n.tag + '>');
const all = (n) => n.childNodes.flatMap((c) => (c.nodeType === 1 ? [c, ...all(c)] : []));
const md = (s, opts) => renderMarkdown(s, { doc, ...opts });
const html = (s, opts) => ser(md(s, opts));
const tags = (s, tag, opts) => all(md(s, opts)).filter((e) => e.tag === tag);

const ALLOWED = new Set('p br h1 h2 h3 h4 h5 h6 pre code ul ol li blockquote hr table thead tbody tr th td strong em del a span'.split(' '));

test('source never uses HTML sinks', () => {
  const src = readFileSync(new URL('../markdown.js', import.meta.url), 'utf8');
  for (const bad of ['innerHTML', 'outerHTML', 'insertAdjacentHTML', 'document.write', 'eval(']) assert.ok(!src.includes(bad), bad);
});

test('headings and paragraphs', () => {
  assert.equal(html('# 標題\n## 二級 ##\n####### 七'), '<h1>標題</h1><h2>二級</h2><p>####### 七</p>');
  assert.equal(html('第一行\n第二行\n\n第二段'), '<p>第一行<br></br>第二行</p><p>第二段</p>');
});

test('fenced code stays literal', () => {
  assert.equal(html('```js\n<b>x</b>\n**no**\n```\n後面'),
    '<pre><code class="lang-js">&lt;b&gt;x&lt;/b&gt;\n**no**</code></pre><p>後面</p>');
  assert.equal(html('~~~\na\nb'), '<pre><code>a\nb</code></pre>');
  assert.equal(tags('```x" onclick=1\ncode\n```', 'code')[0].className, 'lang-x');
});

test('nested and ordered lists', () => {
  assert.equal(html('- a\n  - b\n  - c\n- d'), '<ul><li>a<ul><li>b</li><li>c</li></ul></li><li>d</li></ul>');
  assert.equal(html('3. x\n4) y'), '<ol start="3"><li>x</li><li>y</li></ol>');
  assert.equal(html('1. 一\n   - 子\n2. 二'), '<ol><li>一<ul><li>子</li></ul></li><li>二</li></ol>');
  assert.equal(html('- [ ] todo'), '<ul><li>[ ] todo</li></ul>');
  assert.equal(html('文字\n- 項目'), '<p>文字</p><ul><li>項目</li></ul>');
});

test('blockquote and hr', () => {
  assert.equal(html('> 引用 **粗**\n> - 項'), '<blockquote><p>引用 <strong>粗</strong></p><ul><li>項</li></ul></blockquote>');
  for (const h of ['---', '***', '___', '- - -']) assert.equal(html(h), '<hr></hr>');
});

test('table', () => {
  assert.equal(html('| 名稱 | 值 |\n|:--|--:|\n| **a** | `b` |\n| c |'),
    '<table><thead><tr><th align="left">名稱</th><th align="right">值</th></tr></thead>' +
    '<tbody><tr><td align="left"><strong>a</strong></td><td align="right"><code>b</code></td></tr>' +
    '<tr><td align="left">c</td><td align="right"></td></tr></tbody></table>');
  assert.equal(tags('a | b\nplain', 'table').length, 0);
});

test('inline formatting', () => {
  assert.equal(html('**粗** __粗2__ *斜* _斜2_ ~~刪~~ ***both***'),
    '<p><strong>粗</strong> <strong>粗2</strong> <em>斜</em> <em>斜2</em> <del>刪</del> <strong><em>both</em></strong></p>');
  assert.equal(html('snake_case_name 與 a * b * c'), '<p>snake_case_name 與 a * b * c</p>');
  assert.equal(html('`` a`b `` 和 `x`'), '<p><code>a`b</code> 和 <code>x</code></p>');
  assert.equal(html('\\*not\\* \\# \\x'), '<p>*not* # \\x</p>');
  assert.equal(html('**未結束'), '<p>**未結束</p>');
});

test('hostile html is text', () => {
  assert.equal(html('<script>alert(1)</script>'), '<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>');
  assert.equal(tags('<script>alert(1)</script>', 'script').length, 0);
  const el = md('<img src=x onerror=alert(1)>');
  assert.equal(all(el).filter((e) => e.tag === 'img').length, 0);
  assert.ok(all(el).every((e) => Object.keys(e.attrs).every((k) => !k.startsWith('on'))));
  assert.match(ser(el), /&lt;img src=x onerror=alert\(1\)&gt;/);
});

test('only http(s) links get an href', () => {
  for (const s of ['[點我](javascript:alert(1))', '[x]( JaVaScRiPt:alert(1))', '[x](data:text/html,<script>)',
    '<javascript:alert(1)>', '[x](vbscript:a)', '[x](file:///etc/passwd)', '[x](/rel)', '[x](mailto:a@b.c)']) {
    assert.equal(tags(s, 'a').length, 0, s);
  }
  assert.match(html('[點我](javascript:alert(1))'), /^<p>點我/);
  const [a] = tags('[ok](https://example.com/a?b=1)', 'a');
  assert.equal(a.getAttribute('href'), 'https://example.com/a?b=1');
  assert.equal(a.getAttribute('target'), '_blank');
  assert.match(a.getAttribute('rel'), /noopener/);
  assert.equal(a.textContent, 'ok');
  assert.equal(tags('[x](HTTP://EXAMPLE.com)', 'a').length, 1);
});

test('autolinks and bare urls', () => {
  assert.equal(tags('<https://a.b/c>', 'a')[0].getAttribute('href'), 'https://a.b/c');
  const cases = { '見 https://a.b/c.': 'https://a.b/c', '(https://a.b/c)': 'https://a.b/c', 'http://a.b/c，然後': 'http://a.b/c', '網址https://x.y。': 'https://x.y' };
  for (const [s, url] of Object.entries(cases)) assert.equal(tags(s, 'a')[0].getAttribute('href'), url, s);
  assert.equal(tags('[https://a.b](https://c.d)', 'a').length, 1);
  assert.equal(tags('xhttps://a.b', 'a').length, 0);
});

test('url attribute values are set verbatim via setAttribute', () => {
  const [a] = tags('[x](https://e.com/a"b\'c<d>&e=1)', 'a');
  assert.equal(a.getAttribute('href'), 'https://e.com/a"b\'c<d>&e=1');
  assert.ok(!ser(a).includes('<d>'));
  assert.equal(Object.keys(a.attrs).sort().join(), 'href,rel,target');
});

test('images never load', () => {
  assert.equal(html('![貓](https://x.y/c.png)'), '<p>[圖片：貓]</p>');
  assert.equal(tags('![a](javascript:1) ![b](http://x/y.png)', 'img').length, 0);
});

test('pathOf makes file links', () => {
  const pathOf = (raw) => (/^[\w./-]+\.\w+$/.test(raw) ? '/repo/' + raw : null);
  const [a] = tags('看 `src/a.js` 和 `foo`', 'a', { pathOf });
  assert.equal(a.className, 'file-link');
  assert.equal(a.getAttribute('data-path'), '/repo/src/a.js');
  assert.equal(a.getAttribute('href'), '#');
  assert.equal(a.textContent, 'src/a.js');
  assert.equal(tags('看 `src/a.js` 和 `foo`', 'a', { pathOf }).length, 1);
  const [b] = tags('[檔案](docs/b.md) [bad](javascript:x.js)', 'a', { pathOf });
  assert.equal(b.getAttribute('data-path'), '/repo/docs/b.md');
  assert.equal(b.textContent, '檔案');
  assert.equal(tags('[bad](javascript:x.js)', 'a', { pathOf }).length, 0);
  assert.equal(tags('[ok](https://a.b/c.js)', 'a', { pathOf })[0].getAttribute('href'), 'https://a.b/c.js');
});

test('artifactOf adds a pin button after matching links only', () => {
  const u = 'https://claude.ai/artifact/8eEnrxVLz91CTy8NyQCYyf';
  const artifactOf = (url) => (url === u ? url : null);
  const [b] = tags('做好了：[盤點表](' + u + ') 和 [別的](https://a.b)', 'button', { artifactOf });
  assert.deepEqual(b.attrs, { class: 'artifact-pin', type: 'button', 'data-artifact': u, 'data-title': '盤點表' });
  assert.equal(tags('[別的](https://a.b)', 'button', { artifactOf }).length, 0);
  // bare and <auto> links have no title of their own; tables and lists get the button too
  for (const s of [u, '<' + u + '>', '- 看 ' + u + '。', '| a |\n|---|\n| ' + u + ' |']) {
    const found = tags(s, 'button', { artifactOf });
    assert.equal(found.length, 1, s);
    assert.equal(found[0].getAttribute('data-title'), null, s);
  }
  assert.equal(tags('[x](' + u + ')', 'button').length, 0);
  assert.equal(tags('`' + u + '`', 'button', { artifactOf }).length, 0);
});

test('every element is allowlisted', () => {
  const sample = [
    '# h\n\npara\nline <b>x</b>', '- a\n  1. b\n> q\n---', '| a | b |\n|---|---|\n| 1 | 2 |',
    '```js\ncode\n```', '**b** *i* ~~d~~ [l](https://x.y) <https://z.z> https://w.w ![i](u)',
  ].join('\n\n');
  const els = all(md(sample));
  assert.ok(els.length > 20);
  for (const e of els) assert.ok(ALLOWED.has(e.tag), e.tag);
});

test('performance on large and pathological input', () => {
  const big = '段落 **粗** 和 `code` 與 [連結](https://a.b) https://c.d\n- 項目\n  - 子項\n\n'.repeat(6000);
  const inputs = {
    big, stars: '*'.repeat(200000), starsSp: '*a '.repeat(60000), under: '_a '.repeat(60000), tildes: '~~a '.repeat(60000),
    brackets: '['.repeat(200000), bracketsClose: '['.repeat(100000) + ']'.repeat(100000), links: '[a](('.repeat(50000),
    ticks: '`'.repeat(200000), ticksVar: '` ``'.repeat(30000), lt: '<'.repeat(200000),
    quotes: '> '.repeat(100000), nest: '- '.repeat(100000), bangs: '![a]'.repeat(40000), pipes: '|a'.repeat(50000) + '\n' + '|-'.repeat(50000),
    h: 'h'.repeat(200000), spaces: '# ' + ' '.repeat(200000) + '#',
  };
  assert.ok(inputs.big.length >= 200000);
  for (const [name, s] of Object.entries(inputs)) {
    const t = performance.now();
    md(s);
    const ms = performance.now() - t;
    // 1 s still catches quadratic blow-ups; 200 ms flaked under machine load.
    assert.ok(ms < 1000, name + ' took ' + ms.toFixed(0) + 'ms');
  }
});

test('balanced parentheses stay inside the link destination', () => {
  const f = md('[點我](javascript:alert(1)) 後面');
  assert.equal(tags('[點我](javascript:alert(1))', 'a').length, 0);
  assert.equal(ser(f).includes(')'), false);
  const a = tags('[wiki](https://en.wikipedia.org/wiki/Foo_(bar))', 'a')[0];
  assert.equal(a.getAttribute('href'), 'https://en.wikipedia.org/wiki/Foo_(bar)');
  const t0 = Date.now();
  md('[a]('.repeat(20000) + '('.repeat(20000));
  assert.ok(Date.now() - t0 < 500);
});
