/**
 * FQ's downloads: atlas tiles anywhere (not only the 3x3 around the device that Dispatch keeps), the place and postal
 * shards, the per-tile extras and the airport list. Each file is kept in the same cache storage as the atlas ('atlas',
 * by URL), so a tile Dispatch already fetched is not fetched again, and is used for 7 days, then offline after that.
 * A sidecar that is not there yet (404) is remembered as missing for a while and FQ works without it. The worldwide
 * name index (fq/w) is read the same way: worldSearch() is null until the build publishes it, and the caller then
 * searches the tiles around the reference as before.
 */
import { ATLAS_BASE, ATLAS_MAX_AGE, cacheStore, fetchText, type AtlasIndex, type AtlasStore, type FetchText } from './atlas.js';
import {
  FQ_TILE_CACHE, FQ_WORLD_FILES, FQ_WORLD_PAGE, FqSet, agencyOf, airports, mergeWorld, parseExtras, parseIndex, parsePlaces,
  parseTile, parseWorldShard, parseZips, placeFold, placeShard, postalFold, postalShard, tilesForRadius, worldCertain,
  FQ_SCAN_TILES, scanTiles, type FqScanTile,
  worldHits, worldPlan, type FqAgency, type FqAirport, type FqExtra, type FqIndex, type FqPlace, type FqTile,
  type FqWorldEntry, type FqWorldHit, type FqWorldPlan,
} from './fq.js';

/** How long a missing sidecar is not asked for again (ms). */
export const FQ_MISS_MS = 30 * 60_000;
/** World index files kept parsed at once. */
export const FQ_WORLD_CACHE = 96;

/** A world search so far: its hits nearest first, how many of them are final, and whether "more" can add any. */
export interface FqWorldResult {
  plan: FqWorldPlan;
  hits: FqWorldHit[];
  /** The first [certain] hits are in their final order (no file not read yet can hold a nearer one). */
  certain: number;
  /** Files of the plan not read yet (a next call with a bigger [want] reads them). */
  left: number;
  /** More can be shown: hits past [want], or files not read yet. */
  more: boolean;
}

/**
 * A wide search so far: the tiles in its circle nearest first, how many are read, and what was kept of each (only
 * the part a search needs, so a thousand km of tiles is not held in memory).
 */
export interface FqScan {
  plan: FqScanTile[];
  read: number;
  parts: FqTile[];
  /** Everything kept so far, as one set. */
  set: FqSet;
  /** Tiles of the plan not read yet (the next call reads them). */
  left: number;
}

export class FqData {
  private tiles = new Map<string, FqTile>();
  private pending = new Map<string, Promise<FqTile | null>>();
  private extras = new Map<string, Map<number, FqExtra> | null>();
  private shards = new Map<string, FqPlace[]>();
  private world = new Map<string, FqWorldEntry[]>();
  private missAt = new Map<string, number>();
  private idx: Promise<AtlasIndex | null> | null = null;
  private fqIdx: { at: number; p: Promise<FqIndex | null> } | null = null;
  private airList: Promise<Map<string, [number, number, string]>> | null = null;

  constructor(readonly base = ATLAS_BASE, private readonly fetchFn: FetchText = fetchText, private readonly store: AtlasStore = cacheStore(),
    private readonly now: () => number = () => Date.now(), private readonly airportsUrl = 'assets/airports.json') {}

  /** A file: the kept copy while younger than 7 days, else a fresh one, else the kept copy however old. */
  private async file(name: string): Promise<string | null> {
    const url = this.base + name, kept = await this.store.get(url).catch(() => null);
    if (kept && this.now() - kept.at < ATLAS_MAX_AGE) return kept.text;
    const miss = this.missAt.get(name);
    if (!kept && miss && this.now() - miss < FQ_MISS_MS) return null;
    const t = await this.fetchFn(url);
    if (t !== null) { await this.store.put(url, t).catch(() => undefined); return t; }
    if (!kept) this.missAt.set(name, this.now());
    return kept?.text ?? null;
  }
  private async json(name: string): Promise<unknown> {
    const t = await this.file(name); if (t === null) return null;
    try { return JSON.parse(t); } catch { return null; }
  }

  /** The atlas index (which tiles exist, the credits). */
  index(): Promise<AtlasIndex | null> {
    this.idx ??= this.json('index.json').then(j => {
      const o = j as AtlasIndex | null;
      if (!o || !Array.isArray(o.tiles)) { this.idx = null; return null; }
      return o;
    });
    return this.idx;
  }
  /** The sidecar index, or null until the atlas build has written one (asked again after FQ_MISS_MS). */
  fqIndex(): Promise<FqIndex | null> {
    if (this.fqIdx && (this.now() - this.fqIdx.at < FQ_MISS_MS)) return this.fqIdx.p;
    const p = this.json('fq/index.json').then(parseIndex);
    this.fqIdx = { at: this.now(), p };
    return p;
  }

  /** One tile, parsed, kept among the FQ_TILE_CACHE used last. */
  tile(key: string): Promise<FqTile | null> {
    const have = this.tiles.get(key);
    if (have) { this.tiles.delete(key); this.tiles.set(key, have); return Promise.resolve(have); }
    let p = this.pending.get(key);
    if (!p) {
      p = this.json(`${key}.json`).then(j => {
        this.pending.delete(key);
        if (!j) return null;
        const t = parseTile(key, j as never);
        this.tiles.set(key, t);
        while (this.tiles.size > FQ_TILE_CACHE) { const old = this.tiles.keys().next().value as string; this.tiles.delete(old); this.extras.delete(old); }
        return t;
      });
      this.pending.set(key, p);
    }
    return p;
  }
  /** The rows of every tile a circle touches (the ones the index lists). */
  async around(lat: number, lon: number, km: number): Promise<FqSet> {
    const idx = await this.index();
    const have = new Set(idx?.tiles ?? []);
    const keys = tilesForRadius(lat, lon, km).filter(k => have.has(k));
    return new FqSet(await Promise.all(keys.map(k => this.tile(k))));
  }

  /** A wide search around [ref] out to [km], nothing read yet (scanMore() reads it). */
  async scanStart(ref: { lat: number; lon: number }, km: number): Promise<FqScan> {
    const idx = await this.index();
    const plan = scanTiles(ref, km, new Set(idx?.tiles ?? []));
    return { plan, read: 0, parts: [], set: new FqSet([]), left: plan.length };
  }
  /**
   * The next [budget] tiles of a wide search, nearest first, four at a time: [pick] keeps what the search needs of
   * each, the tile itself goes back to the cache of the ones used last.
   */
  async scanMore(sc: FqScan, pick: (t: FqTile) => FqTile, budget = FQ_SCAN_TILES): Promise<FqScan> {
    const parts = [...sc.parts];
    let read = sc.read;
    const end = Math.min(sc.plan.length, read + Math.max(1, budget));
    while (read < end) {
      const keys = sc.plan.slice(read, Math.min(end, read + 4)).map(t => t.key);
      const tiles = await Promise.all(keys.map(k => this.tile(k)));
      for (const t of tiles) if (t) parts.push(pick(t));
      read += keys.length;
    }
    return { plan: sc.plan, read, parts, set: new FqSet(parts), left: sc.plan.length - read };
  }

  /** The FCC service and station class of a tile's rows, when the sidecar is there and was written for this tile. */
  async extrasFor(t: FqTile): Promise<Map<number, FqExtra> | null> {
    if (this.extras.has(t.key)) return this.extras.get(t.key) ?? null;
    const fi = await this.fqIndex();
    const x = fi?.x ? parseExtras(await this.json(`fq/x/${t.key}.json`), t) : null;
    this.extras.set(t.key, x);
    return x;
  }
  /** The parsed tiles in memory (a detail card reads their extras). */
  loaded(key: string): FqTile | undefined { return this.tiles.get(key); }

  /** The places whose name could be [text] (one shard), or [] while there is no place index. */
  async placeRows(text: string): Promise<FqPlace[]> {
    const fi = await this.fqIndex(); if (!fi) return [];
    const k = placeShard(placeFold(text));
    if (!fi.n.includes(k)) return [];
    return this.shard(`n/${k}`, parsePlaces);
  }
  /** The postal codes in the shard of [code], or []. */
  async zipRows(code: string): Promise<FqPlace[]> {
    const fi = await this.fqIndex(); if (!fi) return [];
    const k = postalShard(postalFold(code));
    if (!fi.z.includes(k)) return [];
    return this.shard(`z/${k}`, parseZips);
  }
  private async shard(name: string, parse: (j: unknown) => FqPlace[]): Promise<FqPlace[]> {
    const have = this.shards.get(name); if (have) return have;
    const rows = parse(await this.json(`fq/${name}.json`));
    if (this.shards.size > 24) this.shards.delete(this.shards.keys().next().value as string);
    this.shards.set(name, rows);
    return rows;
  }

  /** The worldwide name index, or null while the build has not published one. */
  async worldIndex() { return (await this.fqIndex())?.w ?? null; }
  /** One fq/w file, parsed and kept among the FQ_WORLD_CACHE used last ([] when it is missing). */
  private async worldFile(name: string): Promise<FqWorldEntry[]> {
    const have = this.world.get(name);
    if (have) { this.world.delete(name); this.world.set(name, have); return have; }
    const j = await this.json(`fq/w/${name}.json`);
    const rows = parseWorldShard(j);
    // a file that is not there (the 404 backoff in file()) is asked for again later, not kept as empty
    if (j === null) return rows;
    this.world.set(name, rows);
    while (this.world.size > FQ_WORLD_CACHE) this.world.delete(this.world.keys().next().value as string);
    return rows;
  }
  /** Whether a world file is parsed already (it costs no download). */
  private worldHas(name: string): boolean { return this.world.has(name); }

  /**
   * Licensees and airports anywhere in the world whose name has every word of [text] (each as a word start, accent
   * and case blind) or that are of the category a word names ("fd" is fire too), nearest to [ref] first. Reads the
   * plan's files nearest first until [want] hits are certain, at most [maxFiles] new downloads per call; call again
   * with a bigger [want] for more (what was read is kept). Null when there is no world index yet or no word of
   * [text] can be looked up: then search the tiles around [ref] (around(), nameRows()).
   */
  async worldSearch(text: string, ref: { lat: number; lon: number }, want = FQ_WORLD_PAGE, maxFiles = FQ_WORLD_FILES): Promise<FqWorldResult | null> {
    const w = await this.worldIndex(); if (!w) return null;
    const plan = worldPlan(text, w, ref); if (!plan) return null;
    const lists: FqWorldEntry[][] = [];
    let i = 0, fetched = 0, hits: FqWorldHit[] = [];
    while (i < plan.files.length) {
      // the next files in distance order, at most four at once and [maxFiles] new downloads per call
      const batch: string[] = [];
      while (i < plan.files.length && batch.length < 4) {
        const f = plan.files[i];
        if (!this.worldHas(f.name)) { if (fetched >= maxFiles) break; fetched++; }
        batch.push(f.name); i++;
      }
      if (!batch.length) break;
      lists.push(...await Promise.all(batch.map(n => this.worldFile(n))));
      hits = worldHits(mergeWorld(lists), plan.terms, ref);
      const next = plan.files[i]?.minKm ?? Infinity;
      if (worldCertain(hits, next) >= want) break;
    }
    const next = plan.files[i]?.minKm ?? Infinity;
    const left = plan.files.length - i;
    return { plan, hits, certain: worldCertain(hits, next), left, more: left > 0 || hits.length > want };
  }

  /**
   * A world hit as a full agency for its detail card: its rows in the tiles nearest [ref] (at most [maxTiles], the
   * nearest first), measured from [ref]. Null when those tiles no longer have it (another week's build).
   */
  async worldAgency(hit: FqWorldHit, ref: { lat: number; lon: number }, maxTiles = 4): Promise<FqAgency | null> {
    if (hit.entry.t !== 'agency') return null;
    const idx = await this.index();
    const have = new Set(idx?.tiles ?? []);
    const keys = [...new Set([hit.near, ...hit.entry.tiles].map(t => t.tile))].filter(k => have.has(k))
      .map(k => ({ k, t: hit.entry.tiles.find(x => x.tile === k)! }))
      .sort((a, b) => (a.k === hit.near.tile ? -1 : b.k === hit.near.tile ? 1 : 0) || distSq(ref, a.t) - distSq(ref, b.t))
      .slice(0, Math.max(1, Math.min(maxTiles, FQ_TILE_CACHE))).map(x => x.k);
    const set = new FqSet(await Promise.all(keys.map(k => this.tile(k))));
    const rows = set.rows.filter(r => r.key === hit.entry.key);
    return rows.length ? agencyOf(rows, ref) : null;
  }
  /** A world airport hit as the airport card reads it, from its tile. */
  async worldAirport(hit: FqWorldHit, ref: { lat: number; lon: number }): Promise<FqAirport | null> {
    if (hit.entry.t !== 'airport') return null;
    const t = await this.tile(hit.near.tile);
    return airports(new FqSet([t]), ref, Infinity).find(a => a.ident === hit.entry.key) ?? null;
  }

  /** Every airport the app ships (ident to position and name), for an ident typed anywhere in the world. */
  airportList(): Promise<Map<string, [number, number, string]>> {
    this.airList ??= (async () => {
      const m = new Map<string, [number, number, string]>();
      try {
        const t = await this.fetchFn(this.airportsUrl);
        const rows = t ? JSON.parse(t) as [string, number, number, string][] : [];
        for (const r of rows) if (Array.isArray(r) && typeof r[0] === 'string') m.set(r[0], [Number(r[1]), Number(r[2]), String(r[3] ?? '')]);
      } catch { /* no list: airports are still found in the tiles around */ }
      if (!m.size) this.airList = null;
      return m;
    })();
    return this.airList;
  }
}

const distSq = (a: { lat: number; lon: number }, b: { lat: number; lon: number }) => {
  const dLon = (((b.lon - a.lon) % 360) + 540) % 360 - 180;
  return (b.lat - a.lat) ** 2 + (dLon * Math.cos(a.lat * Math.PI / 180)) ** 2;
};
