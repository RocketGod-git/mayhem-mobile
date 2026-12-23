/**
 * The ProtoPirate screen: car key fobs heard by the Devices decoders (ProtoPirate's car-key protocols and Mayhem's
 * car keys), one key tag per fob. Receive only. main.ts supplies the radio around it through `Host`, with the
 * waterfall over it as every receiver has, and hands it every car-key reading the worker reports.
 *
 * LIVE: one tag per fob (make, protocol, serial, button, counter, check). VEHICLES: the fobs grouped by make.
 * SAVED and FILES are placeholders for the next phase. Tapping a tag opens its readout: every field, the key's
 * bits as a trace with each decoded field in its own color, every press with its counter step, and the rolling
 * code timeline.
 */

import type { HeardDevice } from './dsp/r433/index.js';
import { glyph } from './glyphs.js';

export interface Host {
  /** Whether ProtoPirate is the app on screen. */
  showing(): boolean;
  /** Whether a radio is streaming. */
  connected(): boolean;
  /** Tune the radio (HOP walks the bands through this). */
  tune(hz: number): void;
  /** Whether PAUSE holds the list still. */
  paused(): boolean;
}

/** The bands: ProtoPirate's own presets. 433.92 at a 2 MHz span also hears Ford's 434.25 and VAG's 434.42. */
export const PP_BANDS: [string, number][] = [
  ['315.00 · US', 315_000_000],
  ['433.92 · EU', 433_920_000],
  ['434.25 · FORD', 434_250_000],
  ['434.42 · VAG', 434_420_000],
];
/** How long HOP sits on each band: a press repeats for under a second, so short turns. */
const HOP_MS = 6_000;

type Tab = 'live' | 'vehicles' | 'saved' | 'files';
type Btn = 'lock' | 'unlock' | 'trunk' | 'panic' | 'other';
type Check = { state: 'ok' | 'err' | 'none'; text: string };

interface Press { t: number; counter: number | null; button: string; btn: Btn; check: Check; code: string; bits: number; hz: number; repeat: boolean }
interface Fob { key: string; model: string; make: string; id: string; presses: Press[]; first: number; last: number; data: Record<string, unknown> }

const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
const clock = (t: number) => { const d = new Date(t); return [d.getHours(), d.getMinutes(), d.getSeconds()].map(v => String(v).padStart(2, '0')).join(':'); };
const ago = (ms: number) => { const s = Math.max(0, Math.round(ms / 1000)); return s < 60 ? `${s}s ago` : s < 3600 ? `${Math.floor(s / 60)}m ago` : `${Math.floor(s / 3600)}h ${Math.floor(s / 60) % 60}m ago`; };
const mhz = (hz: number) => `${(hz / 1e6).toFixed(3)} MHz`;

/** The maker a protocol belongs to, as its emblem reads. */
const MAKES: [RegExp, string][] = [
  [/^ford/i, 'FORD'], [/^kia/i, 'KIA'], [/hyundai/i, 'HYUNDAI'], [/^vag\b|volkswagen|^vw\b|audi|skoda|seat/i, 'VW GROUP'],
  [/^honda/i, 'HONDA'], [/^subaru/i, 'SUBARU'], [/^mazda/i, 'MAZDA'], [/chrysler|jeep|dodge/i, 'CHRYSLER'], [/^fiat/i, 'FIAT'],
  [/^renault/i, 'RENAULT'], [/^psa\b|peugeot|citro/i, 'PEUGEOT · CITROEN'], [/land ?rover/i, 'LAND ROVER'], [/suzuki/i, 'SUZUKI'],
  [/mitsubishi/i, 'MITSUBISHI'], [/star ?line/i, 'STARLINE'], [/scher/i, 'SCHER-KHAN'],
];
export function makeOf(model: string): string {
  for (const [re, m] of MAKES) if (re.test(model)) return m;
  return (model.split(/[\s_-]/)[0] || model).toUpperCase();
}
/** What the button does, from its decoded name. */
export function btnOf(s: string): Btn {
  if (/unlock|open/i.test(s)) return 'unlock';
  if (/lock|close/i.test(s)) return 'lock';
  if (/trunk|boot|hatch|tail/i.test(s)) return 'trunk';
  if (/panic|alarm|horn/i.test(s)) return 'panic';
  return 'other';
}
const BTN_WORD: Record<Btn, string> = { lock: 'LOCK', unlock: 'UNLOCK', trunk: 'TRUNK', panic: 'PANIC', other: 'BUTTON' };
/** The integrity check a decoder printed, read as passed, failed or not checked. */
export function checkOf(d: Record<string, unknown>): Check {
  for (const k of ['crc', 'chk', 'checksum', 'check', 'crc_byte']) {
    const v = d[k]; if (v === undefined) continue;
    const s = String(v);
    if (/\bOK\b/i.test(s)) return { state: 'ok', text: `${k === 'crc' || k === 'crc_byte' ? 'CRC' : 'CHECK'} OK` };
    if (/BAD|ERR|WRONG|FAIL/i.test(s)) return { state: 'err', text: `${k === 'crc' || k === 'crc_byte' ? 'CRC' : 'CHECK'} ERR` };
    return { state: 'none', text: `${k.toUpperCase().replace('_', ' ')} ${s}` };
  }
  return { state: 'none', text: 'NO CHECK' };
}

/** The decoded fields as nibble ranges in the raw key, found by matching each decoded value against it. */
type SegKind = 'sync' | 'serial' | 'button' | 'counter' | 'hop' | 'crc' | 'data';
const SEG_WORD: Record<SegKind, string> = { sync: 'SYNC', serial: 'SERIAL', button: 'BUTTON', counter: 'COUNTER', hop: 'ROLLING CODE', crc: 'CHECK', data: 'OTHER' };
export function segmentsOf(code: string, d: Record<string, unknown>): SegKind[] {
  const c = code.toUpperCase(), kinds: SegKind[] = Array(c.length).fill('data');
  const free = (i: number, n: number) => { for (let k = i; k < i + n; k++) if (k >= c.length || kinds[k] !== 'data') return false; return true; };
  const mark = (i: number, n: number, k: SegKind) => { for (let j = i; j < i + n; j++) kinds[j] = k; };
  const place = (tok: string, k: SegKind, fromEnd = false, near = false) => {
    if (!tok) return;
    const starts: number[] = [];
    for (let i = c.indexOf(tok); i >= 0; i = c.indexOf(tok, i + 1)) starts.push(i);
    if (fromEnd) starts.reverse();
    for (const i of starts) {
      if (!free(i, tok.length)) continue;
      // a short token (a button nibble) is only trusted next to a field already placed
      if (near && !(kinds[i - 1] && kinds[i - 1] !== 'data') && !(kinds[i + tok.length] && kinds[i + tok.length] !== 'data')) continue;
      mark(i, tok.length, k); return;
    }
  };
  const id = String(d.id ?? '').toUpperCase().replace(/^0X/, '');
  if (id.length >= 4) place(id, 'serial');
  const cnt = Number(d.counter);
  if (Number.isFinite(cnt) && cnt > 0) {
    const h = cnt.toString(16).toUpperCase();
    for (const w of [h.length, 4, 6]) { const t = h.padStart(w, '0'); if (kinds.includes('counter')) break; place(t, 'counter'); }
  }
  const hop = String(d.hop ?? '').toUpperCase().replace(/^0X/, '');
  if (hop.length >= 4) place(hop, 'hop');
  const bt = /^([0-9A-F]{1,2})\b/i.exec(String(d.button ?? ''))?.[1]?.toUpperCase() ?? '';
  place(bt, 'button', false, true);
  const crcRaw = String(d.crc ?? d.chk ?? d.checksum ?? '');
  const ct = /^([0-9A-F]{1,4})\b/i.exec(crcRaw)?.[1]?.toUpperCase() ?? '';
  if (ct && !/^OK$/i.test(crcRaw)) place(ct, 'crc', true);
  const first = kinds.findIndex(k => k !== 'data');
  if (first > 0) mark(0, first, 'sync');
  return kinds;
}

/** A small line drawing of each button, the way a fob's own buttons are marked. */
const BTN_SVG: Record<Btn, string> = {
  lock: '<svg viewBox="0 0 24 24"><rect x="5.5" y="10.5" width="13" height="10" rx="2"/><path d="M8.5 10.5V7.5a3.5 3.5 0 0 1 7 0v3"/></svg>',
  unlock: '<svg viewBox="0 0 24 24"><rect x="5.5" y="10.5" width="13" height="10" rx="2"/><path d="M8.5 10.5V7.5a3.5 3.5 0 0 1 6.8-1.2"/></svg>',
  trunk: '<svg viewBox="0 0 24 24"><path d="M3.5 17.5h17M5 17.5v-4l2.5-5h9l2.5 5v4"/><path d="M7.5 8.5L10 4h6.5"/><circle cx="8" cy="17.5" r="1.6"/><circle cx="16" cy="17.5" r="1.6"/></svg>',
  panic: '<svg viewBox="0 0 24 24"><path d="M12 4l9 16H3z"/><path d="M12 10v4.5M12 17.2v.3"/></svg>',
  other: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="7"/><circle cx="12" cy="12" r="2.2"/></svg>',
};
const CORNER_FULL = '<svg viewBox="0 0 24 24"><path d="M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5"/></svg>';
const CORNER_EXIT = '<svg viewBox="0 0 24 24"><path d="M9 4v5H4M20 9h-5V4M15 20v-5h5M4 15h5v5"/></svg>';

export const PP_ABOUT = 'ProtoPirate listens for car key fobs and reads every press: the make and protocol, the fob\'s serial, the button, its rolling counter and whether the frame\'s own check passed. It runs the same decoders as Devices (ProtoPirate\'s car-key protocols for Kia, Hyundai, Ford, VW Group, Honda, Subaru, Mazda, Chrysler, Fiat, PSA, Renault, Land Rover, StarLine and Scher-Khan, and Mayhem\'s car keys) on every burst in the span. 433.92 also hears Ford\'s 434.25 and VAG\'s 434.42 in the same span; 315 is most US cars, and HOP takes turns. A counter heard twice on two presses is flagged: a fob never reuses one. Receive only, nothing is ever transmitted.';

export class ProtoPirateUi {
  tab: Tab = 'live';
  sel = '';
  full = false;
  hop = false;
  private fobs = new Map<string, Fob>();
  private root: HTMLElement | null = null;
  private timer = 0;
  private hopTimer = 0;
  private band = 1;
  private lastBtn: { btn: Btn; t: number } | null = null;
  private drawnList = '';
  private drawnDetail = '';
  private hold = false;

  constructor(private host: Host) {}

  get count(): number { return this.fobs.size; }

  /** A car-key reading from the worker. */
  onReading(d: HeardDevice & { hz?: number }): void {
    if (d.family !== 'key') return;
    const data = d.data as Record<string, unknown>;
    let f = this.fobs.get(d.key);
    if (!f) { f = { key: d.key, model: d.model, make: makeOf(d.model), id: String(data.id ?? ''), presses: [], first: d.lastSeen, last: d.lastSeen, data }; this.fobs.set(d.key, f); }
    const counter = data.counter !== undefined && Number.isFinite(Number(data.counter)) ? Number(data.counter) : null;
    const button = String(data.button ?? data.btn ?? '');
    const p: Press = { t: d.lastSeen, counter, button, btn: btnOf(button), check: checkOf(data), code: String(data.code ?? ''), bits: Number(data.bits ?? 0), hz: d.hz ?? 0,
      repeat: counter !== null && counter > 0 && f.presses.some(x => x.counter === counter) };
    f.presses.push(p);
    if (f.presses.length > 200) f.presses.shift();
    f.last = d.lastSeen; f.data = data;
    this.lastBtn = { btn: p.btn, t: performance.now() };
    this.ping();
    this.draw();
  }

  clear(): void { this.fobs.clear(); this.sel = ''; this.drawnList = ''; this.drawnDetail = ''; this.draw(); }

  /** The fob cluster under the frequency card: the fob with its buttons, the counter, the tell-tales. */
  faceHtml(): string {
    const btns = (['lock', 'unlock', 'trunk', 'panic'] as Btn[]).map(b => `<span class="pp-fb ${b}" data-ppfb="${b}">${BTN_SVG[b]}<small>${BTN_WORD[b]}</small></span>`).join('');
    return `<div class="pp-cluster"><div class="pp-fob"><i class="pp-ring"></i><div class="pp-fobbody">${btns}</div></div>`
      + `<div class="pp-gauges"><div class="pp-odo"><small>LAST COUNTER</small><div class="pp-drums" id="pp-drums">${this.drumsHtml(null)}</div><em id="pp-odo-who">no press yet</em></div>`
      + `<div class="pp-stats"><div><b id="pp-keys">0</b><small>KEYS HEARD</small></div><div><b id="pp-presses">0</b><small>PRESSES</small></div></div>`
      + `<div class="pp-tells"><span class="pp-tell" id="pp-t-listen"><i></i>LISTENING</span><span class="pp-tell amber" id="pp-t-key"><i></i>KEY</span><span class="pp-tell red" id="pp-t-rep"><i></i>REPLAY</span></div></div></div>`;
  }

  private drumsHtml(n: number | null): string {
    const s = n === null ? '------' : String(n).padStart(6, '0').slice(-6);
    return [...s].map(ch => `<span class="pp-drum"><span class="pp-reel" style="--d:${ch === '-' ? 10 : Number(ch)}">${'0123456789-'.split('').map(x => `<i>${x}</i>`).join('')}</span></span>`).join('');
  }

  /** The controls column: tabs, the stage with its corner full screen button, and the about text. */
  html(extra = ''): string {
    const tabs: [Tab, string][] = [['live', 'LIVE'], ['vehicles', 'VEHICLES'], ['saved', 'SAVED'], ['files', 'FILES']];
    return `<div class="ctlrow pp-tabs"><div class="seg">${tabs.map(([t, l]) => `<button data-pptab="${t}">${l}</button>`).join('')}</div><span class="row">${extra}</span></div>`
      + `<div class="pp-stage" id="pp-stage"><button class="pp-corner" id="pp-full" title="full screen" aria-label="full screen">${CORNER_FULL}</button>`
      + `<div class="pp-list" id="pp-list"></div><div class="pp-detail" id="pp-detail" hidden></div></div>`
      + `<div class="note about">${esc(PP_ABOUT)}</div>`;
  }

  mount(view: HTMLElement): void {
    this.root = view;
    this.drawnList = ''; this.drawnDetail = '';
    view.querySelectorAll<HTMLButtonElement>('[data-pptab]').forEach(b => b.onclick = () => { this.tab = b.dataset.pptab as Tab; this.sel = ''; this.draw(true); });
    const hop = view.querySelector<HTMLButtonElement>('#pp-hop');
    if (hop) { hop.classList.toggle('on', this.hop); hop.onclick = () => { this.hop = !this.hop; hop.classList.toggle('on', this.hop); this.runHop(); }; }
    view.querySelector<HTMLButtonElement>('#pp-full')!.onclick = () => this.setFull(!this.full);
    const list = view.querySelector<HTMLElement>('#pp-list')!;
    list.onclick = (e) => { const c = (e.target as HTMLElement).closest<HTMLElement>('[data-ppsel]'); if (c) { this.sel = this.sel === c.dataset.ppsel ? '' : c.dataset.ppsel!; this.draw(true); } };
    // a list redrawn on a timer under a finger swallows the tap: hold still while a pointer is down
    list.addEventListener('pointerdown', () => { this.hold = true; });
    window.addEventListener('pointerup', () => { this.hold = false; }, { passive: true });
    view.querySelector<HTMLElement>('#pp-detail')!.onclick = (e) => { const b = (e.target as HTMLElement).closest<HTMLElement>('[data-ppdo]'); if (b?.dataset.ppdo === 'close') { this.sel = ''; this.draw(true); } };
    this.setFull(this.full);
    clearInterval(this.timer);
    this.timer = window.setInterval(() => { if (!this.host.showing()) { clearInterval(this.timer); return; } this.draw(); }, 1000);
    this.runHop();
    this.draw(true);
  }

  private runHop(): void {
    clearInterval(this.hopTimer); this.hopTimer = 0;
    if (!this.hop || !this.host.showing()) return;
    // 315 and the 433.92 group are 119 MHz apart: turns between the two, 433.92's span holding Ford and VAG
    const walk = [0, 1];
    let i = 0;
    this.hopTimer = window.setInterval(() => {
      if (!this.host.showing() || !this.hop) { clearInterval(this.hopTimer); this.hopTimer = 0; return; }
      i = (i + 1) % walk.length; this.band = walk[i]; this.host.tune(PP_BANDS[this.band][1]);
    }, HOP_MS);
  }

  private setFull(on: boolean): void {
    this.full = on;
    const v = this.root; if (!v) return;
    v.classList.toggle('ppfull', on);
    const b = v.querySelector<HTMLButtonElement>('#pp-full');
    if (b) { b.innerHTML = on ? CORNER_EXIT : CORNER_FULL; b.title = on ? 'leave full screen' : 'full screen'; b.setAttribute('aria-label', b.title); }
  }

  /** The tell-tales and the fob's lit button blink with every press. */
  private ping(): void {
    const v = this.root; if (!v) return;
    const k = v.querySelector('#pp-t-key'); if (k) { k.classList.remove('on'); void (k as HTMLElement).offsetWidth; k.classList.add('on'); }
    const lb = this.lastBtn;
    v.querySelectorAll<HTMLElement>('[data-ppfb]').forEach(el => {
      const on = !!lb && el.dataset.ppfb === lb.btn;
      el.classList.toggle('last', on);
      if (on) { el.classList.remove('lit'); void el.offsetWidth; el.classList.add('lit'); }
    });
  }

  refresh(): void { this.draw(true); }

  private draw(force = false): void {
    const v = this.root; if (!v || !this.host.showing()) return;
    if (this.hold && !force) return;
    const fobs = [...this.fobs.values()].sort((a, b) => b.last - a.last), now = Date.now();
    const presses = fobs.reduce((n, f) => n + f.presses.length, 0);
    const set = (id: string, t: string) => { const e = v.querySelector('#' + id); if (e && e.textContent !== t) e.textContent = t; };
    set('pp-keys', String(fobs.length)); set('pp-presses', String(presses));
    v.querySelector('#pp-t-listen')?.classList.toggle('on', this.host.connected());
    v.querySelector('#pp-t-rep')?.classList.toggle('on', fobs.some(f => f.presses.some(p => p.repeat)));
    const top = fobs[0]?.presses[fobs[0].presses.length - 1];
    const drums = v.querySelector('#pp-drums');
    const dsig = top ? `${fobs[0].key}|${top.counter}` : '';
    if (drums && drums.getAttribute('data-sig') !== dsig) {
      drums.setAttribute('data-sig', dsig);
      if (top?.counter !== null && top) {
        const s = String(top.counter).padStart(6, '0').slice(-6);
        const reels = drums.querySelectorAll<HTMLElement>('.pp-reel');
        if (reels.length === 6) [...s].forEach((ch, i) => reels[i].style.setProperty('--d', ch));
        else drums.innerHTML = this.drumsHtml(top.counter);
      }
      set('pp-odo-who', top ? `${fobs[0].make} · ${fobs[0].id || fobs[0].model}` : 'no press yet');
    }
    v.querySelectorAll<HTMLButtonElement>('[data-pptab]').forEach(b => {
      const t = b.dataset.pptab as Tab; b.classList.toggle('on', t === this.tab);
      const n = t === 'live' ? ` ${fobs.length}` : t === 'vehicles' ? ` ${new Set(fobs.map(f => f.make)).size}` : '';
      const label = { live: 'LIVE', vehicles: 'VEHICLES', saved: 'SAVED', files: 'FILES' }[t] + n;
      if (b.textContent !== label) b.textContent = label;
    });
    if (this.host.paused() && !force) return;
    const list = v.querySelector<HTMLElement>('#pp-list')!;
    let html: string;
    if (this.tab === 'saved') html = this.soonHtml('SAVED KEYS ARE COMING', ['Keep any fob from LIVE: every press, its counter history and the raw frames, kept on this device to compare later', 'A saved key shows here with its make and when it was last heard, and opens to the same readout']);
    else if (this.tab === 'files') html = this.soonHtml('FILES ARE COMING', ['Open a .sub file from a Flipper Zero, or a capture made in this app, and every press in it is decoded here, the way ProtoPirate\'s Sub Decode reads them', 'Each file lists its fobs as LIVE does']);
    else if (!fobs.length) html = this.emptyHtml();
    else html = this.tab === 'live' ? `<div class="pp-tags">${fobs.map(f => this.tagHtml(f, now)).join('')}</div>` : this.vehiclesHtml(fobs, now);
    const filled = !!fobs.length && (this.tab === 'live' || this.tab === 'vehicles');
    list.classList.toggle('filled', filled);
    if (filled) html = `<div class="pp-cap">${this.tab === 'live' ? `${fobs.length} FOB${fobs.length === 1 ? '' : 'S'} · NEWEST FIRST` : `${new Set(fobs.map(f => f.make)).size} MAKES · ${fobs.length} FOBS`}</div>${html}`;
    if (html !== this.drawnList) { const st = list.scrollTop; list.innerHTML = html; list.scrollTop = st; this.drawnList = html; }
    const det = v.querySelector<HTMLElement>('#pp-detail')!;
    const f = this.fobs.get(this.sel);
    det.hidden = !f;
    if (f) {
      const sig = `${f.key}|${f.presses.length}`;
      if (sig !== this.drawnDetail) { det.innerHTML = this.detailHtml(f); this.drawnDetail = sig; det.scrollTop = 0; }
      else { const a = det.querySelector('#pp-d-ago'); if (a) a.textContent = ago(now - f.last); }
    } else this.drawnDetail = '';
  }

  private emptyHtml(): string {
    return `<div class="pp-empty"><span class="pp-eg">${glyph('protopirate', 'currentColor', 52)}</span><b>No key fobs heard yet</b><ul>`
      + ['Press a key fob near the antenna: lock, unlock, trunk or panic', '433.92 also hears Ford on 434.25 and VAG on 434.42; most US cars use 315', 'HOP takes turns between 315 and 433.92'].map(t => `<li>${esc(t)}</li>`).join('')
      + `</ul><p>${esc(PP_ABOUT)}</p></div>`;
  }

  private soonHtml(title: string, lines: string[]): string {
    return `<div class="pp-empty soon"><span class="pp-eg">${glyph('protopirate', 'currentColor', 52)}</span><b>${esc(title)}</b><ul>${lines.map(t => `<li>${esc(t)}</li>`).join('')}</ul></div>`;
  }

  private emblem(make: string, big = false): string {
    let h = 0; for (const c of make) h = (h * 31 + c.charCodeAt(0)) >>> 0;
    return `<span class="pp-emb${big ? ' big' : ''}" style="--eh:${h % 360}"><span>${esc(make)}</span></span>`;
  }
  private checkChip(c: Check): string { return `<span class="pp-chk ${c.state}">${esc(c.text)}</span>`; }

  /** One fob as a key tag: the ring hole, its emblem, protocol and serial, the button, counter and check. */
  private tagHtml(f: Fob, now: number): string {
    const p = f.presses[f.presses.length - 1], age = now - f.last, live = age < 15_000, flash = Math.max(0, 1 - age / 2500);
    const rep = f.presses.some(x => x.repeat);
    return `<div class="pp-tag${this.sel === f.key ? ' sel' : ''}${live ? '' : ' dim'}${rep ? ' rep' : ''}" data-ppsel="${esc(f.key)}" style="--flash:${flash.toFixed(2)}">`
      + `<i class="pp-hole"></i><div class="pp-tag-in">`
      + `<div class="pp-th">${this.emblem(f.make)}<span class="pp-proto">${esc(f.model)}</span><span class="mt-live ${live ? 'on' : ''}"><i></i>${live ? 'LIVE' : ago(age)}</span></div>`
      + `<div class="pp-sn"><small>SERIAL</small><b>${esc(f.id || 'none sent')}</b></div>`
      + `<div class="pp-tr"><span class="pp-bt ${p.btn}">${BTN_SVG[p.btn]}<b>${BTN_WORD[p.btn]}</b>${p.button ? `<small>${esc(p.button)}</small>` : ''}</span>`
      + `<span class="pp-cn"><small>COUNTER</small><b>${p.counter ?? '-'}</b></span>${this.checkChip(p.check)}</div>`
      + `<div class="pp-tf"><span>${f.presses.length} press${f.presses.length === 1 ? '' : 'es'}${rep ? ' · <em>COUNTER REPEATED</em>' : ''}</span><span>${p.hz ? mhz(p.hz) : ''}</span></div>`
      + '</div></div>';
  }

  private vehiclesHtml(fobs: Fob[], now: number): string {
    const by = new Map<string, Fob[]>();
    for (const f of fobs) by.set(f.make, [...(by.get(f.make) ?? []), f]);
    return [...by.entries()].sort((a, b) => b[1].length - a[1].length || a[0].localeCompare(b[0])).map(([make, fs]) =>
      `<div class="pp-veh"><div class="pp-vh">${this.emblem(make, true)}<span><b>${fs.length} fob${fs.length === 1 ? '' : 's'}</b><small>${[...new Set(fs.map(f => f.model))].map(esc).join(' · ')}</small></span></div>`
      + fs.map(f => { const p = f.presses[f.presses.length - 1]; return `<div class="pp-vr${this.sel === f.key ? ' sel' : ''}" data-ppsel="${esc(f.key)}"><span class="pp-bt mini ${p.btn}">${BTN_SVG[p.btn]}</span><b>${esc(f.id || f.model)}</b><small>${esc(f.model)} · ${f.presses.length}× · counter ${p.counter ?? '-'}</small>${this.checkChip(p.check)}<em>${ago(now - f.last)}</em></div>`; }).join('')
      + '</div>').join('');
  }

  /** The readout: everything the fob sent, its bits, every press and the counter over time. */
  private detailHtml(f: Fob): string {
    const p = f.presses[f.presses.length - 1], d = f.data;
    const reps = [...new Set(f.presses.filter(x => x.repeat).map(x => x.counter))];
    const skip = new Set(['model', 'id', 'button', 'counter', 'code', 'bits']);
    const rows: [string, string][] = [['MAKE', f.make], ['PROTOCOL', f.model], ['SERIAL', f.id || 'none sent'], ['BUTTON', `${BTN_WORD[p.btn]}${p.button ? ` (${p.button})` : ''}`],
      ['COUNTER', p.counter !== null ? `${p.counter} (0x${p.counter.toString(16).toUpperCase()})` : 'none sent'], ['CHECK', p.check.text], ['BITS', String(p.bits)], ['RAW KEY', p.code]];
    for (const [k, val] of Object.entries(d)) if (!skip.has(k) && !['crc', 'chk', 'checksum'].includes(k)) rows.push([k.replace(/_/g, ' ').toUpperCase(), String(val)]);
    if (p.hz) rows.push(['FREQUENCY', mhz(p.hz)]);
    rows.push(['HEARD', `${f.presses.length} press${f.presses.length === 1 ? '' : 'es'} · first ${clock(f.first)} · last ${clock(f.last)}`]);
    return `<div class="pp-dh">${this.emblem(f.make, true)}<span class="pp-dt"><b>${esc(f.id || f.model)}</b><small>${esc(f.model)} · <span id="pp-d-ago">${ago(Date.now() - f.last)}</span></small></span>${this.checkChip(p.check)}<button class="chip" data-ppdo="close" aria-label="close">✕</button></div>`
      + (reps.length ? `<div class="pp-warn"><b>COUNTER ${reps.join(', ')} HEARD ON TWO PRESSES</b><span>A fob steps its counter on every press and never sends one twice. A repeat means a replayed or recorded signal, or a misread frame: compare the rolling codes below.</span></div>` : '')
      + `<div class="pp-dash">${this.dashTile('BUTTON', `<span class="pp-bt ${p.btn}">${BTN_SVG[p.btn]}<b>${BTN_WORD[p.btn]}</b></span>`)}${this.dashTile('COUNTER', `<div class="pp-drums small">${this.drumsHtml(p.counter)}</div>`)}${this.dashTile('PRESSES', `<b class="pp-big">${f.presses.length}</b>`)}${this.dashTile('BITS', `<b class="pp-big">${p.bits}</b>`)}</div>`
      + `<div class="pp-sec"><p>THE KEY, BIT BY BIT</p>${this.traceHtml(p.code, d)}</div>`
      + `<div class="pp-sec"><p>EVERY PRESS</p>${this.pressesHtml(f)}</div>`
      + `<div class="pp-sec"><p>ROLLING CODE TIMELINE</p>${this.timelineHtml(f)}</div>`
      + `<div class="pp-sec"><p>READOUT</p><div class="pp-rows">${rows.map(([a, b]) => `<div><b>${esc(a)}</b><span>${esc(b)}</span></div>`).join('')}</div></div>`;
  }
  private dashTile(label: string, inner: string): string { return `<div class="pp-dtile"><small>${label}</small>${inner}</div>`; }

  /** The raw key as a level trace, one bit per step, each decoded field's bits in its own color. */
  private traceHtml(code: string, d: Record<string, unknown>): string {
    if (!code) return '<div class="pp-none">no raw key sent</div>';
    const kinds = segmentsOf(code, d), bits: number[] = [], bk: SegKind[] = [];
    for (let i = 0; i < code.length; i++) { const n = parseInt(code[i], 16) || 0; for (let b = 3; b >= 0; b--) { bits.push((n >> b) & 1); bk.push(kinds[i]); } }
    const W = 4, H = 30, n = bits.length, w = n * W;
    const runs: { k: SegKind; a: number; b: number }[] = [];
    bk.forEach((k, i) => { const r = runs[runs.length - 1]; if (r && r.k === k) r.b = i + 1; else runs.push({ k, a: i, b: i + 1 }); });
    const path = (a: number, b: number) => { let s = `M${a * W} ${bits[a] ? 4 : H}`; for (let i = a; i < b; i++) { const y = bits[i] ? 4 : H; s += ` V${y} H${(i + 1) * W}`; } return s; };
    const nib = [...code.toUpperCase()].map((c, i) => `<text x="${i * 4 * W + 2 * W}" y="${H + 12}" class="k-${kinds[i]}">${c}</text>`).join('');
    const svg = `<svg class="pp-trace" viewBox="-2 0 ${w + 4} ${H + 16}" preserveAspectRatio="none" style="min-width:${Math.min(w, 520)}px">`
      + runs.map(r => `<rect class="k-${r.k}" x="${r.a * W}" y="0" width="${(r.b - r.a) * W}" height="${H + 2}"/>`).join('')
      + runs.map((r, i) => `<path class="k-${r.k}" style="--i:${i}" d="${path(r.a, r.b)}"/>`).join('') + nib + '</svg>';
    const used = [...new Set(kinds)];
    return `<div class="pp-tracewrap">${svg}</div><div class="pp-legend">${used.map(k => `<span class="k-${k}"><i></i>${SEG_WORD[k]}</span>`).join('')}</div>`
      + `<div class="pp-note">${n} bits as received in hex (${Number(d.bits ?? n)} decoded). Each field is placed where its decoded value sits in the key; bits no field claims show as OTHER.</div>`;
  }

  private pressesHtml(f: Fob): string {
    return `<div class="pp-strip">${f.presses.slice().reverse().map((p, i, arr) => {
      const prev = arr[i + 1];
      const delta = p.counter !== null && prev?.counter != null ? p.counter - prev.counter : null;
      const dt = delta === null ? 'FIRST' : delta === 0 ? 'REPEAT' : `${delta > 0 ? '+' : ''}${delta}`;
      return `<div class="pp-pr${p.repeat ? ' rep' : ''}${delta !== null && delta < 0 ? ' back' : ''}"><span class="pp-bt mini ${p.btn}">${BTN_SVG[p.btn]}</span><b>${p.counter ?? '-'}</b><em>${dt}</em><small>${clock(p.t)}</small></div>`;
    }).join('')}</div>`;
  }

  /** The counter against time, one dot per press; a repeat is drawn red. */
  private timelineHtml(f: Fob): string {
    const ps = f.presses.filter(p => p.counter !== null);
    if (ps.length < 2) return '<div class="pp-none">the timeline draws from the second press</div>';
    const t0 = ps[0].t, t1 = Math.max(ps[ps.length - 1].t, t0 + 1);
    const lo = Math.min(...ps.map(p => p.counter!)), hi = Math.max(...ps.map(p => p.counter!)), span = Math.max(hi - lo, 1);
    const W = 300, H = 90, x = (t: number) => 8 + (W - 16) * (t - t0) / (t1 - t0), y = (c: number) => H - 10 - (H - 22) * (c - lo) / span;
    const pts = ps.map(p => `${x(p.t).toFixed(1)},${y(p.counter!).toFixed(1)}`).join(' ');
    return `<div class="pp-tl"><svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="none"><g class="g">${[0, 1, 2, 3].map(i => `<line x1="0" x2="${W}" y1="${12 + i * (H - 22) / 3}" y2="${12 + i * (H - 22) / 3}"/>`).join('')}</g>`
      + `<polyline class="ln" points="${pts}"/>${ps.map(p => `<circle class="${p.repeat ? 'rep' : p.btn}" cx="${x(p.t).toFixed(1)}" cy="${y(p.counter!).toFixed(1)}" r="${p.repeat ? 4 : 3}"/>`).join('')}</svg>`
      + `<div class="pp-tll"><span>${hi}</span><span>${lo}</span></div><div class="pp-tlx"><span>${clock(t0)}</span><span>${ps.length} presses · counter ${lo} to ${hi}</span><span>${clock(t1)}</span></div></div>`;
  }
}
