import { test } from 'node:test';
import assert from 'node:assert/strict';
import { shellQuote, pasteName, transferFiles, pasteFiles, fileKind, uploadError, uploadFile, UPLOAD_CHUNK } from '../files.js';

test('shellQuote', () => {
  assert.equal(shellQuote('/Users/a/Library/Caches/cmux-pocket/uploads/20261219/貼上-20261219-101010.png'), '/Users/a/Library/Caches/cmux-pocket/uploads/20261219/貼上-20261219-101010.png');
  assert.equal(shellQuote('/tmp/a b.png'), "'/tmp/a b.png'");
  assert.equal(shellQuote("/tmp/it's.png"), "'/tmp/it'\\''s.png'");
  assert.equal(shellQuote('/tmp/$(rm).txt'), "'/tmp/$(rm).txt'");
  assert.equal(shellQuote('/tmp/a;b'), "'/tmp/a;b'");
});

test('pasteName', () => {
  assert.equal(pasteName(new Date(2026, 11, 9, 8, 5, 3)), '貼上-20261209-080503.png');
  assert.equal(pasteName(new Date(2026, 0, 1, 23, 59, 59), 'jpg'), '貼上-20260101-235959.jpg');
});

test('transferFiles names screenshots, keeps real names, text paste is empty', () => {
  const now = new Date(2026, 11, 19, 14, 30, 0);
  assert.deepEqual(transferFiles(null), []);
  assert.deepEqual(transferFiles({ files: [], items: [{ kind: 'string' }] }), []);
  const shot = new File([new Uint8Array([1, 2])], 'image.png', { type: 'image/png' });
  const doc = new File(['x'], '報告 v2.pdf', { type: 'application/pdf' });
  const out = transferFiles({ files: [shot, doc] }, now);
  assert.equal(out[0].name, '貼上-20261219-143000.png');
  assert.equal(out[0].size, 2);
  assert.equal(out[1], doc);
  const viaItems = transferFiles({ files: [], items: [{ kind: 'file', getAsFile: () => new File(['j'], '', { type: 'image/jpeg' }) }] }, now);
  assert.equal(viaItems[0].name, '貼上-20261219-143000.jpg');
});

test('fileKind / uploadError', () => {
  assert.equal(fileKind('a.PNG'), 'image');
  assert.equal(fileKind('x', 'video/mp4'), 'video');
  assert.equal(fileKind('clip.mov'), 'video');
  assert.equal(fileKind('a.zip'), 'file');
  assert.equal(uploadError(new Error('upload too large')), '超過 200 MB');
  assert.equal(uploadError(new Error('timeout')), '上傳逾時');
  assert.equal(uploadError(new Error('file not accessible')), '上傳失敗');
});

test('uploadFile chunks, continues with path, reports progress, cancels', async () => {
  const calls = [];
  const rpc = async (m, p) => { calls.push({ m, p }); return { path: '/u/uploads/x.bin', size: 0 }; };
  const blob = new Blob([new Uint8Array(UPLOAD_CHUNK * 2 + 5)]);
  const prog = [];
  const path = await uploadFile(rpc, 's1', blob, { name: 'x.bin', progress: (d, s) => prog.push([d, s]) });
  assert.equal(path, '/u/uploads/x.bin');
  assert.equal(calls.length, 3);
  assert.equal(calls[0].p.path, undefined);
  assert.equal(calls[1].p.path, '/u/uploads/x.bin');
  assert.equal(atob(calls[2].p.data_base64).length, 5);
  assert.deepEqual(prog.at(-1), [UPLOAD_CHUNK * 2 + 5, UPLOAD_CHUNK * 2 + 5]);
  // empty file: one call creates it
  calls.length = 0;
  await uploadFile(rpc, 's1', new Blob([]), { name: 'e.txt' });
  assert.equal(calls.length, 1);
  await assert.rejects(uploadFile(rpc, 's1', blob, { name: 'x', cancelled: () => true }), /cancelled/);
  await assert.rejects(uploadFile(rpc, 's1', { size: 201 * 1024 * 1024, name: 'big' }), /超過 200 MB/);
  await assert.rejects(uploadFile(async () => { throw new Error('upload too large'); }, 's1', new Blob(['a']), {}), /超過 200 MB/);
});

test('pasteFiles: text next to a lone unnamed image wins; screenshots and named files still upload', () => {
  const now = new Date(2026, 11, 19, 14, 30, 0);
  const img = () => new File([new Uint8Array([1])], 'image.png', { type: 'image/png' });
  const doc = new File(['x'], 'a.pdf', { type: 'application/pdf' });
  const dt = (files, text) => ({ files, getData: (t) => (t === 'text/plain' ? text : '') });
  assert.deepEqual(pasteFiles(dt([img()], '儲存格 A1\t5'), now), []); // Excel / Word / OneNote
  assert.equal(pasteFiles(dt([img()], ''), now)[0].name, '貼上-20261219-143000.png'); // screenshot
  assert.equal(pasteFiles({ files: [img()] }, now).length, 1); // no getData
  assert.deepEqual(pasteFiles(dt([doc], 'a.pdf'), now), [doc]); // Explorer copy carries the name as text
  assert.equal(pasteFiles(dt([img(), img()], 'x'), now).length, 2);
  assert.deepEqual(pasteFiles(dt([], 'hi'), now), []);
});
