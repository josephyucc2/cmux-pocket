import test from "node:test";
import assert from "node:assert/strict";
import { GridEngine, cellWidth, textOfRows } from "../term.js";

const F = "cmux.render-grid.v1";
const full = (o = {}) => ({ format: F, surface_id: "s", state_seq: 1, render_epoch: "e1", columns: 6, rows: 3, full: true, ...o });
const delta = (o = {}) => ({ format: F, surface_id: "s", state_seq: 2, render_epoch: "e1", columns: 6, rows: 3, full: false, ...o });
const span = (row, column, text, style_id = 0) => ({ row, column, style_id, text });
const text = (row) => row.map((c) => c.ch).join("");

test("cellWidth", () => {
  assert.equal(cellWidth("a".codePointAt(0)), 1);
  assert.equal(cellWidth("你".codePointAt(0)), 2);
  assert.equal(cellWidth(0x303f), 1);
  assert.equal(cellWidth("😀".codePointAt(0)), 2);
});

test("baseline paints wide CJK as width 2 then width 0; defaults used", () => {
  const e = new GridEngine();
  assert.equal(e.applyFrame(full({ row_spans: [span(0, 0, "a你b")] })), "baseline");
  const r = e.grid[0];
  assert.deepEqual([r[0].ch, r[1].ch, r[1].width, r[2].ch, r[2].width, r[3].ch], ["a", "你", 2, "", 0, "b"]);
  assert.equal(r[0].fg, "#D4D4D4");
  assert.equal(r[0].bg, "#1E1E1E");
  assert.equal(e.syncState, "healthy");
});

test("styles persist across frames; inverse kept", () => {
  const e = new GridEngine();
  e.applyFrame(full({ styles: [{ id: 5, foreground: "#ff0000", background: "#00ff00", bold: true, inverse: true }], row_spans: [span(0, 0, "x", 5)] }));
  assert.equal(e.grid[0][0].fg, "#ff0000");
  assert.equal(e.grid[0][0].bold, true);
  assert.equal(e.grid[0][0].inverse, true);
  assert.equal(e.applyFrame(delta({ row_spans: [span(1, 0, "y", 5)] })), "delta");
  assert.equal(e.grid[1][0].bg, "#00ff00");
  assert.equal(e.stateSeq, 2);
});

test("delta: gap, epoch mismatch, no baseline -> need_replay; barrier holds", () => {
  const e = new GridEngine();
  assert.equal(e.applyFrame(delta()), "need_replay");
  e.applyFrame(full());
  assert.equal(e.applyFrame(delta({ state_seq: 3 })), "need_replay");
  assert.equal(e.syncState, "awaiting_replay");
  assert.equal(e.applyFrame(delta({ state_seq: 2 })), "need_replay"); // barrier
  e.applyFrame(full({ state_seq: 4 }));
  assert.equal(e.applyFrame(delta({ state_seq: 5, render_epoch: "other" })), "need_replay");
});

test("stale full and old delta are duplicates", () => {
  const e = new GridEngine();
  e.applyFrame(full({ state_seq: 10 }));
  assert.equal(e.applyFrame(full({ state_seq: 9 })), "duplicate");
  assert.equal(e.applyFrame(delta({ state_seq: 10 })), "duplicate");
  assert.equal(e.applyFrame({ ...full(), format: "x" }), "duplicate");
});

test("cleared_rows reset to defaults", () => {
  const e = new GridEngine();
  e.applyFrame(full({ terminal_background: "#000000", row_spans: [span(1, 0, "abc")] }));
  e.applyFrame(delta({ cleared_rows: [1, 99] }));
  assert.equal(text(e.grid[1]).trim(), "");
  assert.equal(e.grid[1][0].bg, "#000000");
});

test("scrollback hydration capped at 500", () => {
  const e = new GridEngine();
  const spans = [];
  for (let i = 0; i < 600; i++) spans.push(span(i, 0, "r" + i));
  assert.equal(e.applyFrame(full({ scrollback_rows: 600, scrollback_spans: spans, history_rows: 600 })), "baseline");
  assert.equal(e.scrollback.length, 500);
  assert.equal(text(e.scrollback[0]).trim(), "r100");
  assert.equal(text(e.scrollback[499]).trim(), "r599");
  assert.equal(e.historyRows, 600);
});

test("history advance pushes top rows of previous grid", () => {
  const e = new GridEngine();
  e.applyFrame(full({ history_rows: 5, row_spans: [span(0, 0, "top"), span(1, 0, "mid")] }));
  assert.equal(e.scrollback.length, 0);
  assert.equal(e.applyFrame(full({ state_seq: 2, history_rows: 7 })), "baseline");
  assert.deepEqual(e.scrollback.map((r) => text(r).trim()), ["top", "mid"]);
  // rewound history -> discontinuity
  assert.equal(e.applyFrame(full({ state_seq: 3, history_rows: 1 })), "need_replay");
  assert.equal(e.scrollback.length, 0);
  assert.equal(e.syncState, "awaiting_replay");
});

test("epoch change clears scrollback; size change without scrollback -> need_replay", () => {
  const e = new GridEngine();
  e.applyFrame(full({ scrollback_rows: 1, scrollback_spans: [span(0, 0, "old")], history_rows: 1 }));
  assert.equal(e.scrollback.length, 1);
  e.applyFrame(full({ state_seq: 2, render_epoch: "e2" }));
  assert.equal(e.scrollback.length, 0);
  e.applyFrame(full({ state_seq: 3, render_epoch: "e2", scrollback_rows: 1, scrollback_spans: [span(0, 0, "x")] }));
  assert.equal(e.applyFrame(full({ state_seq: 4, render_epoch: "e2", columns: 8 })), "need_replay");
  assert.equal(e.scrollback.length, 0);
  assert.equal(e.columns, 8);
  // size change carrying scrollback is fine
  assert.equal(e.applyFrame(full({ state_seq: 5, render_epoch: "e2", columns: 9, scrollback_rows: 1, scrollback_spans: [span(0, 0, "y")] })), "baseline");
});

test("reset", () => {
  const e = new GridEngine();
  e.applyFrame(full({ row_spans: [span(0, 0, "a")] }));
  e.reset();
  assert.equal(e.syncState, "empty");
  assert.equal(e.applyFrame(delta()), "need_replay");
});

const mk = (s) => [...s].map((ch) => ({ ch }));
const rowsOf = (...ss) => ss.map(mk);

test("textOfRows: single row, inclusive end, trailing spaces trimmed", () => {
  const rows = rowsOf("hello   ");
  assert.equal(textOfRows(rows, { line: 0, col: 1 }, { line: 0, col: 3 }), "ell");
  assert.equal(textOfRows(rows, { line: 0, col: 3 }, { line: 0, col: 7 }), "lo");
});

test("textOfRows: reversed anchors and multi-row stream selection", () => {
  const rows = rowsOf("abcd", "efgh", "ijkl");
  assert.equal(textOfRows(rows, { line: 2, col: 1 }, { line: 0, col: 2 }), "cd\nefgh\nij");
});

test("textOfRows: wide-char continuation cells skipped; missing rows empty", () => {
  const rows = [[{ ch: "a" }, { ch: "你" }, { ch: "" }, { ch: "b" }]];
  assert.equal(textOfRows(rows, { line: 0, col: 0 }, { line: 0, col: 3 }), "a你b");
  assert.equal(textOfRows(rows, { line: 0, col: 2 }, { line: 2, col: 0 }), "b\n\n");
});
