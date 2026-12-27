/**
 * The Flipper Zero app: a thin portal for a Flipper Zero on USB (Web Serial), used as a sub-GHz radio front end the way
 * the Evil Crow is. Nothing here decodes on its own: the Flipper streams its CC1101's raw pulse timings and every
 * interval goes into ProtoPirate's own decoders (flipper.ts, ProtoPirateUi.flipperFeed), so a remote the Flipper's
 * firmware cannot name still decodes. It says plainly what one CC1101 can and cannot do, listens on one frequency, and
 * hands any capture to Analyze or a .sub file. With the Mayhem TPP companion running on the Flipper (installed on
 * connect) it also takes FM (2-FSK) keys, shows the radio's RSSI live, and every decode lands on the Flipper's screen.
 * The Android FlipperScreen is its twin.
 */
import { toSub } from './dsp/analyzer/files.js';
import { hasWebSerial } from './crowlink.js';
import { connectFlipper, disconnectFlipper, flipperAuto, flipperLink, flipperHz, flipperPreset, onFlipperChange, setFlipperAuto, setFlipperPreset, tuneFlipper, FLIPPER_PRESETS, type FlipperCapture } from './flipper.js';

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
  [false, 'No IQ spectrum, its CC1101 is not an SDR'],
  [false, 'No raw IQ, it reports pulse timings'],
  [false, 'Transmit and Bluetooth are not here yet'],
];
const WITH_TPP: [boolean, string][] = [
  [true, 'AM and FM (2-FSK) keys, with Mayhem TPP on the Flipper'],
  [true, "Live RSSI, and each decode shows on the Flipper's screen"],
];
const NO_TPP: [boolean, string][] = [
  [false, 'AM (OOK) only without Mayhem TPP, it installs on connect for Momentum, Unleashed and official firmware'],
];

/** The RSSI trace: -110 dBm at the bottom, -30 at the top, newest on the right. */
function rssiSvg(v: number[]): string {
  if (v.length < 2) return '';
  const n = 90, w = 300, h = 44, x0 = n - v.length;
  const pts = v.map((d, k) => `${(((x0 + k) / (n - 1)) * w).toFixed(1)},${(h * (1 - Math.min(80, Math.max(0, d + 110)) / 80)).toFixed(1)}`).join(' ');
  return `<svg viewBox="0 0 ${w} ${h}" preserveAspectRatio="none" style="width:100%;height:44px;margin-top:8px;display:block">
    <line x1="0" y1="${h / 2}" x2="${w}" y2="${h / 2}" stroke="var(--accent)" stroke-opacity=".25"/>
    <polyline points="${pts}" fill="none" stroke="var(--accent)" stroke-width="2" vector-effect="non-scaling-stroke"/></svg>`;
}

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
        <div class="sset-note">Plug a Flipper Zero into this computer or Android phone with a data cable and connect it once. From then on it reconnects and starts listening on its own. Any firmware works, and on Momentum, Unleashed or official firmware Mayhem installs its Mayhem TPP app on the Flipper for FM keys and live RSSI. Mayhem takes the raw signal from its radio and decodes it itself, so it can read remotes the Flipper cannot. Close qFlipper first, it holds the port.</div>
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
      const pr = flipperPreset();
      // AUTO takes turns between AM and FM and stays on the one that decodes, so a key needs no choosing
      const auto = flipperAuto();
      const presets = `<button class="${auto ? 'on' : ''}" data-fz="auto">AUTO</button>` + FLIPPER_PRESETS.map(p => `<button class="${!auto && (fz.companion ? pr.wire : 'ook650') === p.wire ? 'on' : ''}" data-fz="preset" data-w="${p.wire}">${p.label}</button>`).join('');
      const tppText = fz.companion ? 'Running on the Flipper. FM keys, live RSSI, and every decode shows on its screen.' : (fz.companionNote || 'Checking the Flipper');
      const lastRssi = fz.rssi.length ? `${fz.rssi[fz.rssi.length - 1]} dBm` : 'TPP';
      body = `<div class="sset"><div class="sset-h">FLIPPER ZERO <button class="chip fw-back" data-fz="disc">DISCONNECT</button></div>
          ${line ? `<div class="sset-note">${esc(line)}</div>` : ''}</div>
        <div class="sset"><div style="display:flex;gap:12px;align-items:center">
            <img src="assets/flipper/tpp_skull.png" alt="The Pirates Plunder" style="width:64px;height:auto;flex:none">
            <div style="flex:1;min-width:0"><div class="sset-h" style="margin:0">MAYHEM TPP${fz.companion ? ` <span class="chip" style="pointer-events:none">${esc(lastRssi)}</span>` : ''}</div>
              <div class="sset-note" style="margin-top:2px">${esc(tppText)}</div></div></div>
          ${fz.screen ? '<canvas id="fz-mirror" width="128" height="64" style="display:block;width:100%;margin-top:10px;image-rendering:pixelated;border-radius:10px;border:6px solid #1a1a1a;box-sizing:border-box"></canvas>' : ''}
          ${fz.companion ? rssiSvg(fz.rssi) : ''}</div>
        <div class="sset"><div class="sset-h">RECEIVING &middot; INTO PROTOPIRATE</div>
          <div class="ctlrow"><span class="rl">BAND</span><div class="seg">${bands}</div></div>
          <div class="ctlrow"><span class="rl">MOD</span><div class="seg">${presets}</div></div>
          ${auto && fz.companion ? `<div class="sset-note">AUTO is on ${esc(fz.preset.label)} now</div>` : ''}
          <div class="ctlrow"><span class="rl">MHz</span><input id="fz-mhz" class="txin" inputmode="decimal" value="${esc(this.mhz)}" style="width:8em">
            <button class="chip primary" data-fz="tune">TUNE</button>
            ${fz.listening ? '' : '<button class="chip" data-fz="retry">TRY AGAIN</button>'}
            <button class="chip" data-fz="pp">OPEN PROTOPIRATE &rarr;</button></div>
          ${status ? `<div class="sset-note">${esc(status)}</div>` : ''}
          ${caps ? `<div class="sset-h" style="margin-top:10px">CAPTURES</div>${caps}` : fz.listening ? '<div class="sset-note">Press a remote near the Flipper.</div>' : ''}</div>
        <div class="sset"><div class="sset-h">WHAT IT CAN DO</div>
          ${[...ABILITIES.slice(0, 4), ...(fz.companion ? WITH_TPP : NO_TPP), ...ABILITIES.slice(4)].map(([ok, t]) => `<div class="sset-note"><b style="color:var(${ok ? '--ok' : '--danger'})">${ok ? '&#10003;' : '&#10007;'}</b> ${esc(t)}</div>`).join('')}</div>`;
    }
    this.root.innerHTML = `<section class="controls settings-page fw">
      ${!ws ? '<div class="fw-result bad"><b>This browser has no Web Serial.</b> Use Chrome or Edge on a computer, or Chrome on Android.</div>' : ''}
      ${body}</section>`;
    this.root.scrollTop = top;
    // the Flipper's own screen, pixel for pixel on its orange LCD
    const mc = this.root.querySelector<HTMLCanvasElement>('#fz-mirror');
    const fb = flipperLink()?.screen;
    if (mc && fb) {
      const g = mc.getContext('2d');
      if (g) {
        const img = g.createImageData(128, 64);
        for (let y = 0; y < 64; y++) for (let x = 0; x < 128; x++) {
          const on = (fb[x + 128 * (y >> 3)] >> (y & 7)) & 1;
          const i = (y * 128 + x) * 4;
          img.data[i] = on ? 0x1a : 0xff; img.data[i + 1] = on ? 0x0e : 0x8c; img.data[i + 2] = on ? 0x00 : 0x1a; img.data[i + 3] = 255;
        }
        g.putImageData(img, 0, 0);
      }
    }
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
    if (act === 'auto') { this.note = ''; await setFlipperAuto(true); return; }
    if (act === 'preset') {
      const p = FLIPPER_PRESETS.find(x => x.wire === b.dataset.w);
      if (!p) return;
      if (p.wire !== 'ook650' && !fz.companion) { this.note = 'AM 270 and FM need Mayhem TPP on the Flipper'; this.draw(); return; }
      this.note = '';
      await setFlipperPreset(p);
      return;
    }
    if (act === 'retry') { this.note = ''; await tuneFlipper(flipperHz()); return; }
    const c = fz.captures[Number(b.dataset.i)];
    if (!c) return;
    const sub = toSub(c.pulses, c.hz, c.fsk, c.shiftHz);
    const n = Number(b.dataset.i);
    if (act === 'analyze') this.host.analyze(fname(c, n), sub, c.hz);
    else if (act === 'save') {
      const url = URL.createObjectURL(new Blob([sub], { type: 'text/plain' }));
      const a = document.createElement('a'); a.href = url; a.download = fname(c, n); a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    }
  }
}
