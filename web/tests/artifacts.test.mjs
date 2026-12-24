import test from 'node:test';
import assert from 'node:assert/strict';
import { isArtifactUrl, parseArtifacts, filterArtifacts, pinnedArtifacts, relativeTime, pinErrorText } from '../artifacts.js';

const U = 'https://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p';
const V = 'https://claude.ai/artifact/WorkerArtifact00000001';
const BAD = [
  'http://claude.ai/artifact/TvHjfGudSVj9Kzh58uZn5p', 'https://claude.ai.evil.com/artifact/TvHjfGudSVj9Kzh58uZn5p',
  'https://claudexai/artifact/TvHjfGudSVj9Kzh58uZn5p', 'javascript:alert(1)//' + U, U + '/', U + '?a=1', U + '\n', ' ' + U,
  'https://claude.ai/artifact/short', 'https://claude.ai/artifact/' + 'a'.repeat(41), 'https://claude.ai/artifact/abc-def-ghij', null, 5,
];

test('url rule', () => {
  assert.ok(isArtifactUrl(U));
  assert.ok(isArtifactUrl('https://claude.ai/artifact/' + 'a'.repeat(10)));
  assert.ok(isArtifactUrl('https://claude.ai/artifact/' + 'a'.repeat(40)));
  for (const u of BAD) assert.ok(!isArtifactUrl(u), String(u));
});

test('parse drops bad urls and keeps titles verbatim', () => {
  for (const root of [null, undefined, {}, 'x', { artifacts: {} }]) assert.equal(parseArtifacts(root), null);
  const d = parseArtifacts({
    artifacts: [null, { url: 'javascript:alert(1)', title: 'x' }, { url: U, title: '<img src=x>', updated_at: '2026-11-28T23:40:44Z', source: 'main' }, { url: V, source: 'worker' }],
    pins: [V, 'https://evil.example/', U], scanning: true,
  });
  assert.deepEqual(d.items, [
    { url: U, title: '<img src=x>', updatedAt: '2026-11-28T23:40:44Z', worker: false },
    { url: V, title: V, updatedAt: null, worker: true },
  ]);
  assert.deepEqual(d.pins, [V, U]);
  assert.equal(d.scanning, true);
  assert.deepEqual(pinnedArtifacts(d).map((a) => a.url), [V, U]); // pin order, not list order
  assert.deepEqual(pinnedArtifacts(null), []);
});

test('filter is a case-insensitive title substring', () => {
  const items = [{ title: '共編 UX 提案' }, { title: 'worker 產的報告' }];
  assert.deepEqual(filterArtifacts(items, ' ux '), [items[0]]);
  assert.deepEqual(filterArtifacts(items, '報告'), [items[1]]);
  assert.equal(filterArtifacts(items, '  ').length, 2);
  assert.equal(filterArtifacts(items, 'zzz').length, 0);
});

test('relative time', () => {
  const now = Date.parse('2026-11-28T12:00:00Z');
  assert.equal(relativeTime('2026-11-28T11:59:30Z', now), '剛剛');
  assert.equal(relativeTime('2026-11-28T12:05:00Z', now), '剛剛'); // clock skew
  assert.equal(relativeTime('2026-11-28T11:55:00Z', now), '5 分前');
  assert.equal(relativeTime('2026-11-28T09:00:00Z', now), '3 小時前');
  assert.equal(relativeTime('2026-11-25T12:00:00Z', now), '3 天前');
  assert.equal(relativeTime(null, now), '');
  assert.equal(relativeTime('nope', now), '');
});

test('pin errors are readable', () => {
  assert.match(pinErrorText(new Error('too many pins')), /100/);
  assert.match(pinErrorText(new Error('invalid artifact url')), /有效/);
  assert.equal(pinErrorText(new Error('timeout')), '釘選失敗：timeout');
});
