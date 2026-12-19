// Settings stored in localStorage (not secret). No DOM at import time.
import { NOTIF_KINDS } from './needsme.js';

const KEY = 'cmuxPocket.settings';
export const DEFAULTS = Object.freeze({
  notify: false, // master switch; permission is asked only when the user turns it on
  kinds: Object.fromEntries(NOTIF_KINDS.map(([k, , on]) => [k, on])),
  whileVisible: false, // Android notifWhileForeground default
  zoom: null, // null = auto (18..11 px), {fit:true}, {size:n}
  claudeView: 'chat', // default view of Claude tabs
});

/** Merges stored values over the defaults, dropping anything malformed. */
export function normalize(raw) {
  const s = raw && typeof raw === 'object' ? raw : {};
  const kinds = { ...DEFAULTS.kinds };
  if (s.kinds && typeof s.kinds === 'object') for (const k of Object.keys(kinds)) if (typeof s.kinds[k] === 'boolean') kinds[k] = s.kinds[k];
  const z = s.zoom;
  const zoom = z && z.fit === true ? { fit: true } : z && Number.isFinite(z.size) ? { size: Math.max(8, Math.min(32, Math.round(z.size))) } : null;
  return {
    notify: s.notify === true, kinds, whileVisible: s.whileVisible === true, zoom,
    claudeView: s.claudeView === 'terminal' ? 'terminal' : 'chat',
  };
}
export function loadSettings() {
  try { return normalize(JSON.parse(localStorage.getItem(KEY) || 'null')); } catch { return normalize(null); }
}
export function saveSettings(s) { localStorage.setItem(KEY, JSON.stringify(normalize(s))); }
/** Ctrl+= / Ctrl+- step from the size in use. */
export const zoomStep = (fontSize, dir) => ({ size: Math.max(8, Math.min(32, Math.round(fontSize) + dir)) });
