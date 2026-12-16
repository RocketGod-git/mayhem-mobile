/**
 * The Live Eye screen: the lock (LOCKED, HOLDING or SEARCHING, with what was read or why not), the eye and the I×Q
 * view side by side, and the controls: the demodulation (AUTO, or OOK, ASK, FSK by hand), the symbol rate (AUTO, or
 * typed in), the trail (how many traces stay on screen), FREEZE and CLEAR. The worker does the work
 * (`dsp/liveeye/processor.ts`); this draws what it sends. main.ts supplies the shell around it through `Host`, with
 * the waterfall over it as every receiver has.
 * Twin of the Android ui/LiveEyeScreen.kt and the Apple App/ui/LiveEyeScreen.swift.
 */

import { EYE_DEMODS, type EyeDemod, type EyeSnap } from './dsp/liveeye/engine.js';
import { paintLiveEye, paintLiveIq } from './liveeye-paint.js';
import { NO_DATA, hasRadio } from './util/live.js';

export interface Host {
  /** Send to the DSP worker. */
  post(msg: Record<string, unknown>): void;
  /** Whether Live Eye is the app on screen. */
  showing(): boolean;
}

/** The trail lengths: the newest traces drawn. */
export const TRAILS = { SHORT: 48, LONG: 256 } as const;
export type Trail = keyof typeof TRAILS;
const STATE_WORD = { locked: 'LOCKED', holding: 'HOLDING', searching: 'SEARCHING' } as const;
const CODING_WORD: Record<string, string> = { NRZ: 'NRZ', Manchester: 'MANCHESTER', PWM: 'PWM', PPM: 'PPM' };
export const LIVE_EYE_ABOUT = 'Live Eye folds the tuned signal onto itself, symbol by symbol, as it plays. AUTO reads the signal the way the Analyzer does, OOK and ASK from the envelope and FSK from the frequency, fits the symbol rate, narrows the channel to the signal so its neighbors stay out, then runs a clock that every edge pulls into line, and draws the two symbols around each tick, the older traces fading. LOCKED means the edges land on the clock, HOLDING that the signal paused between bursts, SEARCHING that nothing steady was found yet, and why. A different signal heard twice re-locks on its own. Pick the demodulation or type the rate to hold either, a rate typed in keeps its period and the clock follows only the phase. I×Q shows the samples on the carrier, each symbol\'s middle brighter. Tune by tapping the waterfall or with the dial.';

/** The rate field's hint, and the same in a field too narrow for it (a foldable open, a phone): never cut. */
export const RATE_HINT = 'symbols a second', RATE_HINT_SHORT = 'symbols/s';

const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
/** A rate in words: 4800, 2.40k. */
export const rateWords = (v: number) => (v >= 10_000 ? `${(v / 1000).toFixed(1)}k` : v >= 1000 ? `${(v / 1000).toFixed(2)}k` : v.toFixed(0));

/** The reading line under the lock: what was read, in the app's words. */
export function readingOf(s: EyeSnap): string {
  if (!s.mod) return '';
  const parts = [s.mod, `${rateWords(s.symRate)} symbols a second`];
  if (s.coding) parts.push(`${CODING_WORD[s.coding] ?? s.coding} ${rateWords(s.baud)} bits a second`);
  if (s.shiftHz > 0) parts.push(`${(s.shiftHz / 1000).toFixed(1)} kHz shift`);
  if (s.state === 'locked') parts.push(`jitter ${s.jitterPct.toFixed(0)}%`);
  if (s.snrDb > 0) parts.push(`${s.snrDb.toFixed(0)} dB over the noise`);
  if (s.chanHz > 0) parts.push(`${(s.chanHz / 1000).toFixed(0)} kHz channel`);
  return parts.join(' · ');
}

/** What was set by hand, for the end of the reason line. */
export function handWords(s: EyeSnap): string {
  if (s.manualRate) return 'rate held by hand, the clock follows the phase only';
  return s.manual ? 'set by hand' : '';
}

export class LiveEyeUi {
  demod: EyeDemod = 'AUTO';
  /** Symbols a second by hand, 0 for AUTO. */
  symRate = 0;
  trail: Trail = 'LONG';
  frozen = false;
  private snap: EyeSnap | null = null;
  private root: HTMLElement | null = null;
  private raf = 0;
  private hintWatch: ResizeObserver | null = null;
  private hintCtx: CanvasRenderingContext2D | null = null;

  constructor(private readonly host: Host) {}

  html(): string {
    const seg = (name: string, vals: readonly string[], cur: string) => `<div class="seg">${vals.map(v => `<button data-le${name}="${v}" class="${cur === v ? 'on' : ''}">${v}</button>`).join('')}</div>`;
    return `
      <div class="le-status" id="le-status"></div>
      <div class="le-views"><div class="le-eye"><canvas id="le-eye"></canvas></div><div class="le-iq"><canvas id="le-iqcv"></canvas></div></div>
      <div class="ctlrow le-row"><span class="rl">DEMOD</span>${seg('demod', EYE_DEMODS, this.demod)}</div>
      <div class="ctlrow le-row"><span class="rl">RATE</span><button class="tog ${this.symRate ? '' : 'on'}" id="le-rauto">AUTO</button><input id="le-rate" class="txin le-rate" inputmode="decimal" placeholder="${RATE_HINT}" value="${this.symRate || ''}" aria-label="symbols a second"><button class="chip" id="le-rset">SET</button></div>
      <div class="ctlrow le-row le-trail"><span class="rl">TRAIL</span>${seg('trail', Object.keys(TRAILS), this.trail)}<button class="tog ${this.frozen ? 'on' : ''}" id="le-freeze">FREEZE</button><button class="chip" id="le-clear">CLEAR</button></div>
      <div class="note about">${esc(LIVE_EYE_ABOUT)}</div>`;
  }

  mount(root: HTMLElement): void {
    this.root = root;
    root.querySelectorAll<HTMLButtonElement>('[data-ledemod]').forEach(b => b.onclick = () => { this.demod = b.dataset.ledemod as EyeDemod; this.send(); this.refresh(); });
    root.querySelectorAll<HTMLButtonElement>('[data-letrail]').forEach(b => b.onclick = () => { this.trail = b.dataset.letrail as Trail; this.refresh(); });
    const rate = root.querySelector<HTMLInputElement>('#le-rate')!;
    const apply = () => { const v = Number(rate.value.replace(',', '.')); if (v > 0 && Number.isFinite(v)) { this.symRate = v; this.send(); this.refresh(); } };
    rate.onkeydown = (e) => { if (e.key === 'Enter') apply(); };
    this.hintWatch?.disconnect();
    if (typeof ResizeObserver !== 'undefined') { this.hintWatch = new ResizeObserver(() => this.fitHint(rate)); this.hintWatch.observe(rate); }
    root.querySelector<HTMLButtonElement>('#le-rset')!.onclick = apply;
    root.querySelector<HTMLButtonElement>('#le-rauto')!.onclick = () => { this.symRate = 0; rate.value = ''; this.send(); this.refresh(); };
    root.querySelector<HTMLButtonElement>('#le-freeze')!.onclick = () => { this.frozen = !this.frozen; this.refresh(); };
    root.querySelector<HTMLButtonElement>('#le-clear')!.onclick = () => { this.host.post({ type: 'liveeye', cmd: 'clear' }); if (this.snap) this.snap = { ...this.snap, count: 0, iqCount: 0, symCount: 0 }; this.refresh(); };
    this.send();
    this.refresh();
  }

  /** The rate field's hint whole, or its short form where the field is too narrow for it. */
  private fitHint(input: HTMLInputElement): void {
    const cs = getComputedStyle(input);
    const room = input.clientWidth - parseFloat(cs.paddingLeft) - parseFloat(cs.paddingRight);
    const ctx = this.hintCtx ??= document.createElement('canvas').getContext('2d');
    if (!ctx || !(room > 0)) return;
    ctx.font = `${cs.fontStyle} ${cs.fontWeight} ${cs.fontSize} ${cs.fontFamily}`;
    const want = ctx.measureText(RATE_HINT).width <= room ? RATE_HINT : RATE_HINT_SHORT;
    if (input.placeholder !== want) input.placeholder = want;
  }

  /** The settings to the worker (each change starts the search again). */
  send(): void { this.host.post({ type: 'liveeye', cmd: 'set', demod: this.demod, symRate: this.symRate }); }

  /** A frame from the worker. */
  onFrame(m: Record<string, unknown>): void {
    if (this.frozen || !this.host.showing()) return;
    this.snap = m as unknown as EyeSnap;
    if (!this.raf) this.raf = requestAnimationFrame(() => { this.raf = 0; this.refresh(); });
  }

  refresh(): void {
    const root = this.root;
    if (!root || !this.host.showing()) return;
    const s = this.snap;
    root.querySelectorAll<HTMLButtonElement>('[data-ledemod]').forEach(b => b.classList.toggle('on', b.dataset.ledemod === this.demod));
    root.querySelectorAll<HTMLButtonElement>('[data-letrail]').forEach(b => b.classList.toggle('on', b.dataset.letrail === this.trail));
    root.querySelector('#le-rauto')?.classList.toggle('on', !this.symRate);
    root.querySelector('#le-freeze')?.classList.toggle('on', this.frozen);
    const st = s?.state ?? 'searching';
    const status = root.querySelector<HTMLElement>('#le-status');
    if (status) {
      const read = s ? readingOf(s) : '';
      const html = !hasRadio() ? `<span class="le-pill">NO RADIO</span><div class="le-why">${NO_DATA}</div>` : `<span class="le-pill le-${st}">${STATE_WORD[st]}</span>${this.frozen ? '<span class="le-pill le-frozen">FROZEN</span>' : ''}${read ? `<span class="le-read">${esc(read)}</span>` : ''}<div class="le-why">${esc(s?.why || 'listening')}${s && handWords(s) ? ` · ${handWords(s)}` : ''}</div>`;
      if (status.innerHTML !== html) status.innerHTML = html;
    }
    const eye = root.querySelector<HTMLCanvasElement>('#le-eye'), iq = root.querySelector<HTMLCanvasElement>('#le-iqcv');
    if (eye) paintLiveEye(eye, s, TRAILS[this.trail]);
    if (iq) paintLiveIq(iq, s);
  }
}
