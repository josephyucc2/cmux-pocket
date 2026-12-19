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
