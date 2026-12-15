export interface PttDeps {
  openMic(): Promise<boolean>;
  releaseMic(): void;
  unkey(): void;
  onTimeout(): void;
  timeoutMs: number;
}

export class PttGate {
  private press = 0;
  private held = false;
  private timedOut = false;
  private timer: ReturnType<typeof setTimeout> | undefined;
  keyed = false;
  private readonly d: PttDeps;
  constructor(d: PttDeps) { this.d = d; }

  async down(key: () => boolean, noMic: () => void): Promise<void> {
    if (this.held || this.keyed || this.timedOut) return;
    const me = ++this.press; this.held = true;
    const ok = await this.d.openMic();
    if (me !== this.press) return;
    // released while the microphone was opening: never key, and close what just opened
    if (!this.held) { this.d.releaseMic(); return; }
    if (!ok) { noMic(); return; }
    if (!key()) return;
    this.keyed = true;
    this.timer = setTimeout(() => { this.timer = undefined; this.stop(); this.timedOut = true; this.d.onTimeout(); }, this.d.timeoutMs);
  }

  up(): void { this.timedOut = false; this.stop(); }

  private stop(): void {
    this.held = false;
    if (this.timer !== undefined) { clearTimeout(this.timer); this.timer = undefined; }
    this.d.releaseMic();
    if (!this.keyed) return;
    this.keyed = false;
    this.d.unkey();
  }
}
