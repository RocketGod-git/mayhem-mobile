/**
 * The Signal Generator app: one radio (a HackRF or a Pluto), seventeen waveforms, keyed until STOP. The screen is
 * the signal itself: its spectrum with a waterfall under it, its I×Q phasor and its time trace, all drawn live from
 * the same engine (dsp/siggen.ts) the transmitter plays, so the picture is what goes out. Settings move while it
 * transmits, without a click in the carrier. main.ts supplies the radio and the dial through `SigHost`.
 * Twin of the Android ui/SigGenScreen.kt.
 */
import { WAVES, waveOf, defaultParams, previewSpan, SigGen, type SigParams, type WaveId } from './dsp/siggen.js';
import { fft } from './fft.js';
import { escapeHtml as esc } from './util/html.js';

export interface SigHost {
  /** The tuned frequency, in Hz. */
  freq(): number;
  setFreq(hz: number): void;
  /** Start transmitting [gen] (built at the transmit rate) on the tuned frequency; false if the radio refused. */
  key(label: string, gen: SigGen): boolean;
  unkey(): void;
  /** Move a running transmission to [hz] (the dial moved while keyed). */
  retune(hz: number): void;
  onAir(): boolean;
  /** The radio that would transmit, in words, or null when none that can is connected. */
  radioName(): string | null;
  showing(): boolean;
}

export const TX_FS = 2_000_000;
const N = 1024;
/** The trace's length, and the rate it is made at: about three cycles of a tone, sixteen data symbols, one sweep. */
const TN = 640, TMAX = 8192;
function traceFs(p: SigParams): number {
  const w = p.wave;
  const per = w === 'brute' ? 1 / (p.rate * 1e-6 * 2) : p.rate || 1000;
  const units = w === 'ook' || w === 'fsk' || w === 'fskwide' || w === 'msk' || w === 'gfsk' ? 16 : w === 'brute' ? 90 : w === 'chirp' ? 1.5 : w === 'burst' || w === 'gauss' ? 3 : w === 'noise' || w === 'cw' ? 0 : 3;
  if (!units) return previewSpan(p);
  return Math.min(4_000_000, Math.max(2000, minFs(p), TN * per / units));
}
/** The lowest rate that holds this wave without folding: a few samples a turn at its highest frequency. */
function minFs(p: SigParams): number {
  const top = p.wave === 'msk' ? p.rate / 4 : p.wave === 'chirp' ? p.dev / 2 : p.wave === 'am' || p.wave === 'cw' || p.wave === 'ook' || p.wave === 'brute' || p.wave === 'gauss' || p.wave === 'burst' ? 0 : p.dev;
  return 8 * top;
}
/** How many trace samples to make at [fs]: the window's units, never more than the buffer holds. */
function traceLen(p: SigParams, fs: number): number {
  const w = p.wave;
  const per = w === 'brute' ? 1 / (p.rate * 1e-6 * 2) : p.rate || 1000;
  const units = w === 'ook' || w === 'fsk' || w === 'fskwide' || w === 'msk' || w === 'gfsk' ? 16 : w === 'brute' ? 90 : w === 'chirp' ? 1.5 : w === 'burst' || w === 'gauss' ? 3 : w === 'noise' || w === 'cw' ? 0 : 3;
  return units ? Math.max(64, Math.min(TMAX, Math.round(units * fs / per))) : TN;
}
const BANDS: [string, number][] = [['315.00', 315_000_000], ['390.00', 390_000_000], ['433.92', 433_920_000], ['868.35', 868_350_000], ['915.00', 915_000_000], ['2.4 GHz', 2_440_000_000]];
const GROUPS = ['TONES', 'SHAPES', 'DATA', 'SWEEP · NOISE'] as const;
const AMP_WAVES = new Set<WaveId>(['cw', 'am', 'ook', 'brute', 'gauss', 'burst']);

const fmtHz = (v: number) => v >= 1e6 ? `${(v / 1e6).toFixed(v >= 1e7 ? 1 : 2)} MHz` : v >= 1000 ? `${(v / 1000).toFixed(v >= 1e5 ? 0 : v >= 1e4 ? 1 : 2)} kHz` : `${Math.round(v)} Hz`;
const fmtVal = (v: number, unit: string) => unit === 'Hz' ? fmtHz(v) : unit === 'baud' ? (v >= 1000 ? `${(v / 1000).toFixed(v >= 1e4 ? 1 : 2)}k baud` : `${Math.round(v)} baud`) : `${v >= 1000 ? (v / 1000).toFixed(1) + 'k' : Math.round(v)} ${unit}`;
/** Sliders move on a log scale, so a knob that spans 10 Hz to 20 kHz has room at both ends. */
const toPos = (v: number, min: number, max: number) => Math.round(1000 * Math.log(v / min) / Math.log(max / min));
const fromPos = (p: number, min: number, max: number) => {
  const v = min * Math.pow(max / min, p / 1000);
  const mag = Math.pow(10, Math.floor(Math.log10(v)) - 1);
  return Math.min(max, Math.max(min, Math.round(v / mag) * mag));
};

/** A wave's shape as a small SVG path, drawn by the engine itself: amplitude for keyed waves, frequency for the rest. */
function glyph(id: WaveId): string {
  const p = defaultParams(id);
  if (id === 'brute') p.rate = 100;
  const fs = traceFs(p), n = Math.min(4000, traceLen(p, fs));
  const g = new SigGen(p, fs);
  const re = new Float32Array(n), im = new Float32Array(n);
  g.fill(re, im, n);
  const pts: number[] = [];
  const amp = AMP_WAVES.has(id);
  let lastPh = Math.atan2(im[0], re[0]);
  for (let i = 0; i < n; i++) {
    let v: number;
    if (id === 'noise') v = re[i];
    else if (amp) v = Math.hypot(re[i], im[i]) * 2 - 1;
    else { const ph = Math.atan2(im[i], re[i]); let d = ph - lastPh; if (d > Math.PI) d -= 2 * Math.PI; if (d < -Math.PI) d += 2 * Math.PI; lastPh = ph; v = d * fs / (2 * Math.PI) / Math.max(1, id === 'msk' ? p.rate / 4 : id === 'chirp' ? p.dev / 2 : p.dev || 1); }
    pts.push(Math.max(-1, Math.min(1, v)));
  }
  const W = 64, H = 22, step = Math.max(1, Math.floor(n / 128));
  let d = '';
  for (let i = 0, k = 0; i < n; i += step, k++) {
    const x = (i / (n - 1)) * W, y = H / 2 - pts[i] * (H / 2 - 2);
    d += `${k ? 'L' : 'M'}${x.toFixed(1)} ${y.toFixed(1)}`;
  }
  return `<svg class="sg-glyph" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none" aria-hidden="true"><path d="${d}"/></svg>`;
}

export class SigGenUi {
  p: SigParams = defaultParams('fm');
  private root: HTMLElement | null = null;
  private raf = 0;
  private prev: SigGen | null = null;
  private prevFs = 0;
  private txGen: SigGen | null = null;
  private keyedAt = 0;
  private keyedHz = 0;
  private statusText = '';
  private re = new Float32Array(N); private im = new Float32Array(N);
  private fre = new Float32Array(N); private fim = new Float32Array(N);
  private spec = new Float32Array(N); private peak = new Float32Array(N).fill(-120);
  private win = new Float32Array(N).map((_, i) => 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1)));
  private trail: Float32Array[] = [];
  private tGen: SigGen | null = null; private tFs = 0;
  private tre = new Float32Array(TMAX); private tim = new Float32Array(TMAX); private tn = TN;
  private wf: HTMLCanvasElement | null = null;
  private glyphs = new Map<WaveId, string>();
  private resize: ResizeObserver | null = null;

  constructor(private readonly host: SigHost) {
    try { const s = JSON.parse(localStorage.getItem('mayhem.siggen') ?? 'null'); if (s && WAVES.some(w => w.id === s.wave)) this.p = { ...defaultParams(s.wave), ...s }; } catch { /* first run */ }
  }

  html(): string {
    if (!this.glyphs.size) for (const w of WAVES) this.glyphs.set(w.id, glyph(w.id));
    const radio = this.host.radioName();
    return `
      <div class="sg-stage">
        <canvas id="sg-cv"></canvas>
        <div class="sg-hud">
          <span class="sg-badge" id="sg-badge">PREVIEW</span>
          <span class="sg-wname" id="sg-wname"></span>
          <span class="sg-clock" id="sg-clock"></span>
        </div>
      </div>
      <div class="sg-keyrow">
        <button class="sg-key" id="sg-key" aria-label="transmit"><span class="sg-keyring"></span><span class="sg-keytxt" id="sg-keytxt">KEY</span></button>
        <div class="sg-keyinfo">
          <div class="sg-freq" id="sg-freq"></div>
          <div class="sg-radio">${radio ? `on the ${esc(radio)}` : 'connect a HackRF or a Pluto to transmit'}</div>
          <div class="sg-status" id="sg-status">${esc(this.statusText)}</div>
        </div>
      </div>
      <div class="sg-bands">${BANDS.map(([l, hz]) => `<button class="chip" data-sgband="${hz}">${l}</button>`).join('')}</div>
      <div id="sg-knobs" class="sg-knobs"></div>
      ${GROUPS.map(g => `
        <div class="sg-group">${g}</div>
        <div class="sg-waves">${WAVES.filter(w => w.group === g).map(w => `
          <button class="sg-wave" data-sgwave="${w.id}" title="${esc(w.blurb)}">${this.glyphs.get(w.id)}<b>${esc(w.name)}</b><small>${esc(w.blurb)}</small></button>`).join('')}
        </div>`).join('')}
      <div class="note about">Signal Generator transmits a test signal on one radio, a HackRF or a Pluto, until you press STOP. Use a dummy load or a cable and attenuator into the equipment you are testing. Sending these on the air where others can hear them is against the law in most places. The spectrum, waterfall, I×Q and trace above are drawn from the same generator the radio plays. For two radios at once, use the Evil Crow app.</div>`;
  }

  mount(root: HTMLElement): void {
    this.root = root;
    root.querySelectorAll<HTMLButtonElement>('[data-sgwave]').forEach(b => b.onclick = () => this.pick(b.dataset.sgwave as WaveId));
    root.querySelectorAll<HTMLButtonElement>('[data-sgband]').forEach(b => b.onclick = () => { this.host.setFreq(Number(b.dataset.sgband)); this.refresh(); });
    (root.querySelector('#sg-key') as HTMLButtonElement).onclick = () => this.toggle();
    this.drawKnobs();
    this.refresh();
    const cv = root.querySelector<HTMLCanvasElement>('#sg-cv')!;
    this.resize?.disconnect();
    this.resize = new ResizeObserver(() => this.fit(cv));
    this.resize.observe(cv);
    this.fit(cv);
    cancelAnimationFrame(this.raf);
    const tick = () => {
      if (!this.root?.isConnected || !this.host.showing()) { this.raf = 0; this.resize?.disconnect(); return; }
      this.paint(cv);
      this.raf = requestAnimationFrame(tick);
    };
    this.raf = requestAnimationFrame(tick);
  }

  /** What the radio said, under the key. */
  status(s: string): void {
    this.statusText = s;
    const el = this.root?.querySelector('#sg-status'); if (el) el.textContent = s;
    if (!this.host.onAir()) this.txGen = null;
    this.refresh();
  }

  /** Leaving the screen never leaves a carrier on. */
  leave(): void { if (this.txGen) this.host.unkey(); this.txGen = null; }

  private save(): void { try { localStorage.setItem('mayhem.siggen', JSON.stringify(this.p)); } catch { /* private mode */ } }

  private pick(id: WaveId): void {
    const keep = this.p;
    this.p = defaultParams(id);
    const w = waveOf(id);
    // a knob that means the same thing carries over (a tone stays a tone, a deviation a deviation)
    const was = waveOf(keep.wave);
    if (w.rate && was.rate && w.rate.label === was.rate.label && w.rate.unit === was.rate.unit) this.p.rate = Math.min(w.rate.max, Math.max(w.rate.min, keep.rate));
    if (w.dev && was.dev && w.dev.label === was.dev.label) this.p.dev = Math.min(w.dev.max, Math.max(w.dev.min, keep.dev));
    if (w.duty) this.p.duty = keep.duty;
    this.apply();
    this.drawKnobs();
  }

  private apply(): void {
    this.save();
    this.txGen?.set(this.p);
    this.refresh();
  }

  private toggle(): void {
    if (this.host.onAir()) { this.host.unkey(); this.txGen = null; this.refresh(); return; }
    const gen = new SigGen(this.p, TX_FS);
    const w = waveOf(this.p.wave);
    if (this.host.key(`${w.name} ${(this.host.freq() / 1e6).toFixed(4)} MHz`, gen)) { this.txGen = gen; this.keyedAt = performance.now(); this.keyedHz = this.host.freq(); }
    this.refresh();
  }

  private drawKnobs(): void {
    const box = this.root?.querySelector('#sg-knobs'); if (!box) return;
    const w = waveOf(this.p.wave);
    const knob = (key: 'rate' | 'dev', k: NonNullable<typeof w.rate>) => `
      <label class="sg-knob"><span class="rl">${k.label}</span>
        <input type="range" min="0" max="1000" value="${toPos(this.p[key], k.min, k.max)}" data-sgk="${key}">
        <output id="sg-out-${key}">${fmtVal(this.p[key], k.unit)}</output></label>`;
    box.innerHTML = (w.rate ? knob('rate', w.rate) : '') + (w.dev ? knob('dev', w.dev) : '')
      + (w.duty ? `<label class="sg-knob"><span class="rl">DUTY</span><input type="range" min="2" max="98" value="${Math.round(this.p.duty * 100)}" data-sgk="duty"><output id="sg-out-duty">${Math.round(this.p.duty * 100)}%</output></label>` : '')
      + (!w.rate && !w.dev && !w.duty ? `<div class="sg-noknob">a carrier has nothing to set, tune it with the dial</div>` : '');
    box.querySelectorAll<HTMLInputElement>('[data-sgk]').forEach(inp => inp.oninput = () => {
      const key = inp.dataset.sgk as 'rate' | 'dev' | 'duty';
      const out = box.querySelector(`#sg-out-${key}`)!;
      if (key === 'duty') { this.p.duty = Number(inp.value) / 100; out.textContent = `${inp.value}%`; }
      else { const k = (key === 'rate' ? w.rate : w.dev)!; this.p[key] = fromPos(Number(inp.value), k.min, k.max); out.textContent = fmtVal(this.p[key], k.unit); }
      this.apply();
    });
  }

  private refresh(): void {
    const r = this.root; if (!r) return;
    const on = this.host.onAir() && !!this.txGen;
    r.querySelectorAll<HTMLButtonElement>('[data-sgwave]').forEach(b => b.classList.toggle('on', b.dataset.sgwave === this.p.wave));
    const f = this.host.freq();
    r.querySelectorAll<HTMLButtonElement>('[data-sgband]').forEach(b => b.classList.toggle('on', Math.abs(Number(b.dataset.sgband) - f) < 1000));
    r.querySelector('.sg-stage')?.classList.toggle('live', on);
    r.querySelector('#sg-key')?.classList.toggle('live', on);
    const kt = r.querySelector('#sg-keytxt'); if (kt) kt.textContent = on ? 'STOP' : 'KEY';
    const b = r.querySelector('#sg-badge'); if (b) b.textContent = on ? 'ON AIR' : 'PREVIEW';
    const wn = r.querySelector('#sg-wname'); if (wn) wn.textContent = waveOf(this.p.wave).name.toUpperCase();
    const fr = r.querySelector('#sg-freq'); if (fr) fr.textContent = `${(f / 1e6).toFixed(4)} MHz`;
  }

  private fit(cv: HTMLCanvasElement): void {
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const w = Math.max(200, Math.round(cv.clientWidth * dpr)), h = Math.max(160, Math.round(cv.clientHeight * dpr));
    if (cv.width !== w || cv.height !== h) { cv.width = w; cv.height = h; this.wf = null; }
  }

  private paint(cv: HTMLCanvasElement): void {
    const ctx = cv.getContext('2d'); if (!ctx) return;
    const css = getComputedStyle(cv);
    const tok = (n: string, d: string) => css.getPropertyValue(n).trim() || d;
    const accent = tok('--accent', '#4c8dff'), accent2 = tok('--accent2', '#ffaf00'), danger = tok('--danger', '#ff4d5e'), paper = tok('--paper', '#0a0d13'), ink = tok('--ink', '#e8ecf4'), muted = tok('--muted', '#8d97ab');
    const on = this.host.onAir() && !!this.txGen;
    const hot = on ? danger : accent;
    const W = cv.width, H = cv.height, dpr = Math.min(2, window.devicePixelRatio || 1);

    // the preview runs at a rate that fits the signal: its spectrum fills the plot
    const span = previewSpan(this.p);
    if (!this.prev || this.prevFs !== span) { this.prev = new SigGen(this.p, span); this.prevFs = span; this.peak.fill(-120); }
    else this.prev.set(this.p);
    this.prev.fill(this.re, this.im, N);
    for (let i = 0; i < N; i++) { this.fre[i] = this.re[i] * this.win[i]; this.fim[i] = this.im[i] * this.win[i]; }
    fft(this.fre, this.fim);
    for (let k = 0; k < N; k++) {
      const j = (k + N / 2) % N;
      const db = 10 * Math.log10((this.fre[j] ** 2 + this.fim[j] ** 2) / (N * N / 4) + 1e-12);
      this.spec[k] = this.spec[k] * 0.55 + db * 0.45;
      this.peak[k] = Math.max(this.spec[k], this.peak[k] - 0.35);
    }

    const narrow = W < 520 * dpr;
    const iqW = narrow ? 0 : Math.round(Math.min(H * 0.9, W * 0.3));
    const pw = Math.round(W - iqW - (iqW ? 10 * dpr : 0));
    const specH = Math.round(H * 0.46), traceH = Math.round(H * 0.2), wfH = Math.max(1, Math.round(H - specH - traceH - 8 * dpr));

    // ground: the paper with a slow vignette, a faint grid
    const bg = ctx.createLinearGradient(0, 0, 0, H);
    bg.addColorStop(0, `color-mix(in srgb, ${hot} 10%, ${paper})`); bg.addColorStop(0.5, paper); bg.addColorStop(1, `color-mix(in srgb, ${accent2} 5%, ${paper})`);
    ctx.fillStyle = bg; ctx.fillRect(0, 0, W, H);
    ctx.strokeStyle = `color-mix(in srgb, ${ink} 7%, transparent)`; ctx.lineWidth = 1;
    ctx.beginPath();
    for (let i = 1; i < 10; i++) { const x = Math.round(pw * i / 10) + 0.5; ctx.moveTo(x, 0); ctx.lineTo(x, specH); }
    for (let i = 1; i < 6; i++) { const y = Math.round(specH * i / 6) + 0.5; ctx.moveTo(0, y); ctx.lineTo(pw, y); }
    ctx.stroke();

    // the spectrum: a filled glow, the live line, the slow peak hold
    const lo = -90, hi = 5;
    const yOf = (db: number) => specH - Math.max(0, Math.min(1, (db - lo) / (hi - lo))) * (specH - 14 * dpr) - 2 * dpr;
    const fill = ctx.createLinearGradient(0, 0, 0, specH);
    fill.addColorStop(0, `color-mix(in srgb, ${hot} 70%, transparent)`); fill.addColorStop(1, `color-mix(in srgb, ${hot} 0%, transparent)`);
    ctx.beginPath(); ctx.moveTo(0, specH);
    for (let k = 0; k < N; k++) ctx.lineTo(k / (N - 1) * pw, yOf(this.spec[k]));
    ctx.lineTo(pw, specH); ctx.closePath(); ctx.fillStyle = fill; ctx.fill();
    ctx.save(); ctx.shadowColor = hot; ctx.shadowBlur = 14 * dpr; ctx.strokeStyle = hot; ctx.lineWidth = 1.6 * dpr;
    ctx.beginPath(); for (let k = 0; k < N; k++) { const x = k / (N - 1) * pw, y = yOf(this.spec[k]); if (k) ctx.lineTo(x, y); else ctx.moveTo(x, y); } ctx.stroke(); ctx.restore();
    ctx.strokeStyle = `color-mix(in srgb, ${accent2} 75%, transparent)`; ctx.lineWidth = 1 * dpr; ctx.setLineDash([2 * dpr, 3 * dpr]);
    ctx.beginPath(); for (let k = 0; k < N; k++) { const x = k / (N - 1) * pw, y = yOf(this.peak[k]); if (k) ctx.lineTo(x, y); else ctx.moveTo(x, y); } ctx.stroke(); ctx.setLineDash([]);
    // the carrier's line and the span
    ctx.strokeStyle = `color-mix(in srgb, ${ink} 30%, transparent)`; ctx.beginPath(); ctx.moveTo(pw / 2 + 0.5, 0); ctx.lineTo(pw / 2 + 0.5, specH); ctx.stroke();
    ctx.font = `${10 * dpr}px ui-monospace, monospace`; ctx.fillStyle = muted; ctx.textBaseline = 'bottom';
    ctx.textAlign = 'left'; ctx.fillText(`−${fmtHz(span / 2)}`, 4 * dpr, specH - 2 * dpr);
    ctx.textAlign = 'right'; ctx.fillText(`+${fmtHz(span / 2)}`, pw - 4 * dpr, specH - 2 * dpr);
    ctx.textAlign = 'center'; ctx.fillText(`${(this.host.freq() / 1e6).toFixed(4)} MHz`, pw / 2, specH - 2 * dpr);

    // the waterfall: one new row a frame, the rest slides down
    const wy = specH + 4 * dpr;
    if (!this.wf || this.wf.width !== Math.round(pw) || this.wf.height !== wfH) { this.wf = document.createElement('canvas'); this.wf.width = Math.max(1, Math.round(pw)); this.wf.height = Math.max(1, wfH); }
    const wctx = this.wf.getContext('2d')!;
    wctx.drawImage(this.wf, 0, 1);
    const row = wctx.createImageData(this.wf.width, 1);
    const [hr, hg, hb] = rgb(hot, ctx), [ar, ag, ab] = rgb(accent2, ctx), [pr, pg, pb] = rgb(paper, ctx);
    for (let x = 0; x < this.wf.width; x++) {
      // the strongest bin under this pixel, so a narrow line is never stepped over
      const b0 = Math.floor(x / this.wf.width * N), b1 = Math.max(b0 + 1, Math.floor((x + 1) / this.wf.width * N));
      let db = -200; for (let b = b0; b < b1 && b < N; b++) if (this.spec[b] > db) db = this.spec[b];
      // paper, then the accent, then amber, then white at the very top: a quiet floor and lines that burn
      const t = Math.max(0, Math.min(1, (db + 78) / 72));
      let r: number, g: number, b: number;
      if (t < 0.55) { const u = t / 0.55; r = pr + (hr - pr) * u; g = pg + (hg - pg) * u; b = pb + (hb - pb) * u; }
      else if (t < 0.85) { const u = (t - 0.55) / 0.3; r = hr + (ar - hr) * u; g = hg + (ag - hg) * u; b = hb + (ab - hb) * u; }
      else { const u = (t - 0.85) / 0.15; r = ar + (255 - ar) * u; g = ag + (255 - ag) * u; b = ab + (255 - ab) * u; }
      row.data[4 * x] = r; row.data[4 * x + 1] = g; row.data[4 * x + 2] = b; row.data[4 * x + 3] = 255;
    }
    wctx.putImageData(row, 0, 0);
    ctx.drawImage(this.wf, 0, wy);

    // the time trace: amplitude for keyed waves, frequency for the rest, across the frame just made
    const ty = wy + wfH + 4 * dpr, th = traceH - 4 * dpr;
    ctx.fillStyle = `color-mix(in srgb, ${ink} 4%, transparent)`; ctx.fillRect(0, ty, pw, th);
    const amp = AMP_WAVES.has(this.p.wave);
    const scale = this.p.wave === 'msk' ? this.p.rate / 4 : this.p.wave === 'chirp' ? this.p.dev / 2 : Math.max(1, this.p.dev);
    ctx.save(); ctx.shadowColor = accent2; ctx.shadowBlur = 8 * dpr; ctx.strokeStyle = accent2; ctx.lineWidth = 1.3 * dpr; ctx.beginPath();
    const tfs = traceFs(this.p);
    if (!this.tGen || this.tFs !== tfs) { this.tGen = new SigGen(this.p, tfs); this.tFs = tfs; } else this.tGen.set(this.p);
    const tn = this.tn = traceLen(this.p, tfs);
    this.tGen.fill(this.tre, this.tim, tn);
    const tre = this.tre, tim = this.tim;
    let lastPh = Math.atan2(tim[0], tre[0]);
    for (let i = 0; i < tn; i++) {
      let v: number;
      if (this.p.wave === 'noise') v = tre[i];
      else if (amp) v = Math.hypot(tre[i], tim[i]) * 2 - 1;
      else { const ph = Math.atan2(tim[i], tre[i]); let d = ph - lastPh; if (d > Math.PI) d -= 2 * Math.PI; if (d < -Math.PI) d += 2 * Math.PI; lastPh = ph; v = i ? d * tfs / (2 * Math.PI) / scale : 0; }
      const x = i / (tn - 1) * pw, y = ty + th / 2 - Math.max(-1, Math.min(1, v)) * (th / 2 - 3 * dpr);
      if (i) ctx.lineTo(x, y); else ctx.moveTo(x, y);
    }
    ctx.stroke(); ctx.restore();
    ctx.fillStyle = muted; ctx.textAlign = 'left'; ctx.textBaseline = 'top'; ctx.fillText(amp || this.p.wave === 'noise' ? 'AMPLITUDE' : 'FREQUENCY', 4 * dpr, ty + 2 * dpr);

    // the I×Q phasor: the newest points glow brightest
    if (iqW) {
      const cx = pw + 10 * dpr + iqW / 2, cy = H / 2, R = Math.min(iqW, H) / 2 - 12 * dpr;
      ctx.fillStyle = `color-mix(in srgb, ${ink} 3%, transparent)`; ctx.fillRect(pw + 10 * dpr, 0, iqW, H);
      ctx.strokeStyle = `color-mix(in srgb, ${ink} 12%, transparent)`; ctx.lineWidth = 1;
      ctx.beginPath(); ctx.arc(cx, cy, R, 0, 2 * Math.PI); ctx.moveTo(cx - R, cy); ctx.lineTo(cx + R, cy); ctx.moveTo(cx, cy - R); ctx.lineTo(cx, cy + R); ctx.stroke();
      // the newest frames as glowing traces, older ones fading: a circle for FM, a line for AM, dots for keying
      const pn = Math.min(this.tn, 1200), pts = new Float32Array(pn * 2);
      for (let i = 0; i < pn; i++) { pts[2 * i] = this.tre[i]; pts[2 * i + 1] = this.tim[i]; }
      this.trail.push(pts); if (this.trail.length > 6) this.trail.shift();
      ctx.save(); ctx.globalCompositeOperation = 'lighter'; ctx.lineJoin = 'round';
      this.trail.forEach((tr, k) => {
        const age = (k + 1) / this.trail.length, newest = k === this.trail.length - 1;
        ctx.strokeStyle = `color-mix(in srgb, ${newest ? hot : accent2} ${Math.round(10 + 70 * age * age)}%, transparent)`;
        ctx.lineWidth = (newest ? 1.8 : 1) * dpr; ctx.shadowColor = newest ? hot : 'transparent'; ctx.shadowBlur = newest ? 12 * dpr : 0;
        ctx.beginPath();
        for (let i = 0; i < tr.length / 2; i++) { const x = cx + tr[2 * i] * R, y = cy - tr[2 * i + 1] * R; if (i) ctx.lineTo(x, y); else ctx.moveTo(x, y); }
        ctx.stroke();
      });
      const last = this.trail[this.trail.length - 1], li = last.length / 2 - 1;
      ctx.fillStyle = '#fff'; ctx.shadowColor = hot; ctx.shadowBlur = 16 * dpr;
      ctx.beginPath(); ctx.arc(cx + last[2 * li] * R, cy - last[2 * li + 1] * R, 3.2 * dpr, 0, 2 * Math.PI); ctx.fill();
      ctx.restore();
      ctx.fillStyle = muted; ctx.textAlign = 'left'; ctx.textBaseline = 'top'; ctx.fillText('I × Q', pw + 16 * dpr, 6 * dpr);
    }

    const fNow = this.host.freq();
    if (on && fNow !== this.keyedHz) { this.keyedHz = fNow; this.host.retune(fNow); }
    const fr = this.root?.querySelector('#sg-freq'); if (fr) fr.textContent = `${(fNow / 1e6).toFixed(4)} MHz`;
    const clock = this.root?.querySelector('#sg-clock');
    if (clock) {
      if (on) { const s = Math.floor((performance.now() - this.keyedAt) / 1000); clock.textContent = `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`; }
      else clock.textContent = '';
    }
    if (!on && this.txGen) { this.txGen = null; this.refresh(); }
  }
}

/** A CSS color as [r, g, b], read back through the canvas so any color the skin uses works. */
const rgbCache = new Map<string, [number, number, number]>();
function rgb(c: string, ctx: CanvasRenderingContext2D): [number, number, number] {
  const hit = rgbCache.get(c); if (hit) return hit;
  ctx.save(); ctx.fillStyle = '#000'; ctx.fillStyle = c; const s = ctx.fillStyle as string; ctx.restore();
  let out: [number, number, number] = [128, 128, 128];
  const m = /^#([0-9a-f]{6})$/i.exec(s);
  if (m) out = [parseInt(m[1].slice(0, 2), 16), parseInt(m[1].slice(2, 4), 16), parseInt(m[1].slice(4, 6), 16)];
  else { const n = s.match(/[\d.]+/g); if (n && n.length >= 3) out = [Number(n[0]), Number(n[1]), Number(n[2])]; }
  rgbCache.set(c, out); return out;
}
