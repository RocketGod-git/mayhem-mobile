/**
 * Dispatch REC storage: the recorded calls' rows and WAVs, kept in IndexedDB so they outlast a reload or a restart.
 * Two stores in one database: the rows (small, all read at once for the RECORDED list) and the WAVs as Blobs (read one
 * at a time, to play or to export). Every write is one transaction for a row and its audio, off the radio's thread.
 * No fixed cap: the browser's own quota is the limit, and a write it refuses says so ([RecFull]).
 */
import { REC_AUDIO, REC_CALLS, REC_DB, type RecRow } from './dsp/fleet/rec.js';

/** The device has no room for another recording. */
export class RecFull extends Error { constructor() { super('storage full'); } }

let opening: Promise<IDBDatabase> | null = null;
function db(): Promise<IDBDatabase> {
  return opening ??= new Promise((ok, no) => {
    const r = indexedDB.open(REC_DB, 1);
    r.onupgradeneeded = () => {
      const d = r.result;
      if (!d.objectStoreNames.contains(REC_CALLS)) d.createObjectStore(REC_CALLS, { keyPath: 'id' });
      if (!d.objectStoreNames.contains(REC_AUDIO)) d.createObjectStore(REC_AUDIO, { keyPath: 'id' });
    };
    r.onsuccess = () => ok(r.result);
    r.onerror = () => { opening = null; no(r.error); };
  });
}
const full = (e: unknown) => (e as DOMException | null)?.name === 'QuotaExceededError';
const done = (t: IDBTransaction) => new Promise<void>((ok, no) => { t.oncomplete = () => ok(); t.onabort = t.onerror = () => no(full(t.error) ? new RecFull() : t.error); });

/** Keeps one call: its row, and its WAV when it has one. */
export async function recSave(row: RecRow, wav: Uint8Array | null): Promise<void> {
  const d = await db(), t = d.transaction([REC_CALLS, REC_AUDIO], 'readwrite');
  try {
    t.objectStore(REC_CALLS).put(row);
    if (wav) t.objectStore(REC_AUDIO).put({ id: row.id, wav: new Blob([wav], { type: 'audio/wav' }) });
  } catch (e) { t.abort(); throw full(e) ? new RecFull() : e; }
  return done(t);
}
/** Every recorded call's row, newest first. */
export async function recRows(): Promise<RecRow[]> {
  const d = await db();
  return new Promise((ok, no) => {
    const r = d.transaction(REC_CALLS).objectStore(REC_CALLS).getAll();
    r.onsuccess = () => ok((r.result as RecRow[]).sort((a, b) => b.startMs - a.startMs));
    r.onerror = () => no(r.error);
  });
}
/** A recorded call's WAV bytes, or null. */
export async function recWav(id: string): Promise<Uint8Array | null> {
  const b = await recWavBlob(id);
  return b ? new Uint8Array(await b.arrayBuffer()) : null;
}
/** A recorded call's WAV as kept (a Blob, not read into memory), or null. */
export async function recWavBlob(id: string): Promise<Blob | null> {
  const d = await db();
  const v = await new Promise<{ wav: Blob } | undefined>((ok, no) => { const r = d.transaction(REC_AUDIO).objectStore(REC_AUDIO).get(id); r.onsuccess = () => ok(r.result); r.onerror = () => no(r.error); });
  return v?.wav ?? null;
}
/** Deletes every recorded call and its audio. */
export async function recWipe(): Promise<void> {
  const d = await db(), t = d.transaction([REC_CALLS, REC_AUDIO], 'readwrite');
  t.objectStore(REC_CALLS).clear(); t.objectStore(REC_AUDIO).clear();
  return done(t);
}
