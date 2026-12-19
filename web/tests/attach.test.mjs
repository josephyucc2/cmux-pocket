import test from 'node:test';
import assert from 'node:assert/strict';
import * as L from '../chatlogic.js';

const a = (id, status, extra = {}) => ({ id, status, size: 100, done: 0, path: status === 'done' ? '/up/uploads/' + id + '.png' : null, ...extra });

test('canSend: text or a done chip, never while uploading/awaiting/sending', () => {
  assert.equal(L.canSend('', []), false);
  assert.equal(L.canSend(' hi ', []), true);
  assert.equal(L.canSend('', [a(1, 'done')]), true);
  assert.equal(L.canSend('', [a(1, 'error')]), false);
  assert.equal(L.canSend('hi', [a(1, 'error')]), true);
  assert.equal(L.canSend('hi', [a(1, 'uploading')]), false);
  assert.equal(L.canSend('hi', [], { awaiting: true }), false);
  assert.equal(L.canSend('hi', [], { sending: true }), false);
});

test('attachmentPaths / withoutSent / uploadPercent', () => {
  const l = [a(1, 'done'), a(2, 'error'), a(3, 'uploading', { done: 45 }), a(4, 'done')];
  assert.deepEqual(L.attachmentPaths(l), ['/up/uploads/1.png', '/up/uploads/4.png']);
  assert.equal(L.anyUploading(l), true);
  assert.deepEqual(L.withoutSent(l, [1, 4]).map((x) => x.id), [2, 3]);
  assert.equal(L.uploadPercent(l[2]), 45);
  assert.equal(L.uploadPercent({ size: 0, done: 0 }), 0);
});

test('message with uploaded paths: image paths become thumbnails, echo still matches', () => {
  const msg = L.composeMessage('看這個', ['/m/uploads/a.png', '/m/uploads/b.pdf']);
  assert.equal(msg, '看這個\n/m/uploads/a.png\n/m/uploads/b.pdf');
  assert.deepEqual(L.splitUploadImages(msg), { text: '看這個\n/m/uploads/b.pdf', paths: ['/m/uploads/a.png'] });
  assert.ok(L.promptMatches(msg, '看這個 [Image #1]'));
  assert.ok(L.promptMatches('/m/uploads/a.png', 'anything'));
  const rows = L.buildChatRows([], 'idle', ['/m/uploads/a.png']);
  assert.deepEqual(rows[0].files, ['/m/uploads/a.png']);
});
