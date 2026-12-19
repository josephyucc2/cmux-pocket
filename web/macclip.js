// 「傳到 Mac 剪貼簿」 dialog: host.clipboard.set with {text} or {path} of an uploaded png/jpg.
import { transferFiles, uploadFile, uploadError } from './files.js';
import { formatSize } from './preview.js';

const $ = (id) => document.getElementById(id);
const TEXT_MAX = 1 << 20;

export const isClipImage = (f) => !!f && (/^image\/(png|jpe?g)$/.test(f.type) || (!f.type && /\.(png|jpe?g)$/i.test(f.name || '')));

/** Error from host.clipboard.set / upload -> Chinese status text. */
export function clipError(e) {
  const m = String((e && e.message) || e || '');
  if (/too large/.test(m)) return '文字超過 1 MB';
  if (/path not allowed/.test(m)) return '只能傳剛上傳的 PNG / JPG';
  if (/^(上傳|連線|超過)/.test(m)) return m;
  return '無法設定 Mac 剪貼簿';
}

export function createMacClipboard({ rpc, toast, getSid }) {
  const dlg = $('macclip'), status = $('mc-status'), drop = $('mc-drop'), btns = [$('mc-send-text')];
  const dropHint = drop.textContent;
  let busy = false, url = null;
  const say = (t) => { status.textContent = t; };
  const setBusy = (b) => { busy = b; for (const x of btns) x.disabled = b; };
  const clearPreview = () => { if (url) URL.revokeObjectURL(url); url = null; drop.textContent = dropHint; };
  const done = () => { say('已複製到 Mac 剪貼簿'); toast('已複製到 Mac 剪貼簿'); };

  async function sendText() {
    if (busy) return;
    const text = $('mc-text').value;
    if (!text) return say('請先輸入文字');
    if (new Blob([text]).size > TEXT_MAX) return say('文字超過 1 MB');
    setBusy(true);
    try { await rpc('host.clipboard.set', { text }, 15000); done(); }
    catch (e) { say('複製失敗：' + clipError(e)); }
    finally { setBusy(false); }
  }

  async function sendImage(dt) {
    if (busy) return;
    const file = transferFiles(dt)[0];
    if (!file) return;
    if (!isClipImage(file)) return say('只支援 PNG / JPG 圖片');
    const sid = getSid();
    if (!sid) return say('還沒連上 Mac');
    clearPreview();
    url = URL.createObjectURL(file);
    const img = document.createElement('img');
    img.src = url; img.alt = file.name;
    const cap = document.createElement('div');
    cap.textContent = file.name + '（' + formatSize(file.size) + '）';
    drop.replaceChildren(img, cap);
    setBusy(true);
    try {
      const path = await uploadFile(rpc, sid, file, { progress: (d, n) => say('上傳中 ' + Math.round(n ? (d / n) * 100 : 100) + '%') });
      await rpc('host.clipboard.set', { path }, 15000);
      done();
    } catch (e) { say('複製失敗：' + clipError(e)); }
    finally { setBusy(false); }
  }

  $('macclip-btn').onclick = () => { say(''); dlg.showModal(); $('mc-text').focus(); };
  $('mc-send-text').onclick = sendText;
  dlg.addEventListener('close', clearPreview);
  dlg.addEventListener('paste', (ev) => {
    if (ev.target === $('mc-text')) return;
    if (transferFiles(ev.clipboardData).length) { ev.preventDefault(); sendImage(ev.clipboardData); }
  });
  const over = (on) => drop.classList.toggle('over', on);
  drop.addEventListener('dragover', (ev) => { ev.preventDefault(); over(true); });
  drop.addEventListener('dragleave', () => over(false));
  drop.addEventListener('drop', (ev) => { ev.preventDefault(); over(false); sendImage(ev.dataTransfer); });
  return { sendText, sendImage };
}
