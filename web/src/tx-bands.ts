// same table as the Android core/TxBands.kt: testdata/vectors/tx-bands.json holds both to it. loHz is in a band, hiHz is not.
export interface TxBand { name: string; loHz: number; hiHz: number }

const M = 1_000_000;
const band = (name: string, lo: number, hi: number): TxBand => ({ name, loHz: Math.round(lo * M), hiHz: Math.round(hi * M) });

// the narrow emergency bands come before the bands that contain them, so the error names the narrow one
export const TX_BLOCKED: readonly TxBand[] = [
  band('121.5 MHz emergency', 121.4, 121.6),
  band('243 MHz emergency', 242.9, 243.1),
  band('aviation VHF', 108, 137),
  band('406 MHz beacons', 406, 406.1),
  band('1030 MHz SSR', 1025, 1035),
  band('1090 MHz ADS-B', 1085, 1095),
  band('GNSS L5/E5', 1164, 1215),
  band('GNSS L2/G2', 1215, 1240),
  band('GNSS L1/E1/G1', 1559, 1610),
  band('cell downlink B71', 617, 652),
  band('cell downlink B12/B13/B17', 729, 756),
  band('cell downlink B14/B20/B28', 758, 821),
  // band 5 starts at 869 MHz: 869-870 stays open for the 868/869 MHz LoRa sub-bands (Meshtastic EU, RU, PH)
  band('cell downlink B5', 870, 894),
  // band 8 starts at 925 MHz: 925-928 stays open for the 902-928 MHz ISM band (US LoRa, 33 cm)
  band('cell downlink B8', 928, 960),
  band('cell downlink B3', 1805, 1880),
  band('cell downlink B2/B25', 1930, 1995),
  band('cell downlink B1/B4/B66', 2110, 2200),
  band('cell downlink B7', 2620, 2690),
];

/** The first protected band that the span loHz..hiHz touches, or null. A single frequency is a span of zero width. */
export function blockedBand(loHz: number, hiHz = loHz): TxBand | null {
  for (const b of TX_BLOCKED) if (loHz < b.hiHz && hiHz >= b.loHz) return b;
  return null;
}

export const blockedMessage = (b: TxBand): string => `blocked: ${b.name}. Allow protected bands in Settings`;
