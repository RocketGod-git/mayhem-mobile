/**
 * CrowLink client over Web Serial: talk to our firmware on an Evil Crow RF V2 (see the firmware's PROTOCOL.md).
 * Line-based ASCII at 115200. Used by the Firmware tool's Evil Crow TEST, and the base for a web control tool later.
 */
export interface CrowHooks {
  log(msg: string): void;
}

export function hasWebSerial(): boolean {
  return typeof navigator !== 'undefined' && 'serial' in navigator;
}

export class CrowLink {
  private port: SerialPort | null = null;
  private reader: ReadableStreamDefaultReader<Uint8Array> | null = null;
  private writer: WritableStreamDefaultWriter<Uint8Array> | null = null;
  private buf = '';
  private lines: string[] = [];
  private closed = false;
  // Receive state for startRx/stopRx: a CC1101 demodulates one way at a time, so radio A (0) listens OOK and radio B
  // (1) listens 2-FSK on the same frequency, both feeding the burst callback. B starts only once the firmware
  // acknowledges its carrier-sense squelch, or an FSK demodulator would stream noise nonstop and starve A's captures.
  private listening = false;
  private rxFreqHz = 433_920_000;
  private fskOn = false;        // radio B is listening FSK (the firmware acknowledged the squelch)
  private fskPending = false;   // radio B's FSK config is sent and its acknowledgement not yet seen
  /** Called with each RSSI sweep row ("SCAN <r> <dbm>...") for the waterfall. */
  onScan: ((rssi: number[]) => void) | null = null;
  /** Called with each captured burst ("RX <r> <count> <signed us>..."); fsk marks a radio-B 2-FSK burst in listen mode. */
  onBurst: ((radio: number, edges: number[], fsk: boolean) => void) | null = null;
  /** Called with a human status line as receive is (re)configured (listen start/stop, FSK squelch gating). */
  onStatus: ((msg: string) => void) | null = null;

  constructor(private hooks: CrowHooks) {}

  async connect(vendorId = 0x1a86, productId = 0x7523): Promise<void> {
    if (!hasWebSerial()) throw new Error('This browser has no Web Serial. Use Chrome or Edge on a computer, or Chrome on Android.');
    const serial = (navigator as Navigator & { serial: { requestPort(opts?: unknown): Promise<SerialPort> } }).serial;
    this.port = await serial.requestPort({ filters: [{ usbVendorId: vendorId, usbProductId: productId }] });
    await this.port.open({ baudRate: 115200 });
    this.writer = this.port.writable!.getWriter();
    void this.pump();
    // Make sure the board is running our firmware, not held in reset by the port opening, nor still sitting in the ROM
    // boot loader right after a flash. Pulse the auto-reset line into run mode (EN low then high, IO0 high), then wait
    // for the boot banner. If the board has no auto-reset wiring this is a harmless no-op and a power cycle is needed.
    try {
      await this.port.setSignals({ dataTerminalReady: false, requestToSend: false });
      await new Promise(r => setTimeout(r, 60));
      await this.port.setSignals({ requestToSend: true });   // EN low: hold in reset
      await new Promise(r => setTimeout(r, 120));
      await this.port.setSignals({ requestToSend: false });  // EN high: boot into the app (IO0 stays high)
      await new Promise(r => setTimeout(r, 900));
    } catch { /* the platform has no serial signal control; the board must already be running */ }
  }

  private async pump(): Promise<void> {
    const dec = new TextDecoder();
    this.reader = this.port!.readable!.getReader();
    try {
      while (!this.closed) {
        const { value, done } = await this.reader.read();
        if (done) break;
        if (!value) continue;
        this.buf += dec.decode(value, { stream: true });
        let i: number;
        while ((i = this.buf.indexOf('\n')) >= 0) {
          const ln = this.buf.slice(0, i).replace(/\r$/, '').trim();
          this.buf = this.buf.slice(i + 1);
          if (ln) {
            this.lines.push(ln);
            // Radio B's FSK config acknowledged: only a firmware that knows the squelch echoes "sq=", and only then
            // does B start listening. Older CrowLink would stream FSK noise nonstop, so there we stay OOK only.
            if (this.fskPending && ln.startsWith('OK CFG 1')) this.onFskAck(ln);
            // A capture burst is "RX <r> <count> <signed us>..."; the "OK RX 0 f=..." ack starts with "OK", so a bare
            // "RX <digit> <digit> " is a real burst. A sweep row is "SCAN <r> <dbm>..."; its "OK SCAN 0 start=..." ack
            // has no number after "SCAN r ", so skip it.
            const bm = this.onBurst ? /^RX (\d+) (\d+) (.+)$/.exec(ln) : null;
            const sm = !bm && this.onScan ? /SCAN \d+ (-?\d[-\d ]*)/.exec(ln) : null;
            if (bm) { const radio = Number(bm[1]); this.onBurst!(radio, bm[3].trim().split(/\s+/).map(Number).filter(n => !isNaN(n)), radio === 1 && this.fskOn); }
            else if (sm) this.onScan!(sm[1].trim().split(/\s+/).map(Number).filter(n => !isNaN(n)));
            else this.hooks.log(ln);
          }
        }
      }
    } catch { /* reader canceled on close */ }
  }

  /** Index into the line log, so a wait only sees replies that arrive after it. */
  mark(): number { return this.lines.length; }

  async send(cmd: string): Promise<void> {
    if (!this.writer) throw new Error('not connected');
    await this.writer.write(new TextEncoder().encode(cmd + '\n'));
  }

  /** PING then INFO; null if the board did not answer. */
  async ping(): Promise<{ fw: string; radioA: boolean; radioB: boolean } | null> {
    let m = this.mark(); await this.send('PING');
    const pong = await this.waitFor('OK PONG', 2500, m);
    if (!pong) return null;
    const fw = (/CROW\s+(\S+)/.exec(pong) || [])[1] || '?';
    m = this.mark(); await this.send('INFO');
    const info = await this.waitFor('OK INFO', 2000, m);
    const p = info ? /present=(\d),(\d)/.exec(info) : null;
    return { fw, radioA: p?.[1] === '1', radioB: p?.[2] === '1' };
  }

  /** Wait up to `ms` for a line (at or after `from`) containing `needle`. Matches anywhere, so boot-ROM noise printed
   *  in front of the first firmware reply (e.g. a garbled "}B!FBOK PONG ...") still counts. */
  async waitFor(needle: string, ms: number, from = 0): Promise<string | null> {
    const end = Date.now() + ms;
    for (;;) {
      for (let i = from; i < this.lines.length; i++) if (this.lines[i].includes(needle)) return this.lines[i];
      if (Date.now() >= end) return null;
      await new Promise(r => setTimeout(r, 40));
    }
  }

  /** Collect every line (at or after `from`) matching `re` over `ms`. */
  async collect(re: RegExp, ms: number, from: number): Promise<string[]> {
    await new Promise(r => setTimeout(r, ms));
    return this.lines.slice(from).filter(l => re.test(l));
  }

  private cfg(radio: number, hz: number): void { void this.send(`CFG ${radio} f=${Math.round(hz)} mod=ASK drate=5000 rxbw=203 pa=max`); }

  /**
   * Radio B's 2-FSK receive profile. A CC1101 demodulates one way at a time, so the two radios split the work: A
   * listens OOK, B listens 2-FSK on the same frequency, and both feed [onBurst]. 23 kHz deviation in a 102 kHz
   * filter, measured on the bench to pass a 315 MHz FSK fob frame for frame; the data rate only sets the async timing
   * resolution. sq=0 gates capture on carrier sense, so an FSK demodulator does not flood the link with noise.
   */
  private cfgFsk(radio: number, hz: number): void { void this.send(`CFG ${radio} f=${Math.round(hz)} mod=2FSK drate=7812 rxbw=102 dev=23 sq=0`); }

  private onFskAck(line: string): void {
    this.fskPending = false;
    if (this.listening && line.includes('sq=')) { this.fskOn = true; void this.send('RX 1'); this.onStatus?.(`Listening on ${(this.rxFreqHz / 1e6).toFixed(3)} MHz, OOK on radio A and FSK on radio B`); }
    else if (this.listening) this.onStatus?.(`Listening on ${(this.rxFreqHz / 1e6).toFixed(3)} MHz, OOK only. Update CrowLink to also hear FSK fobs on radio B.`);
  }

  /** Listen for fobs on one frequency: OOK on radio A, 2-FSK on radio B (B starts only once the firmware acks sq=). */
  startRx(hz: number): void {
    this.rxFreqHz = hz; this.listening = true;
    this.cfg(0, hz); void this.send('RX 0');
    this.fskOn = false; this.fskPending = true;
    this.cfgFsk(1, hz);   // RX 1 follows only if the firmware acknowledges sq= (see onFskAck)
    this.onStatus?.(`Listening on ${(hz / 1e6).toFixed(3)} MHz`);
  }

  stopRx(): void {
    this.listening = false; this.fskPending = false;
    void this.send('RXSTOP 0'); if (this.fskOn) void this.send('RXSTOP 1'); this.fskOn = false;
    this.onStatus?.('Receive stopped');
  }

  async close(): Promise<void> {
    this.listening = false;
    this.closed = true;
    try { await this.reader?.cancel(); } catch { /* already gone */ }
    try { this.reader?.releaseLock(); } catch { /* already released */ }
    try { this.writer?.releaseLock(); } catch { /* already released */ }
    try { await this.port?.close(); } catch { /* already closed */ }
  }
}

/**
 * One-tap self-test of a freshly flashed Evil Crow: confirm the firmware answers, both CC1101s are present, then
 * transmit on radio 1 while receiving on radio 0 (on-board loopback) to prove RX, TX and full duplex with no fob.
 * Returns a human sentence for the result banner. Throws on no reply (wrong port or not flashed).
 */
export async function crowSelfTest(hooks: CrowHooks): Promise<string> {
  const cl = new CrowLink(hooks);
  await cl.connect();
  try {
    let m = cl.mark();
    await cl.send('PING');
    const pong = await cl.waitFor('OK PONG', 2500, m);
    if (!pong) throw new Error('No reply to PING. Unplug and replug the board, pick its CH340 port, and make sure CrowLink is flashed.');
    const ver = (/CROW\s+(\S+)/.exec(pong) || [])[1] || '?';

    m = cl.mark();
    await cl.send('INFO');
    const info = await cl.waitFor('OK INFO', 2500, m);
    const pres = info ? /present=(\d),(\d)/.exec(info) : null;
    const radioA = pres?.[1] === '1', radioB = pres?.[2] === '1';

    // On-board loopback: RX on radio 0, TX on radio 1, both at 433.92 ASK/OOK, max power.
    m = cl.mark();
    await cl.send('CFG 0 f=433920000 mod=ASK drate=5000 rxbw=203 pa=max'); await cl.waitFor('OK CFG 0', 1500, m);
    m = cl.mark();
    await cl.send('CFG 1 f=433920000 mod=ASK drate=5000 rxbw=203 pa=max'); await cl.waitFor('OK CFG 1', 1500, m);
    m = cl.mark();
    await cl.send('RX 0'); await cl.waitFor('OK RX 0', 1500, m);
    const capFrom = cl.mark();
    await cl.send('TXRAW 1 reps=6 +500 -500 +500 -500 +1000 -1000 +500 -1500 +500 -500');
    await cl.waitFor('OK TX 1', 3000, capFrom);
    // A capture burst is "RX 0 <count> <signed us>..."; the ack "OK RX 0 f=..." has no digit after "RX 0 ", so this
    // regex tells them apart.
    const caps = await cl.collect(/RX 0 \d+ /, 2000, capFrom);
    await cl.send('RXSTOP 0');
    const heard = caps.length > 0;
    const edges = heard ? (/RX 0 (\d+) /.exec(caps[0]) || [])[1] || '?' : '0';

    const radios = `Radio A ${radioA ? 'OK' : 'not found'}, Radio B ${radioB ? 'OK' : 'not found'}`;
    const loop = heard
      ? `Loopback passed: radio 0 heard radio 1 (${edges} edges), so receive, transmit and full duplex all work.`
      : 'Loopback: radio 0 did not hear radio 1. Firmware and radios are fine, check the antennas are on.';
    return `CrowLink ${ver} is running. ${radios}. ${loop}`;
  } finally {
    await cl.close();
  }
}
