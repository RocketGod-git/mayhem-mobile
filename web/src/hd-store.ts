export const hdLogoKey = (hz: number, program: string | number) => `${hz}/${program}`;

export function hdParseLogoKey(key: string): { hz: number; program: string } | null {
  const m = /^(\d+)\/(-?\d+)$/.exec(key);
  return m ? { hz: Number(m[1]), program: m[2] } : null;
}

// Logos live in IndexedDB. Logos an older version kept in localStorage stay there until IndexedDB confirms it holds them.
export function hdStationsJson<T extends { hz: number; logos: Record<string, string> }>(recs: Iterable<T>, unmoved: ReadonlyMap<number, Record<string, string>>): string {
  return JSON.stringify([...recs].map(rec => {
    const { logos: _l, ...r } = rec, old = unmoved.get(rec.hz);
    return old ? { ...r, logos: old } : r;
  }));
}
