import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { escapeHtml, escapeAttr } from '../dist/util/html.js';

const doc = new JSDOM('<!doctype html><body></body>').window.document;

function rng(seed) {
  let s = seed >>> 0;
  return () => { s = (s * 1664525 + 1013904223) >>> 0; return s / 2 ** 32; };
}
const PIECES = ['&', '<', '>', '"', "'", '=', '/', ' ', 'a', 'Z', '0', '`', '&amp;', '&quot;', '&#39;', '&lt;', '<img src=x onerror=alert(1)>', '"><svg onload=alert(1)>', "' autofocus onfocus='x", '<!--', '-->', '<script>', '</div>', 'é', '🔊', ' '];
function randomString(r) {
  let out = '';
  const n = Math.floor(r() * 12);
  for (let i = 0; i < n; i++) out += PIECES[Math.floor(r() * PIECES.length)];
  return out;
}

test('escaped text has no raw markup or quote characters', () => {
  const r = rng(1);
  for (let i = 0; i < 2000; i++) {
    const out = escapeHtml(randomString(r));
    assert.doesNotMatch(out, /[<>"']/);
    assert.doesNotMatch(out.replace(/&(amp|lt|gt|quot|#39);/g, ''), /&/);
  }
});

test('escaped text round-trips through element text, double-quoted and single-quoted attributes', () => {
  const r = rng(2);
  for (let i = 0; i < 2000; i++) {
    const s = randomString(r);
    const host = doc.createElement('div');
    host.innerHTML = `<div data-x="${escapeAttr(s)}" title='${escapeAttr(s)}'>${escapeHtml(s)}</div>`;
    assert.equal(host.children.length, 1, JSON.stringify(s));
    const el = host.firstElementChild;
    assert.equal(el.children.length, 0, JSON.stringify(s));
    assert.deepEqual(el.getAttributeNames(), ['data-x', 'title'], JSON.stringify(s));
    assert.equal(el.dataset.x, s);
    assert.equal(el.title, s);
    assert.equal(el.textContent, s);
  }
});

test('numbers are escaped as their text', () => {
  assert.equal(escapeHtml(-12.5), '-12.5');
});
