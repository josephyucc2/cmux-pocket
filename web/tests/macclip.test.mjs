import test from "node:test";
import assert from "node:assert/strict";
import { clipError, isClipImage } from "../macclip.js";

test("clipError maps gateway messages", () => {
  assert.equal(clipError(new Error("text too large")), "文字超過 1 MB");
  assert.equal(clipError(new Error("path not allowed")), "只能傳剛上傳的 PNG / JPG");
  assert.equal(clipError(new Error("clipboard failed")), "無法設定 Mac 剪貼簿");
  assert.equal(clipError(new Error("超過 200 MB")), "超過 200 MB");
  assert.equal(clipError(new Error("上傳逾時")), "上傳逾時");
});

test("isClipImage", () => {
  assert.equal(isClipImage({ type: "image/png", name: "a" }), true);
  assert.equal(isClipImage({ type: "image/jpeg", name: "a" }), true);
  assert.equal(isClipImage({ type: "", name: "A.JPG" }), true);
  assert.equal(isClipImage({ type: "image/gif", name: "a.gif" }), false);
  assert.equal(isClipImage({ type: "application/pdf", name: "a.png" }), false);
  assert.equal(isClipImage(null), false);
});
