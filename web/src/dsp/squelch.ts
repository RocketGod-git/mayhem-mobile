// The old per-buffer steps (0.2 down, 0.002 up) at 2 Msps with 32768-sample buffers, as time constants.
export const SQ_FALL_S = 0.0734, SQ_RISE_S = 8.18;

export class SquelchFloor {
  floor = NaN;
  open = true;
  private settled = false;

  retuned(): void { this.settled = false; }

  update(db: number, seconds: number, thresholdDb: number): boolean {
    if (Number.isNaN(this.floor)) this.floor = db;
    else if (db < this.floor) this.floor += (1 - Math.exp(-seconds / SQ_FALL_S)) * (db - this.floor);
    // frozen while open, except until it first closes after a retune: the new channel's noise may sit higher
    else if (!(this.settled && thresholdDb > 0 && db > this.floor + thresholdDb)) this.floor += (1 - Math.exp(-seconds / SQ_RISE_S)) * (db - this.floor);
    this.open = thresholdDb === 0 || db > this.floor + thresholdDb;
    if (!this.open) this.settled = true;
    return this.open;
  }
}
