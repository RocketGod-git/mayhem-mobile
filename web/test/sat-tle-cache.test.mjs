import test from 'node:test';
import assert from 'node:assert/strict';

class MemStorage {
  constructor() { this.m = new Map(); }
  getItem(k) { return this.m.has(k) ? this.m.get(k) : null; }
  setItem(k, v) { this.m.set(k, String(v)); }
  removeItem(k) { this.m.delete(k); }
}
globalThis.localStorage = new MemStorage();
const { fetchTles, fetchGroup, parseTles } = await import('../dist/sat.js');

const ISS = {
  name: 'ISS (ZARYA)',
  line1: '1 25544U 98067A   08264.51782528 -.00002182  00000-0 -11606-4 0  2927',
  line2: '2 25544  51.6416 247.4627 0006703 130.5360 325.0288 15.72125391563537',
};
function withSum(line) {
  let sum = 0;
  for (const c of line.slice(0, 68)) { if (c >= '0' && c <= '9') sum += Number(c); else if (c === '-') sum += 1; }
  return line.slice(0, 68) + (sum % 10);
}
const AO7 = {
  name: 'AO-07',
  line1: withSum(ISS.line1.replace('25544U', '07530U')),
  line2: withSum(ISS.line2.replace('25544', '07530')),
};
const tleText = (...ts) => ts.map(t => `${t.name}\n${t.line1}\n${t.line2}`).join('\n');
const DAY = 86_400_000;
const HTML_403 = '<!DOCTYPE html>\n<html>\n<head><title>403 Forbidden</title></head>\n<body>\n<h1>Forbidden</h1>\n<p>You have been rate limited.</p>\n</body>\n</html>\n';

function fakeFetch(answer) {
  const calls = [];
  globalThis.fetch = async (url) => { calls.push(String(url)); return answer(String(url)); };
  return calls;
}
const reply = (status, body) => new Response(body, { status });
const elements = (t) => t && { name: t.name, line1: t.line1, line2: t.line2 };

test('a 403 HTML page keeps the stale TLE set and leaves the cache unchanged', async () => {
  const cached = JSON.stringify({ at: Date.now() - 2 * DAY, absent: [], list: [{ norad: 25544, ...ISS }] });
  localStorage.setItem('mayhem.tle', cached);
  fakeFetch(() => reply(403, HTML_403));
  const got = await fetchTles([25544]);
  assert.deepEqual(elements(got.get(25544)), ISS);
  assert.equal(localStorage.getItem('mayhem.tle'), cached);
});

test('a 200 reply with an HTML body is not cached as TLEs', async () => {
  const cached = JSON.stringify({ at: Date.now() - 2 * DAY, absent: [], list: [{ norad: 25544, ...ISS }] });
  localStorage.setItem('mayhem.tle', cached);
  fakeFetch(() => reply(200, HTML_403));
  const got = await fetchTles([25544]);
  assert.deepEqual(elements(got.get(25544)), ISS);
  assert.equal(localStorage.getItem('mayhem.tle'), cached);
});

test('with no cache, a 403 is an error, not an empty set saved for a day', async () => {
  localStorage.removeItem('mayhem.tle');
  fakeFetch(() => reply(403, HTML_403));
  await assert.rejects(fetchTles([25544]));
  assert.equal(localStorage.getItem('mayhem.tle'), null);
});

test('a supplementary group that fails keeps the stale entry and saves the good groups for a few hours', async () => {
  const cached = JSON.stringify({ at: Date.now() - 2 * DAY, absent: [], list: [{ norad: 25544, ...ISS }] });
  localStorage.setItem('mayhem.tle', cached);
  const calls = fakeFetch((url) => url.includes('GROUP=amateur') ? reply(200, tleText(AO7)) : reply(403, HTML_403));
  const got = await fetchTles([25544, 7530]);
  assert.ok(calls.some(u => u.includes('GROUP=stations')));
  assert.deepEqual(elements(got.get(25544)), ISS);
  assert.deepEqual(elements(got.get(7530)), AO7);
  const saved = JSON.parse(localStorage.getItem('mayhem.tle'));
  assert.deepEqual(saved.list, [{ norad: 7530, ...AO7 }, { norad: 25544, ...ISS }]);
});

test('with no cache, a failed supplementary group does not make the next open download amateur again', async () => {
  localStorage.removeItem('mayhem.tle');
  let calls = fakeFetch((url) => url.includes('GROUP=amateur') ? reply(200, tleText(AO7)) : reply(403, HTML_403));
  await fetchTles([25544, 7530]);
  calls = fakeFetch(() => reply(403, HTML_403));
  const again = await fetchTles([25544, 7530]);
  assert.deepEqual(calls, []);
  assert.deepEqual(elements(again.get(7530)), AO7);
  const saved = JSON.parse(localStorage.getItem('mayhem.tle'));
  localStorage.setItem('mayhem.tle', JSON.stringify({ ...saved, at: Date.now() - 4 * 3_600_000 }));
  calls = fakeFetch((url) => url.includes('GROUP=stations') ? reply(200, tleText(ISS)) : reply(200, tleText(AO7)));
  const later = await fetchTles([25544, 7530]);
  assert.ok(calls.some(u => u.includes('GROUP=stations')), 'the partial set is retried after a few hours, not kept for a day');
  assert.deepEqual(elements(later.get(25544)), ISS);
});

test('a good reply is cached and an ISS found in stations is kept', async () => {
  localStorage.removeItem('mayhem.tle');
  fakeFetch((url) => url.includes('GROUP=stations') ? reply(200, `${ISS.name}\r\n${ISS.line1}\r\n${ISS.line2}\r\n`) : reply(200, `JUNK\n1 bad\n2 bad\n${tleText(AO7)}\n`));
  const got = await fetchTles([25544, 7530]);
  assert.deepEqual(elements(got.get(25544)), ISS);
  const saved = JSON.parse(localStorage.getItem('mayhem.tle'));
  assert.deepEqual(saved.absent, []);
  assert.deepEqual(saved.list, [{ norad: 7530, ...AO7 }, { norad: 25544, ...ISS }]);
});

test('fetchGroup keeps the stale group on a 403', async () => {
  const cached = JSON.stringify({ at: Date.now() - 2 * DAY, list: [ISS] });
  localStorage.setItem('mayhem.tle.orbcomm', cached);
  fakeFetch(() => reply(403, HTML_403));
  assert.deepEqual(await fetchGroup('orbcomm'), [ISS]);
  assert.equal(localStorage.getItem('mayhem.tle.orbcomm'), cached);
});

test('parseTles drops lines with a bad checksum and resynchronises after garbage', () => {
  const badSum = ISS.line2.slice(0, 68) + '0';
  assert.deepEqual(parseTles(`${ISS.name}\n${ISS.line1}\n${badSum}`), []);
  assert.deepEqual(parseTles(`${AO7.name}\n${AO7.line1}\n${ISS.line2}`), [], 'line 1 and line 2 of different satellites');
  assert.deepEqual(parseTles(tleText(ISS, AO7)), [ISS, AO7]);
  assert.deepEqual(parseTles(`<html>\nnoise\n${ISS.name}\n${ISS.line1}\n${ISS.line2}\n`), [ISS]);
});
