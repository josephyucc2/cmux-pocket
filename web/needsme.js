// 「待我處理」 board + browser notifications (port of android needsme/NeedsMeLogic.kt, NotifKind.kt,
// AgentCompletionNotifications.kt, NeedsMeAlertNotifications.kt). Pure helpers first; no DOM at import time.

/** Fixed display order of the categories. */
export const NEEDS_GROUPS = [['waiting', '等你回覆'], ['stuck', '卡住'], ['done', '做完待看'], ['long', '跑太久']];
/** Notification kinds with Android's defaults (NotifKind.kt). */
export const NOTIF_KINDS = [
  ['completion', '任務完成', true], ['waiting', '等你回覆', true], ['stuck', '卡住', true],
  ['done', '做完待看', false], ['long', '跑太久', false],
];

const str = (v) => (typeof v === 'string' ? v : null);
function parseItem(io) {
  if (!io || typeof io !== 'object') return null;
  const category = str(io.category);
  if (!category) return null;
  const ws = io.workspace && typeof io.workspace === 'object' ? io.workspace : {};
  const sf = io.surface && typeof io.surface === 'object' ? io.surface : {};
  return {
    category, label: str(io.label) || '', workspaceId: str(ws.id), workspaceTitle: str(ws.title) || '',
    surfaceId: str(sf.id), surfaceTitle: str(sf.title) || '', since: str(io.since), summary: str(io.summary) || '',
    kind: str(io.kind), cwd: str(io.cwd),
  };
}
/** Worker rows have no tab to open. */
export const clickable = (item) => item.kind !== 'worker' && item.surfaceId !== null;

/** null when root is not an object; bad items are skipped. */
export function parseNeedsMe(root) {
  if (!root || typeof root !== 'object') return null;
  return {
    updatedAt: str(root.updatedAt), stale: root.stale === true,
    items: (Array.isArray(root.items) ? root.items : []).map(parseItem).filter(Boolean),
  };
}
const millisOf = (iso) => { const t = iso ? Date.parse(iso) : NaN; return Number.isFinite(t) ? t : null; };
export function waitedMinutes(since, now) {
  const t = millisOf(since);
  return t === null ? null : Math.max(0, Math.floor((now - t) / 60000));
}
/** Known groups in fixed order, empty ones omitted; oldest since first, null last. */
export function groupNeedsMe(state) {
  const key = (i) => millisOf(i.since) ?? Infinity;
  return NEEDS_GROUPS.map(([cat, title]) => [title, state.items.filter((i) => i.category === cat).sort((a, b) => key(a) - key(b))])
    .filter(([, rows]) => rows.length);
}
export function needsMeBadge(state) {
  if (!state) return null;
  if (state.stale) return '?';
  const n = state.items.filter((i) => i.category === 'waiting' || i.category === 'stuck').length;
  return n ? String(n) : null;
}
export function staleLine(state, now) {
  if (!state.stale) return null;
  const m = waitedMinutes(state.updatedAt, now);
  return m === null ? '收集器停了' : '收集器停了（' + m + ' 分鐘沒更新）';
}
/** One needsMe.alert push: newly alerted items (with their key) and every alerted key still pending. */
export function parseAlert(root) {
  if (!root || typeof root !== 'object') return null;
  const fresh = (Array.isArray(root.fresh) ? root.fresh : []).map((e) => {
    const key = e && str(e.key);
    const item = key && parseItem(e);
    return item ? [key, item] : null;
  }).filter(Boolean);
  return { fresh, live: new Set((Array.isArray(root.live) ? root.live : []).filter((k) => typeof k === 'string')) };
}
/** "等你回覆 · Coedit / TigerDragon"; worker rows have no tab, so only the workspace. */
export function alertTitle(item) {
  const where = [item.workspaceTitle, item.surfaceTitle].filter((s) => s.trim()).join(' / ');
  return [item.label, where].filter((s) => s.trim()).join(' · ');
}
export function alertBody(item, now) {
  const m = waitedMinutes(item.since, now);
  return [m === null ? null : '已等 ' + m + ' 分', item.kind === 'worker' && item.cwd && item.cwd.trim() ? item.cwd : null, item.summary.trim() ? item.summary : null]
    .filter(Boolean).join('\n');
}
/** Posted keys the gateway no longer lists as pending. */
export const keysToCancel = (posted, live) => [...posted].filter((k) => !live.has(k));
/** The kind a category is posted as, or null when unknown / off. */
export const notifKindOf = (category, enabled) => (NOTIF_KINDS.some(([k]) => k === category && k !== 'completion') && enabled(category) ? category : null);
/** Title / body of an agent.session.completed notification (label = "ws › #n title" or null). */
export function completionText(c, label) {
  const agent = (str(c.agent_kind) || '').trim() || 'Agent';
  const line = agent + ' 任務完成';
  const reply = (str(c.body) || '').trim();
  return { title: label || line, body: reply || (label ? line : '點一下打開完成的分頁') };
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined && text !== null) e.textContent = text;
  return e;
}

/**
 * Board panel #needs + notifications. deps: rpc, settings() (current settings object), findByUuid(uuid) -> surface id | null,
 * labelOf(surfaceId) -> "ws › #n title" | null, select(surfaceId), selected() -> surface id, toast(text), onChange() (re-render sidebar).
 */
export function createNeedsMe(deps) {
  const $ = (id) => document.getElementById(id);
  let state = null;
  const posted = new Map(); // needs-me key -> Notification
  const canNotify = () => typeof Notification === 'function' && Notification.permission === 'granted';
  const enabled = (kind) => { const s = deps.settings(); return s.notify && s.kinds[kind] !== false && canNotify(); };
  // Android: while the app is on screen the sidebar badge / a toast is enough, unless "notify while open" is on.
  const foreground = () => document.visibilityState === 'visible' && document.hasFocus() && !deps.settings().whileVisible;

  function post(title, body, tag, target) {
    let n;
    try { n = new Notification(title, { body, tag, lang: 'zh-TW' }); } catch { return null; }
    n.onclick = () => { window.focus(); if (target) deps.select(target); n.close(); };
    return n;
  }

  function onCompletion(c) {
    if (!c || typeof c.surface_id !== 'string') return;
    const label = deps.labelOf(c.surface_id);
    const { title, body } = completionText(c, label);
    if (foreground()) {
      if (!c.content_update && c.surface_id !== deps.selected()) deps.toast('✓ ' + (label || title) + ' 完成了');
      return;
    }
    if (!enabled('completion')) return;
    // Same tag = the gateway's content_update replaces the earlier one (Android reuses the request code).
    post(title, body, 'done:' + (c.event_id || c.surface_id), label ? c.surface_id : null);
  }

  function onAlert(data) {
    const a = parseAlert(data);
    if (!a) return;
    for (const k of keysToCancel(posted.keys(), a.live)) { try { posted.get(k).close(); } catch {} posted.delete(k); }
    if (foreground()) return;
    const now = Date.now();
    for (const [key, item] of a.fresh) {
      if (!notifKindOf(item.category, enabled)) continue;
      const target = clickable(item) ? deps.findByUuid(item.surfaceId) : null;
      const n = post(alertTitle(item), alertBody(item, now), 'needs:' + key, target);
      if (n) posted.set(key, n);
    }
  }

  function setState(s) {
    state = s;
    deps.onChange();
    render();
  }

  function render() {
    const body = $('needs-body');
    if (!body || $('needs').classList.contains('hidden')) return;
    const now = Date.now();
    const out = [];
    if (!state) { body.replaceChildren(el('div', 'muted', '讀取中…')); return; }
    const sl = staleLine(state, now);
    if (sl) out.push(el('div', 'u-bad', sl));
    const groups = groupNeedsMe(state);
    if (!groups.length) out.push(el('div', 'muted', '目前沒有需要你處理的事'));
    for (const [title, rows] of groups) {
      out.push(el('h3', 'n-group', title + '（' + rows.length + '）'));
      for (const item of rows) {
        const target = clickable(item) ? deps.findByUuid(item.surfaceId) : null;
        const r = el(target ? 'button' : 'div', 'n-item' + (target ? ' go' : ''));
        if (target) { r.type = 'button'; r.onclick = () => { deps.select(target); hide(); }; }
        const head = el('div', 'n-head');
        head.append(el('span', 'n-where', [item.workspaceTitle, item.surfaceTitle].filter((s) => s.trim()).join(' / ') || item.label));
        const m = waitedMinutes(item.since, now);
        if (m !== null) head.append(el('span', 'n-since', m + ' 分鐘前'));
        r.append(head);
        if (item.kind === 'worker' && item.cwd) r.append(el('div', 'n-cwd', item.cwd));
        if (item.summary) r.append(el('div', 'n-sum', item.summary));
        if (clickable(item) && !target) r.append(el('div', 'n-cwd', '（這個分頁不在目前的 cmux 裡）'));
        out.push(r);
      }
    }
    body.replaceChildren(...out);
  }

  function hide() { $('needs').classList.add('hidden'); }
  $('needs-close').onclick = hide;

  return {
    async load() { try { setState(parseNeedsMe(await deps.rpc('needsMe.get'))); } catch {} },
    onChanged(data) { const s = parseNeedsMe(data); if (s) setState(s); },
    onAlert, onCompletion,
    show() { $('needs').classList.remove('hidden'); render(); this.load(); },
    hide,
    get open() { return !$('needs').classList.contains('hidden'); },
    get state() { return state; },
    badge: () => needsMeBadge(state),
    /** surface uuid -> first (most urgent) category on the board. */
    categoryOf(uuid) {
      if (!state || state.stale || !uuid) return null;
      for (const [cat, title] of NEEDS_GROUPS) if (state.items.some((i) => i.category === cat && i.surfaceId === uuid)) return [cat, title];
      return null;
    },
  };
}
