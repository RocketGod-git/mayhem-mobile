/**
 * Pager SINGLE: the tuned channel's discriminator into FLEX and POCSAG side by side by default (what PDW does), or
 * just one of them.
 */
import type { Emit, IqProcessor } from './core.js';
import { FlexDecoder } from './flex.js';
import { PocsagDecoder } from './pocsag.js';

export type PagerWhich = 'flex' | 'pocsag' | 'both';

export class PagerSingle implements IqProcessor {
  readonly wantsFm = true;
  which: PagerWhich = 'both';
  private readonly flex: FlexDecoder; private readonly pocsag: PocsagDecoder;
  constructor(emit: Emit) { this.flex = new FlexDecoder(emit); this.pocsag = new PocsagDecoder(emit); }
  select(w: PagerWhich): void { this.which = w; this.reset(); }
  reset(): void { this.pocsag.reset(); this.flex.reset(); }
  onIq(): void {}
  onFm(sm: Float32Array, n: number, r: number): void {
    if (this.which !== 'pocsag') this.flex.onFm(sm, n, r);
    if (this.which !== 'flex') this.pocsag.onFm(sm, n, r);
  }
}
