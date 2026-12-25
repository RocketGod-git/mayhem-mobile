import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { escapeHtml } from '../dist/util/html.js';
import { dmrSlotHtml, ft8RowHtml, packetRowHtml, qsoRowHtml } from '../dist/ham-rows.js';
import { fromAdif } from '../dist/callsign.js';

const doc = new JSDOM('<!doctype html><body></body>').window.document;
const PAYLOAD = '<img src=x onerror=alert(1)>';

function mount(html) {
  const host = doc.createElement('div');
  host.innerHTML = html;
  return host;
}
function tags(host) {
  return [...host.querySelectorAll('*')].map(e => e.tagName.toLowerCase());
}
function assertNoInjected(host) {
  assert.equal(host.querySelectorAll('img, svg, script, iframe').length, 0);
  for (const e of host.querySelectorAll('*')) for (const a of e.getAttributeNames()) assert.doesNotMatch(a, /^on/, `${e.tagName} has ${a}`);
}

test('a DMR talker alias received over the air shows as text', () => {
  const slot = { voice: true, tg: 9, src: 3125678, group: true, alias: PAYLOAD, cc: 1, last: '"><svg onload=alert(1)>', since: 0, errs: 0, gps: null };
  const host = mount(dmrSlotHtml(1, slot, true, 1));
  assertNoInjected(host);
  assert.deepEqual(tags(host), ['b', 'span', 'span']);
  assert.match(host.children[1].textContent, /“<img src=x onerror=alert\(1\)>”$/);
  assert.equal(host.children[2].textContent, '"><svg onload=alert(1)> · CC 1');
});

test('decoded PSK31 text in the DIGITAL tab shows as text', () => {
  const text = `CQ CQ DE K1ABC ${PAYLOAD} </pre><script>alert(1)</script> "quoted" & 'single'`;
  const host = mount(`<pre id="digi-text" class="panel digitext">${escapeHtml(text)}</pre>`);
  assertNoInjected(host);
  assert.deepEqual(tags(host), ['pre']);
  assert.equal(host.firstElementChild.textContent, text);
});

test('an FT8 hashed callsign keeps its brackets and stays visible', () => {
  const host = mount(ft8RowHtml({ utc: '123045', snr: -7, dt: 0.2, hz: 1234, text: '<K1ABC> W9XYZ RR73' }, 0));
  assertNoInjected(host);
  assert.deepEqual(tags(host), ['div', 'span', 'span', 'span']);
  assert.equal(host.querySelectorAll('span')[2].textContent, '<K1ABC> W9XYZ RR73');
});

test('a satellite packet line shows as text', () => {
  const line = `12:00:00 N0CALL>APRS,ARISS:${PAYLOAD}`;
  for (const tap of [true, false]) {
    const host = mount(packetRowHtml(line, 1, tap));
    assertNoInjected(host);
    assert.deepEqual(tags(host), ['div']);
    assert.equal(host.firstElementChild.textContent, line);
  }
});

test('an imported ADIF record shows as text and keeps its id in the row attributes', () => {
  const field = (k, v) => `<${k}:${v.length}>${v}`;
  const call = `K1ABC"><img src=x onerror=alert(1)>`;
  const adif = 'x<EOH>\n' + field('CALL', call) + field('QSO_DATE', '20260102') + field('TIME_ON', '1230') + field('FREQ', '14.074')
    + field('MODE', `FT8<svg onload=alert(1)>`) + field('NAME', `"><script>alert(1)</script>`) + field('QTH', PAYLOAD) + field('GRIDSQUARE', "FN42' onmouseover='x")
    + field('COUNTRY', '<b>USA</b>') + field('RST_SENT', '<i>59') + '<EOR>\n';
  const [q] = fromAdif(adif);
  assert.ok(q);
  const host = mount(qsoRowHtml(q, 0, ''));
  assertNoInjected(host);
  assert.deepEqual(tags(host), ['div', 'span', 'span', 'b', 'span', 'button']);
  const row = host.firstElementChild;
  assert.equal(row.dataset.qso, q.id);
  assert.equal(host.querySelector('button').dataset.del, q.id);
  assert.equal(host.querySelector('b').textContent, q.call);
  assert.match(row.textContent, /FT8<svg onload=alert\(1\)> · <i>59\/—/);
  assert.equal(host.querySelectorAll('span')[2].textContent, `"><script>alert(1)</script> · <img src=x onerror=alert(1)> · FN42' onmouseover='x · <b>USA</b> ✕`);
});
