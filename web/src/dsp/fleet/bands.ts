/**
 * Dispatch's bands: the land mobile bands its AUTO steps through and a listener can pick, by region. No DOM.
 *
 * Every one is a business, public safety or federal band; none is a ham band (Repeaters has those), so AUTO never
 * visits one: 144 to 148 MHz is left out of VHF, and in North America 420 to 450 MHz (70 cm) is left out of what the
 * rest of the world calls TETRA's 380 to 430 MHz. There, 380 to 420 MHz is federal (406.1 to 420 MHz federal land
 * mobile, much of it P25) and is named so. 136 to 144 MHz is federal and land mobile too, and 220 to 222 MHz is land
 * mobile (narrowband business, and rail) in North America only.
 */

/** [id, the name shown with the span, low Hz, high Hz, the button's label]. */
export type FleetBand = [string, string, number, number, string];

const COMMON_LO: FleetBand[] = [
  ['VHF136', 'VHF 136–144', 136_000_000, 144_000_000, 'VHF LO'],
  ['VHF', 'VHF 148–174', 148_000_000, 174_000_000, 'VHF'],
];
const COMMON_HI: FleetBand[] = [
  ['UHF', 'UHF 450–470', 450_000_000, 470_000_000, 'UHF'], ['TBAND', 'T-BAND 470–512', 470_000_000, 512_000_000, 'T-BAND'],
  ['700', '700 769–775', 769_000_000, 775_000_000, '700'], ['800', '800 851–869', 851_000_000, 869_000_000, '800'], ['900', '900 935–941', 935_000_000, 941_000_000, '900'],
];
/** North America: 220 MHz land mobile, and 380 to 420 MHz as the federal band it is there. */
export const FLEET_BANDS_NA: FleetBand[] = [...COMMON_LO, ['220', '220 220–222', 220_000_000, 222_000_000, '220'], ['FED', 'FEDERAL 380–420', 380_000_000, 420_000_000, 'FEDERAL'], ...COMMON_HI];
/** Elsewhere: TETRA's 380 to 430 MHz (70 cm is 430 to 440 MHz there). */
export const FLEET_BANDS_WORLD: FleetBand[] = [...COMMON_LO, ['TETRA', 'TETRA 380–430', 380_000_000, 430_000_000, 'TETRA'], ...COMMON_HI];

const NA_ZONES = /^America\/(New_York|Detroit|Kentucky\/|Indiana\/|Chicago|Menominee|North_Dakota\/|Denver|Boise|Phoenix|Los_Angeles|Anchorage|Juneau|Sitka|Metlakatla|Yakutat|Nome|Adak|Puerto_Rico|St_Thomas|Toronto|Montreal|Vancouver|Edmonton|Winnipeg|Regina|Halifax|St_Johns|Moncton|Glace_Bay|Goose_Bay|Whitehorse|Dawson|Yellowknife|Iqaluit|Rankin_Inlet|Resolute|Cambridge_Bay|Swift_Current|Atikokan|Creston|Dawson_Creek|Fort_Nelson|Inuvik|Thunder_Bay|Nipigon|Rainy_River|Pangnirtung)/;
/** Whether a time zone is in the United States or Canada (their band plans put 380 to 420 MHz federal). */
export function northAmericaZone(zone: string): boolean { return /^(US|Canada)\//.test(zone) || zone === 'Pacific/Honolulu' || zone === 'Pacific/Guam' || NA_ZONES.test(zone); }
export function fleetBandsFor(zone: string): FleetBand[] { return northAmericaZone(zone) ? FLEET_BANDS_NA : FLEET_BANDS_WORLD; }

/**
 * The VHF and UHF ham bands Dispatch keeps out of: the US plan in North America (Repeaters' own), and where 70 cm is
 * 430 to 440 MHz elsewhere (ITU Regions 1 and 3; 144 to 148 MHz covers the 2 m band of every region).
 */
export const HAM_NA: [number, number][] = [[28_000_000, 29_700_000], [50_000_000, 54_000_000], [144_000_000, 148_000_000], [222_000_000, 225_000_000], [420_000_000, 450_000_000], [902_000_000, 928_000_000], [1_240_000_000, 1_300_000_000]];
export const HAM_WORLD: [number, number][] = [[28_000_000, 29_700_000], [50_000_000, 54_000_000], [144_000_000, 148_000_000], [430_000_000, 440_000_000], [1_240_000_000, 1_300_000_000]];
export const inHamBand = (hz: number, na: boolean) => (na ? HAM_NA : HAM_WORLD).some(([lo, hi]) => hz >= lo && hz <= hi);

/**
 * The band the receiver is on: the one of the window it was sent to when the center is within 2 MHz of it, else the
 * band holding the center, else the nearest one within 2 MHz. (The first band within 2 MHz of the center used to win,
 * so a window at the bottom of T-band showed as UHF, and one at the top of VHF LO as VHF.)
 */
export function fleetBandAt(bands: FleetBand[], hz: number, windowBand = ''): FleetBand | undefined {
  const near = (b: FleetBand) => hz >= b[2] - 2e6 && hz <= b[3] + 2e6;
  const w = windowBand ? bands.find(b => b[0] === windowBand) : undefined;
  if (w && near(w)) return w;
  const inside = bands.find(b => hz >= b[2] && hz <= b[3]); if (inside) return inside;
  let best: FleetBand | undefined, d = Infinity;
  for (const b of bands) { const e = hz < b[2] ? b[2] - hz : hz - b[3]; if (e <= 2e6 && e < d) { d = e; best = b; } }
  return best ?? w;
}
