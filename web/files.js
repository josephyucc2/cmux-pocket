// Chunked file reads over the gateway's file.read / chat.image RPCs (thumbnails and the preview panel share them).
import { CHAT_IMAGE_PREFIX, realFilePath } from './chatlogic.js';

const CHUNK = 512 * 1024;

/**
 * Reads method(key=value) piece by piece. opts: extra (more params), limit (stop after this many bytes),
 * chunk, progress(done, size), cancelled() -> true to give up (throws "cancelled").
 * -> {blob, size, path, truncated}. Pieces of a file that changed between reads would not belong together.
 */
export async function readChunks(rpc, sid, method, key, value, opts = {}) {
  const parts = [];
  const chunk = opts.chunk || CHUNK;
  let done = 0, size = -1, mtime, mime = null, path = null;
  for (;;) {
    if (opts.cancelled && opts.cancelled()) throw new Error('cancelled');
    const want = opts.limit ? Math.min(chunk, opts.limit - done) : chunk;
    const r = await rpc(method, { surface_id: sid, [key]: value, offset: done, length: want, ...opts.extra }, 60000);
    if (typeof r?.size !== 'number') throw new Error('bad reply');
    if (size >= 0 && (r.size !== size || (mtime != null && r.mtime_ns != mtime))) throw new Error('檔案在下載途中變動了');
    if (size < 0) { mtime = r.mtime_ns; mime = r.mime || null; path = r.path || null; }
    size = r.size;
    if (done >= size) break;
    const bin = atob(r.data_base64 || '');
    if (!bin.length || done + bin.length > size) throw new Error('bad chunk');
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    parts.push(bytes);
    done += bytes.length;
    if (opts.progress) opts.progress(done, size);
    if (done >= size || (opts.limit && done >= opts.limit)) break; // no extra round trip for the end
  }
  return { blob: new Blob(parts, { type: mime || 'application/octet-stream' }), size, path, truncated: done < size };
}

/** The whole file (download mode: any type up to 100 MB); an image that only exists in the transcript comes from chat.image. */
export async function loadFile(rpc, sid, path, opts = {}) {
  const file = realFilePath(path);
  const ref = path.startsWith(CHAT_IMAGE_PREFIX) ? path.slice(CHAT_IMAGE_PREFIX.length).split('|')[0] : null;
  const fromTranscript = () => readChunks(rpc, sid, 'chat.image', 'ref', ref, opts);
  if (!file) return fromTranscript();
  try { return await readChunks(rpc, sid, 'file.read', 'path', file, { ...opts, extra: { download: true } }); }
  catch (e) { if (!ref || e.message === 'cancelled') throw e; return fromTranscript(); } // the copy in the transcript
}

/** Hands blob to the browser as a download named name. */
export function saveBlob(blob, name) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 60000);
}

// ---------- uploads (file.upload: the first chunk creates a private file in the gateway's uploads dir) ----------
export const UPLOAD_LIMIT = 200 * 1024 * 1024; // gateway MAX_UPLOAD_BYTES
export const UPLOAD_CHUNK = 1 << 20; // gateway refuses bigger chunks

function b64(bytes) {
  let s = '';
  for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
  return btoa(s);
}

/**
 * Uploads a File / Blob in 1 MB chunks -> the absolute path on the Mac. opts: name (default file.name),
 * progress(done, size), cancelled() -> true to stop (throws "cancelled"). Errors carry a Chinese message.
 */
export async function uploadFile(rpc, sid, file, opts = {}) {
  const name = opts.name || file.name || 'file';
  if (file.size > UPLOAD_LIMIT) throw new Error('超過 200 MB');
  let path = null, done = 0;
  do {
    if (opts.cancelled && opts.cancelled()) throw new Error('cancelled');
    const bytes = new Uint8Array(await file.slice(done, done + UPLOAD_CHUNK).arrayBuffer());
    let r;
    try {
      r = await rpc('file.upload', { surface_id: sid, name, data_base64: b64(bytes), ...(path ? { path } : {}) }, 60000);
    } catch (e) { throw new Error(uploadError(e)); }
    if (typeof r?.path !== 'string') throw new Error('上傳失敗');
    path = r.path;
    done += bytes.length;
    if (opts.progress) opts.progress(done, file.size);
  } while (done < file.size);
  return path;
}

/** Gateway / transport error -> Chinese text. */
export function uploadError(e) {
  const m = String((e && e.message) || e || '');
  if (/too large/.test(m) || m === '超過 200 MB') return '超過 200 MB';
  if (/timeout|timed out/i.test(m)) return '上傳逾時';
  if (/not connected|closed/i.test(m)) return '連線中斷';
  return '上傳失敗';
}

const pad = (n) => String(n).padStart(2, '0');
/** 貼上-YYYYMMDD-HHMMSS.<ext> (local time) for a pasted screenshot. */
export const pasteName = (d = new Date(), ext = 'png') =>
  '貼上-' + d.getFullYear() + pad(d.getMonth() + 1) + pad(d.getDate()) + '-' + pad(d.getHours()) + pad(d.getMinutes()) + pad(d.getSeconds()) + '.' + ext;

const rawFiles = (dt) => {
  let files = [...(dt?.files || [])];
  if (!files.length && dt?.items) files = [...dt.items].filter((i) => i.kind === 'file').map((i) => i.getAsFile()).filter(Boolean);
  return files;
};
const isUnnamedImage = (f) => (!f.name || f.name === 'image.png') && /^image\//.test(f.type);

/** Files for a paste: like transferFiles, but a lone unnamed image next to text (Excel/Word/OneNote copy) yields [] so the text is pasted. */
export function pasteFiles(dt, now) {
  const raw = rawFiles(dt);
  if (raw.length === 1 && isUnnamedImage(raw[0]) && dt.getData?.('text/plain')) return [];
  return transferFiles(dt, now);
}

/**
 * Files in a paste / drop DataTransfer ([] = plain text paste). A screenshot comes as an unnamed
 * "image.png"; it gets a 貼上-… name. Files copied in Explorer keep theirs.
 */
export function transferFiles(dt, now = new Date()) {
  return rawFiles(dt).map((f) => {
    if (!isUnnamedImage(f)) return f;
    const ext = (f.type.split('/')[1] || 'png').replace('jpeg', 'jpg').replace(/[^a-z0-9]/g, '') || 'png';
    return new File([f], pasteName(now, ext), { type: f.type, lastModified: f.lastModified });
  });
}

/** 'image' | 'video' | 'file' for a chip icon. */
export function fileKind(name, type = '') {
  if (/^image\//.test(type) || /\.(png|jpe?g|gif|webp|bmp)$/i.test(name)) return 'image';
  if (/^video\//.test(type) || /\.(mp4|m4v|mov|webm|mkv|avi)$/i.test(name)) return 'video';
  return 'file';
}

/** A path as one shell word: as-is when it only has safe characters, else single-quoted. */
export const shellQuote = (p) => (/^[\p{L}\p{N}_\-.\/,:@%+=]+$/u.test(p) ? p : "'" + p.replace(/'/g, "'\\''") + "'");
