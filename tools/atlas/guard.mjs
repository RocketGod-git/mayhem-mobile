// A new Agency Atlas build never publishes less than the one that is live. Run after build.mjs, before publishing:
//   node tools/atlas/guard.mjs --old <live atlas/v1 folder> --new <built atlas/v1 folder> [--drop 0.10]
// Each live tile the new build lost, or that lost more than --drop of its rows (a source that half downloaded, a
// parser that broke), is put back from the live copy, with its FQ service sidecar so the two still match. FQ's place
// and postal index is kept from the live copy when the new one is missing or smaller by more than --drop. Rows a
// source really dropped (licenses that expired) still go when the change is small. Everything put back is listed.
import fs from 'node:fs';
import path from 'node:path';

const args = Object.fromEntries(process.argv.slice(2).reduce((a, v, i, all) => (v.startsWith('--') ? a.concat([[v.slice(2), all[i + 1]]]) : a), []));
const OLD = args.old, NEW = args.new, DROP = Number(args.drop ?? 0.10);
if (!OLD || !NEW) { console.error('usage: guard.mjs --old <dir> --new <dir> [--drop 0.10]'); process.exit(2); }

const readJson = f => { try { return JSON.parse(fs.readFileSync(f, 'utf8')); } catch { return null; } };
const rows = t => (t && Array.isArray(t.lic) ? t.lic.length : 0) + (t && Array.isArray(t.air) ? t.air.length : 0);
const copy = (from, to) => { fs.mkdirSync(path.dirname(to), { recursive: true }); fs.copyFileSync(from, to); };

const oldIndex = readJson(path.join(OLD, 'index.json'));
const newIndex = readJson(path.join(NEW, 'index.json'));
if (!oldIndex || !Array.isArray(oldIndex.tiles)) { console.log('guard: no live atlas to compare with, nothing to keep'); process.exit(0); }
if (!newIndex || !Array.isArray(newIndex.tiles)) { console.error('::error::guard: the new build has no index.json'); process.exit(1); }

const have = new Set(newIndex.tiles);
const kept = [];
for (const k of oldIndex.tiles) {
  const oldFile = path.join(OLD, `${k}.json`);
  if (!fs.existsSync(oldFile)) continue;
  const before = rows(readJson(oldFile));
  const after = have.has(k) ? rows(readJson(path.join(NEW, `${k}.json`))) : -1;
  if (after >= 0 && after >= before * (1 - DROP)) continue;
  copy(oldFile, path.join(NEW, `${k}.json`));
  // the service sidecar is tied to its tile by row count and hash: keep the live pair, or none
  const oldX = path.join(OLD, 'fq', 'x', `${k}.json`), newX = path.join(NEW, 'fq', 'x', `${k}.json`);
  if (fs.existsSync(oldX)) copy(oldX, newX); else if (fs.existsSync(newX)) fs.unlinkSync(newX);
  have.add(k);
  kept.push(`${k} (${after < 0 ? 'missing' : after} rows, live ${before})`);
}
newIndex.tiles = [...have].sort();
fs.writeFileSync(path.join(NEW, 'index.json'), JSON.stringify(newIndex));

// FQ's place and postal index: all or nothing, so shards and index.json always agree
const shards = dir => { try { return fs.readdirSync(dir).length; } catch { return 0; } };
const oldFq = path.join(OLD, 'fq'), newFq = path.join(NEW, 'fq');
const oldPlaces = shards(path.join(oldFq, 'n')) + shards(path.join(oldFq, 'z'));
const newPlaces = shards(path.join(newFq, 'n')) + shards(path.join(newFq, 'z'));
let places = 'new';
if (oldPlaces > 0 && (!fs.existsSync(path.join(newFq, 'index.json')) || newPlaces < oldPlaces * (1 - DROP))) {
  for (const sub of ['n', 'z']) {
    fs.rmSync(path.join(newFq, sub), { recursive: true, force: true });
    const src = path.join(oldFq, sub);
    if (fs.existsSync(src)) for (const f of fs.readdirSync(src)) copy(path.join(src, f), path.join(newFq, sub, f));
  }
  copy(path.join(oldFq, 'index.json'), path.join(newFq, 'index.json'));
  places = `kept live (new had ${newPlaces} shards, live ${oldPlaces})`;
}

console.log(`guard: ${oldIndex.tiles.length} live tiles, ${kept.length} put back from the live copy; FQ places ${places}`);
for (const k of kept.slice(0, 200)) console.log(`  kept ${k}`);
if (kept.length > 200) console.log(`  ... and ${kept.length - 200} more`);
if (kept.length > 0 || places !== 'new') console.log(`::warning::atlas guard kept ${kept.length} live tiles${places !== 'new' ? ' and the live FQ place index' : ''}`);
