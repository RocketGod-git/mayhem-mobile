/**
 * The HFDL ground stations: our own table of the public facts every station broadcasts in the HFDL system table
 * (version 52): its ID, where it is and its frequencies (kHz, assigned USB frequency), in the system table's order.
 * The order matters: a squitter says which of a station's frequencies are in use as a bit mask over that order.
 *
 * Kolkata is not in the system table the stations broadcast now, so it is not listed (a frame from an unknown ID
 * shows as GS and its number).
 */
export const HFDL_TABLE_VERSION = 52;

export interface HfdlStation { id: number; name: string; short: string; lat: number; lon: number; khz: number[] }

export const HFDL_STATIONS: HfdlStation[] = [
  { id: 1, name: 'San Francisco, California', short: 'San Francisco', lat: 38.385, lon: -121.760, khz: [21934, 17919, 13276, 11327, 10081, 8927, 6559, 5508] },
  { id: 2, name: 'Molokai, Hawaii', short: 'Molokai', lat: 21.184, lon: -157.187, khz: [21937, 17919, 13324, 13312, 13276, 11348, 11312, 10027, 8936, 8912, 6565, 5514] },
  { id: 3, name: 'Reykjavik, Iceland', short: 'Reykjavik', lat: 63.847, lon: -22.456, khz: [17985, 15025, 11184, 8977, 6712, 5720, 3900] },
  { id: 4, name: 'Riverhead, New York', short: 'Riverhead', lat: 40.882, lon: -72.638, khz: [21931, 17919, 13276, 11387, 8912, 6661, 5652] },
  { id: 5, name: 'Auckland, New Zealand', short: 'Auckland', lat: -37.016, lon: 174.810, khz: [17916, 13351, 10084, 8921, 6535, 5583] },
  { id: 6, name: 'Hat Yai, Thailand', short: 'Hat Yai', lat: 6.938, lon: 100.388, khz: [21949, 17928, 13270, 10066, 8825, 6535, 5655] },
  { id: 7, name: 'Shannon, Ireland', short: 'Shannon', lat: 52.744, lon: -8.927, khz: [11384, 10081, 8942, 8843, 6532, 5547, 3455, 2998] },
  { id: 8, name: 'Johannesburg, South Africa', short: 'Johannesburg', lat: -26.130, lon: 28.206, khz: [21949, 17922, 13321, 11321, 8834, 5529, 4681, 3016] },
  { id: 9, name: 'Barrow, Alaska', short: 'Barrow', lat: 71.258, lon: -156.577, khz: [21937, 21928, 17934, 17919, 11354, 10093, 10027, 8936, 8927, 6646, 5544, 5538, 5529, 4687, 4654, 3497, 3007, 2992, 2944] },
  { id: 10, name: 'Muan, South Korea', short: 'Muan', lat: 35.032, lon: 126.239, khz: [21931, 17958, 13342, 10060, 8939, 6619, 5502, 2941] },
  { id: 11, name: 'Albrook, Panama', short: 'Albrook', lat: 9.085, lon: -79.374, khz: [17901, 13264, 10063, 8894, 6589, 5589] },
  { id: 13, name: 'Santa Cruz, Bolivia', short: 'Santa Cruz', lat: -17.671, lon: -63.157, khz: [21997, 17916, 13315, 11318, 8957, 6628, 4660] },
  { id: 14, name: 'Krasnoyarsk, Russia', short: 'Krasnoyarsk', lat: 56.153, lon: 92.583, khz: [21990, 17912, 13321, 10087, 8886, 6596, 5622] },
  { id: 15, name: 'Al Muharraq, Bahrain', short: 'Al Muharraq', lat: 26.309, lon: 50.472, khz: [21982, 17967, 13312, 10030, 8885, 6646, 5544, 2986] },
  { id: 16, name: 'Agana, Guam', short: 'Agana', lat: 13.489, lon: 144.828, khz: [21928, 17919, 13312, 11306, 8927, 6652, 5451] },
  { id: 17, name: 'Canarias, Spain', short: 'Canarias', lat: 27.961, lon: -15.406, khz: [21955, 17928, 13303, 11348, 8948, 6529] },
];

const BY_ID = new Map(HFDL_STATIONS.map(s => [s.id, s]));
export const hfdlStation = (id: number): HfdlStation | undefined => BY_ID.get(id);
/** A station's short name, or GS and its number when it is not in the table. */
export const hfdlStationName = (id: number) => BY_ID.get(id)?.short ?? `GS ${id}`;
/** Every HFDL frequency (kHz), each once, lowest first. */
export const HFDL_ALL_KHZ: number[] = [...new Set(HFDL_STATIONS.flatMap(s => s.khz))].sort((a, b) => a - b);
/** The stations that use a frequency (several share some, far apart). */
export const stationsOn = (khz: number) => HFDL_STATIONS.filter(s => s.khz.includes(khz));
/** The frequencies (kHz) a squitter's 20-bit mask names for a station; empty when the station is unknown. */
export function maskKhz(id: number, mask: number): number[] {
  const s = BY_ID.get(id); if (!s) return [];
  return s.khz.filter((_, i) => (mask >> i) & 1);
}
/** The mask over a station's table order for a set of its frequencies (tests and tools). */
export function khzMask(id: number, khz: number[]): number {
  const s = BY_ID.get(id); if (!s) return 0;
  return s.khz.reduce((m, f, i) => (khz.includes(f) ? m | (1 << i) : m), 0);
}
