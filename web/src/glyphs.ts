/** Line-art app glyphs (same drawings as the Android ui/Glyphs.kt), as inline SVG in a 100×100 box. */

function wave(x0: number, x1: number, y: number, amp: number, n: number, k: number): string {
  let d = '';
  for (let i = 0; i <= n; i++) {
    const x = x0 + (x1 - x0) * i / n;
    const env = Math.sin(Math.PI * i / n);
    const yy = y + amp * env * Math.sin(i * k);
    d += (i === 0 ? 'M' : 'L') + x.toFixed(1) + ' ' + yy.toFixed(1) + ' ';
  }
  return d;
}
function arc(cx: number, cy: number, r: number, a0: number, a1: number, step = 10): string {
  let d = '';
  for (let a = a0; a <= a1; a += step) {
    const x = cx + r * Math.cos(a * Math.PI / 180), y = cy + r * Math.sin(a * Math.PI / 180);
    d += (a === a0 ? 'M' : 'L') + x.toFixed(1) + ' ' + y.toFixed(1) + ' ';
  }
  return d;
}

const PATHS: Record<string, { d: string; circles?: [number, number, number][]; dot?: [number, number, number] }> = {
  ham: { d: 'M50 92 L50 14 M24 22 L76 22 M30 36 L70 36 M36 50 L64 50 M34 92 L66 92' },
  // HAM+: a repeater mast hearing on every side at once, and a plus
  hamplus: { d: 'M42 90 L42 36 M28 90 H56 M42 56 L32 90 M42 56 L52 90 ' + arc(42, 32, 14, 145, 215, 7) + arc(42, 32, 26, 150, 210, 7) + arc(42, 32, 14, -35, 35, 7) + arc(42, 32, 26, -30, 30, 7) + 'M80 4 V26 M69 15 H91', circles: [[42, 32, 4]] },
  // JS8: a chat bubble holding a run of 8-FSK tone steps
  js8: { d: 'M14 16 H86 Q92 16 92 22 V60 Q92 66 86 66 H42 L24 84 V66 H14 Q8 66 8 60 V22 Q8 16 14 16 Z M20 50 H31 V32 H42 V44 H53 V26 H64 V40 H75 V34 H82' },
  audio: { d: wave(5, 95, 50, 38, 40, 0.9) },
  // a broadcast mast with the digital sidebands as two blocks either side of its carrier
  hd: { d: 'M50 30 L36 92 M50 30 L64 92 M41 70 H59 M8 22 H28 V44 H8 Z M72 22 H92 V44 H72 Z ' + arc(50, 30, 12, 200, 340, 14), circles: [[50, 30, 4]] },
  // ProtoPirate: a key fob on its ring, four buttons
  protopirate: { d: 'M36 30 H64 Q74 30 74 40 V82 Q74 92 64 92 H36 Q26 92 26 82 V40 Q26 30 36 30 Z M50 30 V23', circles: [[50, 15, 8], [41, 50, 5], [59, 50, 5], [41, 70, 5], [59, 70, 5]] },
  devices: { d: 'M22 88 L22 54 L50 32 L78 54 L78 88 Z M44 88 L44 70 L56 70 L56 88 ' + arc(50, 32, 12, -150, -30) + arc(50, 32, 22, -150, -30) },
  sat: { d: 'M40 40 L60 40 L60 60 L40 60 Z M10 44 L32 44 L32 56 L10 56 Z M68 44 L90 44 L90 56 L68 56 Z M32 50 L40 50 M60 50 L68 50 M50 60 L50 70 ' + arc(50, 90, 20, 200, 340) },
  // a dish with its feed, looking up at a geostationary satellite
  satcom: { d: 'M14 40 Q22 82 64 78 Z M39 59 L66 32 M40 78 L34 94 H62 L56 78 ' + arc(66, 32, 14, -120, 30), circles: [[66, 32, 4]] },
  adsb: { d: 'M50 6 L50 92 M6 52 L50 38 L94 52 M30 90 L50 78 L70 90' },
  // a small plane over a cloud: weather and traffic from 978 MHz
  uat: { d: 'M50 6 L50 46 M28 26 L50 18 L72 26 M41 46 L50 40 L59 46 M18 86 A12 12 0 0 1 26 64 A17 17 0 0 1 58 58 A14 14 0 0 1 82 72 A9 9 0 0 1 80 86 Z' },
  ais: { d: 'M8 60 L92 60 L78 84 L22 84 Z M50 60 L50 14 M50 20 L72 42 L50 42 ' + wave(8, 92, 94, 3, 12, 1.6) },
  aprs: { d: 'M50 12 L28 92 M50 12 L72 92 M38 55 L62 55 M33 74 L67 74 ' + arc(50, 14, 14, -150, -30) + arc(50, 14, 24, -150, -30) },
  pager: { d: 'M18 28 H82 Q88 28 88 34 V70 Q88 76 82 76 H18 Q12 76 12 70 V34 Q12 28 18 28 Z M22 42 L78 42 M22 54 L60 54 M70 66 L78 66' },
  ert: { d: arc(50, 55, 38, 150, 390) + 'M50 55 L74 30', dot: [50, 55, 5] },
  // three up-chirps, each sweeping the band and wrapping
  lora: { d: 'M10 80 L37 20 L37 80 L63 20 L63 80 L90 20' },
  // a balloon on its line, the sonde hanging under it
  sondes: { d: 'M50 8 A22 22 0 1 0 50.1 8 Z M50 52 L50 74 M40 74 H60 V92 H40 Z M44 81 H56' },
  // a lattice mast with its antennas, waves going out to both sides
  cell: { d: 'M50 30 L34 92 M50 30 L66 92 M41 66 H59 M37 80 H63 M45 48 H55 ' + arc(50, 26, 14, 140, 220, 16) + arc(50, 26, 26, 145, 215, 14) + arc(50, 26, 14, -40, 40, 16) + arc(50, 26, 26, -35, 35, 14), circles: [[50, 26, 4]] },
  btle: { d: 'M32 30 L68 68 L50 88 L50 12 L68 32 L32 70' },
  // the Wi-Fi fan: three arcs over a dot
  wlan: { d: arc(50, 80, 20, 225, 315, 15) + arc(50, 80, 40, 225, 315, 9) + arc(50, 80, 60, 225, 315, 6), dot: [50, 80, 6] },
  prowl: { d: arc(50, 64.8, 40.8, -158.8, -21.2, 11.47) + arc(50, 35.2, 40.8, 21.2, 158.8, 11.47) + 'M50 30 Q57 50 50 70 Q43 50 50 30 Z' },
  subghz: { d: 'M50 92 L50 42 M50 35 A7 7 0 1 0 50 49 A7 7 0 1 0 50 35 Z ' + 'M32.7 32 A20 20 0 0 1 67.3 32 M22.3 26 A32 32 0 0 1 77.7 26 M20 92 L80 92' },
  tpms: { d: 'M50 10 A40 40 0 1 0 50 90 A40 40 0 1 0 50 10 Z M50 30 A20 20 0 1 0 50 70 A20 20 0 1 0 50 30 Z M64 36 L78 22 M36 36 L22 22 M36 64 L22 78 M64 64 L78 78' },
  // a locomotive head-on: the cab, its windshield, two headlights, and the rails running away under it
  // a TV set on its stand with rabbit-ear antennas, a picture on the screen
  atsc: { d: 'M12 34 H88 Q92 34 92 38 V80 Q92 84 88 84 H12 Q8 84 8 80 V38 Q8 34 12 34 Z M18 42 H70 V76 H18 Z M50 34 L34 10 M50 34 L68 12 M30 84 L24 94 M70 84 L76 94 M22 70 L36 54 L46 64 L56 50 L66 62', circles: [[81, 48, 4], [81, 62, 4]] },
  trains: { d: 'M34 8 H66 Q76 8 76 18 V70 H24 V18 Q24 8 34 8 Z M32 20 H68 V38 H32 Z M38 70 L16 94 M62 70 L84 94 M30 82 H70', circles: [[36, 56, 5], [64, 56, 5]] },
  // Dispatch: a handheld radio, its speaker grille, and the call going out from it
  fleet: { d: 'M30 32 H54 Q60 32 60 38 V86 Q60 92 54 92 H30 Q24 92 24 86 V38 Q24 32 30 32 Z M32 32 V8 M32 50 H52 M32 62 H52 M32 74 H52 ' + arc(60, 52, 16, -40, 40, 10) + arc(60, 52, 30, -40, 40, 10) },
  // Airband: a control tower, its cab and the call going out from its mast
  airband: { d: 'M42 92 L45 50 M58 92 L55 50 M34 92 H66 M30 50 H70 L64 32 H36 Z M40 41 H60 M50 32 V16 ' + arc(50, 16, 12, -60, 0, 10) + arc(50, 16, 12, 180, 240, 10) + arc(50, 16, 22, -55, -5, 10) + arc(50, 16, 22, 185, 235, 10) },
  // Military: three rank chevrons under the call going out
  military: { d: 'M18 50 L50 32 L82 50 M18 68 L50 50 L82 68 M18 86 L50 68 L82 86 ' + arc(50, 26, 12, 200, 340, 14) + arc(50, 26, 24, 210, 330, 12) },
  // CB: the same handheld radio, a transceiver on a channel
  cb: { d: 'M30 32 H54 Q60 32 60 38 V86 Q60 92 54 92 H30 Q24 92 24 86 V38 Q24 32 30 32 Z M32 32 V8 M32 50 H52 M32 62 H52 M32 74 H52 ' + arc(60, 52, 16, -40, 40, 10) + arc(60, 52, 30, -40, 40, 10) },
  // GMRS: a family handheld, its stubby antenna and a channel readout over the speaker
  gmrs: { d: 'M30 30 H62 Q68 30 68 36 V86 Q68 92 62 92 H30 Q24 92 24 86 V36 Q24 30 30 30 Z M34 30 V14 M32 40 H60 V52 H32 Z M34 64 H58 M34 74 H58 M34 84 H58 ' + arc(68, 44, 14, -40, 40, 10) },
  vdl2: { d: 'M16 30 H84 Q90 30 90 36 V72 Q90 78 84 78 H16 Q10 78 10 72 V36 Q10 30 16 30 Z M22 66 L36 44 L50 60 L64 40 L78 56 M50 6 L50 20 M38 14 L62 14' },
  hfdl: { d: 'M16 30 H84 Q90 30 90 36 V72 Q90 78 84 78 H16 Q10 78 10 72 V36 Q10 30 16 30 Z M22 66 L36 44 L50 60 L64 40 L78 56 M50 6 L50 20 M38 14 L62 14' },
  acars: { d: 'M16 30 H84 Q90 30 90 36 V72 Q90 78 84 78 H16 Q10 78 10 72 V36 Q10 30 16 30 Z M10 32 L50 56 L90 32 M50 6 L50 20 M38 14 L62 14' },
  // a spectrum peak over a baseline, a marker chevron over it: a bench analyzer's screen
  spectrum: { d: 'M8 86 H92 M8 78 L26 76 L34 72 L40 60 L46 28 L50 18 L54 28 L60 60 L66 72 L74 76 L92 78 M42 4 L50 11 L58 4' },
  // a pulse train over a baseline: what a captured burst looks like once it is sliced
  analyzer: { d: 'M8 70 H22 V32 H36 V70 H46 V32 H54 V70 H66 V32 H84 V70 H92 M8 86 H92' },
  // an eye diagram: the traces crossing at the two symbol edges, open between them, the sample point in the middle
  liveeye: { d: 'M18 50 Q26 24 40 24 H60 Q74 24 82 50 M18 50 Q26 76 40 76 H60 Q74 76 82 50 M4 24 Q12 24 18 50 M4 76 Q12 76 18 50 M96 24 Q88 24 82 50 M96 76 Q88 76 82 50', dot: [50, 50, 5] },
  lookingglass: { d: 'M61 61 L90 90 ' + wave(28, 56, 42, -12, 10, 1.1), circles: [[42, 42, 26]] },
  search: { d: 'M50 8 L50 30 M50 70 L50 92 M8 50 L30 50 M70 50 L92 50', circles: [[50, 50, 30]], dot: [50, 50, 5] },
  capture: { d: '', circles: [[50, 50, 36]], dot: [50, 50, 20] },
  // two arrows passing each other: sending and receiving at once
  duplex: { d: 'M10 34 H84 M70 20 L84 34 L70 48 M90 66 H16 M30 52 L16 66 L30 80' },
  // echoes spreading from an antenna: the Doppler radar
  doppler: { d: 'M28 60 A28 28 0 0 1 72 60 M12 46 A46 46 0 0 1 88 46 M50 88 L50 68', dot: [50, 88, 5] },
  // a sine turning into a square wave on a baseline: the signal generator
  siggen: { d: 'M8 50 C16 18 26 18 34 50 S52 82 60 50 M60 50 V22 H74 V78 H88 V50 M8 90 H92', dot: [60, 50, 4] },
  troll: { d: 'M20 76 H80 M24 76 L18 40 L34 58 L50 34 L66 58 L82 40 L76 76', circles: [[18, 40, 4], [50, 34, 4], [82, 40, 4]] },
  transmit: { d: 'M50 58 L50 92 M30 92 H70 ' + arc(50, 42, 16, -140, -40) + arc(50, 42, 28, -150, -30) + arc(50, 42, 40, -155, -25), dot: [50, 42, 4] },
  // a chip with its pins and a down arrow: firmware going onto the flash
  fq: { d: 'M61 61 L82 82', circles: [[44, 44, 24]] },
  firmware: { d: 'M28 28 H72 V72 H28 Z M38 18 V28 M50 18 V28 M62 18 V28 M38 72 V82 M50 72 V82 M62 72 V82 M18 38 H28 M18 50 H28 M18 62 H28 M72 38 H82 M72 50 H82 M72 62 H82 M50 38 V60 M42 52 L50 60 L58 52' },
  settings: { d: Array.from({ length: 8 }, (_, k) => { const a = k * 45 * Math.PI / 180; return `M${(50 + 28 * Math.cos(a)).toFixed(1)} ${(50 + 28 * Math.sin(a)).toFixed(1)} L${(50 + 40 * Math.cos(a)).toFixed(1)} ${(50 + 40 * Math.sin(a)).toFixed(1)}`; }).join(' '), circles: [[50, 50, 16], [50, 50, 28]] },
};

export function glyph(id: string, color: string, size = 36): string {
  const g = PATHS[id] ?? PATHS.capture;
  const circles = (g.circles ?? []).map(([cx, cy, r]) => `<circle cx="${cx}" cy="${cy}" r="${r}" fill="none" stroke="${color}" stroke-width="7"/>`).join('');
  const dot = g.dot ? `<circle cx="${g.dot[0]}" cy="${g.dot[1]}" r="${g.dot[2] + 2}" fill="${color}"/>` : '';
  return `<svg class="glyph" width="${size}" height="${size}" viewBox="0 0 100 100" aria-hidden="true"><path d="${g.d}" fill="none" stroke="${color}" stroke-width="7" stroke-linecap="round" stroke-linejoin="round"/>${circles}${dot}</svg>`;
}
