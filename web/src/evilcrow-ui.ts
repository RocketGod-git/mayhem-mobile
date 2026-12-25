/**
 * The Evil Crow RF app: the functional sub-apps you run on an Evil Crow RF V2 (ESP32 + two CC1101) once it is
 * flashed with CrowLink. Flashing, backup and restore live in the Firmware tool (they are firmware things); this app
 * is what you DO with a flashed board. It needs the board connected over Web Serial (USB CH340); with none it says
 * to connect one, and points at the Firmware tool to flash one. Sub-apps, both radios independent:
 *   - Signal Generator: per-radio waveform + frequency (14 waveforms), both at once.
 *   - Capture: per-radio OOK receive; each burst replays on the board or saves as a Flipper .sub for ProtoPirate.
 *   - Scan: an RSSI sweep waterfall.
 */
import { escapeHtml as esc } from './util/html.js';
import { CrowLink, hasWebSerial } from './crowlink.js';

/** Sub-GHz bands the scan waterfall can sweep (CC1101 coverage). */
const CROW_BANDS: { id: string; label: string; start: number; step: number; n: number }[] = [
  { id: '433', label: '433 MHz', start: 433_000_000, step: 30_000, n: 64 },
  { id: '315', label: '315 MHz', start: 314_900_000, step: 20_000, n: 64 },
  { id: '868', label: '868 MHz', start: 868_000_000, step: 50_000, n: 64 },
  { id: '915', label: '915 MHz', start: 902_000_000, step: 200_000, n: 128 },
];

/** Signal-generator waveforms (the CrowLink JAM modes; "jammer" is just flair). Each radio can run one. */
const SIG_MODES = ['ook650', '2fsk238', '2fsk476', 'msk', 'gfsk', 'bruteforce', 'sine', 'square', 'sawtooth', 'whitenoise', 'triangle', 'chirp', 'gaussian', 'burst'];

/** RSSI (0 weak .. 1 strong) to a waterfall color: navy, teal, green, yellow, red. */
function heat(t: number): [number, number, number] {
  const stops: [number, [number, number, number]][] = [
    [0, [10, 12, 40]], [0.35, [20, 120, 170]], [0.6, [40, 200, 120]], [0.8, [240, 220, 60]], [1, [240, 60, 40]],
  ];
  for (let i = 1; i < stops.length; i++) {
    if (t <= stops[i][0]) {
      const [a, ca] = stops[i - 1], [b, cb] = stops[i], f = (t - a) / (b - a);
      return [Math.round(ca[0] + (cb[0] - ca[0]) * f), Math.round(ca[1] + (cb[1] - ca[1]) * f), Math.round(ca[2] + (cb[2] - ca[2]) * f)];
    }
  }
  return [240, 60, 40];
}

function saveFile(bytes: Uint8Array, name: string, type = 'application/octet-stream'): void {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([bytes as BlobPart], { type }));
  a.download = name; a.style.display = 'none';
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 20_000);
}

export interface EvilCrowHost {
  log(m: string): void;
}

export class EvilCrowUi {
  private crow: CrowLink | null = null;
  private crowInfo = '';
  private crowBand = '433';
  private wf: number[][] = [];                 // recent RSSI rows (oldest first)
  // Per-radio signal generator (the two CC1101s run independently).
  private sig = [{ on: false, mode: 'ook650', mhz: '433.92' }, { on: false, mode: 'ook650', mhz: '433.92' }];
  // Per-radio capture (RX), and the OOK bursts it has caught (newest first).
  private cap = [{ on: false, mhz: '433.92' }, { on: false, mhz: '433.92' }];
  private captures: { r: number; mhz: string; edges: number[]; at: number }[] = [];
  private running = false;
  private logLines: string[] = [];
  private bound = false;

  constructor(private root: HTMLElement, private host: EvilCrowHost) {}

  /** While a connect or action is going nothing else may start, and the app may not be closed. */
  get busy(): boolean { return this.running; }

  async open(): Promise<void> {
    if (!this.bound) {
      this.bound = true;
      this.root.addEventListener('click', e => void this.onClick(e));
    }
    this.draw();
  }

  async close(): Promise<void> {
    if (this.running) return;
    const c = this.crow; this.crow = null; this.wf = []; this.crowInfo = '';
    if (c) {
      try {
        for (let r = 0; r < 2; r++) {
          if (this.sig[r].on) await c.send(`JAMSTOP ${r}`);
          if (this.cap[r].on) await c.send(`RXSTOP ${r}`);
        }
        await c.send('SCANSTOP 0');
      } catch { /* going away */ }
      await c.close();
    }
    for (let r = 0; r < 2; r++) { this.sig[r].on = false; this.cap[r].on = false; }
  }

  private log(m: string): void {
    this.logLines.push(m);
    if (this.logLines.length > 300) this.logLines.shift();
    this.host.log(m);
    const lg = this.root.querySelector<HTMLElement>('#ec-log');
    if (lg) { lg.textContent = this.logLines.join('\n'); lg.scrollTop = lg.scrollHeight; }
  }

  // ---- drawing ------------------------------------------------------------------------------------------------------
  private draw(): void {
    const top = this.root.scrollTop;
    this.root.innerHTML = `<section class="controls settings-page fw">
      ${!hasWebSerial() ? '<div class="fw-result bad"><b>This browser has no Web Serial.</b> Use Chrome or Edge on a computer, or Chrome on Android.</div>' : ''}
      ${this.crow ? this.connectedHtml() : this.idleHtml()}
      <div class="sset"><div class="sset-h">LOG</div><pre class="fw-log" id="ec-log">${esc(this.logLines.join('\n'))}</pre></div>
    </section>`;
    this.root.scrollTop = top;
    const lg = this.root.querySelector<HTMLElement>('#ec-log'); if (lg) lg.scrollTop = lg.scrollHeight;
    if (this.crow) this.renderWaterfall();
  }

  /** No board connected: say you need an Evil Crow, and offer to connect one. */
  private idleHtml(): string {
    const off = this.running ? 'disabled' : '', ws = hasWebSerial();
    const msg = this.running ? (this.crowInfo || 'Connecting...') : 'The signal generator, capture and scan run on an Evil Crow RF V2 (two CC1101 radios) flashed with CrowLink. Connect the board over USB to begin.';
    return `<div class="sset"><div class="sset-h">EVIL CROW RF</div>
      <div class="sset-note">${esc(msg)}</div>
      <div class="fw-acts"><button class="fw-act primary" data-ec="connect" ${ws ? off : 'disabled'}><b>CONNECT EVIL CROW</b><small>pick its serial port (CH340)</small></button></div>
      <div class="sset-note">No Evil Crow yet, or need to (re)flash it? Flash CrowLink in the Firmware tool first.</div></div>`;
  }

  /** Connected: the functional sub-apps (scan waterfall, capture, signal generator). */
  private connectedHtml(): string {
    const off = this.running ? 'disabled' : '';
    const band = CROW_BANDS.find(b => b.id === this.crowBand)!;
    const bands = CROW_BANDS.map(b => `<button class="${this.crowBand === b.id ? 'on' : ''}" data-ec="band" data-band="${b.id}" ${off}>${b.label}</button>`).join('');
    return `<div class="sset"><div class="sset-h">EVIL CROW RF <button class="chip fw-back" data-ec="disc" ${off}>DISCONNECT</button></div>
        <div class="sset-note">${esc(this.crowInfo || 'Connected.')}</div></div>
      <div class="sset"><div class="sset-h">SCAN &middot; WATERFALL</div>
        <div class="ctlrow"><span class="rl">BAND</span><div class="seg">${bands}</div></div>
        <canvas id="crow-wf" width="${band.n}" height="160" style="width:100%;height:230px;image-rendering:pixelated;border-radius:8px;display:block;background:#0a0c28"></canvas></div>
      <div class="sset"><div class="sset-h">CAPTURE &middot; RX &rarr; PROTOPIRATE</div>
        <div class="sset-note">Receive OOK signals on either radio; both can capture at once. Each burst replays on the Evil Crow or saves as a Flipper .sub to open in ProtoPirate.</div>
        ${this.capRow(0, off)}${this.capRow(1, off)}${this.capturesHtml(off)}</div>
      <div class="sset"><div class="sset-h">SIGNAL GENERATOR &middot; TWO RADIOS</div>
        <div class="sset-note">Each radio drives its own waveform and frequency, so both can run at once. Always max TX power. Waveforms: carrier, FSK, noise and shapes (the "jammer" modes, for flair). 300-928 MHz.</div>
        ${this.sigRow(0, off)}${this.sigRow(1, off)}</div>`;
  }

  // ---- connect + scan waterfall -------------------------------------------------------------------------------------
  private async connect(): Promise<void> {
    if (this.running || this.crow) return;
    this.running = true; this.crowInfo = 'Pick the Evil Crow CH340 port...'; this.draw();
    const crow = new CrowLink({ log: m => this.log(m) });
    try {
      await crow.connect();
      const info = await crow.ping();
      if (!info) { this.log('No reply from the Evil Crow. Unplug and replug it, then connect again. Make sure CrowLink is flashed (Firmware tool).'); await crow.close(); this.running = false; this.draw(); return; }
      this.crow = crow;
      crow.onScan = rssi => { this.wf.push(rssi); if (this.wf.length > 400) this.wf.shift(); this.renderWaterfall(); };
      crow.onBurst = (r, edges, _fsk) => {
        if (!this.cap[r]?.on) return;
        this.captures.unshift({ r, mhz: this.cap[r].mhz, edges, at: Date.now() });
        if (this.captures.length > 20) this.captures.pop();
        this.draw();
      };
      this.crowInfo = `CrowLink ${info.fw} · radio A ${info.radioA ? 'OK' : 'off'}, radio B ${info.radioB ? 'OK' : 'off'}`;
      this.startScan();
    } catch (e) {
      const err = e as Error;
      this.log(err.name === 'NotFoundError' ? 'No serial port picked.' : `Connect failed: ${err.message}`);
      await crow.close();
      this.crow = null;
    } finally {
      this.running = false; this.draw();
    }
  }

  private startScan(): void {
    const b = CROW_BANDS.find(x => x.id === this.crowBand)!;
    this.wf = [];
    void this.crow?.send(`SCAN 0 start=${b.start} step=${b.step} n=${b.n}`);
  }

  private bandPick(id: string): void {
    if (!this.crow || id === this.crowBand) return;
    this.crowBand = id;
    this.startScan();
    this.draw();
  }

  private async disconnect(): Promise<void> {
    const c = this.crow; this.crow = null; this.wf = []; this.crowInfo = '';
    try {
      for (let r = 0; r < 2; r++) {
        if (this.sig[r].on) { await c?.send(`JAMSTOP ${r}`); this.sig[r].on = false; }
        if (this.cap[r].on) { await c?.send(`RXSTOP ${r}`); this.cap[r].on = false; }
      }
      await c?.send('SCANSTOP 0');
    } catch { /* going away */ }
    await c?.close();
    this.draw();
  }

  /** Draw the recent RSSI rows as a scrolling waterfall (newest at the bottom). */
  private renderWaterfall(): void {
    const c = this.root.querySelector<HTMLCanvasElement>('#crow-wf'); if (!c) return;
    const w = c.width, h = c.height, ctx = c.getContext('2d'); if (!ctx) return;
    const img = ctx.createImageData(w, h);
    const start = Math.max(0, this.wf.length - h);
    for (let y = 0; y < h; y++) {
      const row = this.wf[start + y];
      for (let x = 0; x < w; x++) {
        const dbm = row ? (row[x] ?? -120) : -120;
        const [r, g, b] = heat(Math.max(0, Math.min(1, (dbm + 110) / 85)));
        const o = (y * w + x) * 4;
        img.data[o] = r; img.data[o + 1] = g; img.data[o + 2] = b; img.data[o + 3] = 255;
      }
    }
    ctx.putImageData(img, 0, 0);
  }

  // ---- signal generator ---------------------------------------------------------------------------------------------
  private sigRow(r: number, off: string): string {
    const s = this.sig[r];
    const opts = SIG_MODES.map(m => `<option value="${m}" ${s.mode === m ? 'selected' : ''}>${m}</option>`).join('');
    const lock = s.on ? 'disabled' : off;
    return `<div class="ctlrow"><span class="rl">RADIO ${r === 0 ? 'A' : 'B'}</span>
      <select id="sig-mode-${r}" ${lock}>${opts}</select>
      <input id="sig-freq-${r}" type="number" step="0.01" min="300" max="928" value="${esc(s.mhz)}" ${lock} style="width:6.5em">
      <span class="rl">MHz</span>
      ${s.on
        ? `<button class="chip" data-ec="sig-stop" data-r="${r}" ${off}>STOP</button><span class="sset-note" style="display:inline">on ${esc(s.mode)} @ ${esc(s.mhz)}</span>`
        : `<button class="chip primary" data-ec="sig-start" data-r="${r}" ${off}>START</button>`}
    </div>`;
  }

  private async sigStart(r: number): Promise<void> {
    if (!this.crow || this.sig[r].on) return;
    const mode = this.root.querySelector<HTMLSelectElement>(`#sig-mode-${r}`)?.value || 'ook650';
    const mhz = parseFloat(this.root.querySelector<HTMLInputElement>(`#sig-freq-${r}`)?.value || '433.92');
    if (!isFinite(mhz) || mhz < 300 || mhz > 928) { this.log('Signal generator: frequency must be 300-928 MHz'); return; }
    const hz = Math.round(mhz * 1e6);
    this.log(`Signal generator: radio ${r} ${mode} at ${mhz} MHz`);
    try { await this.crow.send(`JAM ${r} mode=${mode} f=${hz}`); this.sig[r] = { on: true, mode, mhz: String(mhz) }; }
    catch (e) { this.log(`Signal generator failed: ${(e as Error).message}`); }
    this.draw();
  }

  private async sigStop(r: number): Promise<void> {
    if (!this.crow) return;
    try { await this.crow.send(`JAMSTOP ${r}`); } catch { /* ignore */ }
    this.log(`Signal generator: radio ${r} stopped`);
    this.sig[r].on = false;
    this.draw();
  }

  // ---- capture / replay ---------------------------------------------------------------------------------------------
  private capRow(r: number, off: string): string {
    const c = this.cap[r];
    return `<div class="ctlrow"><span class="rl">RADIO ${r === 0 ? 'A' : 'B'}</span>
      <input id="cap-freq-${r}" type="number" step="0.01" min="300" max="928" value="${esc(c.mhz)}" ${c.on ? 'disabled' : off} style="width:6.5em">
      <span class="rl">MHz</span>
      ${c.on
        ? `<button class="chip" data-ec="cap-stop" data-r="${r}" ${off}>STOP</button><span class="sset-note" style="display:inline">capturing ${esc(c.mhz)}</span>`
        : `<button class="chip primary" data-ec="cap-start" data-r="${r}" ${off}>CAPTURE</button>`}
    </div>`;
  }

  private capturesHtml(off: string): string {
    if (this.captures.length === 0) return '<div class="sset-note">No bursts captured yet. Press CAPTURE and trigger a remote nearby.</div>';
    const rows = this.captures.map((c, i) => `<div class="fw-bk"><div><b>Radio ${c.r === 0 ? 'A' : 'B'} &middot; ${esc(c.mhz)} MHz &middot; ${c.edges.length} edges</b><small>${new Date(c.at).toLocaleTimeString('en-US')}</small></div>`
      + `<button class="chip primary" data-ec="cap-replay" data-i="${i}" ${off}>REPLAY</button><button class="chip" data-ec="cap-save" data-i="${i}">SAVE .sub</button></div>`).join('');
    return `${rows}<div class="fw-row"><button class="chip" data-ec="cap-clear" ${off}>CLEAR ALL</button></div>`;
  }

  private async capStart(r: number): Promise<void> {
    if (!this.crow || this.cap[r].on) return;
    const mhz = parseFloat(this.root.querySelector<HTMLInputElement>(`#cap-freq-${r}`)?.value || '433.92');
    if (!isFinite(mhz) || mhz < 300 || mhz > 928) { this.log('Capture: frequency must be 300-928 MHz'); return; }
    const hz = Math.round(mhz * 1e6);
    try {
      await this.crow.send(`CFG ${r} f=${hz} mod=ASK drate=5000 rxbw=203 pa=max`);
      await this.crow.send(`RX ${r}`);
      this.cap[r] = { on: true, mhz: String(mhz) };
      this.log(`Capture: radio ${r} listening at ${mhz} MHz`);
    } catch (e) { this.log(`Capture failed: ${(e as Error).message}`); }
    this.draw();
  }

  private async capStop(r: number): Promise<void> {
    if (!this.crow) return;
    try { await this.crow.send(`RXSTOP ${r}`); } catch { /* ignore */ }
    this.cap[r].on = false;
    this.draw();
  }

  /** Replay a captured burst over the air on its radio, at its frequency (TXRAW, max power). */
  private async capReplay(i: number): Promise<void> {
    const c = this.captures[i]; if (!this.crow || !c) return;
    const hz = Math.round(parseFloat(c.mhz) * 1e6);
    this.log(`Replay: radio ${c.r} ${c.edges.length} edges at ${c.mhz} MHz`);
    try {
      await this.crow.send(`CFG ${c.r} f=${hz} mod=ASK pa=max`);
      await this.crow.send(`TXRAW ${c.r} reps=1 ${c.edges.join(' ')}`);
    } catch (e) { this.log(`Replay failed: ${(e as Error).message}`); }
  }

  /** Save a captured burst as a Flipper RAW .sub (opens in ProtoPirate and on a Flipper Zero). */
  private capSave(i: number): void {
    const c = this.captures[i]; if (!c) return;
    const hz = Math.round(parseFloat(c.mhz) * 1e6);
    const sub = `Filetype: Flipper SubGhz RAW File\nVersion: 1\nFrequency: ${hz}\nPreset: FuriHalSubGhzPresetOok650Async\nProtocol: RAW\nRAW_Data: ${c.edges.join(' ')}\n`;
    saveFile(new TextEncoder().encode(sub), `evilcrow-${c.mhz.replace('.', '_')}MHz-${c.at}.sub`, 'text/plain');
  }

  private capClear(): void { this.captures = []; this.draw(); }

  // ---- events -------------------------------------------------------------------------------------------------------
  private async onClick(e: Event): Promise<void> {
    const t = (e.target as HTMLElement).closest<HTMLElement>('[data-ec]'); if (!t || (t as HTMLButtonElement).disabled) return;
    if (this.running) return;
    switch (t.dataset.ec) {
      case 'connect': await this.connect(); break;
      case 'disc': await this.disconnect(); break;
      case 'band': this.bandPick(t.dataset.band!); break;
      case 'sig-start': await this.sigStart(Number(t.dataset.r)); break;
      case 'sig-stop': await this.sigStop(Number(t.dataset.r)); break;
      case 'cap-start': await this.capStart(Number(t.dataset.r)); break;
      case 'cap-stop': await this.capStop(Number(t.dataset.r)); break;
      case 'cap-replay': await this.capReplay(Number(t.dataset.i)); break;
      case 'cap-save': this.capSave(Number(t.dataset.i)); break;
      case 'cap-clear': this.capClear(); break;
    }
  }
}
