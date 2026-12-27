/**
 * The Flipper Zero app: a thin portal for a Flipper Zero on USB (Web Serial), used as a sub-GHz radio front end the way
 * the Evil Crow is. Nothing here decodes on its own: the Flipper streams its CC1101's raw pulse timings and every
 * interval goes into ProtoPirate's own decoders (flipper.ts, ProtoPirateUi.flipperFeed), so a remote the Flipper's
 * firmware cannot name still decodes. It says plainly what one CC1101 can and cannot do, listens on one frequency, and
 * hands any capture to Analyze or a .sub file. The Android FlipperScreen is its twin.
 */
import { toSub } from './dsp/analyzer/files.js';
import { hasWebSerial } from './crowlink.js';
import { connectFlipper, disconnectFlipper, flipperLink, flipperHz, onFlipperChange, tuneFlipper, type FlipperCapture } from './flipper.js';

export interface FlipperHost {
  log(m: string): void;
  /** Open this RAW .sub in Analyze; [hz] is the capture's own frequency. */
  analyze(name: string, sub: string, hz: number): void;
  openProtoPirate(): void;
}

const FZ_BANDS: [string, number][] = [['315', 315_000_000], ['433.92', 433_920_000], ['868.35', 868_350_000], ['915', 915_000_000]];

/** A CC1101 tunes 300 to 348, 387 to 464 and 779 to 928 MHz. */
const inBand = (hz: number) => (hz >= 300e6 && hz <= 348e6) || (hz >= 387e6 && hz <= 464e6) || (hz >= 779e6 && hz <= 928e6);

const ABILITIES: [boolean, string][] = [
  [true, "Receive remotes and car keys, decoded by ProtoPirate's own decoders, not the Flipper's"],
  [true, 'Open any capture in Analyze for its fields, rolling code and checksum'],
  [true, 'Tune 300 to 348, 387 to 464 and 779 to 928 MHz'],
  [false, 'One radio, so one frequency at a time'],
  [false, 'No spectrum or waterfall, its CC1101 is not an SDR'],
  [false, 'No raw IQ, it reports pulse timings'],
  [false, 'Listens AM (OOK) only for now, 2-FSK keys need the Evil Crow or an SDR'],
  [false, 'Transmit and Bluetooth are not here yet'],
];

function esc(s: string): string {
  return s.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]!));
}

const fname = (c: FlipperCapture, n: number) => `flipper-${(c.hz / 1e6).toFixed(2)}MHz-${Math.floor(c.at / 1000) + n}.sub`;

export class FlipperUi {
  private mhz = (flipperHz() / 1e6).toFixed(2);
  private busy = false;
  private note = '';
  private bound = false;
  private unwatch: (() => void) | null = null;

  constructor(private root: HTMLElement, private host: FlipperHost) {}

  open(): void {
    if (!this.bound) {
      this.bound = true;
      this.root.addEventListener('click', e => void this.onClick(e));
    }
    this.unwatch ??= onFlipperChange(() => this.draw());
    this.draw();
  }

  /** A connected Flipper keeps receiving into ProtoPirate after this app closes (owner: if connected it should just work). */
  async close(): Promise<void> {
    this.unwatch?.(); this.unwatch = null;
  }

  private draw(): void {
    const top = this.root.scrollTop;
    const fz = flipperLink();
    const ws = hasWebSerial();
    let body: string;
    if (!fz) {
      body = `<div class="sset"><div class="sset-h">CONNECT A FLIPPER ZERO</div>
        <div class="sset-note">Plug a Flipper Zero into this computer or Android phone with a data cable and connect it once. From then on it reconnects and starts listening on its own. Any firmware works. Mayhem takes the raw signal from its radio and decodes it itself, so it can read remotes the Flipper cannot. Close qFlipper first, it holds the port.</div>
        <div class="fw-acts"><button class="fw-act primary" data-fz="connect" ${ws && !this.busy ? '' : 'disabled'}><b>CONNECT FLIPPER</b><small>pick its serial port</small></button></div>
        ${this.note ? `<div class="sset-note">${esc(this.note)}</div>` : ''}</div>`;
    } else {
      const i = fz.info;
      const line = [i?.name, i?.firmware, i?.hardware, i?.region ? `region ${i.region}` : ''].filter(Boolean).join(' · ');
      const bands = FZ_BANDS.map(([l, hz]) => `<button class="${flipperHz() === hz ? 'on' : ''}" data-fz="band" data-hz="${hz}">${l}</button>`).join('');
      const caps = fz.captures.slice(0, 8).map((c, n) => {
        const ago = Math.max(0, Math.round((Date.now() - c.at) / 1000));
        return `<div class="ctlrow"><span class="rl">${(c.hz / 1e6).toFixed(2)} MHz · ${c.pulses.length} pulses · ${ago < 60 ? ago + 's' : Math.round(ago / 60) + 'm'} ago</span>
          <button class="chip primary" data-fz="analyze" data-i="${n}">ANALYZE</button><button class="chip" data-fz="save" data-i="${n}">SAVE .sub</button></div>`;
      }).join('');
      // No LISTEN or STOP: a connected Flipper is always receiving, on the band picked here, into ProtoPirate.
      const status = this.note || (fz.listening ? `Receiving on ${(fz.rxHz / 1e6).toFixed(2)} MHz, ${fz.heard} burst${fz.heard === 1 ? '' : 's'} heard since it connected` : fz.status);
      body = `<div class="sset"><div class="sset-h">FLIPPER ZERO <button class="chip fw-back" data-fz="disc">DISCONNECT</button></div>
          ${line ? `<div class="sset-note">${esc(line)}</div>` : ''}</div>
        <div class="sset"><div class="sset-h">RECEIVING &middot; INTO PROTOPIRATE</div>
          <div class="ctlrow"><span class="rl">BAND</span><div class="seg">${bands}</div></div>
          <div class="ctlrow"><span class="rl">MHz</span><input id="fz-mhz" class="txin" inputmode="decimal" value="${esc(this.mhz)}" style="width:8em">
            <button class="chip primary" data-fz="tune">TUNE</button>
            ${fz.listening ? '' : '<button class="chip" data-fz="retry">TRY AGAIN</button>'}
            <button class="chip" data-fz="pp">OPEN PROTOPIRATE &rarr;</button></div>
          ${status ? `<div class="sset-note">${esc(status)}</div>` : ''}
          ${caps ? `<div class="sset-h" style="margin-top:10px">CAPTURES</div>${caps}` : fz.listening ? '<div class="sset-note">Press a remote near the Flipper.</div>' : ''}</div>
        <div class="sset"><div class="sset-h">WHAT IT CAN DO</div>
          ${ABILITIES.map(([ok, t]) => `<div class="sset-note"><b style="color:var(${ok ? '--ok' : '--danger'})">${ok ? '&#10003;' : '&#10007;'}</b> ${esc(t)}</div>`).join('')}</div>`;
    }
    this.root.innerHTML = `<section class="controls settings-page fw">
      ${!ws ? '<div class="fw-result bad"><b>This browser has no Web Serial.</b> Use Chrome or Edge on a computer, or Chrome on Android.</div>' : ''}
      ${body}</section>`;
    this.root.scrollTop = top;
    const mhz = this.root.querySelector<HTMLInputElement>('#fz-mhz');
    if (mhz) mhz.oninput = () => { this.mhz = mhz.value.replace(/[^0-9.]/g, '').slice(0, 12); };
  }

  private async onClick(e: Event): Promise<void> {
    const b = (e.target as HTMLElement).closest<HTMLElement>('[data-fz]');
    if (!b) return;
    const act = b.dataset.fz;
    const fz = flipperLink();
    if (act === 'connect') {
      if (this.busy) return;
      this.busy = true; this.note = 'Pick the Flipper\'s serial port.'; this.draw();
      try { await connectFlipper(); this.note = ''; }
      catch (err) {
        const er = err as Error;
        this.note = er.name === 'NotFoundError' ? 'No serial port picked.' : er.message;
        this.host.log(`Flipper: ${this.note}`);
      } finally { this.busy = false; this.draw(); }
      return;
    }
    if (!fz) return;
    if (act === 'disc') { await disconnectFlipper(); this.note = ''; return; }
    if (act === 'pp') { this.host.openProtoPirate(); return; }
    if (act === 'band') {
      const hz = Number(b.dataset.hz);
      this.mhz = (hz / 1e6).toFixed(2); this.note = '';
      await tuneFlipper(hz);
      return;
    }
    if (act === 'tune') {
      const hz = Math.round(parseFloat(this.mhz) * 1e6);
      if (!inBand(hz)) { this.note = 'A CC1101 tunes 300 to 348, 387 to 464 and 779 to 928 MHz'; this.draw(); return; }
      this.note = '';
      await tuneFlipper(hz);
      return;
    }
    if (act === 'retry') { this.note = ''; await tuneFlipper(flipperHz()); return; }
    const c = fz.captures[Number(b.dataset.i)];
    if (!c) return;
    const sub = toSub(c.pulses, c.hz, false, 0);
    const n = Number(b.dataset.i);
    if (act === 'analyze') this.host.analyze(fname(c, n), sub, c.hz);
    else if (act === 'save') {
      const url = URL.createObjectURL(new Blob([sub], { type: 'text/plain' }));
      const a = document.createElement('a'); a.href = url; a.download = fname(c, n); a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    }
  }
}
