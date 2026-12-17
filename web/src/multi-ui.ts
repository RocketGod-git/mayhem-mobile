/**
 * The radios row a multi-radio screen shows (multi.ts): radio A, each extra with its letter in its color, the end of
 * its serial number (so two radios of one make can be told apart), its sample loss when it loses any, a remove
 * button, and ADD RADIO.
 */

import { LETTERS, type Lease, type Pool, type RadioView } from './multi.js';
import type { Radio } from './radio.js';

/** One color per radio, in a fixed order that follows the radio, never its rank. Validated for color-blind reading
 *  as adjacent lines on the app's dark paper; every radio also carries its letter, so color is never alone. */
export const SERIES = ['#338ced', '#e76624', '#00a888', '#d28e05', '#e24d8b', '#0aac23', '#9887ef', '#eb6263'];

export const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));

/** Under this share of its samples delivered over the last ten seconds, a radio's chip says how much it loses. */
const LOSS_SHOWN = 0.995;

/**
 * [box] is redrawn on every pool change and on [redraw] until [off] is called. [main] is radio A and its device
 * while CONNECT has it; [note] shows a failure; [more] adds words to a radio's chip (by slot, 0 for A).
 */
export function mountRadioRow(box: HTMLElement, pool: Pool, lease: Lease, main: () => { radio: Radio; dev: USBDevice | null } | null,
  note: (s: string) => void, more: (slot: number) => string = () => ''): { redraw: () => void; off: () => void } {
  const now = () => performance.now();
  const serial = (sn: string | undefined) => (sn ? `<small>…${esc(sn.slice(-3).toUpperCase())}</small>` : '');
  const loss = (r: RadioView) => {
    const s = r.delivery.share(now());
    return s < LOSS_SHOWN ? `<small class="mr-loss">LOSES ${Math.max(1, Math.round((1 - s) * 100))}%</small>` : '';
  };
  const chip = (slot: number, label: string, tail: string) =>
    `<span class="mr-rx" style="--c:${SERIES[slot]}"><i>${LETTERS[slot]}</i><b>${esc(label)}</b>${tail}</span>`;
  let last = '';
  const draw = () => {
    const a = main();
    const html = (a ? chip(0, a.radio.label, `${serial(a.dev?.serialNumber)}${more(0)}${loss(a.radio)}<small class="mr-state">MAIN RADIO</small>`) : chip(0, 'not connected', '<small>CONNECT OPENS IT</small>'))
      + pool.extras.map(x => chip(x.slot, x.label, serial(x.serial) + more(x.slot) + (x.status === 'running' ? loss(x.radio) : '')
        + (x.status === 'opening' ? '<small class="mr-state">OPENING</small>' : x.status === 'idle' ? '<small class="mr-state">PARKED</small>' : '')
        + `<button class="mr-rm" data-mrrm="${x.slot}" aria-label="Remove radio ${x.letter}">✕</button>`)).join('')
      + `<button class="chip primary mr-add" data-mradd ${pool.full ? 'disabled' : ''}>+ ADD RADIO</button>`;
    if (html !== last) { box.innerHTML = html; last = html; }
  };
  box.classList.add('mr-radios');
  box.onclick = e => {
    const t = e.target as HTMLElement;
    if (t.closest('[data-mradd]')) pool.add(lease).then(x => { if (x) note(''); }, err => note((err as Error).message));
    const rm = t.closest<HTMLElement>('[data-mrrm]');
    if (rm) pool.remove(lease, Number(rm.dataset.mrrm));
  };
  draw();
  const off = pool.onChange(draw);
  return { redraw: draw, off };
}
