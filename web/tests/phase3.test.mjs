import { test } from 'node:test';
import assert from 'node:assert/strict';
import { usageLevel, pctText, remainingText, agoText, sameLoginAliases, parseUsage, localTime } from '../usage.js';
import { parseNeedsMe, groupNeedsMe, needsMeBadge, staleLine, parseAlert, alertTitle, alertBody, keysToCancel, notifKindOf, completionText, clickable } from '../needsme.js';
import { normalize, zoomStep, DEFAULTS } from '../settings.js';
import { readFileSync } from 'node:fs';

test('usage levels / pct floor / remaining / ago (UsageLogic.kt)', () => {
  assert.equal(usageLevel(79.9), 'calm'); assert.equal(usageLevel(80), 'warn'); assert.equal(usageLevel(95), 'crit');
  assert.equal(pctText(79.9), '79%');
  const now = Date.UTC(2026, 11, 8, 10, 0);
  assert.equal(remainingText(now + 122 * 60000, now), '2h02m');
  assert.equal(remainingText(now + 26 * 3600000, now), '1d2h');
  assert.equal(remainingText(now + 5 * 60000, now), '5m');
  assert.equal(remainingText(now, now), null);
  assert.equal(agoText(now / 1000 - 300, now), '5 分');
  assert.equal(agoText(now / 1000 + 300, now), '0 分');
  assert.equal(agoText(0, now), null);
  assert.equal(agoText(null, now), null);
  assert.equal(localTime('garbage'), null);
  assert.match(localTime('2026-12-08T10:00:00Z'), /^\d\d\/\d\d \d\d:\d\d$/);
});

test('parseUsage skips junk and finds same-login accounts', () => {
  const d = parseUsage({ accounts: [
    { alias: 'b', email: 'X@a.io ', source: 'stale', five_hour: { pct: 94, resets_at: null }, scoped: [{ name: 'Fable', pct: 1 }, { pct: 3 }] },
    { alias: 'c', email: 'x@a.io', source: 'live', seven_day: { pct: 'no' } },
    7, { alias: 'd', email: '  ', source: 'none', note: '尚未登入' },
  ], burn_until: 5, error: 'e' });
  assert.equal(d.accounts.length, 3);
  assert.deepEqual(d.accounts[0].scoped, [{ name: 'Fable', win: { pct: 1, resetsAt: null } }]);
  assert.equal(d.accounts[1].sevenDay, null);
  assert.equal(d.burnUntil, null);
  assert.equal(d.error, 'e');
  assert.deepEqual(sameLoginAliases(d.accounts, d.accounts[0]), ['c']);
  assert.deepEqual(sameLoginAliases(d.accounts, d.accounts[2]), []);
  assert.deepEqual(parseUsage(null).accounts, []);
});

test('needs-me parse / group / badge / stale (NeedsMeLogic.kt)', () => {
  const s = parseNeedsMe({ updatedAt: '2026-12-09T10:00:00Z', stale: false, items: [
    { category: 'stuck', label: '卡住', kind: 'worker', cwd: '/w', surface: { id: null, title: 'w' }, workspace: { id: null, title: '/w' } },
    { category: 'waiting', label: '等你回覆', surface: { id: 'U2', title: 'B' }, workspace: { title: 'WS' }, since: '2026-12-09T10:05:00Z' },
    { category: 'waiting', surface: { id: 'U1' }, since: '2026-12-09T10:00:00Z' },
    { category: 'weird' }, { category: 'done' }, { label: 'no category' }, 'x',
  ] });
  assert.equal(s.items.length, 5); // unknown categories parse, but are never grouped
  const g = groupNeedsMe(s);
  assert.deepEqual(g.map(([t, r]) => [t, r.length]), [['等你回覆', 2], ['卡住', 1]]);
  assert.equal(g[0][1][0].surfaceId, 'U1', 'oldest first');
  assert.equal(needsMeBadge(s), '3');
  assert.equal(needsMeBadge({ ...s, stale: true }), '?');
  assert.equal(needsMeBadge({ stale: false, items: [] }), null);
  assert.equal(needsMeBadge(null), null);
  assert.equal(clickable(s.items[0]), false);
  assert.equal(clickable(s.items[1]), true);
  const now = Date.parse('2026-12-09T10:07:00Z');
  assert.equal(staleLine(s, now), null);
  assert.equal(staleLine({ ...s, stale: true }, now), '收集器停了（7 分鐘沒更新）');
  assert.equal(staleLine({ updatedAt: null, stale: true }, now), '收集器停了');
  assert.equal(alertTitle(s.items[1]), '等你回覆 · WS / B');
  assert.equal(alertTitle(s.items[0]), '卡住 · /w / w');
  assert.equal(alertBody(s.items[1], now), '已等 2 分');
  assert.equal(alertBody({ ...s.items[0], summary: '鎖住了' }, now), '/w\n鎖住了');
  assert.equal(parseNeedsMe(5), null);
});

test('alerts: keys, cancel, kinds, completion text', () => {
  const a = parseAlert({ fresh: [{ key: 'U1|waiting|t', category: 'waiting' }, { category: 'stuck' }, { key: 'k2' }], live: ['U1|waiting|t', 3] });
  assert.deepEqual(a.fresh.map(([k]) => k), ['U1|waiting|t']);
  assert.deepEqual([...a.live], ['U1|waiting|t']);
  assert.deepEqual(keysToCancel(new Set(['U1|waiting|t', 'old']), a.live), ['old']);
  const on = (k) => k !== 'long';
  assert.equal(notifKindOf('waiting', on), 'waiting');
  assert.equal(notifKindOf('long', on), null);
  assert.equal(notifKindOf('done', () => true), null);
  assert.equal(notifKindOf('completion', on), null);
  assert.equal(notifKindOf('nope', on), null);
  assert.deepEqual(completionText({ agent_kind: 'claude', body: ' 好了 ' }, 'WS › #1 a'), { title: 'WS › #1 a', body: '好了' });
  assert.deepEqual(completionText({}, 'L'), { title: 'L', body: 'Agent 任務完成' });
  assert.deepEqual(completionText({ agent_kind: 'codex' }, null), { title: 'codex 任務完成', body: '點一下打開完成的分頁' });
});

test('settings normalize + zoom step', () => {
  assert.deepEqual(normalize(null), { ...DEFAULTS, kinds: { ...DEFAULTS.kinds } });
  assert.equal(DEFAULTS.kinds.long, false);
  assert.equal(DEFAULTS.notify, false, 'never on by default: permission is asked only from the toggle');
  const s = normalize({ notify: 'yes', kinds: { long: true, done: true, bogus: true, waiting: 1 }, zoom: { size: 99 }, claudeView: 'x' });
  assert.equal(s.notify, false);
  assert.equal(s.kinds.long, true);
  assert.equal('done' in s.kinds, false, 'a stored toggle of the removed kind is dropped');
  assert.equal(s.kinds.waiting, true);
  assert.equal('bogus' in s.kinds, false);
  assert.deepEqual(s.zoom, { size: 32 });
  assert.equal(s.claudeView, 'chat');
  assert.deepEqual(normalize({ zoom: { fit: true, size: 3 } }).zoom, { fit: true });
  assert.deepEqual(zoomStep(14, 1), { size: 15 });
  assert.deepEqual(zoomStep(8, -1), { size: 8 });
});

test('phase-3 modules never use HTML sinks and never ask for permission on load', () => {
  for (const f of ['usage.js', 'needsme.js', 'dialog.js', 'settings.js', 'app.js', 'preview.js', 'files.js', 'chat.js', 'artifacts.js']) {
    const src = readFileSync(new URL('../' + f, import.meta.url), 'utf8');
    assert.ok(!/innerHTML|outerHTML|insertAdjacentHTML|document\.write|eval\(|new Function/.test(src), f + ': HTML sink');
    assert.ok(!/window\.(confirm|alert|prompt)\(|[^.\w](confirm|alert)\(/.test(src), f + ': native dialog');
  }
  const app = readFileSync(new URL('../app.js', import.meta.url), 'utf8');
  assert.equal(app.match(/requestPermission/g).length, 1, 'only in the settings toggle handler');
  assert.ok(!/terminal\.viewport/.test(app), 'the web client never reports a viewport');
});
