/**
 * The Firmware tool's screen: update Mayhem (stable or nightly), install NetRF, flash a file, back up, restore, and
 * DFU recovery for a HackRF that will not start. The progress view follows hackrf.app's firmware manager; the work
 * itself is in firmware.ts and firmware-flow.ts.
 */
import { escapeHtml as esc } from './util/html.js';
import {
  DFU_PID, DFU_VID, HACKRF_PID, HACKRF_VID, KIND_BOARD, MAYHEM_SERIAL_PID, NETRF_CHUNK, RELEASES_URL, WONT_BOOT_URL, ZADIG_URL,
  HackRfFlasher, checkImage, checkRestore, dfuDownload, fetchPackage, fetchVersions, identify, isTar, lpcHeaderOk, makeZip,
  netrfOffered, parseDfu, patchHrf1, unpackPpfw, versionLink, versionType, wordSum,
  type BoardKind, type Channel, type Identity, type LatestVersions, type Package,
} from './firmware.js';
import { runBackup, runFlash, type FlowHooks, type FlowResult, type StageId, type StageState, type WriteSummary } from './firmware-flow.js';
import { deleteBackup, listBackups, storeBackup, type StoredBackup } from './firmware-store.js';
import { CROW_TARGETS, EVIL_CROW, backupEsp, flashEsp, flashEspBytes, hasWebSerial, type EspTarget } from './esp-flash.js';
import { CrowLink, crowSelfTest } from './crowlink.js';

/** Sub-GHz bands the Evil Crow waterfall can sweep (CC1101 coverage). */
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

export interface FirmwareHost {
  /** Stop the app's own radio and wait until it has let go of the USB device. */
  releaseRadio(): Promise<void>;
  /** Send Mayhem's shell command `hackrf` to a PortaPack in serial mode. */
  switchPortaPack(d: USBDevice): Promise<boolean>;
  log(m: string): void;
}

const STAGES: [StageId, string][] = [['backup', 'BACKUP'], ['check', 'CHECK'], ['write', 'ERASE AND WRITE'], ['verify', 'VERIFY']];
const isWindows = () => /Windows/i.test(navigator.userAgent);
const wait = (ms: number) => new Promise<void>(r => setTimeout(r, ms));
const stamp = () => { const d = new Date(), p = (n: number) => String(n).padStart(2, '0'); return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}`; };
const fmtTime = (s: number) => `${Math.floor(s / 60)}m ${Math.floor(s % 60)}s`;
const kb = (n: number) => `${(n / 1024).toFixed(0)} KB`;
function saveFile(bytes: Uint8Array, name: string, type = 'application/octet-stream'): void {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([bytes as BlobPart], { type }));
  a.download = name; a.style.display = 'none';
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 20_000);
}
async function asset(name: string): Promise<Uint8Array> {
  const r = await fetch(`assets/firmware/${name}`, { cache: 'no-cache' });
  if (!r.ok) throw new Error(`Could not load ${name} (${r.status}).`);
  return new Uint8Array(await r.arrayBuffer());
}
const typeWord = (v: string) => { const t = versionType(v); return t === 'unknown' ? '' : t; };
const verLink = (v: string) => { const u = versionLink(v); return u ? `<a href="${u}" target="_blank" rel="noopener">${esc(v)}</a>` : esc(v || 'unknown'); };

type View = 'main' | 'restore' | 'dfu';

export class FirmwareUi {
  private dev: USBDevice | null = null;
  private flasher: HackRfFlasher | null = null;
  private ident: Identity | null = null;
  private status = '';
  private versions: LatestVersions | null = null;
  private versionsErr = '';
  private running = false;
  private guardOn = false;
  private view: View = 'main';
  private stages = new Map<StageId, { state: StageState; pct: number }>();
  private result: (FlowResult & { extra?: string; actions?: [string, string][] }) | null = null;
  private apps: { version: string; pkg: Package } | null = null;
  private dfuKind: BoardKind = 'pro';
  private dfuState: { pct: number; msg: string; ok: boolean | null; zadig: boolean } = { pct: 0, msg: '', ok: null, zadig: false };
  /** The board picked for recovery, while the HackRF it booted from RAM is still to be connected. */
  private recovered: BoardKind | null = null;
  private stored: StoredBackup[] = [];
  private confirmAsk: { html: string; yes: string; resolve: (ok: boolean) => void } | null = null;
  private stat = { id: '' as StageId | '', t0: 0 };
  private logLines: string[] = [];
  private bound = false;
  private esp: { pct: number; msg: string; ok: boolean | null } = { pct: 0, msg: '', ok: null };
  private crow: CrowLink | null = null;       // live connection for the waterfall
  private crowInfo = '';                       // one-line status while connected
  private crowBand = '433';
  private crowFw: EspTarget = EVIL_CROW;        // which firmware the FLASH button writes
  private wf: number[][] = [];                 // recent RSSI rows (oldest first)
  // Per-radio signal generator (the two CC1101s run independently).
  private sig = [{ on: false, mode: 'ook650', mhz: '433.92' }, { on: false, mode: 'ook650', mhz: '433.92' }];
  // Per-radio capture (RX), and the OOK bursts it has caught (newest first).
  private cap = [{ on: false, mhz: '433.92' }, { on: false, mhz: '433.92' }];
  private captures: { r: number; mhz: string; edges: number[]; at: number }[] = [];

  constructor(private root: HTMLElement, private host: FirmwareHost) {}

  /** While a run is going nothing else may start, and the tool may not be closed. */
  get busy(): boolean { return this.running; }

  async open(): Promise<void> {
    if (!this.bound) {
      this.bound = true;
      addEventListener('beforeunload', e => { if (this.guardOn) { e.preventDefault(); e.returnValue = ''; } });
      navigator.usb?.addEventListener('disconnect', e => {
        if (e.device !== this.dev) return;
        this.log('The HackRF was unplugged');
        this.dev = null; this.flasher = null; this.ident = null;
        if (!this.running) { this.status = 'Unplugged.'; this.draw(); }
      });
      this.root.addEventListener('click', e => void this.onClick(e));
      this.root.addEventListener('change', e => void this.onChange(e));
    }
    this.view = 'main';
    this.draw();
    if (!navigator.usb) return;
    if (!this.versions) void this.loadVersions();
  }

  /** Lets go of the device when the tool closes (never during a run). */
  async close(): Promise<void> {
    if (this.running) return;
    if (this.crow) { const c = this.crow; this.crow = null; this.wf = []; try { await c.send('SCANSTOP 0'); } catch { /* going away */ } await c.close(); }
    const d = this.dev;
    this.dev = null; this.flasher = null; this.ident = null; this.status = '';
    await d?.close().catch(() => undefined);
  }

  // ---- drawing ------------------------------------------------------------------------------------------------------
  private draw(): void {
    const top = this.root.scrollTop;
    this.root.innerHTML = `<section class="controls settings-page fw">${!navigator.usb ? '<div class="fw-result bad"><b>This browser has no WebUSB.</b> Use Chrome or Edge on a computer or an Android phone.</div>' : ''}
      ${this.guardOn ? '<div class="fw-banner">WRITING THE FLASH. Do not unplug the HackRF or close this page.</div>' : ''}
      ${this.view === 'dfu' ? this.dfuHtml() : this.view === 'restore' ? this.restoreHtml() : this.mainHtml()}
      ${this.runHtml()}
      <div class="sset"><div class="sset-h">LOG</div><pre class="fw-log" id="fw-log">${esc(this.logLines.join('\n'))}</pre></div>
      <div class="fw-links"><a href="${RELEASES_URL}" target="_blank" rel="noopener">Mayhem releases</a><a href="${WONT_BOOT_URL}" target="_blank" rel="noopener">Will not start? (Mayhem wiki)</a><a href="https://hackrf.app" target="_blank" rel="noopener">hackrf.app (PortaRF)</a></div>
      <input type="file" id="fw-file" accept=".bin,.tar,.ppfw" hidden><input type="file" id="fw-rfile" accept=".bin" hidden><input type="file" id="crow-rfile" accept=".bin" hidden>
    </section>${this.confirmAsk ? `<div class="fw-confirm"><div class="fw-confirm-card">${this.confirmAsk.html}<div class="fw-row"><button class="chip" data-fw="no">CANCEL</button><button class="chip primary" data-fw="yes">${esc(this.confirmAsk.yes)}</button></div></div></div>` : ''}`;
    this.root.scrollTop = top;
    const lg = this.root.querySelector<HTMLElement>('#fw-log'); if (lg) lg.scrollTop = lg.scrollHeight;
    if (this.crow) this.renderWaterfall();
  }

  private deviceHtml(): string {
    const id = this.ident, b = id?.board;
    const cls = !this.dev ? '' : b ? 'on' : 'bad';
    const title = !this.dev ? 'NO HACKRF' : b ? b.name.toUpperCase() : 'NOT SUPPORTED';
    const sub = !this.dev
      ? (this.status || 'Plug in a HackRF, or a PortaPack running Mayhem (it is switched to HackRF mode for you).')
      : b ? [id!.version ? `firmware ${esc(id!.version)}${typeWord(id!.version) ? ` (${typeWord(id!.version)})` : ''}` : 'firmware unknown', this.dev.serialNumber ? `serial ...${esc(this.dev.serialNumber.slice(-8))}` : '', id!.netrfRunning ? 'NetRF running' : 'HackRF mode'].filter(Boolean).join(' · ')
      : esc(id?.reason ?? this.status);
    const btn = this.dev ? `<button class="chip" data-fw="disconnect" ${this.running ? 'disabled' : ''}>DISCONNECT</button>` : `<button class="act" data-fw="connect" ${this.running || !navigator.usb ? 'disabled' : ''}>CONNECT</button>`;
    return `<div class="radiocard fw-dev ${cls}"><div><b>${title}</b><small>${sub}</small></div>${btn}</div>`;
  }

  private mainHtml(): string {
    const b = this.ident?.board ?? null, v = this.versions, off = this.running || !b ? 'disabled' : '';
    const ver = (c: Channel) => v ? v[c].version : '';
    const netrf = b && netrfOffered(b.kind);
    const act = (id: string, title: string, sub: string, dis = off, cls = '') => `<button class="fw-act ${cls}" data-fw="${id}" ${dis}><b>${title}</b><small>${sub}</small></button>`;
    const netrfNote = !b ? 'Only needed to use this HackRF with an iPhone. An iPhone cannot drive a USB radio, so this adds NetRF, which lets the iPhone app reach the HackRF over USB-C. Android, iPad, Mac, Windows and the web use a HackRF as it is. Connect a HackRF to see what it can take.'
      : netrf ? 'Only needed to use this HackRF with an iPhone. An iPhone cannot drive a USB radio, so this adds NetRF, which lets the iPhone app reach the HackRF over USB-C. Android, iPad, Mac, Windows and the web use a HackRF as it is. Only the HackRF mode inside Mayhem changes. Your Mayhem apps, settings and files stay as they are, and everything else still sees a normal HackRF.'
      : 'iPhone support works on the HackRF Pro today. HackRF One support is on the way.';
    return `${this.deviceHtml()}
      <div class="sset fw-netrf"><div class="sset-h">IPHONE SUPPORT (NETRF)</div><div class="sset-note">${netrfNote}</div><div class="fw-acts">
        ${act('netrf', 'ADD IPHONE SUPPORT', 'into the Mayhem already on this HackRF', netrf ? off : 'disabled', 'primary')}
        ${act('stable-netrf', `MAYHEM STABLE${v ? ' ' + esc(ver('stable')) : ''} + IPHONE SUPPORT`, b?.kind === 'one' ? 'a HackRF One has 1 MB, so stable with iPhone support may not fit, nightly does' : 'update Mayhem and add iPhone support in one write', netrf ? off || (v ? '' : 'disabled') : 'disabled')}
        ${act('nightly-netrf', `MAYHEM NIGHTLY${v ? ' ' + esc(ver('nightly')) : ''} + IPHONE SUPPORT`, 'newest Mayhem with iPhone support in one write', netrf ? off || (v ? '' : 'disabled') : 'disabled')}
      </div></div>
      <div class="sset"><div class="sset-h">MAYHEM FIRMWARE</div><div class="panel about">
        <div class="kv"><span>On the HackRF</span><span>${this.ident ? verLink(this.ident.version) : 'connect to see'}</span></div>
        <div class="kv"><span>Latest stable</span><span>${v ? verLink(v.stable.version) : esc(this.versionsErr || 'checking...')}</span></div>
        <div class="kv"><span>Latest nightly</span><span>${v ? verLink(v.nightly.version) : esc(this.versionsErr ? '' : 'checking...')}</span></div>
        ${this.versionsErr ? `<div class="fw-row"><button class="chip" data-fw="versions">TRY AGAIN</button><a class="chip" href="${RELEASES_URL}" target="_blank" rel="noopener">MAYHEM RELEASES</a></div>` : ''}
      </div><div class="sset-note">Official PortaPack Mayhem, as released. These do not add iPhone support.</div><div class="fw-acts">
        ${act('stable', `UPDATE TO STABLE${v ? ' ' + esc(ver('stable')) : ''}`, 'the latest Mayhem release', off || (v ? '' : 'disabled'))}
        ${act('nightly', `UPDATE TO NIGHTLY${v ? ' ' + esc(ver('nightly')) : ''}`, 'newest features, less tested', off || (v ? '' : 'disabled'))}
        ${act('file', 'FLASH A FILE', 'a Mayhem .bin or .ppfw.tar from the releases page')}
      </div></div>
      <div class="sset"><div class="sset-h">BACKUP</div><div class="fw-acts">
        ${act('backup', 'BACK UP', 'the whole flash, to a file and this browser')}
        ${act('restore-view', 'RESTORE', 'put a backup back', this.running || !b ? 'disabled' : '')}
      </div></div>
      <div class="sset"><div class="sset-h">RECOVERY</div><div class="fw-acts">
        ${act('dfu-view', 'DFU RECOVERY', 'for a HackRF that will not start', this.running ? 'disabled' : '', 'warn')}
      </div><div class="sset-note">Every write reads a full backup first, saves it, asks you once, then checks every byte it wrote.</div></div>
      ${this.espHtml()}`;
  }

  /** Evil Crow RF (ESP32 + two CC1101) flashing, over Web Serial with esptool-js. Independent of the HackRF path. */
  private espHtml(): string {
    const s = this.esp, off = this.running ? 'disabled' : '', ws = hasWebSerial();
    const note = !ws
      ? 'This browser has no Web Serial, which the Evil Crow needs. Use Chrome or Edge on a computer, or Chrome on Android.'
      : this.crowFw.id === 'stock'
        ? 'Put the original Evil Crow RF firmware back on the board, with its own Wi-Fi web interface. Use this to return to stock after trying CrowLink. Plug the board in, press FLASH, then pick its serial port (CH340).'
        : 'Flash our CrowLink firmware onto an Evil Crow RF V2 (ESP32 with two CC1101 radios), for sub-GHz receive, transmit and full duplex that feed ProtoPirate. Plug the board in over USB, press FLASH, then pick its serial port (CH340). Back up the current firmware first if you want a way back.';
    const bar = s.msg
      ? `<div class="fw-stage ${s.ok === false ? 'err' : s.ok ? 'done' : 'run'}" id="fw-esp"><span>FLASH</span><i><em style="width:${s.pct}%"></em></i><b>${s.ok ? 'OK' : s.ok === false ? 'X' : Math.round(s.pct) + '%'}</b></div><div class="fw-result ${s.ok === false ? 'bad' : s.ok ? 'ok' : ''}">${esc(s.msg)}</div>`
      : '';
    if (this.crow) {
      const band = CROW_BANDS.find(b => b.id === this.crowBand)!;
      const bands = CROW_BANDS.map(b => `<button class="${this.crowBand === b.id ? 'on' : ''}" data-fw="crow-band" data-band="${b.id}" ${off}>${b.label}</button>`).join('');
      return `<div class="sset"><div class="sset-h">EVIL CROW RF &middot; WATERFALL <button class="chip fw-back" data-fw="crow-disc" ${off}>DISCONNECT</button></div>
        <div class="ctlrow"><span class="rl">BAND</span><div class="seg">${bands}</div></div>
        <canvas id="crow-wf" width="${band.n}" height="160" style="width:100%;height:230px;image-rendering:pixelated;border-radius:8px;display:block;background:#0a0c28"></canvas>
        <div class="sset-note">${esc(this.crowInfo || 'Connected, sweeping...')}</div></div>
        <div class="sset"><div class="sset-h">CAPTURE &middot; RX &rarr; PROTOPIRATE</div>
        <div class="sset-note">Receive OOK signals on either radio; both can capture at once. Each burst replays on the Evil Crow or saves as a Flipper .sub to open in ProtoPirate.</div>
        ${this.capRow(0, off)}${this.capRow(1, off)}${this.capturesHtml(off)}</div>
        <div class="sset"><div class="sset-h">SIGNAL GENERATOR &middot; TWO RADIOS</div>
        <div class="sset-note">Each radio drives its own waveform and frequency, so both can run at once. Always max TX power. Waveforms: carrier, FSK, noise and shapes (the "jammer" modes, for flair). 300-928 MHz.</div>
        ${this.sigRow(0, off)}${this.sigRow(1, off)}</div>`;
    }
    const fwPick = CROW_TARGETS.map(t => `<button class="${this.crowFw.id === t.id ? 'on' : ''}" data-fw="crow-fw" data-fwid="${t.id}" ${off}>${esc(t.name.toUpperCase())}</button>`).join('');
    const flashLabel = this.crowFw.id === 'stock' ? 'FLASH STOCK FIRMWARE' : 'FLASH CROWLINK';
    return `<div class="sset"><div class="sset-h">OTHER BOARDS &middot; EVIL CROW RF</div>
      <div class="sset-note">${note}</div>
      <div class="ctlrow"><span class="rl">FIRMWARE</span><div class="seg">${fwPick}</div></div>
      <div class="fw-acts">
      <button class="fw-act primary" data-fw="crow-flash" ${ws ? off : 'disabled'}><b>${flashLabel}</b><small>${esc(this.crowFw.blurb)}</small></button>
      <button class="fw-act" data-fw="crow-test" ${ws ? off : 'disabled'}><b>TEST CROWLINK</b><small>ping, check both radios, loopback RX and TX</small></button>
      <button class="fw-act" data-fw="crow-connect" ${ws ? off : 'disabled'}><b>CONNECT &amp; WATERFALL</b><small>live sub-GHz signal strength</small></button>
      <button class="fw-act" data-fw="crow-backup" ${ws ? off : 'disabled'}><b>BACK UP CURRENT FIRMWARE</b><small>save the whole 4 MB flash to a file, so you can go back</small></button>
      <button class="fw-act" data-fw="crow-restore" ${ws ? off : 'disabled'}><b>RESTORE FROM A FILE</b><small>flash a .bin backup you saved earlier</small></button>
    </div>${bar}</div>`;
  }

  // ---- Evil Crow live connection + waterfall ------------------------------------------------------------------------
  private async crowConnect(): Promise<void> {
    if (this.running || this.crow) return;
    this.running = true; this.crowInfo = 'Pick the Evil Crow CH340 port...'; this.draw();
    const crow = new CrowLink({ log: m => this.log(m) });
    try {
      await crow.connect();
      const info = await crow.ping();
      if (!info) { this.log('No reply from the Evil Crow. Unplug and replug it, then connect again.'); await crow.close(); this.running = false; this.draw(); return; }
      this.crow = crow;
      crow.onScan = rssi => { this.wf.push(rssi); if (this.wf.length > 400) this.wf.shift(); this.renderWaterfall(); };
      crow.onBurst = (r, edges) => {
        if (!this.cap[r]?.on) return;
        this.captures.unshift({ r, mhz: this.cap[r].mhz, edges, at: Date.now() });
        if (this.captures.length > 20) this.captures.pop();
        this.draw();
      };
      this.crowInfo = `CrowLink ${info.fw} · radio A ${info.radioA ? 'OK' : 'off'}, radio B ${info.radioB ? 'OK' : 'off'}`;
      this.startCrowScan();
    } catch (e) {
      const err = e as Error;
      this.log(err.name === 'NotFoundError' ? 'No serial port picked.' : `Connect failed: ${err.message}`);
      await crow.close();
      this.crow = null;
    } finally {
      this.running = false; this.draw();
    }
  }

  private startCrowScan(): void {
    const b = CROW_BANDS.find(x => x.id === this.crowBand)!;
    this.wf = [];
    void this.crow?.send(`SCAN 0 start=${b.start} step=${b.step} n=${b.n}`);
  }

  private crowBandPick(id: string): void {
    if (!this.crow || id === this.crowBand) return;
    this.crowBand = id;
    this.startCrowScan();
    this.draw();
  }

  private async crowDisconnect(): Promise<void> {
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

  /** One signal-generator radio row: waveform picker, frequency, and start/stop. Values are read from the DOM at start. */
  private sigRow(r: number, off: string): string {
    const s = this.sig[r];
    const opts = SIG_MODES.map(m => `<option value="${m}" ${s.mode === m ? 'selected' : ''}>${m}</option>`).join('');
    const lock = s.on ? 'disabled' : off;
    return `<div class="ctlrow"><span class="rl">RADIO ${r === 0 ? 'A' : 'B'}</span>
      <select id="sig-mode-${r}" ${lock}>${opts}</select>
      <input id="sig-freq-${r}" type="number" step="0.01" min="300" max="928" value="${esc(s.mhz)}" ${lock} style="width:6.5em">
      <span class="rl">MHz</span>
      ${s.on
        ? `<button class="chip" data-fw="sig-stop" data-r="${r}" ${off}>STOP</button><span class="sset-note" style="display:inline">on ${esc(s.mode)} @ ${esc(s.mhz)}</span>`
        : `<button class="chip primary" data-fw="sig-start" data-r="${r}" ${off}>START</button>`}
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

  /** One capture (RX) radio row: frequency and start/stop. OOK bursts arrive via CrowLink onBurst. */
  private capRow(r: number, off: string): string {
    const c = this.cap[r];
    return `<div class="ctlrow"><span class="rl">RADIO ${r === 0 ? 'A' : 'B'}</span>
      <input id="cap-freq-${r}" type="number" step="0.01" min="300" max="928" value="${esc(c.mhz)}" ${c.on ? 'disabled' : off} style="width:6.5em">
      <span class="rl">MHz</span>
      ${c.on
        ? `<button class="chip" data-fw="cap-stop" data-r="${r}" ${off}>STOP</button><span class="sset-note" style="display:inline">capturing ${esc(c.mhz)}</span>`
        : `<button class="chip primary" data-fw="cap-start" data-r="${r}" ${off}>CAPTURE</button>`}
    </div>`;
  }

  /** The list of captured OOK bursts, each with replay and save-as-.sub. */
  private capturesHtml(off: string): string {
    if (this.captures.length === 0) return '<div class="sset-note">No bursts captured yet. Press CAPTURE and trigger a remote nearby.</div>';
    const rows = this.captures.map((c, i) => `<div class="fw-bk"><div><b>Radio ${c.r === 0 ? 'A' : 'B'} &middot; ${esc(c.mhz)} MHz &middot; ${c.edges.length} edges</b><small>${new Date(c.at).toLocaleTimeString('en-US')}</small></div>`
      + `<button class="chip primary" data-fw="cap-replay" data-i="${i}" ${off}>REPLAY</button><button class="chip" data-fw="cap-save" data-i="${i}">SAVE .sub</button></div>`).join('');
    return `${rows}<div class="fw-row"><button class="chip" data-fw="cap-clear" ${off}>CLEAR ALL</button></div>`;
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


  private async crowTest(): Promise<void> {
    if (this.running) return;
    this.running = true;
    this.esp = { pct: 0, ok: null, msg: 'Pick the Evil Crow’s serial port (CH340), then watch the log...' };
    this.draw();
    try {
      const result = await crowSelfTest({ log: m => this.log(m) });
      this.esp = { pct: 100, ok: true, msg: result };
    } catch (e) {
      const err = e as Error;
      this.esp = { pct: 0, ok: false, msg: err.name === 'NotFoundError' ? 'No serial port was picked. Press TEST again and choose the CH340 port.' : `Test failed: ${err.message}` };
      this.log(this.esp.msg);
    } finally {
      this.running = false;
      this.draw();
    }
  }

  /** Live progress wiring shared by flash, restore and backup, so the bar updates without a full redraw. */
  private espProgress(verb: string): (written: number, total: number) => void {
    return (written, total) => {
      this.esp.pct = total ? (100 * written) / total : 0;
      this.esp.msg = `${verb} ${kb(written)} of ${kb(total)}...`;
      const em = this.root.querySelector<HTMLElement>('#fw-esp em'); if (em) em.style.width = `${this.esp.pct}%`;
      const b = this.root.querySelector<HTMLElement>('#fw-esp b'); if (b) b.textContent = `${Math.round(this.esp.pct)}%`;
    };
  }

  private async flashCrow(): Promise<void> {
    if (this.running) return;
    const target = this.crowFw;
    this.running = true;
    this.esp = { pct: 0, msg: 'Pick the Evil Crow’s serial port (CH340) in the chooser.', ok: null };
    this.setGuard(true);
    this.draw();
    try {
      await flashEsp(target, { log: m => this.log(m), progress: this.espProgress('Writing') });
      this.esp = { pct: 100, ok: true, msg: target.id === 'stock'
        ? 'Stock firmware flashed. The Evil Crow is back on its original firmware and Wi-Fi web interface.'
        : 'CrowLink flashed. The Evil Crow is ready. Open the Evil Crow tool to use it.' };
    } catch (e) {
      const err = e as Error;
      this.esp.ok = false;
      this.esp.msg = err.name === 'NotFoundError' ? 'No serial port was picked. Press FLASH again and choose the CH340 port.' : `Flashing stopped: ${err.message}`;
      this.log(this.esp.msg);
    } finally {
      this.running = false;
      this.setGuard(false);
      this.draw();
    }
  }

  /** Read the whole flash off the board and save it as a .bin, so the current firmware can be put back later. */
  private async crowBackup(): Promise<void> {
    if (this.running) return;
    this.running = true;
    this.esp = { pct: 0, msg: 'Pick the Evil Crow’s serial port (CH340). Reading the flash takes a couple of minutes...', ok: null };
    this.draw();
    try {
      const data = await backupEsp({ log: m => this.log(m), progress: this.espProgress('Read') });
      const stamp = new Date().toISOString().replace(/[:T]/g, '-').slice(0, 19);
      saveFile(data, `evilcrow-backup-${stamp}.bin`);
      this.esp = { pct: 100, ok: true, msg: `Backup saved to your downloads (${kb(data.length)}). Keep it safe. RESTORE FROM A FILE puts it back.` };
    } catch (e) {
      const err = e as Error;
      this.esp = { pct: 0, ok: false, msg: err.name === 'NotFoundError' ? 'No serial port was picked. Press BACK UP again and choose the CH340 port.' : `Backup stopped: ${err.message}` };
      this.log(this.esp.msg);
    } finally {
      this.running = false;
      this.draw();
    }
  }

  /** Flash a .bin backup the user picked (their own or a stock image) back onto the board at 0x0. */
  private async crowRestore(file: File): Promise<void> {
    if (this.running) return;
    this.running = true;
    this.esp = { pct: 0, msg: `Restoring ${file.name}. Pick the Evil Crow’s serial port (CH340)...`, ok: null };
    this.setGuard(true);
    this.draw();
    try {
      const data = new Uint8Array(await file.arrayBuffer());
      await flashEspBytes(data, { log: m => this.log(m), progress: this.espProgress('Writing') });
      this.esp = { pct: 100, ok: true, msg: `Restored from ${file.name}. The board is back to that image.` };
    } catch (e) {
      const err = e as Error;
      this.esp.ok = false;
      this.esp.msg = err.name === 'NotFoundError' ? 'No serial port was picked. Press RESTORE again and choose the CH340 port.' : `Restore stopped: ${err.message}`;
      this.log(this.esp.msg);
    } finally {
      this.running = false;
      this.setGuard(false);
      this.draw();
    }
  }

  private restoreHtml(): string {
    const b = this.ident?.board ?? null, off = this.running || !b ? 'disabled' : '';
    const rows = this.stored.map(s => `<div class="fw-bk"><div><b>${esc(s.board)} · ${new Date(s.at).toLocaleString('en-US')}</b><small>${esc(s.version || 'unknown firmware')} · serial ...${esc(s.serial.slice(-8))} · ${kb(s.size)} · ${s.sumOk ? 'checksum adds up' : 'CHECKSUM DOES NOT ADD UP'}</small></div>`
      + `<button class="chip primary" data-fw="restore-id" data-id="${esc(s.id)}" ${off || (b && s.size !== b.flash ? 'disabled' : '')}>RESTORE</button><button class="chip" data-fw="save-id" data-id="${esc(s.id)}">SAVE</button><button class="chip" data-fw="del-id" data-id="${esc(s.id)}" ${this.running ? 'disabled' : ''}>DELETE</button></div>`).join('');
    return `${this.deviceHtml()}
      <div class="sset"><div class="sset-h">RESTORE A BACKUP <button class="chip fw-back" data-fw="main-view" ${this.running ? 'disabled' : ''}>BACK</button></div>
        ${rows || '<div class="sset-note">No backups kept in this browser yet. Every backup is also saved as a file in your downloads.</div>'}
        <div class="fw-acts">${`<button class="fw-act" data-fw="restore-file" ${off}><b>RESTORE FROM A FILE</b><small>a .bin backup of this board's whole flash</small></button>`}</div>
        <div class="sset-note">The flash as it is now is backed up first, so a restore can be undone too. This browser keeps the last 3 backups for each HackRF.</div>
      </div>`;
  }

  private dfuHtml(): string {
    const s = this.dfuState, off = this.running ? 'disabled' : '';
    const pick = (k: BoardKind) => `<button class="${this.dfuKind === k ? 'on' : ''}" data-fw="dfu-kind" data-kind="${k}" ${off}>${KIND_BOARD[k].name.toUpperCase()}</button>`;
    return `<div class="sset"><div class="sset-h">DFU RECOVERY <button class="chip fw-back" data-fw="main-view" ${off}>BACK</button></div>
      <div class="sset-note">For a HackRF that will not start or will not show up as a HackRF. The chip's own boot loader runs the HackRF firmware from memory, then this page writes Mayhem to the flash.</div>
      <div class="ctlrow"><span class="rl">BOARD</span><div class="seg">${pick('one')}${pick('pro')}</div></div>
      <div class="sset-note">Pick the board you have: the boot loader cannot tell. The wrong one will not start.</div>
      <ol class="fw-steps">
        <li>Plug the HackRF into this ${isWindows() ? 'computer' : 'device'} with a data cable.</li>
        <li>Hold the DFU button, tap RESET, then let go of DFU. The screen stays dark.</li>
        <li>Press START RECOVERY and pick the device called LPC or DFU.</li>
      </ol>
      <div class="fw-acts"><button class="fw-act warn" data-fw="dfu-run" ${off}><b>START RECOVERY</b><small>${esc(KIND_BOARD[this.dfuKind].dfu)}</small></button></div>
      ${s.msg ? `<div class="fw-stage ${s.ok === false ? 'err' : s.ok ? 'done' : 'run'}"><span>DFU</span><i><em style="width:${s.pct}%"></em></i><b>${s.ok ? 'OK' : s.ok === false ? 'X' : Math.round(s.pct) + '%'}</b></div><div class="fw-result ${s.ok === false ? 'bad' : s.ok ? 'ok' : ''}">${s.msg}</div>` : ''}
      ${s.ok ? `<div class="fw-acts"><button class="fw-act primary" data-fw="connect-after-dfu" ${off}><b>CONNECT THE HACKRF</b><small>it shows up as a HackRF now</small></button></div>` : ''}
      ${s.zadig || isWindows() ? `<div class="fw-help"><b>On Windows</b> the boot loader needs the WinUSB driver once. If the chooser lists nothing, or it will not open: run <a href="${ZADIG_URL}" target="_blank" rel="noopener">Zadig</a>, choose Options, List All Devices, pick LPC (USB ID 1FC9 000C), choose WinUSB and press Install Driver. Then put the HackRF in DFU mode again. More help on the <a href="${WONT_BOOT_URL}" target="_blank" rel="noopener">Mayhem wiki</a>.</div>` : ''}
    </div>`;
  }

  private runHtml(): string {
    if (!this.stages.size && !this.result) return '';
    const st = STAGES.map(([id, label]) => {
      const s = this.stages.get(id) ?? { state: null, pct: 0 };
      const mark = s.state === 'done' ? 'OK' : s.state === 'err' ? 'X' : s.state === 'skip' ? '-' : s.state === 'run' ? `${Math.round(s.pct)}%` : '';
      return `<div class="fw-stage ${s.state ?? ''}" id="fw-st-${id}"><span>${label}</span><i><em style="width:${s.state === 'done' ? 100 : s.pct}%"></em></i><b>${mark}</b></div>`;
    }).join('');
    const r = this.result;
    const res = r ? `<div class="fw-result ${r.ok ? 'ok' : 'bad'}"><b>${esc(r.title)}.</b> ${esc(r.detail)}${r.extra ?? ''}
      ${r.actions?.length ? `<div class="fw-row">${r.actions.map(([id, l]) => `<button class="chip primary" data-fw="${id}" ${this.running ? 'disabled' : ''}>${l}</button>`).join('')}</div>` : ''}</div>` : '';
    return `<div class="sset"><div class="sset-h">PROGRESS</div>${st}<div class="fw-stat" id="fw-stat">${this.running ? 'Working...' : ''}</div>${res}</div>`;
  }

  // ---- hooks for the runs -------------------------------------------------------------------------------------------
  private log(m: string): void {
    this.logLines.push(`${new Date().toLocaleTimeString('en-US', { hour12: false })} ${m}`);
    if (this.logLines.length > 400) this.logLines.splice(0, 100);
    this.host.log(`Firmware: ${m}`);
    const el = this.root.querySelector<HTMLElement>('#fw-log');
    if (el) { el.textContent = this.logLines.join('\n'); el.scrollTop = el.scrollHeight; }
  }
  private setStage(id: StageId, state: StageState, pct?: number): void {
    const s = this.stages.get(id) ?? { state: null, pct: 0 };
    s.state = state; if (pct != null) s.pct = pct; if (state === 'done') s.pct = 100; if (state === null) s.pct = 0;
    this.stages.set(id, s);
    const el = this.root.querySelector<HTMLElement>(`#fw-st-${id}`);
    if (!el) return;
    el.className = `fw-stage ${state ?? ''}`;
    el.querySelector<HTMLElement>('em')!.style.width = `${s.pct}%`;
    el.querySelector('b')!.textContent = state === 'done' ? 'OK' : state === 'err' ? 'X' : state === 'skip' ? '-' : state === 'run' ? `${Math.round(s.pct)}%` : '';
  }
  private progress(id: StageId, done: number, total: number): void {
    if (this.stat.id !== id) this.stat = { id, t0: performance.now() };
    const el = this.root.querySelector<HTMLElement>('#fw-stat'); if (!el) return;
    const secs = (performance.now() - this.stat.t0) / 1000, rate = secs > 0 ? done / secs : 0;
    const left = rate > 0 ? (total - done) / rate : 0;
    const name = STAGES.find(s => s[0] === id)?.[1] ?? '';
    el.textContent = `${name} · Progress ${(100 * done / total).toFixed(1)}% · ${kb(done)} of ${kb(total)} · ${(rate / 1024).toFixed(1)} KB/s · elapsed ${fmtTime(secs)} · about ${fmtTime(left)} left`;
  }
  private setGuard(on: boolean): void {
    this.guardOn = on;
    this.draw();
  }
  private confirm(html: string, yes: string): Promise<boolean> {
    return new Promise(resolve => { this.confirmAsk = { html, yes, resolve }; this.draw(); });
  }
  private hooks(): FlowHooks {
    const ident = this.ident!, dev = this.dev!;
    return {
      stage: (id, s, p) => this.setStage(id, s, p),
      progress: (id, d, t) => this.progress(id, d, t),
      log: m => this.log(m),
      guard: on => this.setGuard(on),
      saveBackup: async (img, sumOk) => {
        const serial = dev.serialNumber || 'noserial', b = ident.board!;
        const name = `${b.kind === 'pro' ? 'hackrf-pro' : 'hackrf-one'}-backup-${serial.slice(-8)}-${stamp()}.bin`;
        saveFile(img, name);
        const kept = await storeBackup({ serial, boardId: b.id, board: b.name, version: ident.version, at: Date.now(), size: img.length, sumOk, data: img });
        return `Saved as ${name} in your downloads${kept ? ', and kept in this browser' : ' (this browser could not keep a copy, so keep the file)'}.`;
      },
      confirmBadBackup: sum => this.confirm(`<h3>THE FLASH IS ALREADY DAMAGED</h3><p>The backup just read does not add up (checksum 0x${sum.toString(16)}). ${this.recovered ? 'That is expected on a HackRF that would not start.' : 'Restoring it later would put that damage back.'}</p><p>It is still saved. Go on only if you mean to replace what is on the flash.</p>`, 'GO ON'),
      confirmWrite: (s: WriteSummary) => this.confirm(`<h3>WRITE THE FLASH?</h3>
        <div class="kv"><span>Board</span><span>${esc(s.board)}</span></div>
        <div class="kv"><span>Now</span><span>${esc(s.current)}</span></div>
        <div class="kv"><span>Will be</span><span>${esc(s.target)}</span></div>
        <div class="kv"><span>Backup</span><span>${esc(s.backupNote)}</span></div>
        ${s.warning ? `<p class="fw-warn">${esc(s.warning)}</p>` : ''}
        <p>The flash is erased and written, then every byte is checked. Takes a few minutes. Do not unplug it until it is done.</p>`, 'WRITE'),
    };
  }

  // ---- runs ---------------------------------------------------------------------------------------------------------
  private async run(fn: () => Promise<FlowResult | null>): Promise<void> {
    if (this.running) return;
    this.running = true; this.result = null; this.stages.clear(); this.stat = { id: '', t0: 0 };
    STAGES.forEach(([id]) => this.stages.set(id, { state: null, pct: 0 }));
    this.draw();
    let r: FlowResult | null = null;
    try { r = await fn(); }
    catch (e) { r = { ok: false, written: 'nothing', title: 'Stopped', detail: `${(e as Error).message} Nothing was written.`, next: 'retry' }; }
    this.running = false; this.guardOn = false;
    if (r) this.result = this.decorate(r);
    this.log(r ? `${r.title}: ${r.detail}` : 'Done');
    this.draw();
  }
  private lastBackup: Uint8Array | null = null;
  private decorate(r: FlowResult): FlowResult & { extra?: string; actions?: [string, string][] } {
    if (r.backup) this.lastBackup = r.backup;
    const actions: [string, string][] = [];
    let extra = '';
    if (!r.ok && r.next === 'restore') {
      if (r.backup) actions.push(['restore-last', 'RESTORE THE BACKUP']);
      actions.push(['dfu-view', 'DFU RECOVERY']);
    }
    if (r.ok && r.written === 'complete') { actions.push(['restart', 'RESTART THE HACKRF']); extra += ' Press RESTART THE HACKRF to start the new firmware (or press RESET on it).'; }
    return { ...r, extra: esc(extra) + (r.ok && r.written === 'complete' && this.apps ? this.appsHtml() : ''), actions };
  }
  private appsHtml(): string {
    // TODO(sd-apps): copy APPS/ to the SD card over Mayhem's serial shell (fopen / fwb, as hackrf.app does) once the
    // app has a request-and-reply serial path to the PortaPack; until then the user copies them by hand.
    return `<div class="fw-help"><b>SD card apps.</b> Mayhem's external apps (the APPS folder on the SD card) should match the firmware. Save them, unzip, and copy the APPS folder onto the SD card, replacing the old one.<div class="fw-row"><button class="chip primary" data-fw="save-apps">SAVE SD CARD APPS (${this.apps!.pkg.apps.length} FILES)</button></div></div>`;
  }

  private need(): { f: HackRfFlasher; dev: { board: NonNullable<Identity['board']>; version: string } } | null {
    if (!this.flasher || !this.ident?.board) return null;
    return { f: this.flasher, dev: { board: this.ident.board, version: this.ident.version } };
  }

  private async update(channel: Channel, withNetrf: boolean): Promise<void> {
    const n = this.need(); if (!n || !this.versions) return;
    const version = this.versions[channel].version;
    await this.run(async () => {
      this.log(`Downloading Mayhem ${version} (${channel}) for the ${n.dev.board.name}`);
      const pkg = await fetchPackage(channel, n.dev.board);
      this.log(`Downloaded ${pkg.firmwareName}, ${pkg.apps.length} SD card apps`);
      let img = pkg.firmware;
      const c = checkImage(img, n.dev.board);
      if (!c.ok) return { ok: false, written: 'nothing', title: 'Not written', detail: `The download from hackrf.app did not pass the checks: ${c.reason} Nothing was written.`, next: 'retry' };
      if (withNetrf) {
        try { img = patchHrf1(img, await asset(NETRF_CHUNK[n.dev.board.kind])).out; }
        catch (e) { return { ok: false, written: 'nothing', title: 'Not written', detail: `${(e as Error).message} Nothing was written.`, next: 'none' }; }
        this.log('iPhone support (NetRF) patched into the download');
      }
      this.apps = { version, pkg };
      const label = `Mayhem ${version} (${channel})${withNetrf ? ' with iPhone support' : ''}`;
      const warning = this.ident?.netrfRunning && !withNetrf ? 'iPhone support (NetRF) is on it now. This update puts back the stock HackRF mode, so an iPhone can no longer use it. Choose an update + IPHONE SUPPORT to keep it.' : undefined;
      return runFlash(n.f, n.dev, { label, kind: 'mayhem', warning, build: () => ({ img }) }, this.hooks());
    });
  }

  private async installNetrf(): Promise<void> {
    const n = this.need(); if (!n) return;
    await this.run(async () => {
      const chunk = await asset(NETRF_CHUNK[n.dev.board.kind]);
      this.apps = null;
      const r = await runFlash(n.f, n.dev, {
        label: 'your Mayhem with iPhone support', kind: 'mayhem',
        build: cur => { const p = patchHrf1(cur, chunk); return { img: p.out, same: p.same }; },
        doneText: 'iPhone support is installed. Restart the HackRF, open Mayhem, tap HackRF, plug it into the iPhone, then open Mayhem Mobile or Wardrive Go there.',
      }, this.hooks());
      if (r.same) return { ...r, title: 'iPhone support is already installed', detail: 'Nothing needed changing, and nothing was written.' };
      if (!r.ok && /does not fit/.test(r.detail) && this.versions) {
        return { ...r, detail: `${r.detail} The Mayhem on this HackRF has no room for it. The nightly build does. Use MAYHEM NIGHTLY + IPHONE SUPPORT, which updates and adds it in one write.` };
      }
      return r;
    });
  }

  private async flashFile(file: File): Promise<void> {
    const n = this.need(); if (!n) return;
    await this.run(async () => {
      let img = new Uint8Array(await file.arrayBuffer());
      if (isTar(img)) { const p = unpackPpfw(img); img = p.firmware; this.apps = { version: file.name, pkg: p }; this.log(`${file.name}: ${p.firmwareName} and ${p.apps.length} SD card apps`); }
      else this.apps = null;
      const c = checkImage(img, n.dev.board);
      if (!c.ok) return { ok: false, written: 'nothing', title: 'Not written', detail: `${c.reason} Nothing was written.`, next: 'none' };
      return runFlash(n.f, n.dev, { label: `your file ${file.name}`, kind: 'mayhem', build: () => ({ img }) }, this.hooks());
    });
  }

  private async restore(img: Uint8Array, label: string, warning?: string): Promise<void> {
    const n = this.need(); if (!n) return;
    await this.run(async () => {
      const c = checkRestore(img, n.dev.board);
      if (!c.ok) return { ok: false, written: 'nothing', title: 'Not written', detail: `${c.reason} Nothing was written.`, next: 'none' };
      if (!c.sumOk && !(await this.confirm(`<h3>THIS BACKUP DOES NOT ADD UP</h3><p>Its checksum (0x${wordSum(img).toString(16)}) is not that of a working Mayhem image, so the HackRF may not start from it.</p>`, 'RESTORE ANYWAY'))) {
        return { ok: false, written: 'nothing', title: 'Canceled', detail: 'Nothing was written.', next: 'none' };
      }
      this.apps = null;
      return runFlash(n.f, n.dev, { label, kind: 'restore', warning, build: () => ({ img }), doneText: 'Restored. The flash is exactly as the backup was. Restart the HackRF to start it.' }, this.hooks());
    });
  }

  private async backup(): Promise<void> {
    const n = this.need(); if (!n) return;
    await this.run(async () => {
      const r = await runBackup(n.f, n.dev, this.hooks());
      ['check', 'write', 'verify'].forEach(id => this.setStage(id as StageId, 'skip'));
      return r;
    });
  }

  // ---- connecting -------------------------------------------------------------------------------------------------
  private async loadVersions(): Promise<void> {
    this.versionsErr = '';
    try { this.versions = await fetchVersions(); }
    catch (e) { this.versionsErr = (e as Error).message; }
    if (!this.running) this.draw();
  }

  private async connect(fromDfu = false): Promise<void> {
    if (this.running || !navigator.usb) return;
    try {
      await this.host.releaseRadio();
      const granted = (await navigator.usb.getDevices()).filter(d => d.vendorId === HACKRF_VID && d.productId === HACKRF_PID);
      const d = granted.length === 1 && !fromDfu ? granted[0]
        : await navigator.usb.requestDevice({ filters: [{ vendorId: HACKRF_VID, productId: HACKRF_PID }, { vendorId: HACKRF_VID, productId: MAYHEM_SERIAL_PID }] });
      if (d.productId === MAYHEM_SERIAL_PID) { await this.fromPortaPack(d); return; }
      await this.attach(d);
    } catch (e) {
      const err = e as Error;
      this.status = err.name === 'NotFoundError' ? 'No device picked.' : `Could not connect: ${err.message} In Mayhem tap HackRF first, or unplug it and plug it back in.`;
      this.log(this.status);
      this.draw();
    }
  }

  /** A PortaPack in Mayhem's serial mode: send it `hackrf`, then take the HackRF it reboots into. */
  private async fromPortaPack(d: USBDevice): Promise<void> {
    this.status = 'Switching the PortaPack to HackRF mode...'; this.draw();
    this.log('PortaPack in Mayhem mode: sending "hackrf"');
    if (!(await this.host.switchPortaPack(d))) {
      this.status = 'Could not switch the PortaPack. On its screen tap HackRF, then press CONNECT.'; this.draw(); return;
    }
    for (let i = 0; i < 30; i++) {
      await wait(500);
      const back = (await navigator.usb.getDevices()).find(x => x.vendorId === HACKRF_VID && x.productId === HACKRF_PID);
      if (back) { await this.attach(back); return; }
    }
    this.status = 'The PortaPack is in HackRF mode now. Press CONNECT once more to allow it (the browser asks once for each mode).';
    this.draw();
  }

  private async attach(d: USBDevice): Promise<void> {
    if (!d.opened) await d.open();
    if (!d.configuration) await d.selectConfiguration(1);
    this.dev = d;
    this.flasher = new HackRfFlasher(d);
    this.status = 'Reading the board...'; this.draw();
    try { this.ident = await identify(this.flasher, d); }
    catch (e) { this.ident = { boardId: -1, board: null, version: '', netrfRunning: false, reason: `It did not answer: ${(e as Error).message} Unplug it, plug it back in and try again.` }; }
    const id = this.ident;
    this.log(`Connected: board ${id.boardId}${id.board ? ` (${id.board.name})` : ''}, firmware ${id.version || 'unknown'}${id.netrfRunning ? ', NetRF running' : ''}${d.serialNumber ? `, serial ...${d.serialNumber.slice(-8)}` : ''}`);
    if (!id.board) this.log(id.reason ?? 'Not supported');
    if (this.recovered && id.board && id.board.kind !== this.recovered) this.log(`Recovery was started for a ${KIND_BOARD[this.recovered].name}, and this is a ${id.board.name}. The checks use what the board says it is.`);
    if (this.recovered && id.board) {
      this.result = { ok: true, written: 'nothing', title: 'Recovered into HackRF mode', detail: 'The HackRF firmware is running from memory. Now write Mayhem: UPDATE TO STABLE is the usual choice. The backup read first will not add up, which is expected here.', next: 'none' };
      this.recovered = null;
    }
    this.view = 'main';
    this.status = '';
    this.draw();
  }

  private async disconnect(): Promise<void> { await this.close(); this.draw(); }

  // ---- DFU ----------------------------------------------------------------------------------------------------------
  private async dfuRun(): Promise<void> {
    if (this.running || !navigator.usb) return;
    const board = KIND_BOARD[this.dfuKind];
    const set = (pct: number, msg: string, ok: boolean | null = null, zadig = false) => { this.dfuState = { pct, msg, ok, zadig }; this.draw(); };
    this.running = true;
    let d: USBDevice | null = null;
    try {
      set(0, 'Loading the recovery firmware...');
      const file = parseDfu(await asset(board.dfu));
      if (file.suffix && (file.suffix.vid !== DFU_VID || file.suffix.pid !== DFU_PID)) throw new Error('The recovery file is not for the LPC boot loader.');
      if (!lpcHeaderOk(file.payload)) throw new Error('The recovery file has no LPC image header.');
      this.log(`DFU: ${board.dfu}, ${file.payload.length} bytes to send`);
      await this.close();
      await this.host.releaseRadio();
      set(0, 'Pick the device called LPC or DFU in the chooser.');
      try { d = await navigator.usb.requestDevice({ filters: [{ vendorId: DFU_VID, productId: DFU_PID }] }); }
      catch (e) {
        if ((e as Error).name === 'NotFoundError') { set(0, `No DFU device was picked. Check the HackRF is in DFU mode (hold DFU, tap RESET, let go of DFU).${isWindows() ? ' If the chooser listed nothing, Windows needs the WinUSB driver for it once (see below).' : ''}`, false, true); return; }
        throw e;
      }
      try { await d.open(); if (!d.configuration) await d.selectConfiguration(1); }
      catch (e) { set(0, `The DFU device would not open (${(e as Error).message}).${isWindows() ? ' On Windows that usually means it still needs the WinUSB driver (see below).' : ''}`, false, true); return; }
      const ifc = d.configuration?.interfaces.find(i => i.alternate.interfaceClass === 0xfe && i.alternate.interfaceSubclass === 1) ?? d.configuration?.interfaces[0];
      const iface = ifc?.interfaceNumber ?? 0;
      await d.claimInterface(iface);
      set(0, 'Sending the HackRF firmware to memory...');
      await dfuDownload(d, file.payload, { iface, log: m => this.log(m), onProgress: (x, t) => { this.dfuState.pct = 100 * x / t; const el = this.root.querySelector<HTMLElement>('.fw-stage em'); if (el) el.style.width = `${this.dfuState.pct}%`; const b = this.root.querySelector<HTMLElement>('.fw-stage b'); if (b) b.textContent = `${Math.round(this.dfuState.pct)}%`; } });
      await d.close().catch(() => undefined);
      this.recovered = this.dfuKind;
      set(100, `Done. The HackRF firmware is running from memory, and the ${board.name} now shows up as a HackRF. Press CONNECT THE HACKRF and pick it (a new device to the browser, so it asks once). Nothing has been written to the flash yet.`, true);
      this.log('DFU: done, waiting for the HackRF to be connected');
    } catch (e) {
      await d?.close().catch(() => undefined);
      set(this.dfuState.pct, `Recovery stopped: ${(e as Error).message} Nothing was written to the flash. Put it in DFU mode again and retry.`, false);
      this.log(`DFU: ${(e as Error).message}`);
    } finally {
      this.running = false; this.draw();
    }
  }

  // ---- events -------------------------------------------------------------------------------------------------------
  private async onClick(e: Event): Promise<void> {
    const t = (e.target as HTMLElement).closest<HTMLElement>('[data-fw]'); if (!t || (t as HTMLButtonElement).disabled) return;
    const a = t.dataset.fw!;
    if (a === 'yes' || a === 'no') { const c = this.confirmAsk; this.confirmAsk = null; this.draw(); c?.resolve(a === 'yes'); return; }
    if (this.running) return;
    switch (a) {
      case 'connect': await this.connect(); break;
      case 'connect-after-dfu': await this.connect(true); break;
      case 'disconnect': await this.disconnect(); break;
      case 'versions': this.versionsErr = ''; this.draw(); await this.loadVersions(); break;
      case 'stable': await this.update('stable', false); break;
      case 'nightly': await this.update('nightly', false); break;
      case 'stable-netrf': await this.update('stable', true); break;
      case 'nightly-netrf': await this.update('nightly', true); break;
      case 'netrf': await this.installNetrf(); break;
      case 'file': this.root.querySelector<HTMLInputElement>('#fw-file')?.click(); break;
      case 'backup': await this.backup(); break;
      case 'restore-view': this.view = 'restore'; this.stored = await listBackups(); this.draw(); break;
      case 'main-view': this.view = 'main'; this.draw(); break;
      case 'dfu-view': this.view = 'dfu'; this.draw(); break;
      case 'dfu-kind': this.dfuKind = t.dataset.kind as BoardKind; this.draw(); break;
      case 'dfu-run': await this.dfuRun(); break;
      case 'crow-fw': { const f = CROW_TARGETS.find(x => x.id === t.dataset.fwid); if (f) { this.crowFw = f; this.draw(); } break; }
      case 'crow-flash': await this.flashCrow(); break;
      case 'crow-test': await this.crowTest(); break;
      case 'crow-connect': await this.crowConnect(); break;
      case 'crow-disc': await this.crowDisconnect(); break;
      case 'crow-band': this.crowBandPick(t.dataset.band!); break;
      case 'sig-start': await this.sigStart(Number(t.dataset.r)); break;
      case 'sig-stop': await this.sigStop(Number(t.dataset.r)); break;
      case 'cap-start': await this.capStart(Number(t.dataset.r)); break;
      case 'cap-stop': await this.capStop(Number(t.dataset.r)); break;
      case 'cap-replay': await this.capReplay(Number(t.dataset.i)); break;
      case 'cap-save': this.capSave(Number(t.dataset.i)); break;
      case 'cap-clear': this.capClear(); break;
      case 'crow-backup': await this.crowBackup(); break;
      case 'crow-restore': this.root.querySelector<HTMLInputElement>('#crow-rfile')?.click(); break;
      case 'restore-file': this.root.querySelector<HTMLInputElement>('#fw-rfile')?.click(); break;
      case 'restore-last': if (this.lastBackup) await this.restore(this.lastBackup, 'the backup read at the start of the last run'); break;
      case 'restore-id': case 'save-id': case 'del-id': {
        const s = this.stored.find(x => x.id === t.dataset.id); if (!s) break;
        if (a === 'save-id') saveFile(s.data, `${s.board.replace(/\W+/g, '-').toLowerCase()}-backup-${s.serial.slice(-8)}-${s.at}.bin`);
        else if (a === 'del-id') { if (await this.confirm('<h3>DELETE THIS BACKUP?</h3><p>Only the copy kept in this browser is deleted. A file you saved stays where it is.</p>', 'DELETE')) { await deleteBackup(s.id); this.stored = await listBackups(); this.draw(); } }
        else {
          const other = this.dev?.serialNumber && s.serial !== this.dev.serialNumber ? `This backup came from another HackRF (serial ...${s.serial.slice(-8)}).` : undefined;
          await this.restore(s.data, `the backup from ${new Date(s.at).toLocaleString('en-US')} (${s.version || 'unknown firmware'})`, other);
        }
        break;
      }
      case 'restart': {
        const n = this.need(); if (!n) break;
        this.log('Restarting the HackRF into Mayhem');
        await n.f.restart();
        this.log('Restart sent. Mayhem starts in a few seconds.');
        break;
      }
      case 'save-apps': if (this.apps) saveFile(makeZip(this.apps.pkg.apps), `mayhem-sd-apps-${this.apps.version.replace(/[^\w.-]+/g, '_')}.zip`, 'application/zip'); break;
    }
  }
  private async onChange(e: Event): Promise<void> {
    const inp = e.target as HTMLInputElement;
    if (inp.id !== 'fw-file' && inp.id !== 'fw-rfile' && inp.id !== 'crow-rfile') return;
    const f = inp.files?.[0]; inp.value = '';
    if (!f || this.running) return;
    if (inp.id === 'fw-file') await this.flashFile(f);
    else if (inp.id === 'crow-rfile') await this.crowRestore(f);
    else await this.restore(new Uint8Array(await f.arrayBuffer()), `your backup file ${f.name}`);
  }
}

