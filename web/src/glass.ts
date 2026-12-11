/**
 * Layered Glass motion: on a mouse or trackpad, a card under the pointer leans up to 4 degrees toward it (styles.css
 * reads --tx and --ty). Touch never tilts, reduced motion never tilts, the flat skins never tilt. One listener for
 * the whole page, at most one style write per frame, transforms only (no layout).
 */
const TILT = '.tile, .mt-card, .fl-tile, .hp-tile';
const MAX_DEG = 4;

export function initGlassMotion(): void {
  const fine = matchMedia('(hover: hover) and (pointer: fine)');
  const calm = matchMedia('(prefers-reduced-motion: reduce)');
  let cur: HTMLElement | null = null, raf = 0, px = 0, py = 0;
  const clear = () => { if (cur) { cur.style.removeProperty('--tx'); cur.style.removeProperty('--ty'); cur = null; } };
  const paint = () => {
    raf = 0; if (!cur || !cur.isConnected) { cur = null; return; }
    const r = cur.getBoundingClientRect(); if (!r.width || !r.height) return;
    const x = Math.min(0.5, Math.max(-0.5, (px - r.left) / r.width - 0.5)), y = Math.min(0.5, Math.max(-0.5, (py - r.top) / r.height - 0.5));
    cur.style.setProperty('--tx', `${(x * 2 * MAX_DEG).toFixed(2)}deg`);
    cur.style.setProperty('--ty', `${(-y * 2 * MAX_DEG).toFixed(2)}deg`);
  };
  document.addEventListener('pointermove', (e) => {
    if (e.pointerType !== 'mouse' || !fine.matches || calm.matches || !document.documentElement.classList.contains('glass')) { clear(); return; }
    const el = (e.target instanceof Element ? e.target.closest(TILT) : null) as HTMLElement | null;
    if (el !== cur) { clear(); cur = el; }
    if (!cur) return;
    px = e.clientX; py = e.clientY;
    if (!raf) raf = requestAnimationFrame(paint);
  }, { passive: true });
  document.addEventListener('pointerout', (e) => { if (!e.relatedTarget) clear(); }, { passive: true });
  document.addEventListener('pointerdown', clear, { passive: true });
}
