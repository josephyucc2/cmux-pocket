// Keyboard/IME input for the hidden textarea. Port of TerminalKeyEncoder.kt. No DOM at import time.
import { pasteFiles } from "./files.js";
const ESC = "\x1b";

const BASE = {
  Enter: "\r", Backspace: "\x7f", Tab: "\t", Escape: ESC,
  ArrowUp: ESC + "[A", ArrowDown: ESC + "[B", ArrowRight: ESC + "[C", ArrowLeft: ESC + "[D",
  Home: ESC + "[H", End: ESC + "[F", Insert: ESC + "[2~", Delete: ESC + "[3~",
  PageUp: ESC + "[5~", PageDown: ESC + "[6~",
  F1: ESC + "OP", F2: ESC + "OQ", F3: ESC + "OR", F4: ESC + "OS",
  F5: ESC + "[15~", F6: ESC + "[17~", F7: ESC + "[18~", F8: ESC + "[19~",
  F9: ESC + "[20~", F10: ESC + "[21~", F11: ESC + "[23~", F12: ESC + "[24~",
};

// xterm modified forms: [prefix, final] -> ESC + "[" + prefix + ";" + p + final
const MODIFIED = {
  ArrowUp: ["1", "A"], ArrowDown: ["1", "B"], ArrowRight: ["1", "C"], ArrowLeft: ["1", "D"],
  Home: ["1", "H"], End: ["1", "F"], Insert: ["2", "~"], Delete: ["3", "~"],
  PageUp: ["5", "~"], PageDown: ["6", "~"],
  F1: ["1", "P"], F2: ["1", "Q"], F3: ["1", "R"], F4: ["1", "S"],
  F5: ["15", "~"], F6: ["17", "~"], F7: ["18", "~"], F8: ["19", "~"],
  F9: ["20", "~"], F10: ["21", "~"], F11: ["23", "~"], F12: ["24", "~"],
};

function ctrlCode(ch) {
  const u = ch.toUpperCase();
  if (u >= "A" && u <= "Z") return String.fromCharCode(u.charCodeAt(0) - 64);
  switch (u) {
    case " ": case "@": return "\x00";
    case "[": return ESC;
    case "\\": return "\x1c";
    case "]": return "\x1d";
    case "^": return "\x1e";
    case "_": return "\x1f";
    case "?": return "\x7f";
  }
  return null;
}

export function encodeKey(ev) {
  const { key, ctrlKey: ctrl, shiftKey: shift, altKey: alt } = ev;
  if (ev.metaKey) return null;
  if (ev.getModifierState?.("AltGraph")) return null; // AltGr produces a real character
  if (ctrl && shift && /^[vVcC]$/.test(key)) return null; // browser paste / copy
  const out = (text) => ({ text, kind: "key" });

  if (key in BASE) {
    const p = 1 + (shift ? 1 : 0) + (alt ? 2 : 0) + (ctrl ? 4 : 0);
    if (p === 1) return out(BASE[key]);
    if (MODIFIED[key]) return out(ESC + "[" + MODIFIED[key][0] + ";" + p + MODIFIED[key][1]);
    let seq = BASE[key];
    if (key === "Tab") seq = shift && !ctrl ? ESC + "[Z" : "\t";
    else if (key === "Backspace" && ctrl) seq = "\x08";
    return out(alt ? ESC + seq : seq);
  }

  if ([...key].length !== 1) return null; // Shift, CapsLock, Process, Dead...
  if (!ctrl && !alt) return null; // plain printable: textarea path
  let text = key;
  if (ctrl) {
    const c = ctrlCode(key);
    if (c === null) return null;
    text = c;
  }
  return out(alt ? ESC + text : text);
}

export const PASTE_WAIT = 150; // ms to wait for the paste event after a plain Ctrl+V
export const LATE_PASTE = 1000; // a paste event this soon after we gave up and sent ^V is that same Ctrl+V: drop it

export function attachInput(textarea, { send, onPaste, onFiles }) {
  let composing = false;
  let ctrlV = null; // timer: a plain Ctrl+V is waiting for its paste event
  let sentCtrlV = 0; // when the timer last sent ^V
  let committed = null; // text just sent by compositionend; swallow an echo input event
  const clear = () => { textarea.value = ""; };

  const onKeydown = (ev) => {
    if (ev.isComposing || ev.keyCode === 229) return;
    if (ev.ctrlKey && !ev.shiftKey && !ev.altKey && !ev.metaKey && /^[vV]$/.test(ev.key)) {
      // No preventDefault: the browser fires paste so we can see files; no paste -> still send ^V (Claude Code reads the Mac clipboard)
      clearTimeout(ctrlV);
      ctrlV = setTimeout(() => { ctrlV = null; sentCtrlV = Date.now(); send("\x16", "key"); }, PASTE_WAIT);
      return;
    }
    const k = encodeKey(ev);
    if (k) {
      ev.preventDefault();
      send(k.text, "key");
    }
  };
  const onInput = (ev) => {
    if (composing || ev.isComposing) return;
    const text = ev.data ?? textarea.value;
    clear();
    if (committed !== null && text === committed) { committed = null; return; }
    if (text && (ev.inputType === undefined || ev.inputType.startsWith("insert"))) send(text, "text");
  };
  const onCompStart = () => { composing = true; };
  const onCompEnd = (ev) => {
    composing = false;
    clear();
    if (ev.data) {
      send(ev.data, "text");
      committed = ev.data;
      setTimeout(() => { committed = null; }, 0);
    }
  };
  const onPasteEv = (ev) => {
    ev.preventDefault();
    const plain = ctrlV !== null;
    clearTimeout(ctrlV);
    ctrlV = null;
    if (!plain && Date.now() - sentCtrlV < LATE_PASTE) { sentCtrlV = 0; return; } // ^V already went; never send both
    const files = pasteFiles(ev.clipboardData);
    if (files.length) { onFiles?.(files); return; }
    if (plain) { send("\x16", "key"); return; }
    const text = (ev.clipboardData?.getData("text/plain") ?? "").replace(/\r\n/g, "\n");
    if (!text) return;
    send(text, "text");
    onPaste?.(text);
  };

  const handlers = { keydown: onKeydown, input: onInput, compositionstart: onCompStart, compositionend: onCompEnd, paste: onPasteEv };
  for (const [n, h] of Object.entries(handlers)) textarea.addEventListener(n, h);
  return () => { clearTimeout(ctrlV); for (const [n, h] of Object.entries(handlers)) textarea.removeEventListener(n, h); };
}
