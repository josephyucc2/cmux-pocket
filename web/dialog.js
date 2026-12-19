// In-page confirm / prompt (never window.confirm/alert/prompt). One <dialog id="ask"> in index.html.
const $ = (id) => document.getElementById(id);

function open({ title, body, ok = '確定', danger = false, input = null }) {
  const dlg = $('ask');
  if (dlg.open) dlg.close('cancel');
  $('ask-title').textContent = title;
  $('ask-body').textContent = body || '';
  $('ask-body').classList.toggle('hidden', !body);
  const field = $('ask-input');
  field.classList.toggle('hidden', input === null);
  field.value = input ?? '';
  const okBtn = $('ask-ok');
  okBtn.textContent = ok;
  okBtn.className = danger ? 'danger' : 'primary';
  dlg.returnValue = '';
  return new Promise((resolve) => {
    dlg.addEventListener('close', () => resolve(dlg.returnValue === 'ok'), { once: true });
    dlg.showModal();
    (input === null ? $('ask-cancel') : field).focus();
    if (input !== null) field.select();
  });
}

export function initDialog() {
  $('ask-cancel').onclick = () => $('ask').close('cancel');
  $('ask-form').addEventListener('submit', (ev) => { ev.preventDefault(); $('ask').close('ok'); });
}

/** Resolves true only when the user presses the OK button. */
export const confirmDialog = (opts) => open({ ...opts, input: null });

/** Resolves the trimmed text, or null when cancelled. */
export async function promptDialog({ value = '', ...opts }) {
  return (await open({ ...opts, input: value })) ? $('ask-input').value.trim() : null;
}
