/**
 * FQ's downloads: atlas tiles anywhere (not only the 3x3 around the device that Dispatch keeps), the place and postal
 * shards, the per-tile extras and the airport list. Each file is kept in the same cache storage as the atlas ('atlas',
 * by URL), so a tile Dispatch already fetched is not fetched again, and is used for 7 days, then offline after that.
 * A sidecar that is not there yet (404) is remembered as missing for a while and FQ works without it.
 */
import { ATLAS_BASE, ATLAS_MAX_AGE, cacheStore, fetchText, type AtlasIndex, type AtlasStore, type FetchText } from './atlas.js';
import {
  FQ_TILE_CACHE, FqSet, parseExtras, parseIndex, parsePlaces, parseTile, parseZips, placeFold, placeShard, postalFold,
  postalShard, tilesForRadius, type FqExtra, type FqIndex, type FqPlace, type FqTile,
} from './fq.js';

/** How long a missing sidecar is not asked for again (ms). */
export const FQ_MISS_MS = 30 * 60_000;

export class FqData {
  private tiles = new Map<string, FqTile>();
  private pending = new Map<string, Promise<FqTile | null>>();
  private extras = new Map<string, Map<number, FqExtra> | null>();
  private shards = new Map<string, FqPlace[]>();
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
