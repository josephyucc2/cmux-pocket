#!/usr/bin/env node
// Measures what a phone receives from a Gateway in one scenario.
// Usage: node scripts/measure-traffic.mjs --url ws://127.0.0.1:8093 --token-file F
//          --scenario terminal|chat|background --surface surface:N [--seconds 120] [--label A]
// Prints one JSON line: bytes/min and msgs/min per message kind, plus diagnostics.stats if served.
const args = Object.fromEntries(
  process.argv.slice(2).reduce((acc, a, i, all) => (a.startsWith('--') ? [...acc, [a.slice(2), all[i + 1]]] : acc), []),
);
const fs = await import('node:fs');
const { inflateSync } = await import('node:zlib');
const url = args.url ?? 'ws://127.0.0.1:8093';
const token = fs.readFileSync(args['token-file'], 'utf8').trim();
const scenario = args.scenario ?? 'terminal';
const surface = args.surface;
const seconds = Number(args.seconds ?? 120);

const ws = new WebSocket(url);
ws.binaryType = 'arraybuffer';
let nextId = 1;
const pending = new Map();
const kinds = {};
let measuring = false;
const count = (kind, bytes, raw) => {
  if (!measuring) return;
  const k = (kinds[kind] ??= { msgs: 0, bytes: 0, raw: 0 });
  k.msgs += 1;
  k.bytes += bytes;
  k.raw += raw;
};
const rpc = (method, params = {}) =>
  new Promise((resolve) => {
    const id = `m${nextId++}`;
    pending.set(id, resolve);
    ws.send(JSON.stringify({ id, method, params }));
  });

ws.onmessage = (ev) => {
  // Binary frames are zlib JSON (negotiated compression); wire bytes are what the phone downloads.
  const binary = typeof ev.data !== 'string';
  const text = binary ? inflateSync(Buffer.from(ev.data)).toString() : ev.data;
  const wire = binary ? ev.data.byteLength : Buffer.byteLength(text);
  const msg = JSON.parse(text);
  const kind = msg.event ? `event:${msg.event}` : msg.id ? 'rpc' : msg.type ?? 'other';
  count(kind, wire, Buffer.byteLength(text));
  if (msg.type === 'auth_ok') ws.dispatchEvent(new Event('authed'));
  if (msg.id && pending.has(msg.id)) {
    pending.get(msg.id)(msg);
    pending.delete(msg.id);
  }
};
await new Promise((r) => ws.addEventListener('open', r, { once: true }));
// Old gateways ignore the compression field; --no-compress measures an old app.
const auth = { type: 'auth', token, client_id: 'measure-traffic' };
if (!('no-compress' in args)) auth.compression = 'deflate';
ws.send(JSON.stringify(auth));
await new Promise((r) => ws.addEventListener('authed', r, { once: true }));

await rpc('mobile.events.subscribe', {
  topics: ['terminal.render_grid', 'mobile.sync.delta', 'workspace.tree', 'agent.session.completed'],
});
await rpc('mobile.surface.focus', { surface_id: surface, client_id: 'android-client' });
if (scenario === 'chat') {
  // Old apps keep the terminal surface focused under the chat tab; new apps also report the view.
  await rpc('mobile.client.visibility', { visible: true, view: 'chat', surface_id: surface });
  await rpc('chat.history', { surface_id: surface });
} else if (scenario === 'background') {
  await rpc('mobile.client.visibility', { visible: false });
} else {
  await rpc('mobile.client.visibility', { visible: true, view: 'terminal', surface_id: surface });
}
// Let the initial sync settle, then measure only the steady state.
await new Promise((r) => setTimeout(r, 3000));
measuring = true;
const t0 = Date.now();
await new Promise((r) => setTimeout(r, seconds * 1000));
measuring = false;
const minutes = (Date.now() - t0) / 60000;
const stats = await Promise.race([rpc('diagnostics.stats'), new Promise((r) => setTimeout(() => r(null), 3000))]);
ws.close();

const perMin = {};
let bytes = 0;
let raw = 0;
let msgs = 0;
for (const [k, v] of Object.entries(kinds)) {
  perMin[k] = { msgs_per_min: +(v.msgs / minutes).toFixed(1), bytes_per_min: Math.round(v.bytes / minutes) };
  bytes += v.bytes;
  raw += v.raw;
  msgs += v.msgs;
}
console.log(
  JSON.stringify({
    label: args.label ?? scenario,
    scenario,
    surface,
    seconds,
    bytes_per_min: Math.round(bytes / minutes),
    raw_bytes_per_min: Math.round(raw / minutes),
    msgs_per_min: +(msgs / minutes).toFixed(1),
    kinds: perMin,
    gateway_stats: stats?.result ?? null,
  }),
);
