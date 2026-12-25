export interface LoraMe { id: number; long: string; short: string; licensed: boolean }
/** Your node's names, in bytes: MeshCore keeps 31 of a name (Meshtastic 39, the same name goes to both), Meshtastic 4 of a short name. */
export const LORA_NAME_MAX = { long: 31, short: 4 } as const;
/** The longest start of `s` that fits in `max` UTF-8 bytes, never cutting an emoji or accented letter in half. */
export function loraClipBytes(s: string, max: number): string {
  const enc = new TextEncoder();
  if (enc.encode(s).length <= max) return s;
  let out = '';
  const parts = typeof Intl !== 'undefined' && 'Segmenter' in Intl ? Array.from(new (Intl as unknown as { Segmenter: new () => { segment(s: string): Iterable<{ segment: string }> } }).Segmenter().segment(s), x => x.segment) : Array.from(s);
  for (const g of parts) { if (enc.encode(out + g).length > max) break; out += g; }
  return out;
}

export interface LoraMeStorage { getItem(key: string): string | null; setItem(key: string, value: string): void }

// Read once and kept in memory: with storage blocked the made-up id must still be the same on every call.
export function loraMeStore(storage: LoraMeStorage, randomU32: () => number, key = 'mm.lora.me'): { get(): LoraMe; save(me: LoraMe): void } {
  let cur: LoraMe | null = null;
  const write = (me: LoraMe) => { try { storage.setItem(key, JSON.stringify(me)); } catch { /* storage blocked: kept for this session */ } };
  return {
    get(): LoraMe {
      if (!cur) {
        let raw: string | null = null, m: Partial<LoraMe> = {};
        try { raw = storage.getItem(key); const v: unknown = JSON.parse(raw ?? '{}'); if (v && typeof v === 'object') m = v as Partial<LoraMe>; } catch { /* a fresh node */ }
        let id = typeof m.id === 'number' ? m.id >>> 0 : 0;
        if (id === 0 || id === 0xffffffff) { id = (randomU32() >>> 0) || 0x4d4d4d4d; if (id === 0xffffffff) id = 0x4d4d4d4d; }
        const hex = id.toString(16).padStart(8, '0');
        cur = { id, long: loraClipBytes((typeof m.long === 'string' && m.long.trim()) || `Mayhem ${hex.slice(-4)}`, LORA_NAME_MAX.long), short: loraClipBytes((typeof m.short === 'string' && m.short.trim()) || hex.slice(-4), LORA_NAME_MAX.short), licensed: !!m.licensed };
        if (JSON.stringify(cur) !== raw) write(cur);
      }
      return { ...cur };
    },
    save(me: LoraMe): void { cur = { ...me }; write(cur); },
  };
}
