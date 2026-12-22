import test from 'node:test';
import assert from 'node:assert/strict';
import * as L from '../chatlogic.js';

const user = (id, text) => ({ id, kind: 'user', text });
const text = (id, t) => ({ id, kind: 'text', text: t });
const think = (id, seconds, t) => ({ id, kind: 'thinking', seconds, text: t });
const tool = (id, name = 'Bash', summary = 'ls') => ({ id, kind: 'tool', tool_id: 't-' + id, name, summary, input: '{}' });
const result = (id, forTool, ok = true, t = 'out') => ({ id, kind: 'tool_result', tool_id: 't-' + forTool, ok, text: t, lines: 1 });
const types = (rows) => rows.map((r) => r.type);

test('slash menu: prefix matches then containing, closes after a word', () => {
  const cmds = ['pr-comments', 'copy', 'help', 'compact'].map((name) => ({ name, description: '' }));
  assert.deepEqual(L.slashMatches('/co', cmds).map((c) => c.name), ['copy', 'compact', 'pr-comments']);
  assert.deepEqual(L.slashMatches('/CO', cmds).map((c) => c.name), ['copy', 'compact', 'pr-comments']);
  assert.deepEqual(L.slashMatches('/', cmds), cmds);
  const co = L.slashMatches('/co').map((c) => c.name);
  assert.ok(['compact', 'copy', 'context'].every((n) => co.includes(n)) && co.every((n) => n.startsWith('co')));
  for (const d of ['', 'co', 'hi /co', '/zzz', '//co', '/compact ', '/co\n', ' /co']) assert.deepEqual(L.slashMatches(d), [], JSON.stringify(d));
});

test('file tool diff reaches the tool row and is optional', () => {
  const diff = { add: 2, del: 1, lines: [' x', '-y', '+z', '@', '+w'], more: 4 };
  const edit = { id: 'a:0', kind: 'tool', tool_id: 't1', name: 'Edit', summary: 'c.rs', input: '/a/c.rs', diff };
  const row = L.buildChatRows([edit], 'idle', [])[0];
  assert.deepEqual(row.tools[0].diff, diff);
  assert.equal(L.toolLabel(row.tools[0]), '修改檔案：c.rs');
  assert.equal(L.toolLabel({ ...row.tools[0], name: 'MultiEdit', summary: 'm.rs' }), '修改檔案：m.rs');
  assert.equal(L.buildChatRows([{ id: 'b:0', kind: 'tool', name: 'Edit', input: '{}' }], 'idle', [])[0].tools[0].diff, null);
});

test('folded prompt cannot be answered', () => {
  const long = Array.from({ length: L.PROMPT_BODY_LINES + 1 }, (_, i) => 'line ' + (i + 1)).join('\n');
  assert.equal(L.promptAnswerable(long, false), false);
  assert.equal(L.promptAnswerable(long, true), true);
  assert.equal(L.promptAnswerable(long.split('\n').slice(0, L.PROMPT_BODY_LINES).join('\n'), false), true);
  assert.equal(L.promptAnswerable('', false), true);
});

test('only a refused answer to the same question and body keeps the card open', () => {
  const prompt = (id, question = 'Do you want to proceed?', body = 'rm -r build') => ({ prompt_id: id, question, body, options: [] });
  const old = prompt('p1');
  assert.equal(L.promptFoldKey(null, null, old, false), 'p1');
  assert.equal(L.promptFoldKey(old, 'p1', prompt('p2'), false), 'p2');
  assert.equal(L.promptFoldKey(old, 'p1', prompt('p2'), true), 'p1');
  assert.equal(L.promptFoldKey(old, 'p1', prompt('p2', 'Do you want to create a.md?'), true), 'p2');
  assert.equal(L.promptFoldKey(old, 'p1', prompt('p2', undefined, 'rm -r src'), true), 'p2');
  assert.equal(L.promptFoldKey(old, 'p1', prompt('p2', 'Do you want to\n proceed?', 'rm -r\n  build'), true), 'p1');
  assert.equal(L.promptFoldKey(prompt('p2'), 'p1', prompt('p2'), false), 'p1');
  assert.equal(L.promptFoldKey(old, 'p1', null, true), null);
});

test('merge dedupes and keeps order', () => {
  const cur = [user('a', '1'), text('b', '2')];
  const out = L.mergeChatItems(cur, [text('b', '2x'), text('c', '3')], false);
  assert.deepEqual(out.map((i) => i.id), ['a', 'b', 'c']);
  assert.equal(out[1].text, '2x');
  assert.deepEqual(L.mergeChatItems(cur, [text('c', '3')], true).map((i) => i.id), ['c']);
});

test('thinking + tool + tool_result + text grouping, sums thinking, states per result', () => {
  const items = [
    user('u', 'go'), think('k1', 2, 'a'), tool('t1'), result('r1', 't1'),
    think('k2', 3, 'b'), tool('t2'), result('r2', 't2', false), text('x', 'done'),
  ];
  const rows = L.buildChatRows(items, 'idle', []);
  assert.deepEqual(types(rows), ['user', 'thinking', 'tools', 'assistant']);
  assert.deepEqual(rows.map((r) => r.key), ['u#user', 'k1#thinking', 't1#tools', 'x#text']);
  assert.equal(rows[1].seconds, 5);
  assert.equal(rows[1].text, 'a\n\nb');
  assert.deepEqual(rows[2].tools.map((t) => t.state), ['done', 'failed']);
  assert.equal(rows[2].tools[0].result, 'out');
  assert.equal(rows[2].tools[0].resultLines, 1);
  assert.deepEqual(rows[0], { type: 'user', key: 'u#user', text: 'go', pending: false, files: [] });
});

test('running last tool splits out; states depend on status', () => {
  const items = [user('u', 'go'), think('k', 1, 'x'), tool('t1'), result('r1', 't1'), tool('t2')];
  const working = L.buildChatRows(items, 'working', []);
  assert.deepEqual(types(working), ['user', 'thinking', 'tools', 'tools']);
  assert.deepEqual(working[2].tools.map((t) => t.state), ['done']);
  assert.equal(working[3].key, 't1#last');
  assert.equal(working[3].tools.length, 1);
  assert.equal(working[3].tools[0].state, 'running');
  assert.equal(working[3].tools[0].result, null);
  assert.equal(L.buildChatRows(items, 'needs_input', [])[3].tools[0].state, 'waiting');
  assert.equal(L.buildChatRows(items, 'idle', [])[3].tools[0].state, 'stopped');
});

test('compactSummary and narration are own rows; unknown kinds dropped', () => {
  const items = [
    think('k1', 1), tool('t1'),
    { id: 'c:0', kind: 'compactSummary', text: '# S', timestamp: '2026-12-04T09:43:09.885Z' },
    { id: 'n:0', kind: 'futureKind', text: 'x' },
    think('k2', 2), tool('t2'), result('r2', 't2'),
    { id: 'n', kind: 'narration', text: 'A 完成，接著做 B。' }, text('x', 'done'),
  ];
  const rows = L.buildChatRows(items, 'idle', []);
  assert.deepEqual(types(rows), ['thinking', 'tools', 'summary', 'thinking', 'tools', 'narration', 'assistant']);
  assert.deepEqual(rows[2], { type: 'summary', key: 'c:0#summary', markdown: '# S', timestamp: '2026-12-04T09:43:09.885Z' });
  assert.equal(rows[1].tools[0].state, 'stopped');
  assert.deepEqual(rows[5], { type: 'narration', key: 'n#narration', markdown: 'A 完成，接著做 B。' });
});

test('thinking without seconds is null', () => {
  assert.equal(L.buildChatRows([think('k', undefined, 'x')], 'idle', [])[0].seconds, null);
});

test('tool calls keep two lines until the segment ends', () => {
  const items = [tool('t1'), result('r1', 't1', true, 'saved /tmp/a.png')];
  const keys = new Set();
  for (let i = 2; i <= 4; i++) {
    items.push(tool('t' + i), result('r' + i, 't' + i, true, 'saved /tmp/' + i + '.png'));
    const rows = L.buildChatRows(items, 'working', []);
    keys.add(rows.map((r) => r.key).join());
    assert.equal(rows[0].files.length, items.filter((x) => x.kind === 'tool_result').length);
  }
  assert.deepEqual([...keys], ['t1#tools,t1#last']);
  assert.deepEqual(L.buildChatRows([...items, text('x', 'done')], 'working', []).map((r) => r.key), ['t1#tools', 'x#text']);
});

test('earlier unfinished tool is stopped even while working', () => {
  const rows = L.buildChatRows([tool('t1'), text('x', 'hi'), user('u', 'more'), tool('t2')], 'working', []);
  assert.equal(rows[0].tools[0].state, 'stopped');
  assert.equal(rows.at(-1).tools[0].state, 'running');
});

test('keys stay unique and stable when appending', () => {
  const base = [user('u', 'go'), think('k', 1), tool('t1'), result('r1', 't1'), tool('t2')];
  const before = L.buildChatRows(base, 'working', ['p']);
  const after = L.buildChatRows([...base, result('r2', 't2'), tool('t3'), text('x', 'hi')], 'working', []);
  assert.equal(new Set(after.map((r) => r.key)).size, after.length);
  assert.equal(new Set(before.map((r) => r.key)).size, before.length);
  const stable = before.slice(0, -1).map((r) => r.key).filter((k) => k !== 't1#last');
  assert.ok(stable.every((k) => after.map((r) => r.key).includes(k)));
});

test('pending become trailing user rows', () => {
  const rows = L.buildChatRows([user('u', 'a')], 'idle', ['p1', 'p2']);
  assert.deepEqual(rows.map((r) => r.pending), [false, true, true]);
  assert.equal(rows[1].key, 'pending:0');
});

test('tool files skip listing tools', () => {
  const items = [
    tool('t1', 'Bash'), result('r1', 't1', true, 'saved /tmp/out.png'),
    tool('t2', 'Read'), result('r2', 't2', true, 'see /tmp/skip.png'),
    text('x', 'report in docs/a.md'),
  ];
  const rows = L.buildChatRows(items, 'idle', []);
  assert.deepEqual(rows[0].files, ['/tmp/out.png']);
  assert.deepEqual(rows[1].files, ['docs/a.md']);
});

const d = (t) => L.detectFilePaths(t, 12, 3);
test('detects path forms', () => {
  assert.deepEqual(d('/a/b.PNG ~/c.jpg ./d.md e.webp'), ['/a/b.PNG', '~/c.jpg', './d.md', 'e.webp']);
  assert.deepEqual(d('產出在/tmp/圖片.png。'), ['/tmp/圖片.png']);
  assert.deepEqual(d('看 `我的 報告.md` 吧'), ['我的 報告.md']);
  assert.deepEqual(d('![x](my shot.png)'), ['my shot.png']);
  assert.deepEqual(d('在 /a/b.md:12 裡，或（/a/b.md）'), ['/a/b.md']);
  assert.deepEqual(d('**a.png**'), ['a.png']);
});

test('detects wrapped markdown paths', () => {
  assert.deepEqual(d('見 [計畫](docs/plan.md)。'), ['docs/plan.md']);
  assert.deepEqual(d('[plan](docs/plan.md#step-2) and [p](docs/plan.md "Plan")'), ['docs/plan.md']);
  assert.deepEqual(d('[n](<my notes.md>)'), ['my notes.md']);
  assert.deepEqual(d('已改成完成（`/w/STATUS.md`）。'), ['/w/STATUS.md']);
  assert.deepEqual(d('work_dir 降到 18G，STATUS.md 已改成完成。'), ['STATUS.md']);
  assert.deepEqual(d('(see a/b.md) 「c/d.txt」'), ['a/b.md']);
  assert.deepEqual(d('【x.md】《y.md》'), ['x.md', 'y.md']);
  assert.deepEqual(d('[GIT:origin/main:README.md]'), ['README.md']);
});

test('rejects non-files; limits and dedupes', () => {
  assert.deepEqual(d('see https://x.com/a.png and http://y/b.md'), []);
  assert.deepEqual(d('![](https://x.com/a.png)'), []);
  assert.deepEqual(d('rm *.png and **/x.png and `docs/*.md`'), []);
  assert.deepEqual(d('foo.md.bak a.pngx'), []);
  const t = [1, 2, 3, 4, 5].map((i) => '/i' + i + '.png').join(' ') + ' /i1.png /d1.md /d2.md /d3.md';
  assert.deepEqual(L.detectFilePaths(t, 2, 1), ['/i1.png', '/i2.png', '/d1.md']);
  assert.ok(L.isMarkdownPath('A.MD'));
});

test('prompt matching ignores attachments and image tags', () => {
  const up = '/Users/me/Library/Caches/cmux-pocket/uploads/20990101/7.jpg';
  assert.ok(L.promptMatches('好\n' + up, '[Image #1]好'));
  assert.ok(L.promptMatches('hello   there', 'hello there'));
  assert.ok(L.promptMatches(up, '[Image #1]'));
  assert.ok(L.promptMatches('long prompt text', 'prompt'));
  assert.ok(!L.promptMatches('好', '[Image #1]'));
  assert.ok(!L.promptMatches('yes', 'no'));
});

test('uploaded images move from text to thumbnails', () => {
  const up = '/x/cmux-pocket/uploads/20990101/7.jpg';
  assert.deepEqual(L.splitUploadImages('好\n' + up), { text: '好', paths: [up] });
  assert.deepEqual(L.splitUploadImages('see /x/uploads/a.md'), { text: 'see /x/uploads/a.md', paths: [] });
  const items = [{ id: 'u', kind: 'user', text: '好', images: [{ ref: 'o9:1', path: '/p/a.png' }, { ref: 'o9:2' }] }];
  const rows = L.buildChatRows(items, 'idle', ['hi\n' + up]);
  assert.deepEqual(rows[0].files, ['chat-image:o9:1|/p/a.png', 'chat-image:o9:2|']);
  assert.deepEqual(rows[1], { type: 'user', key: 'pending:0', text: 'hi', pending: true, files: [up] });
  assert.ok(L.isImagePath('chat-image:o9:2|'));
});

test('dropMatched removes the echoed prompt and flags the rest; prunePending after idle', () => {
  const p = (text) => ({ text, queued: true, sawUser: false });
  const [a, b] = [p('one'), p('two')];
  assert.deepEqual(L.dropMatched([a, b], [user('x', 'two')]), [a]);
  assert.equal(a.sawUser, false);
  assert.deepEqual(L.dropMatched([a], [user('y', 'other'), text('z', 'hi')]), [a]);
  assert.equal(a.sawUser, true);
  assert.deepEqual(L.prunePending([a], 'working'), [a]);
  assert.deepEqual(L.prunePending([a], 'idle'), []);
});

test('toolLabel', () => {
  const t = (name, state) => ({ id: 'i', name, summary: 's', input: '', state });
  assert.equal(L.toolLabel(t('Read', 'done')), '讀取檔案：s');
  assert.equal(L.toolLabel(t('Bash', 'running')), '正在執行指令：s');
  assert.equal(L.toolLabel(t('WebFetch', 'running')), '正在執行：s');
  assert.equal(L.toolLabel(t('Edit', 'waiting')), '等你許可：修改檔案');
  assert.equal(L.toolLabel(t('WebFetch', 'waiting')), '等你許可：WebFetch');
  assert.equal(L.toolLabel(t('WebFetch', 'done')), 's');
  assert.equal(L.toolLabel({ ...t('Bash', 'done'), summary: ' ' }), '執行指令：Bash');
});

test('composeMessage', () => {
  assert.equal(L.composeMessage('hi', ['/a.png', '/b.md']), 'hi\n/a.png\n/b.md');
  assert.equal(L.composeMessage('  ', ['/a.png']), '/a.png');
});

test('agentStatus and defaultChatMode', () => {
  const s = (agent_state, extra = {}) => ({ id: 's', agent_state, ...extra });
  for (const [st, want] of [['working', 'working'], ['needs_input', 'needs_input'], ['idle', 'idle'], ['busy', 'working'], ['launching', 'working'],
    ['needsInput', 'needs_input'], ['needs-input', 'needs_input'], ['ended', 'idle'], [undefined, 'unknown'], ['', 'unknown'], ['mystery', 'unknown']]) {
    assert.equal(L.agentStatus(s(st)), want, String(st));
  }
  assert.equal(L.agentStatus(s(undefined, { attention: true })), 'needs_input');
  assert.equal(L.agentStatus(s('mystery', { attention: true })), 'needs_input');
  assert.equal(L.agentStatus(s('working', { dead: true })), 'dead');
  const c = (kind, st, dead = false) => L.defaultChatMode({ agent_kind: kind, agent_state: st, dead });
  assert.ok(c('claude', 'working') && c('claude', 'idle') && c('claude', null) && c('claude', 'unrecognised'));
  assert.ok(!c('claude', 'working', true) && !c('codex', 'working') && !c(null, 'working'));
  assert.deepEqual(['working', 'needs_input', 'idle', 'dead', 'unknown'].map(L.statusLabel), ['工作中', '等你回應', '閒置', '已結束', '']);
});

test('canSendNow and composerButtons', () => {
  assert.ok(L.canSendNow('working', false, [false, true]));
  assert.ok(!L.canSendNow('working', true, [true]) && !L.canSendNow('idle', false, [true]) && !L.canSendNow('working', false, [false]));
  assert.equal(L.composerButtons(false, 'a', 0), 'send');
  assert.equal(L.composerButtons(true, ' ', 0), 'stop');
  assert.equal(L.composerButtons(true, 'a', 0), 'stop_and_send');
  assert.equal(L.composerButtons(true, '', 1), 'stop_and_send');
  assert.equal(L.composerButtons(true, '', [{}]), 'stop_and_send');
});

test('model labels, aliases and options', () => {
  for (const [id, label] of [['claude-opus-5-5', 'Opus 5.5'], ['claude-opus-5-5[1m]', 'Opus 5.5'], ['claude-haiku-4-5-20251001', 'Haiku 4.5'],
    ['claude-sonnet-4-20250514', 'Sonnet 4'], ['claude-3-5-sonnet-20241022', 'Sonnet 3.5'], ['qwen3-coder', 'qwen3-coder']]) assert.equal(L.modelLabel(id), label);
  assert.equal(L.modelAlias('claude-sonnet-5-5'), 'sonnet');
  assert.equal(L.modelAlias('claude-opus-5-5[1m]'), 'opus[1m]');
  assert.equal(L.modelAlias('gpt'), null);
  assert.equal(L.modelAlias(null), null);
  assert.deepEqual(L.MODEL_OPTIONS, ['opus', 'opus[1m]', 'sonnet', 'haiku', 'fable']);
  assert.deepEqual(L.EFFORTS, ['low', 'medium', 'high', 'xhigh', 'max']);
  assert.equal(L.currentModelOption('claude-opus-5-5', 'opus[1m]'), 'opus[1m]');
  assert.equal(L.currentModelOption('claude-opus-5-5', 'opus'), 'opus');
  assert.equal(L.currentModelOption('claude-opus-5-5', null), null);
  assert.equal(L.currentModelOption('claude-opus-5-5', 'sonnet[1m]'), null);
  assert.equal(L.currentModelOption('claude-haiku-5-5', null), 'haiku');
  assert.equal(L.modelOptionLabel('opus[1m]'), 'Opus（1M）');
  assert.equal(L.modelOptionLabel('haiku'), 'Haiku');
});

test('downloadablePath: files, not commands or URLs', () => {
  const eq = (raw, want) => assert.equal(L.downloadablePath(raw), want, JSON.stringify(raw));
  eq('/Users/me/out.zip', '/Users/me/out.zip');
  eq('~/notes/todo', '~/notes/todo');
  eq('a/b.zip', 'a/b.zip');
  eq(' build.gradle ', 'build.gradle');
  eq('src/Main.kt:42', 'src/Main.kt');
  eq('src/Main.kt:42:7', 'src/Main.kt');
  eq('/Users/me/My File.zip', '/Users/me/My File.zip');
  eq('app/(tabs)/[id].tsx', 'app/(tabs)/[id].tsx');
  for (const no of ['https://example.com/a.zip', 'localhost:3000/x.js', 'src/**/*.kt', '*.md', 'git status', 'cd a/b.sh',
    '/clear', '/loop 5m', 'feat/chat-tab', '.env', '.git/config', 'a/.ssh/id.pub', '--no-daemon',
    '@types/node.js', 'v1.2', 'src/', 'foo.bar()', 'a=b.txt', '', '~']) eq(no, null);
});

test('chat image paths', () => {
  assert.equal(L.realFilePath(L.chatImagePath({ ref: 'r1', path: '/up/a.png' })), '/up/a.png');
  assert.equal(L.realFilePath(L.chatImagePath({ ref: 'r1' })), '');
  assert.equal(L.realFilePath('a/b.zip'), 'a/b.zip');
  assert.equal(L.CHAT_IMAGE_PREFIX, 'chat-image:');
});

test('new Claude session: account, recent, candidates', () => {
  for (const a of ['main', 'b', 'c', 'd']) assert.equal(L.normalizeClaudeAccount(a), a);
  for (const bad of [null, undefined, '', 'a', 'B', 'claude-b', ' b']) assert.equal(L.normalizeClaudeAccount(bad), 'main');
  assert.deepEqual(L.CLAUDE_ACCOUNTS, ['main', 'b', 'c', 'd']);
  assert.deepEqual(L.pushRecentFolder(['/a', '/b'], ' /b/ '), ['/b', '/a']);
  assert.deepEqual(L.pushRecentFolder(['/a'], '  '), ['/a']);
  const full = Array.from({ length: 10 }, (_, i) => '/d' + (i + 1));
  const out = L.pushRecentFolder(full, '/new');
  assert.equal(out.length, 10);
  assert.equal(out[0], '/new');
  assert.equal(out[9], '/d9');

  const s = (id, cwd) => ({ id, cwd });
  const ws = (key, ...surfaces) => ({ id: key, key, name: key, surfaces });
  const w = [ws('w1', s('s1', '/a'), s('s2', '/b/')), ws('w2', s('s3', '/c'), s('s4', '/a'))];
  assert.deepEqual(L.claudeCwdCandidates(w, 'w1', 's2'), ['/b', '/a', '/c']);
  assert.deepEqual(L.claudeCwdCandidates(w, 'w2', 's3'), ['/c', '/a', '/b']);
  assert.deepEqual(L.claudeCwdCandidates(w, 'w1', 's3'), ['/c', '/a', '/b']);
  assert.deepEqual(L.claudeCwdCandidates(w, 'w1', 'nope'), ['/a', '/b', '/c']);
  assert.deepEqual(L.claudeCwdCandidates(w, null, null), ['/a', '/b', '/c']);
  assert.deepEqual(L.claudeCwdCandidates(w, 'w1', 's2', ['/c/', '/z', '/a']), ['/c', '/z', '/a', '/b']);
  const blank = [ws('w', s('1', null), s('2', '  '), s('3', ' /x// '), s('4', '/'), s('5', '/x'))];
  assert.deepEqual(L.claudeCwdCandidates(blank, 'w', null), ['/x', '/']);
});

test('classifyClaudeStartError and startErrorText', () => {
  const rpc = (m) => 'RPC Error: ' + JSON.stringify({ code: -32602, message: m });
  const k = (m) => L.classifyClaudeStartError(m);
  assert.deepEqual(k(rpc('Working directory not found: /Users/x/foo')), { kind: 'not_found', detail: '/Users/x/foo' });
  assert.equal(k(rpc('Working directory must be an absolute path: foo')).kind, 'not_absolute');
  assert.equal(k('Gateway request timed out').kind, 'timeout');
  assert.equal(k(rpc('Surface creation failed: cmux new-surface timed out after 9s')).kind, 'timeout');
  assert.equal(k(rpc('cmux gave no response')).kind, 'timeout');
  assert.equal(k('timeout').kind, 'timeout');
  assert.equal(k('Failed to send RPC request: WebSocket not connected').kind, 'not_connected');
  assert.equal(k('Gateway disconnected').kind, 'not_connected');
  assert.equal(k('disconnected').kind, 'not_connected');
  assert.deepEqual(k(rpc('boom')), { kind: 'other', detail: 'boom' });
  assert.deepEqual(k('weird text'), { kind: 'other', detail: 'weird text' });
  assert.deepEqual(k('RPC Error: {bad'), { kind: 'other', detail: 'RPC Error: {bad' });
  assert.equal(k(new Error('not connected')).kind, 'not_connected');
  assert.equal(L.startErrorText(rpc('Working directory not found: /x')), '找不到資料夾：/x');
  assert.equal(L.startErrorText('Working directory must be an absolute path'), '資料夾要寫完整路徑（以 / 或 ~ 開頭）');
  assert.equal(L.startErrorText(new Error('timeout')), 'Mac 沒有及時回應，但分頁可能已經建立了。請先查看分頁清單，再決定是否重試。');
  assert.equal(L.startErrorText('disconnected'), '還沒連上 Mac');
  assert.equal(L.startErrorText(k('boom')), '無法啟動 Claude：boom');
});

test('tool / thinking runs group into one summary line', () => {
  const tool = (name, state = 'done') => ({ name, state });
  const rows = [
    { type: 'user', key: 'u' },
    { type: 'thinking', key: 'th', seconds: 3 },
    { type: 'tools', key: 't1', tools: [tool('Bash'), tool('Read'), tool('Read')] },
    { type: 'tools', key: 't2', tools: [tool('Read', 'failed'), tool('mcp__claude-in-chrome__click'), tool('mcp__claude-in-chrome__read')] },
    { type: 'assistant', key: 'a' },
    { type: 'thinking', key: 'th2', seconds: 4 },
  ];
  const g = L.groupToolRows(rows);
  assert.deepEqual(g.map((r) => r.type), ['user', 'group', 'assistant', 'group']);
  assert.equal(g[1].key, 'th#group');
  assert.deepEqual(g[1].rows.map((r) => r.key), ['th', 't1', 't2']);
  assert.equal(L.groupSummary(g[1].rows), '執行了 1 個指令、讀了 3 個檔案、用了 claude-in-chrome 2 次（1 個失敗）');
  assert.equal(L.groupSummary(g[3].rows), '思考了 4 秒');
  assert.equal(L.groupSummary([{ type: 'thinking', seconds: null }]), '思考過程');
  assert.equal(L.groupSummary([{ type: 'tools', tools: [tool('Edit'), tool('Bash', 'running')] }]), '修改了 1 個檔案、執行了 1 個指令（進行中）');
  assert.equal(L.groupSummary([{ type: 'tools', tools: [tool('Bash', 'waiting')] }]), '執行了 1 個指令（等你許可）');
});

test('effort labels and catalog model matching', () => {
  assert.deepEqual(['low', 'medium', 'high', 'xhigh', 'max', 'ultra'].map(L.effortLabel), ['Low', 'Medium', 'High', 'Extra', 'Max', 'ultra']);
  const models = [{ id: 'claude-opus-5-6' }, { id: 'claude-haiku-4-5-20251001' }, { id: 'claude-sonnet-5-5[1m]' }];
  const hit = (id) => L.currentModel(models, id)?.id ?? null;
  assert.equal(hit('claude-opus-5-6'), 'claude-opus-5-6');
  assert.equal(hit('claude-opus-5-6[1m]'), 'claude-opus-5-6');
  assert.equal(hit('claude-opus-5-6-20261101[1m]'), 'claude-opus-5-6');
  assert.equal(hit('claude-haiku-4-5'), 'claude-haiku-4-5-20251001');
  assert.equal(hit('claude-sonnet-5-5-20261001'), 'claude-sonnet-5-5[1m]');
  assert.equal(hit('claude-opus-5'), null);
  assert.equal(hit(null), null);
  assert.equal(hit('gpt-5'), null);
});
