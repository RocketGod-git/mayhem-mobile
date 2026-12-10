/**
 * Flash backups kept in the browser (IndexedDB), the last few per board serial, alongside the downloaded file.
 * Every call is wrapped: a private window or blocked storage only means the list stays empty.
 */
export interface StoredBackup {
  id: string;
  serial: string;
  boardId: number;
  board: string;
  version: string;
  /** ms since 1970 */
  at: number;
  size: number;
  sumOk: boolean;
  data: Uint8Array;
}
export const KEEP_PER_SERIAL = 3;
const DB = 'mm-firmware', STORE = 'backups';

function openDb(): Promise<IDBDatabase> {
  return new Promise((res, rej) => {
    const r = indexedDB.open(DB, 1);
    r.onupgradeneeded = () => { r.result.createObjectStore(STORE, { keyPath: 'id' }); };
    r.onsuccess = () => res(r.result);
    r.onerror = () => rej(r.error);
    r.onblocked = () => rej(new Error('storage blocked'));
  });
}
function done(t: IDBTransaction): Promise<void> {
  return new Promise((res, rej) => { t.oncomplete = () => res(); t.onerror = () => rej(t.error); t.onabort = () => rej(t.error); });
}

/** Every stored backup, newest first. */
export async function listBackups(): Promise<StoredBackup[]> {
  try {
    const db = await openDb();
    try {
      const all = await new Promise<StoredBackup[]>((res, rej) => {
        const r = db.transaction(STORE, 'readonly').objectStore(STORE).getAll();
        r.onsuccess = () => res(r.result as StoredBackup[]); r.onerror = () => rej(r.error);
      });
      return all.sort((a, b) => b.at - a.at);
    } finally { db.close(); }
  } catch { return []; }
}

/** Keeps this backup and drops the oldest for the same serial past KEEP_PER_SERIAL. False when storage is unavailable. */
export async function storeBackup(b: Omit<StoredBackup, 'id'>): Promise<boolean> {
  try {
    const all = await listBackups();
    const db = await openDb();
    try {
      const t = db.transaction(STORE, 'readwrite'), s = t.objectStore(STORE);
      s.put({ ...b, id: `${b.serial}-${b.at}` });
      all.filter(x => x.serial === b.serial).slice(KEEP_PER_SERIAL - 1).forEach(x => s.delete(x.id));
      await done(t);
      return true;
    } finally { db.close(); }
  } catch { return false; }
}

export async function deleteBackup(id: string): Promise<void> {
  try {
    const db = await openDb();
    try { const t = db.transaction(STORE, 'readwrite'); t.objectStore(STORE).delete(id); await done(t); } finally { db.close(); }
  } catch { /* storage unavailable */ }
}
