// Terminal engine (port of RenderGridStateEngine.kt) + canvas renderer. No DOM at import time.
const MAX_SCROLLBACK = 500;
const DEF_FG = "#D4D4D4", DEF_BG = "#1E1E1E";
const FONT = '"Cascadia Mono", Consolas, Menlo, "DejaVu Sans Mono", "Microsoft JhengHei UI", "Microsoft JhengHei", "PingFang TC", monospace';

export function cellWidth(cp) {
  return (cp >= 0x1100 && cp <= 0x115f) ||
    (cp >= 0x2e80 && cp <= 0xa4cf && cp !== 0x303f) ||
    (cp >= 0xac00 && cp <= 0xd7a3) ||
    (cp >= 0xf900 && cp <= 0xfaff) ||
    (cp >= 0xfe10 && cp <= 0xfe19) ||
    (cp >= 0xfe30 && cp <= 0xfe6f) ||
    (cp >= 0xff01 && cp <= 0xff60) ||
    (cp >= 0xffe0 && cp <= 0xffe6) ||
    (cp >= 0x1f300 && cp <= 0x1f64f) ||
    (cp >= 0x1f680 && cp <= 0x1f6ff) ||
    (cp >= 0x20000 && cp <= 0x2fa1f) ? 2 : 1;
}

const blank = (fg, bg) => ({ ch: " ", fg, bg, bold: false, italic: false, underline: false, inverse: false, width: 1 });
const blankGrid = (rows, cols, fg, bg) => Array.from({ length: rows }, () => Array.from({ length: cols }, () => blank(fg, bg)));

export class GridEngine {
  constructor() {
    this.columns = 80;
    this.rows = 24;
    this.terminalBg = DEF_BG;
    this.terminalFg = DEF_FG;
    this.cursor = { row: 0, column: 0, visible: true, style: "block", blinking: false };
    this.reset();
  }

  reset() {
    this.hasBaseline = false;
    this.epoch = null;
    this.stateSeq = -1;
    this._history = null;
    this.activeScreen = "primary";
    this.scrollback = [];
    this.styles = new Map();
    this.syncState = "empty";
    this.grid = blankGrid(this.rows, this.columns, this.terminalFg, this.terminalBg);
  }

  get historyRows() { return this._history ?? 0; }

  _paint(target, rows, cols, spans, fg0, bg0) {
    for (const span of spans) {
      const r = span.row;
      if (!(r >= 0 && r < rows)) continue;
      const st = this.styles.get(span.style_id);
      const fg = st?.foreground ?? fg0, bg = st?.background ?? bg0;
      const bold = !!st?.bold, italic = !!st?.italic, underline = !!st?.underline, inverse = !!st?.inverse;
      let c = span.column;
      for (const glyph of span.text ?? "") {
        if (c >= cols) break;
        const w = cellWidth(glyph.codePointAt(0));
        target[r][c] = { ch: glyph, fg, bg, bold, italic, underline, inverse, width: w };
        if (w === 2 && c + 1 < cols) {
          target[r][c + 1] = { ch: "", fg, bg, bold: false, italic: false, underline: false, inverse, width: 0 };
        }
        c += w;
      }
    }
  }

  applyFrame(frame) {
    if (frame.format !== "cmux.render-grid.v1") return "duplicate";
    const epoch = frame.render_epoch ?? null;
    const screen = frame.active_screen ?? "primary";
    for (const s of frame.styles ?? []) this.styles.set(s.id, s);

    let discontinuity = false;
    if (frame.full) {
      if (this.hasBaseline && this.epoch === epoch && frame.state_seq < this.stateSeq) return "duplicate";
      if (this.epoch !== null && epoch !== this.epoch) {
        this.scrollback = [];
        this._history = null;
      }
      const sbSpans = frame.scrollback_spans ?? [];
      const hasPayload = sbSpans.length > 0 || (frame.scrollback_rows ?? 0) > 0;
      if (this.hasBaseline && (frame.columns !== this.columns || frame.rows !== this.rows)) {
        this.scrollback = [];
        this._history = null;
        if (!hasPayload) discontinuity = true;
      }
      const fg = frame.terminal_foreground ?? DEF_FG, bg = frame.terminal_background ?? DEF_BG;
      if (hasPayload) {
        const sbRows = frame.scrollback_rows ?? sbSpans.reduce((m, s) => Math.max(m, s.row + 1), 0);
        const sb = blankGrid(sbRows, frame.columns, fg, bg);
        this._paint(sb, sbRows, frame.columns, sbSpans, fg, bg);
        this.scrollback = sb.slice(-MAX_SCROLLBACK);
        this._history = frame.history_rows ?? sbRows;
      } else if (screen === "primary" && this.hasBaseline && this.grid.length) {
        if (frame.history_rows != null && this._history != null) {
          const delta = frame.history_rows - this._history;
          if (delta >= 1 && delta <= this.rows) {
            for (let r = 0; r < delta && r < this.grid.length; r++) this.scrollback.push(this.grid[r].slice());
            if (this.scrollback.length > MAX_SCROLLBACK) this.scrollback = this.scrollback.slice(-MAX_SCROLLBACK);
          } else if (delta > this.rows || delta < 0) {
            this.scrollback = [];
            discontinuity = true;
          }
        }
        if (frame.history_rows != null) this._history = frame.history_rows;
      } else if (frame.history_rows != null) {
        this._history = frame.history_rows;
      }
      this.activeScreen = screen;
      this.epoch = epoch;
      this.stateSeq = frame.state_seq;
      this.columns = frame.columns;
      this.rows = frame.rows;
      this.terminalBg = bg;
      this.terminalFg = fg;
      this.hasBaseline = true;
      this.syncState = discontinuity ? "awaiting_replay" : "healthy";
      this.grid = blankGrid(this.rows, this.columns, fg, bg);
    } else {
      if (this.syncState === "awaiting_replay" || !this.hasBaseline || epoch !== this.epoch) {
        this.syncState = "awaiting_replay";
        return "need_replay";
      }
      if (frame.state_seq <= this.stateSeq) return "duplicate";
      if (frame.state_seq > this.stateSeq + 1) {
        this.syncState = "awaiting_replay";
        return "need_replay";
      }
      if (frame.history_rows != null) this._history = frame.history_rows;
      this.activeScreen = screen;
      this.stateSeq = frame.state_seq;
      this.syncState = "healthy";
    }

    for (const r of frame.cleared_rows ?? []) {
      if (r >= 0 && r < this.rows) this.grid[r] = Array.from({ length: this.columns }, () => blank(this.terminalFg, this.terminalBg));
    }
    this._paint(this.grid, this.rows, this.columns, frame.row_spans ?? [], this.terminalFg, this.terminalBg);
    if (frame.cursor) this.cursor = frame.cursor;
    // Android hides scrollback off the primary screen
    if (this.activeScreen !== "primary") this.scrollback = [];
    return frame.full ? (discontinuity ? "need_replay" : "baseline") : "delta";
  }
}

export class TerminalView {
  constructor(container) {
    this.container = container;
    this.engine = new GridEngine();
    this.canvas = document.createElement("canvas");
    this.canvas.style.display = "block";
    container.appendChild(this.canvas);
    this.ctx = this.canvas.getContext("2d");
    this._accum = 0; // fractional scrollback offset, 0 = live bottom
    this._raf = 0;
    this._size = "";
    this.fit();
  }

  get scrollOffset() {
    if (this.engine.activeScreen !== "primary") return 0;
    return Math.min(Math.round(this._accum), this.engine.scrollback.length);
  }

  applyFrame(frame) {
    const e = this.engine, prevEpoch = e.epoch, prevHist = e.historyRows;
    const res = e.applyFrame(frame);
    if (e.epoch !== prevEpoch || e.activeScreen !== "primary") this._accum = 0;
    else if (this._accum > 0 && e.historyRows > prevHist && !(frame.scrollback_spans?.length || frame.scrollback_rows > 0)) {
      this._accum += e.historyRows - prevHist; // keep the same lines on screen while history grows
    }
    this._accum = Math.min(this._accum, e.scrollback.length);
    if (`${e.columns}x${e.rows}` !== this._size) this.fit(); else this._schedule();
    return res;
  }

  reset() {
    this.engine.reset();
    this._accum = 0;
    this._schedule();
  }

  scrollLines(delta) {
    const e = this.engine;
    if (e.activeScreen !== "primary" || e.scrollback.length === 0) return false;
    this._accum = Math.max(0, Math.min(this._accum + delta, e.scrollback.length));
    this._schedule();
    return true;
  }

  scrollToBottom() {
    this._accum = 0;
    this._schedule();
  }

  fit() {
    const { columns: cols, rows } = this.engine;
    this._size = `${cols}x${rows}`;
    const ctx = this.ctx;
    const availW = this.container.clientWidth, availH = this.container.clientHeight;
    let size = 11;
    for (let s = 18; s >= 11; s--) {
      ctx.font = `${s}px ${FONT}`;
      if (cols * ctx.measureText("M").width <= availW && rows * Math.round(s * 1.2) <= availH) { size = s; break; }
    }
    this.fontSize = size;
    ctx.font = `${size}px ${FONT}`;
    this.cw = ctx.measureText("M").width;
    this.ch = Math.round(size * 1.2);
    const dpr = window.devicePixelRatio || 1;
    const w = Math.ceil(cols * this.cw), h = rows * this.ch;
    this.canvas.style.width = w + "px";
    this.canvas.style.height = h + "px";
    this.canvas.width = Math.round(w * dpr);
    this.canvas.height = Math.round(h * dpr);
    this._schedule();
  }

  cellAt(clientX, clientY) {
    const r = this.canvas.getBoundingClientRect();
    const clamp = (v, n) => Math.max(0, Math.min(n - 1, v));
    return {
      row: clamp(Math.floor((clientY - r.top) / this.ch), this.engine.rows),
      col: clamp(Math.floor((clientX - r.left) / this.cw), this.engine.columns),
    };
  }

  destroy() {
    cancelAnimationFrame(this._raf);
    this.canvas.remove();
  }

  _schedule() {
    if (!this._raf) this._raf = requestAnimationFrame(() => { this._raf = 0; this._draw(); });
  }

  _draw() {
    const e = this.engine, ctx = this.ctx, { cw, ch, fontSize } = this;
    const dpr = window.devicePixelRatio || 1;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.fillStyle = e.terminalBg;
    ctx.fillRect(0, 0, this.canvas.width / dpr, this.canvas.height / dpr);
    const off = this.scrollOffset;
    const sb = e.scrollback, start = sb.length - off;
    const cur = e.cursor, showCursor = cur.visible && off === 0;
    ctx.textBaseline = "alphabetic";
    for (let r = 0; r < e.rows; r++) {
      const i = start + r;
      const row = i < sb.length ? sb[i] : e.grid[i - sb.length];
      if (!row) continue;
      const y = r * ch;
      for (let c = 0; c < row.length && c < e.columns; c++) {
        const cell = row[c];
        const isCur = showCursor && cur.style !== "underline" && cur.style !== "bar" && cur.row === r && cur.column === c;
        let fg = cell.fg, bg = cell.bg;
        if (cell.inverse !== isCur) [fg, bg] = [bg, fg]; // block cursor = inverse of the cell
        const x = c * cw;
        if (bg !== e.terminalBg || isCur) {
          ctx.fillStyle = bg;
          ctx.fillRect(Math.floor(x), y, Math.ceil(cw) + 1, ch);
        }
        if (cell.ch === "" || cell.ch === " ") { if (cell.underline) { ctx.fillStyle = fg; ctx.fillRect(x, y + ch - 2, cw, 1); } continue; }
        ctx.font = `${cell.italic ? "italic " : ""}${cell.bold ? "bold " : ""}${fontSize}px ${FONT}`;
        ctx.fillStyle = fg;
        const base = y + (ch + fontSize * 0.7) / 2;
        if (cell.width === 2) {
          ctx.save();
          ctx.beginPath();
          ctx.rect(x, y, cw * 2, ch);
          ctx.clip();
          ctx.fillText(cell.ch, x, base);
          ctx.restore();
        } else {
          ctx.fillText(cell.ch, x, base);
        }
        if (cell.underline) ctx.fillRect(x, base + 1, cell.width * cw, 1);
      }
      if (showCursor && cur.row === r && (cur.style === "underline" || cur.style === "bar")) {
        ctx.fillStyle = e.terminalFg;
        if (cur.style === "bar") ctx.fillRect(cur.column * cw, y, 2, ch);
        else ctx.fillRect(cur.column * cw, y + ch - 2, cw, 2);
      }
    }
  }
}
