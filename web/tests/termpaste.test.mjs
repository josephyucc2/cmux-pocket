import test from "node:test";
import assert from "node:assert/strict";
import { attachInput, PASTE_WAIT, LATE_PASTE } from "../input.js";

function fakeTextarea() {
  const h = {};
  return {
    value: "",
    addEventListener: (n, f) => { (h[n] ??= new Set()).add(f); },
    removeEventListener: (n, f) => h[n]?.delete(f),
    fire(n, ev = {}) { const e = { preventDefault() { e.prevented = true; }, ...ev }; h[n]?.forEach((f) => f(e)); return e; },
  };
}
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const setup = () => {
  const ta = fakeTextarea(), sent = [], files = [];
  attachInput(ta, { send: (x, k) => sent.push([x, k]), onFiles: (f) => files.push(f) });
  return { ta, sent, files };
};
const ctrlV = { key: "v", ctrlKey: true, keyCode: 86 };
const png = { name: "a.png", type: "image/png" };
const clip = (text, f = []) => ({ clipboardData: { files: f, getData: () => text } });

test("Ctrl+V keydown is not prevented", () => {
  const { ta } = setup();
  assert.equal(ta.fire("keydown", ctrlV).prevented, undefined);
});

test("Ctrl+V + files -> onFiles, nothing sent", async () => {
  const { ta, sent, files } = setup();
  ta.fire("keydown", ctrlV);
  assert.equal(ta.fire("paste", clip("", [png])).prevented, true);
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(sent, []);
  assert.deepEqual(files, [[png]]);
});

test("Ctrl+V + text only -> ^V once", async () => {
  const { ta, sent } = setup();
  ta.fire("keydown", ctrlV);
  ta.fire("paste", clip("hi"));
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(sent, [["\x16", "key"]]);
});

test("Ctrl+Shift+V + text -> text", async () => {
  const { ta, sent } = setup();
  ta.fire("keydown", { key: "V", ctrlKey: true, shiftKey: true });
  ta.fire("paste", clip("hi"));
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(sent, [["hi", "text"]]);
});

test("Ctrl+V without paste event -> ^V after timeout, once", async () => {
  const { ta, sent } = setup();
  ta.fire("keydown", ctrlV);
  assert.deepEqual(sent, []);
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(sent, [["\x16", "key"]]);
});

test("keydown during composition ignored", async () => {
  const { ta, sent } = setup();
  ta.fire("keydown", { ...ctrlV, isComposing: true });
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(sent, []);
});

test("Ctrl+V + text + lone unnamed image (Office copy) -> not uploaded; Ctrl+Shift+V pastes the text", async () => {
  const { ta, sent, files } = setup();
  const office = { files: [{ name: "image.png", type: "image/png" }], getData: () => "A1\tB1" };
  ta.fire("keydown", { key: "V", ctrlKey: true, shiftKey: true });
  ta.fire("paste", { clipboardData: office });
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(files, []);
  assert.deepEqual(sent, [["A1\tB1", "text"]]);
});

test("screenshot (image only, no text) still uploads", async () => {
  const { ta, sent, files } = setup();
  ta.fire("keydown", ctrlV);
  ta.fire("paste", { clipboardData: { files: [{ name: "image.png", type: "image/png" }], getData: () => "" } });
  await wait(PASTE_WAIT + 50);
  assert.equal(files.length, 1);
  assert.deepEqual(sent, []);
});

test("late paste event after ^V was sent is dropped, a later normal paste works", async () => {
  const { ta, sent, files } = setup();
  ta.fire("keydown", ctrlV);
  await wait(PASTE_WAIT + 50);
  assert.deepEqual(sent, [["\x16", "key"]]);
  assert.equal(ta.fire("paste", clip("", [png])).prevented, true);
  assert.deepEqual(files, []);
  assert.deepEqual(sent, [["\x16", "key"]]);
  await wait(LATE_PASTE + 50);
  ta.fire("paste", clip("later"));
  assert.deepEqual(sent, [["\x16", "key"], ["later", "text"]]);
});
