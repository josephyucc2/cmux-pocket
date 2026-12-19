import test from "node:test";
import assert from "node:assert/strict";
import { encodeKey, attachInput } from "../input.js";

const k = (key, o = {}) => encodeKey({ key, code: "", ctrlKey: false, shiftKey: false, altKey: false, metaKey: false, ...o });
const t = (key, o) => k(key, o)?.text;

test("encodeKey special keys", () => {
  assert.equal(t("Enter"), "\r");
  assert.equal(t("Backspace"), "\x7f");
  assert.equal(t("Backspace", { ctrlKey: true }), "\x08");
  assert.equal(t("Tab"), "\t");
  assert.equal(t("Tab", { shiftKey: true }), "\x1b[Z");
  assert.equal(t("Escape"), "\x1b");
  assert.equal(t("ArrowUp"), "\x1b[A");
  assert.equal(t("ArrowLeft"), "\x1b[D");
  assert.equal(t("ArrowUp", { ctrlKey: true }), "\x1b[1;5A");
  assert.equal(t("Home"), "\x1b[H");
  assert.equal(t("End"), "\x1b[F");
  assert.equal(t("PageUp"), "\x1b[5~");
  assert.equal(t("PageDown"), "\x1b[6~");
  assert.equal(t("F5"), "\x1b[15~");
  assert.equal(t("F5", { shiftKey: true }), "\x1b[15;2~");
  assert.equal(t("F1", { altKey: true }), "\x1b[1;3P");
  assert.equal(k("Enter").kind, "key");
});

test("encodeKey ctrl / alt", () => {
  assert.equal(t("c", { ctrlKey: true }), "\x03");
  assert.equal(t("A", { ctrlKey: true, shiftKey: true }), "\x01");
  assert.equal(t("[", { ctrlKey: true }), "\x1b");
  assert.equal(t(" ", { ctrlKey: true }), "\x00");
  assert.equal(t("b", { altKey: true }), "\x1bb");
  assert.equal(t("Enter", { altKey: true }), "\x1b\r");
  assert.equal(t("1", { ctrlKey: true }), undefined);
});

test("encodeKey null cases", () => {
  assert.equal(k("a"), null);
  assert.equal(k(" "), null);
  assert.equal(k("你"), null);
  assert.equal(k("Shift", { shiftKey: true }), null);
  assert.equal(k("CapsLock"), null);
  assert.equal(k("Process"), null);
  assert.equal(k("v", { ctrlKey: true, shiftKey: true }), null);
  assert.equal(k("V", { ctrlKey: true, shiftKey: true }), null);
  assert.equal(k("C", { ctrlKey: true, shiftKey: true }), null);
  assert.equal(k("a", { metaKey: true }), null);
  assert.equal(k("Enter", { metaKey: true }), null);
});

function fakeTextarea() {
  const h = {};
  return {
    value: "",
    addEventListener: (n, f) => { (h[n] ??= new Set()).add(f); },
    removeEventListener: (n, f) => h[n]?.delete(f),
    fire(n, ev = {}) { const e = { preventDefault() { e.prevented = true; }, ...ev }; h[n]?.forEach((f) => f(e)); return e; },
    count: () => Object.values(h).reduce((a, s) => a + s.size, 0),
  };
}

test("attachInput: typing ls", () => {
  const ta = fakeTextarea(), sent = [];
  attachInput(ta, { send: (x, kind) => sent.push([x, kind]) });
  for (const c of "ls") { ta.value = c; ta.fire("input", { data: c, inputType: "insertText", isComposing: false }); }
  ta.fire("keydown", { key: "Enter", keyCode: 13 });
  assert.deepEqual(sent, [["l", "text"], ["s", "text"], ["\r", "key"]]);
  assert.equal(ta.value, "");
});

test("attachInput: zhuyin composition sends once", async () => {
  const ta = fakeTextarea(), sent = [];
  attachInput(ta, { send: (x, kind) => sent.push([x, kind]) });
  ta.fire("keydown", { key: "Process", keyCode: 229, isComposing: false });
  ta.fire("compositionstart", {});
  for (const p of ["ㄋ", "你", "你ㄏ"]) { ta.value = p; ta.fire("input", { data: p, inputType: "insertCompositionText", isComposing: true }); }
  const kd = ta.fire("keydown", { key: "Enter", keyCode: 229, isComposing: true });
  assert.equal(kd.prevented, undefined);
  ta.value = "你好";
  ta.fire("compositionend", { data: "你好" });
  // Safari-style trailing non-composing input must not re-send
  ta.value = "你好";
  ta.fire("input", { data: "你好", inputType: "insertText", isComposing: false });
  assert.deepEqual(sent, [["你好", "text"]]);
  assert.equal(ta.value, "");
  await new Promise((r) => setTimeout(r, 5));
  ta.fire("input", { data: "你好", inputType: "insertText", isComposing: false });
  assert.equal(sent.length, 2); // a later identical input is real typing
});

test("attachInput: paste and detach", () => {
  const ta = fakeTextarea(), sent = [];
  const detach = attachInput(ta, { send: (x, kind) => sent.push([x, kind]) });
  const e = ta.fire("paste", { clipboardData: { getData: () => "a\r\nb" } });
  assert.equal(e.prevented, true);
  ta.fire("paste", { clipboardData: { getData: () => "" } });
  assert.deepEqual(sent, [["a\nb", "text"]]);
  detach();
  assert.equal(ta.count(), 0);
});
