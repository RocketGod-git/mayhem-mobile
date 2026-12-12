const CACHE = 'mayhem-mobile-v3';
// map tiles already looked at, so a map opened off-grid still shows the ground (OSM allows keeping viewed tiles)
const TILES = 'mayhem-tiles-v1';
const TILE_MAX = 2000;
// on one bar of signal a request can hang for a minute: past this the saved copy is used and the network keeps going
const WAIT_MS = 3000;
// the Agency Atlas tiles: the page's atlas module keeps them in its own cache (7 days, read offline), never this worker
const ATLAS = 'atlas';
const isAtlas = (path) => /(^|\/)atlas\//.test(path);

self.addEventListener('install', (e) => { self.skipWaiting(); e.waitUntil(precache().catch(() => {})); });
self.addEventListener('activate', (e) => { e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k => k !== CACHE && k !== TILES && k !== ATLAS).map(k => caches.delete(k)))).then(() => self.clients.claim())); });

/** Every file of the app, saved once per deploy, so a part never opened online still works off-grid. The list
 *  (precache.json) is written by the deploy; without one (a local build) only what is loaded gets saved. */
let precacheAt = 0;
async function precache() {
  precacheAt = Date.now();
  const res = await fetch('./precache.json', { cache: 'no-cache' });
  if (!res.ok) return;
  const list = await res.clone().json();
  const c = await caches.open(CACHE);
  const had = await c.match('./precache.json');
  if (had && (await had.json()).commit === list.commit) return;
  const files = ['./', ...list.files.filter(f => !isAtlas(f))];
  for (let i = 0; i < files.length; i += 6) {
    await Promise.all(files.slice(i, i + 6).map(async (f) => {
      try { const r = await fetch(f, { cache: 'no-cache' }); if (r.ok) await c.put(f, r); } catch { /* the next visit tries again */ }
    }));
  }
  await c.put('./precache.json', res);
}

let tilePuts = 0;
async function trimTiles() {
  const c = await caches.open(TILES), keys = await c.keys();
  for (let i = 0; i < keys.length - TILE_MAX; i++) await c.delete(keys[i]);
}

/** The network first; when it fails or is slower than WAIT_MS, the saved copy (the network still refreshes it). */
async function netOrSaved(e, req, cacheName, init) {
  const net = fetch(req, init).then((res) => {
    if (res.ok && res.type !== 'opaque') {
      const copy = res.clone();
      e.waitUntil(caches.open(cacheName).then(async (c) => {
        await c.delete(req); await c.put(req, copy);
        if (cacheName === TILES && ++tilePuts % 100 === 0) await trimTiles();
      }).catch(() => {}));
    }
    return res;
  });
  const saved = () => caches.match(req).then(hit => hit || (req.mode === 'navigate' ? caches.match('./') : undefined));
  try {
    const first = await Promise.race([net, new Promise(r => setTimeout(r, WAIT_MS, null))]);
    if (first) return first;
    const hit = await saved();
    if (hit) { e.waitUntil(net.catch(() => {})); return hit; }
    return await net;
  } catch {
    return (await saved()) || new Response('offline', { status: 503 });
  }
}

self.addEventListener('fetch', (e) => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.hostname === 'tile.openstreetmap.org') { e.respondWith(netOrSaved(e, req, TILES)); return; }
  if (url.origin !== self.location.origin) return;
  // The APK is served from this origin so it needs no GitHub sign-in, but it is megabytes and is downloaded
  // once - keeping a copy in the cache would evict the app itself, so it goes straight to the network.
  if (/\.(apk|aab)$/.test(url.pathname)) return;
  // atlas tiles go straight to the network: the atlas module caches them itself
  if (isAtlas(url.pathname)) return;
  // a new deploy brings a new file list: saved in the background, at most every 10 minutes
  if (req.mode === 'navigate' && Date.now() - precacheAt > 600_000) e.waitUntil(precache().catch(() => {}));
  // Revalidate with the server every time (a 304 when unchanged) so a new deploy is never masked by the
  // browser's heuristic cache. A navigation request cannot take fetch options, so it goes through as-is.
  e.respondWith(netOrSaved(e, req, CACHE, req.mode === 'navigate' ? undefined : { cache: 'no-cache' }));
});
