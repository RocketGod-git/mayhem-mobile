/**
 * The Analyzer's files: what IMPORT opened (any I/Q layout, WAV, SigMF, sound), what was worked out about each and
 * how to change it, and the full-screen FILE VIEW of one: the whole recording as a spectrogram (time across,
 * frequency up) with zoom and pan in both, time and frequency cursors, a symbol grid, and the amplitude and
 * frequency under it; a stretch picked on it is ANALYZED as a burst. CONVERT writes a file in any other format.
 *
 * The files are read in the worker a window at a time (dsp/analyzer/source.ts); this draws what it sends.
 * Twin of the Android ui/AnalyzerFiles.kt and the iPad/Mac App/ui/AnalyzerFiles.swift.
 */

import { openKeypad, FREQ_UNITS, freqAuto } from './keypad.js';
import { store } from './analyzer-store.js';
import { fmtTime, ticks } from './analyzer-paint.js';
import { FORMAT_LABEL, RAW_FORMATS, kindFromName, type IqFormat } from './dsp/analyzer/formats.js';
import { TARGETS, TARGET_LABEL, targetFits, type Target } from './dsp/analyzer/convert.js';
import type { SourceInfo } from './dsp/analyzer/source.js';
import { closedNote } from './dsp/analyzer/files.js';
import { fileViewHelp, traceLevel, type ViewTile } from './dsp/analyzer/fileview.js';

export interface FilesHost {
  post(msg: Record<string, unknown>, transfer?: Transferable[]): void;
  flash(s: string): void;
  log(line: string): void;
  /** Open the next burst that arrives (the one ANALYZE asked for). */
  openNext(): void;
  /** Drop the bursts that came from a file (before it is read again). */
  dropFrom(name: string): void;
  /** How many kept bursts came from a file. */
  burstsFrom(name: string): number;
}

interface OpenFile {
  fid: number;
  name: string;
  files: File[];
  pcm?: { data: Float32Array; rate: number };
  info: SourceInfo | null;
  error: string;
  /** What the person set by hand. */
  opts: { fmt?: IqFormat; rate?: number; centerHz?: number; wavAudio?: boolean };
  scan: { done: number; total: number; on: boolean };
  /** Its card shows the facts and settings (tap its name); folded, it is one line, so the burst list keeps the screen. */
  open?: boolean;
  conv: { done: number; total: number; on: boolean; to: Target };
}

/** The rate presets offered when a file does not say. */
const RATE_PRESETS: [string, number][] = [['250k', 250e3], ['1M', 1e6], ['2M', 2e6], ['2.4M', 2.4e6], ['8M', 8e6], ['10M', 10e6], ['20M', 20e6]];
const RATE_UNITS: [string, number][] = [['Msps', 1e6], ['ksps', 1e3]];
const FROM_LABEL: Record<string, string> = { header: 'header', meta: 'SigMF', name: 'file name', sniff: 'bytes', user: 'set by hand', guess: 'GUESS', none: 'unknown' };
type FvTool = 'select' | 'measure' | 'grid' | 'pan';

const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
const rateText = (r: number) => (r >= 1e6 ? `${+(r / 1e6).toFixed(3)} Msps` : `${+(r / 1e3).toFixed(3)} ksps`);
const hzText = (hz: number) => (Math.abs(hz) >= 1e6 ? `${(hz / 1e6).toFixed(4)} MHz` : Math.abs(hz) >= 1e3 ? `${(hz / 1e3).toFixed(2)} kHz` : `${hz.toFixed(0)} Hz`);

/** The accept list of the IMPORT picker: every format the Analyzer opens. */
export const IMPORT_ACCEPT = '.cu8,.cs8,.u8,.iq,.raw,.sub,.mmanalyzer,.c8,.s8,.cs16,.sc16,.s16,.cu16,.cf32,.fc32,.cfile,.cf64,.fc64,.complex,.complex16u,.complex16s,.complex32s,.complex32u,.bin,.dat,.wav,.sigmf,.sigmf-meta,.sigmf-data,.mp3,.ogg,.oga,.opus,.flac,.m4a,.aac,.webm,audio/*';

export class AnalyzerFiles {
  readonly files: OpenFile[] = [];
  private nextFid = 1;
  private guessRate = 2e6;
  private guessCenter = 0;
  /** The file view: which file, and its window, tool, cursors, grid and selection. */
  fv = 0;
  private win = { t0: 0, t1: 1, f0: -1, f1: 1 };
  private tool: FvTool = 'select';
  private curA: { t: number; f: number } | null = null;
  private curB: { t: number; f: number } | null = null;
  private grid: { t0: number; per: number } | null = null;
  private sel: { t0: number; t1: number; f0: number; f1: number } | null = null;
  private hideSpec = false;
  private job = 0;
  /** The picture as it arrives: dB per column and row, and the waveform's extremes per column. */
  private db = new Float32Array(0);
  private amp = new Float32Array(0);
  private fq = new Float32Array(0);
  private cols = 0; private rows = 0;
  private dbMax = -200; private dbFloor = 0;
  private reqWin = { t0: 0, t1: 1, f0: -1, f1: 1 };
  private viewTimer = 0;
  private root: HTMLElement | null = null;

  constructor(private readonly host: FilesHost) {
    void store.get<number>('fileRate').then(r => { if (r) this.guessRate = r; });
    void store.get<number>('fileCenter').then(c => { if (c) this.guessCenter = c; });
  }

  mount(root: HTMLElement): void { this.root = root; this.drawPanel(); this.drawView(); }

  // ---- opening ------------------------------------------------------------------------------------------------

  /**
   * Open what was picked or dropped. Sessions and Flipper files are handed back (the screen reads those itself);
   * a .sigmf-meta and its .sigmf-data picked together open as one; sound that is not WAV is decoded here first.
   */
  async open(picked: File[]): Promise<File[]> {
    const rest: File[] = [];
    const used = new Set<File>();
    for (const f of picked) {
      if (used.has(f)) continue;
      const kind = kindFromName(f.name);
      if (kind === 'session' || kind === 'sub') { rest.push(f); continue; }
      if (kind === 'sigmf-meta' || kind === 'sigmf-data') {
        const base = f.name.replace(/\.sigmf-(meta|data)$/i, '');
        const mate = picked.find(g => g !== f && g.name.replace(/\.sigmf-(meta|data)$/i, '') === base);
        if (mate) used.add(mate);
        used.add(f);
        this.start({ name: base + '.sigmf', files: mate ? [f, mate] : [f] });
        continue;
      }
      used.add(f);
      if (kind === 'audio') { void this.decodeSound(f); continue; }
      this.start({ name: f.name, files: [f] });
    }
    return rest;
  }

  /** Sound the browser decodes (MP3, OGG, FLAC, M4A …): the left channel at 48 kHz, handed to the worker. */
  private async decodeSound(f: File): Promise<void> {
    this.host.flash(`DECODING ${f.name}…`);
    try {
      const ctx = new OfflineAudioContext({ numberOfChannels: 1, length: 1, sampleRate: 48_000 });
      const buf = await ctx.decodeAudioData(await f.arrayBuffer());
      const data = buf.getChannelData(0).slice();
      this.start({ name: f.name, files: [], pcm: { data, rate: buf.sampleRate } });
    } catch {
      this.host.flash(`${f.name}: THIS BROWSER CANNOT DECODE IT`);
    }
  }

  private start(o: { name: string; files: File[]; pcm?: { data: Float32Array; rate: number } }): void {
    const f: OpenFile = { fid: this.nextFid++, name: o.name, files: o.files, pcm: o.pcm, info: null, error: '', opts: {}, scan: { done: 0, total: 0, on: true }, conv: { done: 0, total: 0, on: false, to: 'cs16' } };
    this.files.push(f);
    this.send(f);
    this.drawPanel();
  }

  /** Open (or open again with new settings) and scan a file in the worker. */
  private send(f: OpenFile): void {
    f.scan = { done: 0, total: 0, on: true }; f.error = '';
    const opts = { ...f.opts, guessRate: this.guessRate, centerHz: f.opts.centerHz ?? (this.guessCenter || undefined) };
    if (f.pcm) this.host.post({ type: 'analyzer', cmd: 'open', fid: f.fid, name: f.name, pcm: f.pcm.data, rate: f.pcm.rate, opts });
    else this.host.post({ type: 'analyzer', cmd: 'open', fid: f.fid, name: f.name, files: f.files, opts });
  }

  // ---- what the worker sends ----------------------------------------------------------------------------------

  onWorker(m: Record<string, unknown>): void {
    const f = this.files.find(x => x.fid === m.fid);
    if (!f) return;
    switch (m.type) {
      case 'anfile':
        if (m.error) { f.error = String(m.error); f.scan.on = false; this.host.flash(`${f.name}: ${f.error.toUpperCase()}`); }
        else { f.info = m.info as SourceInfo; if (this.fv === f.fid && !this.cols) this.fit(); }
        this.drawPanel();
        break;
      case 'anprog': {
        const p = m as unknown as { what: string; done: number; total: number; finished?: boolean; stopped?: boolean; error?: string };
        if (p.error) this.host.flash(`${f.name}: ${p.error.toUpperCase()}`);
        if (p.what === 'scan') f.scan = { done: p.done, total: p.total, on: !p.finished && !p.stopped };
        else if (p.what === 'convert') f.conv = { ...f.conv, done: p.done, total: p.total, on: !p.stopped };
        this.drawPanel(false);
        break;
      }
      case 'anconv': {
        f.conv.on = false;
        const a = document.createElement('a');
        a.href = URL.createObjectURL(m.blob as Blob); a.download = String(m.name); a.click();
        setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
        this.host.flash(`CONVERTED TO ${String(m.name)}`);
        this.drawPanel();
        break;
      }
      case 'anfv': if (this.fv === f.fid && m.job === this.job) this.onTile(m.tile as ViewTile); break;
    }
  }

  // ---- the files panel ----------------------------------------------------------------------------------------

  /** The panel's html: one row of facts and controls per open file. */
  panelHtml(): string {
    if (!this.files.length) return '';
    return this.files.map(f => {
      const i = f.info;
      const pct = (d: { done: number; total: number }) => (d.total ? Math.round(d.done / d.total * 100) : 0);
      const status = f.error ? `<span class="an-bad">${esc(f.error)}</span>`
        : !i ? 'opening…'
        : f.scan.on ? `reading ${pct(f.scan)}%` : f.conv.on ? `converting ${pct(f.conv)}%` : 'read';
      const facts = i ? [
        `${esc(i.container)} · ${esc(FORMAT_LABEL[i.fmt])}${i.kind === 'audio' ? ' sound' : ''} <i>(${esc(i.fmtWhy)})</i>`,
        `${rateText(i.rate)} <i class="${i.rateFrom === 'guess' ? 'an-guess' : ''}">(${FROM_LABEL[i.rateFrom]})</i>`,
        `${i.centerHz ? hzText(i.centerHz) : 'no center'} <i>(${FROM_LABEL[i.centerFrom]})</i>`,
        `${fmtTime(i.nSamples / i.rate)}${i.annotations.length ? ` · ${i.annotations.length} marked` : ''}`,
      ].join(' · ') : '';
      const fmtSel = i && i.kind === 'iq' && i.container !== 'SigMF' && !i.container.startsWith('WAV')
        ? `<select class="txin" data-anfmt="${f.fid}"><option value="">LAYOUT: AUTO</option>${RAW_FORMATS.map(x => `<option value="${x}" ${f.opts.fmt === x ? 'selected' : ''}>${FORMAT_LABEL[x].toUpperCase()}</option>`).join('')}</select>` : '';
      const rate = i && (i.rateFrom === 'guess' || i.rateFrom === 'name' || i.rateFrom === 'user')
        ? `<span class="an-rates"><button class="chip ${i.rateFrom === 'guess' ? 'an-guessbtn' : ''}" data-anrate="${f.fid}" title="the sample rate">RATE ${rateText(i.rate)}</button>${RATE_PRESETS.map(([l, v]) => `<button class="chip ${Math.abs(i.rate - v) < 1 ? 'on' : ''}" data-anrp="${f.fid}:${v}">${l}</button>`).join('')}</span>` : '';
      const wavSound = i && i.container.startsWith('WAV') && (i.container === 'WAV I/Q' || f.opts.wavAudio) ? `<button class="tog ${f.opts.wavAudio ? 'on' : ''}" data-anwavs="${f.fid}" title="a two-channel WAV of sound rather than I/Q">STEREO IS SOUND</button>` : '';
      const conv = i ? `<select class="txin" data-anct="${f.fid}">${TARGETS.filter(t => targetFits(t, i.kind)).map(t => `<option value="${t}" ${f.conv.to === t ? 'selected' : ''}>${TARGET_LABEL[t]}</option>`).join('')}</select><button class="chip" data-anfdo="convert:${f.fid}" ${f.conv.on ? 'disabled' : ''}>CONVERT</button>` : '';
      const guess = i?.rateFrom === 'guess' && !f.open ? ' · <b class="an-guess">RATE GUESSED</b>' : '';
      return `<div class="an-file" data-anfile="${f.fid}"><div class="an-filehead"><b class="an-fileopen" data-anfopen="${f.fid}" title="show or fold the facts and settings">${f.open ? '▾' : '▸'} ${esc(f.name)}</b><span>${status}${guess}</span>`
        + `<button class="chip" data-anfdo="view:${f.fid}" ${i ? '' : 'disabled'}>VIEW</button>${f.scan.on || f.conv.on ? `<button class="chip" data-anfdo="stop:${f.fid}">STOP</button>` : ''}<button class="chip" data-anfdo="close:${f.fid}" title="close the file (its bursts stay)">✕</button></div>`
        + (facts && f.open ? `<div class="an-filefacts">${facts}</div>` : '')
        + (i && f.open ? `<div class="an-ctl">${fmtSel}${rate}<button class="chip" data-anfreq="${f.fid}">FREQ ${i.centerHz ? hzText(i.centerHz) : 'SET'}</button>${wavSound}<button class="chip" data-anfdo="reread:${f.fid}">READ AGAIN</button>${conv}</div>` : '')
        + (f.scan.on && f.scan.total ? `<div class="an-prog"><i style="width:${pct(f.scan)}%"></i></div>` : f.conv.on && f.conv.total ? `<div class="an-prog"><i style="width:${pct(f.conv)}%"></i></div>` : '')
        + `</div>`;
    }).join('');
  }

  drawPanel(full = true): void {
    const el = this.root?.querySelector<HTMLElement>('#an-files');
    if (!el) return;
    el.hidden = !this.files.length;
    // a progress tick only moves the bar and the status, so a select the person has open is not rebuilt under them
    if (!full) {
      for (const f of this.files) {
        const row = el.querySelector<HTMLElement>(`[data-anfile="${f.fid}"]`);
        const bar = row?.querySelector<HTMLElement>('.an-prog i'), st = row?.querySelector<HTMLElement>('.an-filehead span');
        const on = f.scan.on ? f.scan : f.conv.on ? f.conv : null;
        if (!row || (on && !bar) || (!on && bar)) { this.drawPanel(true); return; }
        if (bar && on) bar.style.width = `${on.total ? Math.round(on.done / on.total * 100) : 0}%`;
        if (st && on) st.textContent = `${f.scan.on ? 'reading' : 'converting'} ${on.total ? Math.round(on.done / on.total * 100) : 0}%`;
      }
      return;
    }
    el.innerHTML = this.panelHtml();
    const byId = (id: number) => this.files.find(x => x.fid === id)!;
    el.querySelectorAll<HTMLElement>('[data-anfopen]').forEach(b => b.onclick = () => { const f = byId(+b.dataset.anfopen!); if (f) { f.open = !f.open; this.drawPanel(); } });
    el.querySelectorAll<HTMLButtonElement>('[data-anfdo]').forEach(b => b.onclick = () => {
      const [what, id] = b.dataset.anfdo!.split(':'); const f = byId(+id);
      if (!f) return;
      if (what === 'view') this.openView(f.fid);
      else if (what === 'stop') this.host.post({ type: 'analyzer', cmd: 'stop', fid: f.fid });
      else if (what === 'close') {
        this.host.post({ type: 'analyzer', cmd: 'close', fid: f.fid }); this.files.splice(this.files.indexOf(f), 1); if (this.fv === f.fid) this.closeView(); this.drawPanel();
        // the file's line goes with it; its bursts stay, and the line says so
        const name = f.info?.name ?? f.name;
        this.host.flash(closedNote(name, this.host.burstsFrom(name)));
      }
      else if (what === 'reread') this.reread(f);
      else if (what === 'convert') { f.conv = { ...f.conv, on: true, done: 0, total: f.info?.nSamples ?? 0 }; this.host.post({ type: 'analyzer', cmd: 'convert', fid: f.fid, to: f.conv.to }); this.drawPanel(); }
    });
    el.querySelectorAll<HTMLSelectElement>('[data-anct]').forEach(s => s.onchange = () => { byId(+s.dataset.anct!).conv.to = s.value as Target; });
    el.querySelectorAll<HTMLSelectElement>('[data-anfmt]').forEach(s => s.onchange = () => { const f = byId(+s.dataset.anfmt!); f.opts.fmt = (s.value || undefined) as IqFormat | undefined; this.reread(f); });
    el.querySelectorAll<HTMLButtonElement>('[data-anrp]').forEach(b => b.onclick = () => { const [id, v] = b.dataset.anrp!.split(':'); this.setRate(byId(+id), +v); });
    el.querySelectorAll<HTMLButtonElement>('[data-anrate]').forEach(b => b.onclick = () => {
      const f = byId(+b.dataset.anrate!);
      openKeypad({ label: 'SAMPLE RATE', units: RATE_UNITS, auto: (n: number) => (n >= 1e4 ? 1 : 1e6), hint: f.info ? rateText(f.info.rate) : '', onEnter: (v: number) => this.setRate(f, Math.round(v)) });
    });
    el.querySelectorAll<HTMLButtonElement>('[data-anfreq]').forEach(b => b.onclick = () => {
      const f = byId(+b.dataset.anfreq!);
      openKeypad({ label: 'CENTER', units: FREQ_UNITS, auto: freqAuto, hint: f.info?.centerHz ? hzText(f.info.centerHz) : 'unknown', onEnter: (hz: number) => {
        f.opts.centerHz = Math.round(hz); this.guessCenter = f.opts.centerHz; void store.set('fileCenter', this.guessCenter); this.reread(f);
      } });
    });
    el.querySelectorAll<HTMLButtonElement>('[data-anwavs]').forEach(b => b.onclick = () => { const f = byId(+b.dataset.anwavs!); f.opts.wavAudio = !f.opts.wavAudio; this.reread(f); });
  }

  private setRate(f: OpenFile, rate: number): void {
    if (!(rate >= 1000)) return;
    f.opts.rate = rate; this.guessRate = rate; void store.set('fileRate', rate);
    this.reread(f);
  }

  /** Read a file again with what the person set: its old bursts go, the new ones come in. */
  private reread(f: OpenFile): void {
    this.host.post({ type: 'analyzer', cmd: 'stop', fid: f.fid });
    this.host.dropFrom(f.info?.name ?? f.name);
    f.info = null;
    this.send(f);
    this.drawPanel();
  }

  // ---- the file view ------------------------------------------------------------------------------------------

  private cur(): OpenFile | undefined { return this.files.find(x => x.fid === this.fv); }

  openView(fid: number): void {
    this.fv = fid; this.sel = null; this.curA = this.curB = null; this.grid = null;
    this.fit();
    this.drawView();
  }
  closeView(): void { this.fv = 0; this.job++; this.drawView(); }

  /** The whole file, and its whole band (a sound's positive half: its analytic signal has nothing below zero). */
  private fit(): void {
    const i = this.cur()?.info;
    if (!i) return;
    this.win = { t0: 0, t1: i.nSamples, f0: i.kind === 'audio' ? 0 : -i.rate / 2, f1: i.rate / 2 };
    this.request(0);
  }

  /** The view's html: its header, tools, the spectrogram with its controls on it, the waveform, and the readouts. */
  private viewHtml(f: OpenFile): string {
    const i = f.info!;
    const seg = (vals: FvTool[]) => `<div class="seg an-seg">${vals.map(v => `<button data-anfvtool="${v}" class="${this.tool === v ? 'on' : ''}">${v.toUpperCase()}</button>`).join('')}</div>`;
    const anns = i.annotations.slice(0, 200).map((a, k) => `<button class="chip" data-anann="${k}" title="${esc(a.label)}">${esc(a.label || `#${k + 1}`)} · ${fmtTime(a.count / i.rate)}</button>`).join('');
    return `<div class="an-head"><b>FILE</b><span>${esc(f.name)} · ${esc(i.container)} · ${rateText(i.rate)}${i.centerHz ? ` · ${hzText(i.centerHz)}` : ''} · ${fmtTime(i.nSamples / i.rate)}</span>`
      + `<button class="chip primary" data-anfvdo="analyze" ${this.sel ? '' : 'disabled'} title="read the selection as a burst">ANALYZE</button><button class="chip" data-anfvdo="close" title="close (Esc)">✕</button></div>`
      + `<div class="an-tools an-fvtools">${seg(['select', 'measure', 'grid', 'pan'])}<span class="an-btns"><button class="chip" data-anfvdo="nocur">CLEAR</button></span></div>`
      + `<div class="an-fvwrap ${this.hideSpec ? 'collapsed' : ''}"><canvas id="an-fvspec"></canvas>`
      + `<button class="an-fvhide" data-anfvdo="hide" title="${this.hideSpec ? 'show' : 'hide'} the spectrogram">${this.hideSpec ? '▸' : '▾'}</button>`
      + `<div class="zoomctl an-fvzoom"><button data-anfvz="t-" title="zoom out in time">−</button><span id="an-fvzt">1×</span><button data-anfvz="t+" title="zoom in in time">+</button><button data-anfvz="f-" title="zoom out in frequency">F−</button><button data-anfvz="f+" title="zoom in in frequency">F+</button><button data-anfvz="fit" title="the whole file">FIT</button></div></div>`
      + `<canvas id="an-fvwave" class="an-fvwave"></canvas>`
      + `<div class="an-cur" id="an-fvread"></div>`
      + (anns ? `<div class="an-sub">MARKED IN THE FILE · TAP ONE TO SELECT IT</div><div class="an-inout">${anns}</div>` : '')
      + `<div class="an-why">${fileViewHelp(matchMedia('(pointer: coarse)').matches)}</div>`;
  }

  drawView(): void {
    const m = this.root?.querySelector<HTMLElement>('#an-fvmodal'), sheet = this.root?.querySelector<HTMLElement>('#an-fvsheet');
    if (!m || !sheet) return;
    const f = this.cur();
    m.hidden = !(f && f.info);
    if (!f || !f.info) return;
    sheet.innerHTML = this.viewHtml(f);
    this.wireView(sheet, f);
    this.paint();
  }

  onKey(e: KeyboardEvent): boolean {
    if (!this.fv || e.key !== 'Escape') return false;
    this.closeView();
    return true;
  }

  /** Ask the worker for the window, a moment after the last change (a drag sends many). */
  private request(delay = 120): void {
    clearTimeout(this.viewTimer);
    this.viewTimer = window.setTimeout(() => {
      const f = this.cur(), cv = this.root?.querySelector<HTMLCanvasElement>('#an-fvspec');
      if (!f?.info) return;
      const w = cv?.getBoundingClientRect().width || 800;
      const cols = Math.max(64, Math.min(1200, Math.round(w))), rows = 256;
      const job = ++this.job;
      this.cols = cols; this.rows = rows;
      this.db = new Float32Array(cols * rows).fill(-200); this.amp = new Float32Array(2 * cols); this.fq = new Float32Array(2 * cols).fill(NaN);
      this.dbMax = -200; this.dbFloor = 0;
      this.reqWin = { ...this.win };
      const band = this.sel ? [this.sel.f0, this.sel.f1] : null;
      this.host.post({ type: 'analyzer', cmd: 'view', fid: f.fid, job, q: { t0: Math.floor(this.win.t0), t1: Math.ceil(this.win.t1), f0: this.win.f0, f1: this.win.f1, cols, rows, band } });
    }, delay);
  }

  private onTile(t: ViewTile): void {
    if (t.c1 > this.cols) return;
    const R = this.rows;
    this.db.set(t.db, t.c0 * R);
    this.amp.set(t.amp, 2 * t.c0); this.fq.set(t.fq, 2 * t.c0);
    let mx = this.dbMax;
    for (let k = 0; k < t.db.length; k++) if (t.db[k] > mx) mx = t.db[k];
    this.dbMax = mx;
    // the floor: the median of what has arrived, so noise sits dark and signals stand out
    const s = Float32Array.from(this.db.subarray(0, t.c1 * R)).filter(v => v > -199).sort();
    if (s.length) this.dbFloor = s[s.length >> 1];
    this.paint();
  }

  // ---- drawing --------------------------------------------------------------------------------------------------

  private colors(el: HTMLElement): { paper: string; accent: string; accent2: string; ink: string; muted: string; ok: string } {
    const css = getComputedStyle(el), v = (k: string, d: string) => css.getPropertyValue(k).trim() || d;
    return { paper: v('--paper', '#0a0d13'), accent: v('--accent', '#4c8dff'), accent2: v('--accent2', '#ffaf00'), ink: v('--ink', '#e8ecf4'), muted: v('--muted', '#8d97ab'), ok: v('--ok', '#3fd07a') };
  }

  /** x of a sample, y of a frequency, on a canvas `w` x `h` (the request's window, shifted to the live one). */
  private xOf(t: number, w: number): number { return (t - this.win.t0) / (this.win.t1 - this.win.t0) * w; }
  private yOf(f: number, h: number): number { return (this.win.f1 - f) / (this.win.f1 - this.win.f0) * h; }
  private tAt(x: number, w: number): number { return this.win.t0 + x / w * (this.win.t1 - this.win.t0); }
  private fAt(y: number, h: number): number { return this.win.f1 - y / h * (this.win.f1 - this.win.f0); }

  paint(): void {
    const f = this.cur(), i = f?.info;
    const spec = this.root?.querySelector<HTMLCanvasElement>('#an-fvspec'), wave = this.root?.querySelector<HTMLCanvasElement>('#an-fvwave');
    if (!i || !spec || !wave) return;
    const k = this.colors(spec), dpr = window.devicePixelRatio || 1;
    for (const cv of [spec, wave]) { const r = cv.getBoundingClientRect(); cv.width = Math.max(1, Math.round(r.width * dpr)); cv.height = Math.max(1, Math.round(r.height * dpr)); }
    const zt = this.root?.querySelector('#an-fvzt'); if (zt) zt.textContent = `${Math.max(1, i.nSamples / (this.win.t1 - this.win.t0)).toFixed(0)}×`;
    this.paintSpec(spec, k, dpr, i);
    this.paintWave(wave, k, dpr, i);
    this.readout(i);
  }

  private paintSpec(cv: HTMLCanvasElement, k: ReturnType<AnalyzerFiles['colors']>, dpr: number, i: SourceInfo): void {
    const g = cv.getContext('2d')!, W = cv.width, H = cv.height;
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    if (this.cols && this.rows) {
      const img = new ImageData(this.cols, this.rows), lo = rgb(k.paper), mid = rgb(k.accent), hi = rgb(k.accent2);
      const floor = this.dbFloor, span = Math.max(10, this.dbMax - floor);
      for (let c = 0; c < this.cols; c++) for (let r = 0; r < this.rows; r++) {
        const v = this.db[c * this.rows + r];
        const p = (r * this.cols + c) * 4;
        if (v <= -199) { img.data[p + 3] = 0; continue; }
        const t = Math.pow(Math.max(0, Math.min(1, (v - floor) / span)), 1.4);
        const [R, G, B] = t < 0.6 ? mix(lo, mid, t / 0.6) : mix(mid, hi, (t - 0.6) / 0.4);
        img.data[p] = R; img.data[p + 1] = G; img.data[p + 2] = B; img.data[p + 3] = 255;
      }
      const tmp = document.createElement('canvas'); tmp.width = this.cols; tmp.height = this.rows;
      tmp.getContext('2d')!.putImageData(img, 0, 0);
      // the picture was made for the window asked for; drawn where that window sits in the live one (pans show at once)
      const x0 = this.xOf(this.reqWin.t0, W), x1 = this.xOf(this.reqWin.t1, W), y0 = this.yOf(this.reqWin.f1, H), y1 = this.yOf(this.reqWin.f0, H);
      g.imageSmoothingEnabled = false;
      g.drawImage(tmp, x0, y0, x1 - x0, y1 - y0);
    }
    // frequency labels down the left, time along the bottom
    g.font = `${10 * dpr}px ui-monospace, monospace`; g.fillStyle = k.ink; g.textBaseline = 'middle';
    const fk = ticks(this.win.f0, this.win.f1, H, 40 * dpr);
    for (const fv of fk.at) { const y = this.yOf(fv, H); if (y < 32 * dpr) continue; g.fillStyle = alpha(k.ink, 0.25); g.fillRect(0, y, 6 * dpr, 1); g.fillStyle = k.ink; g.fillText(hzText(i.centerHz + fv), 8 * dpr, y); }
    this.overlay(g, W, H, k, dpr, i, true);
  }

  private paintWave(cv: HTMLCanvasElement, k: ReturnType<AnalyzerFiles['colors']>, dpr: number, i: SourceInfo): void {
    const g = cv.getContext('2d')!, W = cv.width, H = cv.height, half = H / 2;
    g.fillStyle = k.paper; g.fillRect(0, 0, W, H);
    g.fillStyle = alpha(k.muted, 0.4); g.fillRect(0, half, W, 1);
    let freqLabel = '';
    if (this.cols) {
      let top = 1e-9, flo = Infinity, fhi = -Infinity;
      for (let c = 0; c < this.cols; c++) top = Math.max(top, this.amp[2 * c + 1]);
      // the frequency where something stands above the noise (see traceLevel)
      const lvl = traceLevel(this.amp, this.cols);
      for (let c = 0; c < this.cols; c++) { const a = this.fq[2 * c], b = this.fq[2 * c + 1]; if (!Number.isNaN(a) && this.amp[2 * c + 1] >= lvl) { flo = Math.min(flo, a); fhi = Math.max(fhi, b); } }
      if (flo === Infinity) { flo = -1; fhi = 1; }
      const fr = Math.max(Math.abs(flo), Math.abs(fhi), 1);
      const x0 = this.xOf(this.reqWin.t0, W), x1 = this.xOf(this.reqWin.t1, W), cw = (x1 - x0) / this.cols;
      // each half keeps a strip at its top for its label (and the bottom one a strip for the time axis), so no trace
      // runs under the text
      const lab = 13 * dpr, axis = 12 * dpr;
      const aTop = lab + 2 * dpr, aH = half - aTop - 2, fTop = half + lab + 3 * dpr, fH = H - axis - fTop, fMid = fTop + fH / 2;
      for (let c = 0; c < this.cols; c++) {
        const x = x0 + c * cw;
        if (x + cw < 0 || x > W) continue;
        const a = this.amp[2 * c] / top, b = this.amp[2 * c + 1] / top;
        g.fillStyle = k.ok; g.fillRect(x, aTop + (1 - b) * aH, Math.max(1, cw), Math.max(1, (b - a) * aH));
        // the frequency where something stands above the noise
        const p = this.fq[2 * c], q = this.fq[2 * c + 1];
        if (!Number.isNaN(p) && this.amp[2 * c + 1] >= lvl) { const ya = fMid - q / fr * (fH / 2 - 1), yb = fMid - p / fr * (fH / 2 - 1); g.fillStyle = k.accent2; g.fillRect(x, ya, Math.max(1, cw), Math.max(1, yb - ya)); }
      }
      freqLabel = `FREQUENCY ±${hzText(fr)}${this.sel ? ' · SELECTED BAND' : ''}`;
    }
    // time axis
    const tk = ticks(this.win.t0 / i.rate, this.win.t1 / i.rate, W, 90 * dpr);
    g.font = `${9 * dpr}px ui-monospace, monospace`; g.fillStyle = k.ink; g.textBaseline = 'bottom';
    for (const t of tk.at) { const x = this.xOf(t * i.rate, W); g.fillStyle = alpha(k.ink, 0.3); g.fillRect(x, H - 6 * dpr, 1, 6 * dpr); g.fillStyle = k.ink; g.fillText(fmtTime(t, tk.step), x + 2 * dpr, H - 1); }
    this.overlay(g, W, H, k, dpr, i, false);
    // the labels last, on their own strips, over the selection's tint
    g.font = `${9 * dpr}px ui-monospace, monospace`; g.textBaseline = 'top';
    const label = (text: string, y: number) => { const w = g.measureText(text).width; g.fillStyle = k.paper; g.fillRect(2 * dpr, y, w + 6 * dpr, 12 * dpr); g.fillStyle = k.muted; g.fillText(text, 5 * dpr, y + 1.5 * dpr); };
    label('AMPLITUDE', dpr);
    if (freqLabel) label(freqLabel, half + dpr);
  }

  /** The selection, cursors, grid and marked regions over a canvas (`spec`: frequency is meaningful on it). */
  private overlay(g: CanvasRenderingContext2D, W: number, H: number, k: ReturnType<AnalyzerFiles['colors']>, dpr: number, i: SourceInfo, spec: boolean): void {
    for (const a of i.annotations) {
      const x0 = this.xOf(a.start, W), x1 = this.xOf(a.start + a.count, W);
      if (x1 < 0 || x0 > W) continue;
      const y0 = spec && a.fHi !== undefined ? this.yOf(a.fHi - i.centerHz, H) : 0, y1 = spec && a.fLo !== undefined ? this.yOf(a.fLo - i.centerHz, H) : H;
      g.strokeStyle = alpha(k.ok, 0.9); g.lineWidth = dpr; g.strokeRect(x0, y0, Math.max(1, x1 - x0), y1 - y0);
      if (spec && a.label) { g.fillStyle = k.ok; g.font = `${9 * dpr}px ui-monospace, monospace`; g.textBaseline = 'top'; g.fillText(a.label.slice(0, 24), x0 + 2 * dpr, Math.max(0, y0) + 2 * dpr); }
    }
    if (this.sel) {
      const x0 = this.xOf(this.sel.t0, W), x1 = this.xOf(this.sel.t1, W);
      const y0 = spec ? this.yOf(this.sel.f1, H) : 0, y1 = spec ? this.yOf(this.sel.f0, H) : H;
      g.fillStyle = alpha(k.accent2, 0.14); g.fillRect(x0, y0, x1 - x0, y1 - y0);
      g.strokeStyle = k.accent2; g.lineWidth = 1.5 * dpr; g.strokeRect(x0, y0, x1 - x0, y1 - y0);
    }
    if (this.grid && this.grid.per > 0) {
      const { t0, per } = this.grid;
      const n0 = Math.ceil((this.win.t0 - t0) / per), n1 = Math.floor((this.win.t1 - t0) / per);
      if (n1 - n0 < W / (3 * dpr)) {
        for (let n = n0; n <= n1; n++) { const x = this.xOf(t0 + n * per, W); g.fillStyle = alpha(n === 0 ? k.accent2 : k.accent, n === 0 ? 0.9 : 0.55); g.fillRect(x, 0, Math.max(1, dpr), H); }
      }
    }
    const cur = (c: { t: number; f: number } | null, color: string, name: string) => {
      if (!c) return;
      const x = this.xOf(c.t, W);
      g.fillStyle = color; g.fillRect(x, 0, Math.max(1, dpr), H);
      if (spec) { const y = this.yOf(c.f, H); g.fillRect(0, y, W, Math.max(1, dpr)); }
      g.font = `bold ${10 * dpr}px ui-monospace, monospace`; g.textBaseline = 'top'; g.fillText(name, x + 3 * dpr, 2 * dpr);
    };
    cur(this.curA, k.ok, 'A'); cur(this.curB, '#ff5d5d', 'B');
  }

  private readout(i: SourceInfo): void {
    const el = this.root?.querySelector<HTMLElement>('#an-fvread');
    if (!el) return;
    const t = (s: number) => fmtTime(s / i.rate, 1e-6), parts: string[] = [];
    const at = (c: { t: number; f: number }) => `${t(c.t)} · ${hzText(i.centerHz + c.f)}`;
    if (this.curA) parts.push(`<b class="ca">A</b> ${at(this.curA)}`);
    if (this.curB) parts.push(`<b class="cb">B</b> ${at(this.curB)}`);
    if (this.curA && this.curB) {
      const dt = Math.abs(this.curB.t - this.curA.t) / i.rate, df = Math.abs(this.curB.f - this.curA.f);
      parts.push(`Δt ${fmtTime(dt, 1e-6)} · 1/Δt ${dt ? (1 / dt >= 1000 ? `${(1 / dt / 1000).toFixed(3)} kHz` : `${(1 / dt).toFixed(1)} Hz`) : '-'} · Δf ${hzText(df)}`);
    }
    if (this.grid) parts.push(`GRID ${fmtTime(this.grid.per / i.rate, 1e-7)} a symbol · ${(i.rate / this.grid.per).toFixed(1)} baud`);
    if (this.sel) parts.push(`SELECTED ${fmtTime((this.sel.t1 - this.sel.t0) / i.rate, 1e-6)} × ${hzText(this.sel.f1 - this.sel.f0)} at ${hzText(i.centerHz + (this.sel.f0 + this.sel.f1) / 2)}`);
    el.innerHTML = parts.length ? parts.join(' <i>·</i> ') : `<span class="an-dim">showing ${fmtTime((this.win.t1 - this.win.t0) / i.rate, 1e-6)} of ${fmtTime(i.nSamples / i.rate, 1e-6)}</span>`;
  }

  // ---- the pointer --------------------------------------------------------------------------------------------

  private setWin(t0: number, t1: number, f0: number, f1: number): void {
    const i = this.cur()!.info!;
    const len = Math.max(64, Math.min(i.nSamples, t1 - t0));
    t0 = Math.max(0, Math.min(i.nSamples - len, t0));
    const fl = i.kind === 'audio' ? 0 : -i.rate / 2, fw = Math.max(i.rate / 4096, Math.min(i.rate / 2 - fl, f1 - f0));
    f0 = Math.max(fl, Math.min(i.rate / 2 - fw, f0));
    this.win = { t0, t1: t0 + len, f0, f1: f0 + fw };
    this.paint();
    this.request();
  }

  private wireView(sheet: HTMLElement, f: OpenFile): void {
    const i = f.info!;
    sheet.querySelectorAll<HTMLButtonElement>('[data-anfvtool]').forEach(b => b.onclick = () => { this.tool = b.dataset.anfvtool as FvTool; this.drawView(); });
    sheet.querySelectorAll<HTMLButtonElement>('[data-anfvdo]').forEach(b => b.onclick = () => {
      switch (b.dataset.anfvdo) {
        case 'close': this.closeView(); break;
        case 'hide': this.hideSpec = !this.hideSpec; this.drawView(); break;
        case 'nocur': this.curA = this.curB = null; this.grid = null; this.sel = null; this.request(0); this.drawView(); break;
        case 'analyze': if (this.sel) {
          this.host.openNext();
          this.host.post({ type: 'analyzer', cmd: 'region', fid: f.fid, t0: Math.floor(this.sel.t0), t1: Math.ceil(this.sel.t1), hz: (this.sel.f0 + this.sel.f1) / 2 });
          this.host.flash('READING THE SELECTION…');
        } break;
      }
    });
    sheet.querySelectorAll<HTMLButtonElement>('[data-anfvz]').forEach(b => b.onclick = () => {
      const w = this.win, mt = (w.t0 + w.t1) / 2, mf = (w.f0 + w.f1) / 2, lt = w.t1 - w.t0, lf = w.f1 - w.f0;
      switch (b.dataset.anfvz) {
        case 't+': this.setWin(mt - lt / 4, mt + lt / 4, w.f0, w.f1); break;
        case 't-': this.setWin(mt - lt, mt + lt, w.f0, w.f1); break;
        case 'f+': this.setWin(w.t0, w.t1, mf - lf / 4, mf + lf / 4); break;
        case 'f-': this.setWin(w.t0, w.t1, mf - lf, mf + lf); break;
        case 'fit': this.fit(); this.paint(); break;
      }
    });
    sheet.querySelectorAll<HTMLButtonElement>('[data-anann]').forEach(b => b.onclick = () => {
      const a = i.annotations[+b.dataset.anann!];
      const f0 = a.fLo !== undefined ? a.fLo - i.centerHz : this.win.f0, f1 = a.fHi !== undefined ? a.fHi - i.centerHz : this.win.f1;
      this.sel = { t0: a.start, t1: a.start + a.count, f0, f1 };
      const pad = a.count * 0.2;
      this.setWin(a.start - pad, a.start + a.count + pad, this.win.f0, this.win.f1);
      this.drawView();
    });
    const spec = sheet.querySelector<HTMLCanvasElement>('#an-fvspec')!, wave = sheet.querySelector<HTMLCanvasElement>('#an-fvwave')!;
    for (const cv of [spec, wave]) this.wirePointer(cv, cv === spec);
  }

  private wirePointer(cv: HTMLCanvasElement, spec: boolean): void {
    let mode: 'none' | 'sel' | 'pan' | 'cur' | 'grid' | 'gridline' | 'pinch' = 'none';
    let x0 = 0, y0 = 0, w0 = this.win, which: 'A' | 'B' = 'A', line = 0;
    // two fingers: spreading them across zooms time, spreading them up and down zooms frequency (on the spectrogram),
    // moving them together pans; the point between them stays under them
    const pts = new Map<number, { x: number; y: number }>();
    let pinch = { dx: 0, dy: 0, mx: 0, my: 0, w: this.win };
    const two = () => { const [p, q] = [...pts.values()]; return { dx: Math.abs(p.x - q.x), dy: Math.abs(p.y - q.y), mx: (p.x + q.x) / 2, my: (p.y + q.y) / 2 }; };
    const pos = (e: PointerEvent | WheelEvent) => { const r = cv.getBoundingClientRect(); return { x: e.clientX - r.left, y: e.clientY - r.top, w: r.width, h: r.height }; };
    cv.addEventListener('wheel', (e) => {
      e.preventDefault();
      const p = pos(e), w = this.win;
      const z = Math.exp(Math.max(-1, Math.min(1, e.deltaY * (e.deltaMode ? 0.05 : 0.0025))));
      if (e.shiftKey) { const s = (e.deltaY || e.deltaX) / p.w * (w.t1 - w.t0); this.setWin(w.t0 + s, w.t1 + s, w.f0, w.f1); return; }
      if (e.altKey && spec) { const fc = this.fAt(p.y, p.h), fr = (fc - w.f0) / (w.f1 - w.f0), len = (w.f1 - w.f0) * z; this.setWin(w.t0, w.t1, fc - fr * len, fc - fr * len + len); return; }
      const tc = this.tAt(p.x, p.w), tr = (tc - w.t0) / (w.t1 - w.t0), len = (w.t1 - w.t0) * z;
      this.setWin(tc - tr * len, tc - tr * len + len, w.f0, w.f1);
    }, { passive: false });
    cv.onpointerdown = (e) => {
      cv.setPointerCapture(e.pointerId);
      const p = pos(e); x0 = p.x; y0 = p.y; w0 = { ...this.win };
      pts.set(e.pointerId, { x: p.x, y: p.y });
      if (pts.size === 2) {
        // a second finger ends whatever the first began (a box or grid it was making is dropped)
        if (mode === 'sel') this.sel = null;
        if (mode === 'grid') this.grid = null;
        mode = 'pinch'; pinch = { ...two(), w: { ...this.win } };
        return;
      }
      if (pts.size > 2) return;
      const t = this.tAt(p.x, p.w), f = spec ? this.fAt(p.y, p.h) : 0;
      if (this.tool === 'pan' || e.shiftKey || e.button === 1) { mode = 'pan'; return; }
      if (this.tool === 'measure') {
        mode = 'cur';
        const near = (c: { t: number } | null) => (c ? Math.abs(this.xOf(c.t, p.w) - p.x) : Infinity);
        which = !this.curA ? 'A' : !this.curB ? 'B' : near(this.curA) <= near(this.curB) ? 'A' : 'B';
        const c = { t, f: spec ? f : (which === 'A' ? this.curA : this.curB)?.f ?? 0 };
        if (which === 'A') this.curA = c; else this.curB = c;
        this.paint(); return;
      }
      if (this.tool === 'grid') {
        // near an existing grid line: drag it to fit (the first line stays put); else start a new grid
        if (this.grid) {
          const n = Math.round((t - this.grid.t0) / this.grid.per);
          if (n !== 0 && Math.abs(this.xOf(this.grid.t0 + n * this.grid.per, p.w) - p.x) < 10) { mode = 'gridline'; line = n; return; }
        }
        mode = 'grid'; this.grid = { t0: t, per: 0 }; return;
      }
      mode = 'sel'; this.sel = null;
    };
    cv.onpointermove = (e) => {
      if (pts.has(e.pointerId)) { const q = pos(e); pts.set(e.pointerId, { x: q.x, y: q.y }); }
      if (mode === 'none') return;
      const p = pos(e), t = this.tAt(p.x, p.w);
      if (mode === 'pinch') {
        if (pts.size < 2) return;
        const n = two(), w = pinch.w;
        const lt = pinch.dx > 30 && n.dx > 10 ? (w.t1 - w.t0) * pinch.dx / n.dx : w.t1 - w.t0;
        const lf = spec && pinch.dy > 30 && n.dy > 10 ? (w.f1 - w.f0) * pinch.dy / n.dy : w.f1 - w.f0;
        // the time and frequency first under the fingers' middle stay under it
        const tm = w.t0 + pinch.mx / p.w * (w.t1 - w.t0), fm = w.f1 - pinch.my / p.h * (w.f1 - w.f0);
        const t0 = tm - n.mx / p.w * lt, f1 = spec ? fm + n.my / p.h * lf : w.f1;
        this.setWin(t0, t0 + lt, f1 - lf, f1);
        return;
      }
      if (mode === 'pan') {
        const dt = -(p.x - x0) / p.w * (w0.t1 - w0.t0), df = spec ? (p.y - y0) / p.h * (w0.f1 - w0.f0) : 0;
        this.setWin(w0.t0 + dt, w0.t1 + dt, w0.f0 + df, w0.f1 + df); return;
      }
      if (mode === 'cur') { const c = { t, f: spec ? this.fAt(p.y, p.h) : (which === 'A' ? this.curA : this.curB)?.f ?? 0 }; if (which === 'A') this.curA = c; else this.curB = c; this.paint(); return; }
      if (mode === 'grid' && this.grid) { this.grid.per = Math.abs(t - this.grid.t0); if (t < this.grid.t0) this.grid = { t0: t, per: this.grid.per }; this.paint(); return; }
      if (mode === 'gridline' && this.grid) { const per = (t - this.grid.t0) / line; if (per > 0) this.grid.per = per; this.paint(); return; }
      if (mode === 'sel') {
        const ta = this.tAt(Math.min(x0, p.x), p.w), tb = this.tAt(Math.max(x0, p.x), p.w);
        const fa = spec ? this.fAt(Math.max(y0, p.y), p.h) : this.win.f0, fb = spec ? this.fAt(Math.min(y0, p.y), p.h) : this.win.f1;
        this.sel = { t0: ta, t1: tb, f0: fa, f1: fb };
        this.paint();
      }
    };
    const up = (e: PointerEvent) => {
      pts.delete(e.pointerId);
      if (mode === 'pinch') { if (!pts.size) mode = 'none'; return; }
      if (mode === 'sel') {
        const i = this.cur()!.info!;
        if (this.sel && this.xOf(this.sel.t1, 1000) - this.xOf(this.sel.t0, 1000) < 3) this.sel = null;
        // a band too narrow to mean anything is the whole band
        if (this.sel && this.sel.f1 - this.sel.f0 < i.rate / 2000) { this.sel.f0 = this.win.f0; this.sel.f1 = this.win.f1; }
        this.request(0);
        const b = this.root?.querySelector<HTMLButtonElement>('[data-anfvdo="analyze"]'); if (b) b.disabled = !this.sel;
      }
      if (mode === 'grid' && this.grid && !(this.grid.per > 0)) this.grid = null;
      mode = 'none';
      this.paint();
    };
    cv.onpointerup = up; cv.onpointercancel = up;
  }
}

const rgb = (c: string): [number, number, number] => {
  const m = /^#([0-9a-f]{6})$/i.exec(c.trim());
  if (m) { const v = parseInt(m[1], 16); return [v >> 16, (v >> 8) & 255, v & 255]; }
  const r = /rgba?\((\d+)[, ]+(\d+)[, ]+(\d+)/.exec(c);
  return r ? [+r[1], +r[2], +r[3]] : [0, 0, 0];
};
const alpha = (c: string, a: number) => { const [r, g, b] = rgb(c); return `rgba(${r},${g},${b},${a})`; };
const mix = (a: [number, number, number], b: [number, number, number], t: number): [number, number, number] => [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t];
