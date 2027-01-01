// The old per-buffer steps (0.2 down, 0.002 up) at 2 Msps with 32768-sample buffers, as time constants.
export const SQ_FALL_S = 0.0734, SQ_RISE_S = 8.18;
// While open the floor still creeps up this slowly, so a noise step bigger than the squelch (a gain change) cannot hold it open for good.
export const SQ_HELD_RISE_S = 120;
// After a retune the floor climbs at full speed only this far over the floor it had, so a carrier already up is not taken for noise.
export const SQ_RETUNE_DB = 10;

export class SquelchFloor {
  floor = NaN;
  open = true;
  private settled = false;
  private retuneFloor = NaN;

  retuned(): void { this.settled = false; this.retuneFloor = this.floor; }

  update(db: number, seconds: number, thresholdDb: number): boolean {
    if (Number.isNaN(this.floor)) this.floor = this.retuneFloor = db;
    else if (db < this.floor) this.floor += (1 - Math.exp(-seconds / SQ_FALL_S)) * (db - this.floor);
    else {
      const held = thresholdDb > 0 && db > this.floor + thresholdDb && (this.settled || !(this.floor < this.retuneFloor + SQ_RETUNE_DB));
      this.floor += (1 - Math.exp(-seconds / (held ? SQ_HELD_RISE_S : SQ_RISE_S))) * (db - this.floor);
    }
    this.open = thresholdDb === 0 || db > this.floor + thresholdDb;
    if (!this.open) this.settled = true;
    return this.open;
  }
}
