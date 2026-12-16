/**
 * The Wi-Fi app on the page: network, client and 802.15.4 cards, their detail panels, and the vendor table (an OUI
 * list fetched the first time the app opens), and the sort and filter. The only state kept here is the order SIGNAL
 * and BUSIEST hold between resorts.
 */
import type { WifiClient, WifiNet, WlanSnap, ZbNode, ZbPan } from './dsp/wlan/model.js';
import { wifiCenter, zbCenter } from './dsp/wlan/model.js';
import { matchDevice, devIdReady, DEV_CAT, type DevHit } from './devid.js';

const esc = (s: string) => s.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]!));

type WlStop = { label: string; hz: number };
/** 2.4 GHz: Wi-Fi channels 1 to 13, then 2480 MHz for 802.15.4 channels 25 and 26. */
const STOPS_24: WlStop[] = [
  ...Array.from({ length: 13 }, (_, i) => ({ label: String(i + 1), hz: wifiCenter(i + 1) })),
  { label: '2480', hz: 2480e6 },
];
/** 5 GHz: the UNII-1/2A/2C/3 20 MHz channels. Only a radio that tunes past 5 GHz (a HackRF or a Pluto, not a
 *  dongle) can reach these, so [wlanStopsFor] drops them on a radio whose top is below them. */
const CH_5 = [36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165];
const STOPS_5: WlStop[] = CH_5.map(ch => ({ label: String(ch), hz: wifiCenter(ch) }));
/** Every stop the Wi-Fi sweep knows, 2.4 GHz then 5 GHz; a radio takes the subset it can tune via [wlanStopsFor]. */
export const WLAN_STOPS: WlStop[] = [...STOPS_24, ...STOPS_5];
/** The stops a radio whose highest tunable frequency is `maxHz` can actually reach. */
export function wlanStopsFor(maxHz: number): WlStop[] {
  const reach = WLAN_STOPS.filter(s => s.hz <= maxHz);
  // a radio that reaches none of them (a dongle tops out at 1.766 GHz) still gets the 2.4 GHz list, so the screen has
  // a channel to sit on while it says the radio cannot receive this
  return reach.length ? reach : STOPS_24;
}
export const WLAN_DWELL_MS = 400;

// ---- vendors ---------------------------------------------------------------------------------------------------
const OUI = new Map<string, string>();
let ouiLoad: Promise<void> | null = null;
/** Reads assets/oui.txt ("name<TAB>OUI,OUI,..." lines) once. */
export function loadOui(): Promise<void> {
  ouiLoad ??= fetch('assets/oui.txt').then(r => (r.ok ? r.text() : '')).then(t => parseOui(t)).catch(() => undefined);
  return ouiLoad;
}
export function parseOui(t: string): void {
  for (const line of t.split('\n')) {
    if (!line || line[0] === '#') continue;
    const tab = line.indexOf('\t');
    if (tab < 0) continue;
    const name = line.slice(0, tab);
    for (const o of line.slice(tab + 1).split(',')) if (o) OUI.set(o.trim().toUpperCase(), name);
  }
}
/** The company behind a MAC address, '' when it is randomized or unknown. */
export function vendorOf(mac: string): string {
  const b0 = parseInt(mac.slice(0, 2), 16);
  if (b0 & 2) return '';
  return OUI.get(mac.replace(/:/g, '').slice(0, 6).toUpperCase()) ?? '';
}

// ---- notable devices (devid.ts): a network by its SSID and BSSID, a client by its MAC ---------------------------
const noteMemo = new Map<string, DevHit | null>();
let noteMemoReady = false;
/** Matched once per key; forgotten when the table comes in, so what was read before it is read again. */
function memoNote(key: string, f: () => DevHit | null): DevHit | null {
  const ready = devIdReady();
  if (ready !== noteMemoReady) { noteMemo.clear(); noteMemoReady = ready; }
  if (!noteMemo.has(key)) { if (noteMemo.size > 20_000) noteMemo.clear(); noteMemo.set(key, f()); }
  return noteMemo.get(key)!;
}
/** The notable identity of a network, from its SSID and BSSID. */
export const netNotable = (n: WifiNet): DevHit | null => memoNote(`n|${n.bssid}|${n.ssid}`, () => matchDevice(n.ssid || null, n.bssid, null));
/** The notable identity of a client, from its MAC alone. */
export const cliNotable = (c: WifiClient): DevHit | null => memoNote(`c|${c.mac}`, () => matchDevice(null, c.mac, null));
/** The chip, colored edge and reason line a notable card carries. */
const noteLine = (h: DevHit) => `<div class="dv-note"><span class="acnote">${esc(DEV_CAT[h.cat].label)}</span><span>${esc(h.readable)} · ${esc(h.reason)}</span></div>`;
const noteRow = (h: DevHit) => field('Notable', `${h.readable} · ${h.reason} · ${h.source}`);

// ---- helpers ---------------------------------------------------------------------------------------------------
export const wlAgo = (ms: number) => ms < 2_000 ? 'now' : ms < 60_000 ? `${Math.floor(ms / 1000)} s ago` : ms < 3_600_000 ? `${Math.floor(ms / 60_000)} min ago` : `${Math.floor(ms / 3_600_000)} h ago`;
const clock = (ms: number) => new Date(ms).toTimeString().slice(0, 8);
const LIVE_MS = 8_000;
const hex4 = (v: number) => v.toString(16).padStart(4, '0').toUpperCase();
const field = (name: string, value: string) => `<div><b>${esc(name)}</b><span>${esc(value)}</span></div>`;
const secTag = (s: string) => s === 'Open' ? 'OPEN' : s.toUpperCase();
const netTitle = (n: WifiNet) => n.ssid || '(hidden network)';
/** The owner of a BSSID: its vendor, or that it is locally administered (a second SSID on one router, or a mesh). */
const bssidMaker = (n: WifiNet) => vendorOf(n.bssid) || (n.random ? 'locally administered BSSID' : 'unknown maker');
const ssidOfBssid = (snap: WlanSnap | null, b: string) => snap?.nets.find(n => n.bssid === b)?.ssid ?? '';

function card(sel: boolean, live: boolean, key: string, kind: string, tag: string, tagCls: string, title: string, sub: string, big: string, bigLabel: string, right: string, foot: string, extra = '', note: DevHit | null = null): string {
  return `<div class="mt-card wl ${sel ? 'sel' : ''} ${live ? '' : 'dim'} ${note ? 'notable' : ''}" data-wl="${esc(kind)}:${esc(key)}"${note ? ` style="--nc:${DEV_CAT[note.cat].color}"` : ''}>`
    + `<div class="mt-h"><span class="ble-k ${tagCls}">${esc(tag)}</span><span class="mt-k"><b>${esc(title)}</b><small>${esc(sub)}</small></span><span class="mt-live ${live ? 'on' : ''}"><i></i>${live ? 'LIVE' : ''}</span></div>`
    + (note ? noteLine(note) : '') + extra
    + `<div class="mt-clk"><b>${esc(big)}</b><small>${esc(bigLabel)}</small><em>${esc(right)}</em></div>`
    + `<div class="mt-hex">${esc(foot)}</div></div>`;
}

// ---- networks ----------------------------------------------------------------------------------------------------
export function netCard(n: WifiNet, now: number, sel: boolean): string {
  const live = now - n.last < LIVE_MS;
  const w = n.wps, wpsLine = w && (w.manufacturer || w.model || w.serial)
    ? `<div class="wl-wps">WPS · ${esc([w.manufacturer, w.model, w.modelNo && w.modelNo !== w.model ? w.modelNo : '', w.serial ? `s/n ${w.serial}` : ''].filter(Boolean).join(' · '))}</div>` : '';
  const sub = [bssidMaker(n), `ch ${n.ch}`, n.gen, n.country].filter(Boolean).join(' · ');
  const right = `${n.beacons + n.probeResps} heard${n.clients.length ? ` · ${n.clients.length} client${n.clients.length === 1 ? '' : 's'}` : ''}`;
  return card(sel, live, n.bssid, 'net', secTag(n.security), n.security === 'Open' ? 'trk' : '', netTitle(n), sub, `${Math.round(n.snr)} dB`, 'SIGNAL', right, `${n.bssid} · first ${wlAgo(now - n.first)}`, wpsLine, netNotable(n));
}
export function netDetail(n: WifiNet, snap: WlanSnap | null, now: number): string {
  const w = n.wps;
  const note = netNotable(n);
  const rows = [
    ...(note ? [noteRow(note)] : []),
    field('BSSID', n.bssid), field('Maker', bssidMaker(n)), field('Channel', `${n.ch} (${(wifiCenter(n.ch) / 1e6).toFixed(0)} MHz)`),
    field('Security', n.security), field('Standard', n.gen), field('Rates', n.rates.length ? `${n.rates.join(', ')} Mbps` : '-'),
    field('Country', n.country || '-'), field('Beacon interval', n.beaconTu ? `${n.beaconTu} TU (${Math.round(n.beaconTu * 1.024)} ms)` : '-'),
    field('Vendor elements', n.vendorIes.join(', ') || '-'), field('Heard', `${n.beacons} beacons · ${n.probeResps} probe responses · last at ${n.phy}`),
    field('Data frames', n.data ? `${n.data} (${n.dataProtected} encrypted, not read)` : '-'),
    field('First heard', `${clock(n.first)} · ${wlAgo(now - n.first)}`), field('Last heard', `${clock(n.last)} · ${wlAgo(now - n.last)}`),
  ];
  if (w) {
    if (w.manufacturer) rows.push(field('WPS manufacturer', w.manufacturer));
    if (w.model) rows.push(field('WPS model', w.model));
    if (w.modelNo) rows.push(field('WPS model number', w.modelNo));
    if (w.serial) rows.push(field('WPS serial', w.serial));
    if (w.deviceName) rows.push(field('WPS device name', w.deviceName));
    if (w.deviceType) rows.push(field('WPS device type', w.deviceType));
    if (w.configured !== undefined) rows.push(field('WPS state', w.configured ? 'configured' : 'not configured'));
  }
  const clients = n.clients.map(c => snap?.clients.find(x => x.mac === c)).filter((c): c is WifiClient => !!c);
  return `<div class="mt-dh"><b>${esc(netTitle(n))}</b><span>${esc(secTag(n.security))} · ${esc(bssidMaker(n).toUpperCase())}</span><button class="chip" data-wdo="close">✕</button></div>`
    + `<div class="mt-fields">${rows.join('')}</div>`
    + (clients.length ? `<div class="caption">CLIENTS · ${clients.length}</div><div class="wl-rows">${clients.map(c => `<div data-wl="cli:${esc(c.mac)}"><span>${esc(c.mac)}</span><span>${esc(c.random ? 'random' : vendorOf(c.mac) || 'unknown')}</span><span>${Math.round(c.snr)} dB</span><span>${esc(wlAgo(now - c.last))}</span></div>`).join('')}</div>` : '');
}

// ---- clients -----------------------------------------------------------------------------------------------------
const probeText = (c: WifiClient) => c.probes.length ? c.probes.map(p => p ? `"${p}"` : 'any network').join(', ') : '';
export function clientCard(c: WifiClient, snap: WlanSnap | null, now: number, sel: boolean): string {
  const live = now - c.last < LIVE_MS;
  const maker = c.random ? 'randomized MAC' : vendorOf(c.mac) || 'unknown maker';
  const on = c.bssid ? (ssidOfBssid(snap, c.bssid) || c.bssid) : '';
  const looks = probeText(c);
  const extra = looks ? `<div class="wl-wps">LOOKING FOR · ${esc(looks)}</div>` : '';
  const frames = Object.values(c.frames).reduce((a, b) => a + b, 0);
  return card(sel, live, c.mac, 'cli', c.random ? 'RANDOM' : 'DEVICE', c.random ? 'trk' : '', c.mac, [maker, on ? `on ${on}` : '', `ch ${c.ch}`].filter(Boolean).join(' · '), `${Math.round(c.snr)} dB`, 'SIGNAL', `${frames} frames`, `first ${wlAgo(now - c.first)}`, extra, cliNotable(c));
}
export function clientDetail(c: WifiClient, snap: WlanSnap | null, now: number): string {
  const note = cliNotable(c);
  const rows = [
    ...(note ? [noteRow(note)] : []),
    field('MAC', `${c.mac}${c.random ? ' (randomized: changes, so one phone can show up as several)' : ''}`),
    field('Maker', c.random ? 'hidden by the random address' : vendorOf(c.mac) || 'unknown'),
    field('Connected to', c.bssid ? `${ssidOfBssid(snap, c.bssid) || '(network not heard)'} · ${c.bssid}` : '-'),
    field('Looking for', probeText(c) || '-'), field('Probe requests', String(c.probeCount)),
    field('Frames', Object.entries(c.frames).map(([k, v]) => `${k} ${v}`).join(' · ') || '-'),
    field('Encrypted data', c.dataProtected ? `${c.dataProtected} frames, not read` : '-'),
    field('Channel', String(c.ch)), field('First heard', `${clock(c.first)} · ${wlAgo(now - c.first)}`), field('Last heard', `${clock(c.last)} · ${wlAgo(now - c.last)}`),
  ];
  return `<div class="mt-dh"><b>${esc(c.mac)}</b><span>${esc(c.random ? 'RANDOMIZED MAC' : (vendorOf(c.mac) || 'UNKNOWN MAKER').toUpperCase())}</span><button class="chip" data-wdo="close">✕</button></div>`
    + `<div class="mt-fields">${rows.join('')}</div>`;
}

// ---- 802.15.4 ----------------------------------------------------------------------------------------------------
const stackTag = (p: ZbPan) => /Thread|6LoWPAN/.test(p.stack) ? 'THREAD' : /Zigbee/.test(p.stack) ? 'ZIGBEE' : p.stack === 'non-standard MAC' ? 'OTHER' : '802.15.4';
const panTitle = (p: ZbPan) => p.pan >= 0 ? `PAN ${hex4(p.pan)}` : 'No PAN ID';
const stackText = (p: ZbPan) => p.stack === 'non-standard MAC' ? '802.15.4 radio, not an 802.15.4 MAC' : p.stack || '802.15.4';
export function panCard(p: ZbPan, now: number, sel: boolean): string {
  const live = now - p.last < LIVE_MS;
  const sub = [stackText(p), `ch ${p.ch} · ${(zbCenter(p.ch) / 1e6).toFixed(0)} MHz`].join(' · ');
  const right = `${p.frames} frames${p.nodes.length ? ` · ${p.nodes.length} node${p.nodes.length === 1 ? '' : 's'}` : ''}`;
  const foot = p.secured ? `${p.secured} encrypted (not read) · first ${wlAgo(now - p.first)}` : `first ${wlAgo(now - p.first)}`;
  return card(sel, live, p.key, 'pan', stackTag(p), p.secured ? '' : 'trk', panTitle(p), sub, `${Math.round(p.snr)} dB`, 'SIGNAL', right, foot);
}
export function panDetail(p: ZbPan, snap: WlanSnap | null, now: number): string {
  const nodes = (snap?.nodes ?? []).filter(n => n.panKey === p.key);
  const rows = [
    field('PAN ID', p.pan >= 0 ? `0x${hex4(p.pan)}` : '-'), field('Channel', `${p.ch} (${(zbCenter(p.ch) / 1e6).toFixed(0)} MHz)`),
    field('Stack', stackText(p)), field('Frames', Object.entries(p.types).map(([k, v]) => `${k} ${v}`).join(' · ')),
    field('Encrypted', p.secured ? `${p.secured} frames with MAC security, not read` : 'none heard'),
    field('Last unencrypted payload', p.sample || '-'),
    field('First heard', `${clock(p.first)} · ${wlAgo(now - p.first)}`), field('Last heard', `${clock(p.last)} · ${wlAgo(now - p.last)}`),
  ];
  return `<div class="mt-dh"><b>${esc(panTitle(p))}</b><span>${esc(stackTag(p))} · CH ${p.ch}</span><button class="chip" data-wdo="close">✕</button></div>`
    + `<div class="mt-fields">${rows.join('')}</div>`
    + (nodes.length ? `<div class="caption">NODES · ${nodes.length}</div><div class="wl-rows">${nodes.map(n => nodeRow(n, now)).join('')}</div>` : '');
}
function nodeRow(n: ZbNode, now: number): string {
  const sent = Object.entries(n.frames).map(([k, v]) => `${k} ${v}`).join(' · ');
  const kind = n.addr.length === 16 ? 'long' : 'short';
  return `<div><span>${esc(n.addr.length === 16 ? n.addr.replace(/(..)(?=.)/g, '$1:') : `0x${n.addr.toUpperCase()}`)}</span><span>${kind}${n.coordinator ? ' · coordinator' : ''}</span><span>${esc(sent || 'addressed only')}${n.secured ? ` · ${n.secured} encrypted` : ''}</span><span>${Number.isFinite(n.snr) ? `${Math.round(n.snr)} dB` : ''} ${esc(wlAgo(now - n.last))}</span></div>`;
}

// ---- sort and filter: the cards hold still unless asked to move ------------------------------------------------
export type WlSort = 'new' | 'az' | 'sig' | 'busy';
export type WlList = 'all' | 'nets' | 'clients' | 'zb';
/** One card in the ALL list: a network, a client or an 802.15.4 network, mixed in one order. */
export type WlAny = { k: 'net'; n: WifiNet } | { k: 'cli'; c: WifiClient } | { k: 'pan'; p: ZbPan };
export const WL_SORTS: [WlSort, string][] = [['new', 'NEWEST'], ['az', 'A-Z'], ['sig', 'SIGNAL'], ['busy', 'BUSIEST']];
export const WL_FILTERS: Record<WlList, [string, string][]> = {
  all: [['all', 'ALL'], ['notable', 'NOTABLE']],
  nets: [['all', 'ALL'], ['notable', 'NOTABLE'], ['named', 'NAMED'], ['hidden', 'HIDDEN'], ['open', 'OPEN'], ['wps', 'WPS']],
  clients: [['all', 'ALL'], ['notable', 'NOTABLE'], ['on', 'CONNECTED'], ['probe', 'PROBING'], ['rand', 'RANDOM MAC']],
  zb: [['all', 'ALL'], ['zigbee', 'ZIGBEE'], ['thread', 'THREAD'], ['other', 'OTHER']],
};
/** SIGNAL and BUSIEST change with every frame, so their order is redone this often, not on every redraw. */
export const WL_RESORT_MS = 5_000;
/** rank: the notable category's priority (0 when ordinary): notable cards ride at the top under every sort. */
interface WlRow { key: string; name: string; first: number; snr: number; busy: number; tags: string[]; rank: number }
const rankOf = (h: DevHit | null) => h ? DEV_CAT[h.cat].priority : 0;
const netRow = (n: WifiNet): WlRow => { const h = netNotable(n); return { key: n.bssid, name: n.ssid ? n.ssid.toLowerCase() : `\uffff${n.bssid}`, first: n.first, snr: n.snr, busy: n.beacons + n.probeResps + n.data,
  tags: [h ? 'notable' : '', n.ssid ? 'named' : 'hidden', n.security === 'Open' ? 'open' : '', n.wps && (n.wps.manufacturer || n.wps.model || n.wps.serial) ? 'wps' : ''], rank: rankOf(h) }; };
const cliRow = (c: WifiClient): WlRow => { const h = cliNotable(c); return { key: c.mac, name: (c.random ? `\uffff${c.mac}` : `${vendorOf(c.mac) || '\ufffe'} ${c.mac}`).toLowerCase(), first: c.first, snr: c.snr,
  busy: Object.values(c.frames).reduce((a, b) => a + b, 0), tags: [h ? 'notable' : '', c.bssid ? 'on' : '', c.probes.length ? 'probe' : '', c.random ? 'rand' : ''], rank: rankOf(h) }; };
const panRow = (p: ZbPan): WlRow => ({ key: p.key, name: p.pan >= 0 ? hex4(p.pan) : `\uffff${p.key}`, first: p.first, snr: p.snr, busy: p.frames, tags: [stackTag(p).toLowerCase()], rank: 0 });
/** A card in ALL keeps its own sort keys; only NOTABLE filters there, so the other tags are dropped. */
const anyRow = (a: WlAny): WlRow => {
  const r = a.k === 'net' ? netRow(a.n) : a.k === 'cli' ? cliRow(a.c) : panRow(a.p);
  return { ...r, key: `${a.k}:${r.key}`, tags: r.tags.filter(t => t === 'notable') };
};
const num = (v: number) => Number.isFinite(v) ? v : -1e9;
const cmp: Record<WlSort, (a: WlRow, b: WlRow) => number> = {
  new: (a, b) => b.first - a.first || (a.key < b.key ? -1 : 1),
  az: (a, b) => a.name < b.name ? -1 : a.name > b.name ? 1 : a.key < b.key ? -1 : 1,
  sig: (a, b) => num(b.snr) - num(a.snr) || b.first - a.first,
  busy: (a, b) => b.busy - a.busy || b.first - a.first,
};
const ranks: Record<WlList, { sort: WlSort | ''; at: number; rank: Map<string, number> }> = {
  all: { sort: '', at: 0, rank: new Map() }, nets: { sort: '', at: 0, rank: new Map() }, clients: { sort: '', at: 0, rank: new Map() }, zb: { sort: '', at: 0, rank: new Map() },
};
/**
 * The cards to show, filtered and in order, with how many each filter holds. NEWEST and A-Z never reorder what is
 * already there; SIGNAL and BUSIEST hold their order for WL_RESORT_MS, newcomers after the rest. Notable cards come
 * first under every sort, strongest category first.
 */
export function wlArrange<T>(list: WlList, items: T[], sort: WlSort, filter: string, now: number): { shown: T[]; counts: Record<string, number> } {
  const rowOf = (list === 'all' ? anyRow : list === 'nets' ? netRow : list === 'clients' ? cliRow : panRow) as (x: T) => WlRow;
  const rows = items.map(x => ({ x, r: rowOf(x) }));
  const counts: Record<string, number> = { all: rows.length };
  for (const { r } of rows) for (const t of r.tags) if (t) counts[t] = (counts[t] ?? 0) + 1;
  const kept = filter === 'all' ? rows : rows.filter(({ r }) => r.tags.includes(filter));
  const c = cmp[sort], held = ranks[list];
  if (sort === 'sig' || sort === 'busy') {
    if (held.sort !== sort || now - held.at >= WL_RESORT_MS) {
      held.sort = sort; held.at = now;
      held.rank = new Map([...rows].sort((a, b) => c(a.r, b.r)).map(({ r }, i) => [r.key, i]));
    }
    const rk = (k: string) => held.rank.get(k) ?? Infinity;
    kept.sort((a, b) => b.r.rank - a.r.rank || rk(a.r.key) - rk(b.r.key) || cmp.new(a.r, b.r));
  } else { held.sort = sort; kept.sort((a, b) => b.r.rank - a.r.rank || c(a.r, b.r)); }
  return { shown: kept.map(({ x }) => x), counts };
}
/** Forget a held order (after CLEAR). */
export function wlForget(): void { for (const k of Object.keys(ranks) as WlList[]) ranks[k] = { sort: '', at: 0, rank: new Map() }; }
