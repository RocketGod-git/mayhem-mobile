/**
 * Every utility-meter reading, whichever receiver heard it, put into one shape for the Utility Meters app: who made
 * the meter, what it measures, its register and the unit that register counts in (where the frame says), and every
 * other field the frame carries, named in plain words. The readings come from the rtl_433 meter decoders (run on each
 * burst the meter finder isolates) and from the app's own chip-level ERT / R900 receiver, which hands its packets to
 * the same decoders so both paths read the same fields.
 */
import type { R433Data } from './r433/device.js';

export interface MeterReading {
  /** The card this reading belongs to: protocol family and meter id. */
  key: string;
  /** The meter id as shown. */
  id: string;
  /** A numeric form of the id, for sorting and the existing device table. */
  num: number;
  protocol: string;
  maker: string;
  /** electric, gas, water, heat, or what the frame names. */
  commodity: string;
  /** The main register, or null when the frame has none. */
  cons: number | null;
  /** What the register counts in, when the frame says; '' for a bare register count. */
  unit: string;
  fields: [string, string][];
  /** The interval history some meters send (Itron IDM), oldest last as sent. */
  intervals: number[] | null;
  intervalNote: string;
  /** The interval counter that ticks with each new interval (IDM), to work out the interval length. */
  intervalCount: number | null;
  /** The frame as received, hex. */
  raw: string;
}

/** ERT type nibble to commodity (rtl_433's table; the values were assigned over decades of product lines). */
export function ertCommodity(t: number): string {
  switch (t & 0x0f) {
    case 4: case 5: case 7: case 8: return 'electric';
    case 0: case 1: case 2: case 9: case 12: return 'gas';
    case 3: case 11: case 13: return 'water';
    default: return 'unknown';
  }
}

/** R900 "days" bands: no use, leak. */
const R900_DAYS = ['none', '1-2 days', '3-7 days', '8-14 days', '15-21 days', '22-34 days', '35 days or more', 'code 7'];
const REGISTER_NOTE = 'register count (the utility holds the multiplier, so the unit is not on the air)';

const str = (v: unknown) => Array.isArray(v) ? v.join(' ') : String(v);
const yes = (v: unknown) => Number(v) ? 'yes' : 'no';
const hexId = (v: unknown) => typeof v === 'number' ? v.toString(16).toUpperCase() : String(v);
/** A key as the detail panel shows it: ApplicationVersion -> APPLICATION VERSION, last_yr_heating -> LAST YR HEATING. */
export function fieldName(k: string): string {
  return k.replace(/_/g, ' ').replace(/([a-z])([A-Z])/g, '$1 $2').replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2').toUpperCase();
}
const HIDDEN = new Set(['model', 'type', 'mic', 'protocol', 'raw', 'id']);

/** A rtl_433 meter decoder's reading in the app's shape. Null for a model this app does not treat as a meter. */
export function meterReading(d: R433Data): MeterReading | null {
  const model = d.model;
  const f: [string, string][] = [];
  const used = new Set<string>();
  const put = (name: string, key: string | null, value?: string) => {
    if (key) { if (d[key] === undefined) return; used.add(key); }
    f.push([name, value ?? (key ? str(d[key]) : '')]);
  };
  let protocol = model, maker = '', commodity = 'unknown', cons: number | null = null, unit = '', family = model;
  let intervals: number[] | null = null, intervalNote = '', intervalCount: number | null = null;
  const id = d.id !== undefined ? String(d.id) : '';
  switch (model) {
    case 'ERT-SCM': {
      protocol = 'Itron ERT SCM'; maker = 'Itron'; family = 'ert';
      commodity = ertCommodity(Number(d.ert_type)); cons = Number(d.consumption_data); used.add('consumption_data');
      put('ERT TYPE', 'ert_type', `${d.ert_type} (${commodity})`);
      put('PHYSICAL TAMPER', 'physical_tamper', `${d.physical_tamper}${Number(d.physical_tamper) ? ' (the meter has been moved or opened)' : ' (none)'}`);
      put('ENCODER TAMPER', 'encoder_tamper', `${d.encoder_tamper}${Number(d.encoder_tamper) ? ' (the register encoder reported tampering)' : ' (none)'}`);
      unit = '';
      break;
    }
    case 'SCMplus': {
      protocol = 'Itron ERT SCM+'; maker = 'Itron'; family = 'ert';
      commodity = String(d.MeterType ?? 'unknown').toLowerCase(); cons = Number(d.Consumption); used.add('Consumption'); used.add('MeterType');
      put('ENDPOINT TYPE', 'EndpointType', `${d.EndpointType} (${commodity})`);
      put('PROTOCOL ID', 'ProtocolID');
      put('TAMPER FLAGS', 'Tamper');
      put('PACKET CRC', 'PacketCRC');
      used.add('EndpointID');
      break;
    }
    case 'IDM': case 'NETIDM': {
      const net = model === 'NETIDM';
      protocol = net ? 'Itron ERT IDM (net meter)' : 'Itron ERT IDM'; maker = 'Itron'; family = 'ert';
      commodity = String(d.MeterType ?? 'unknown').toLowerCase(); used.add('MeterType');
      cons = Number(net ? d.LastConsumptionNet : d.LastConsumptionCount); used.add(net ? 'LastConsumptionNet' : 'LastConsumptionCount');
      put('ERT TYPE', 'ERTType', `${d.ERTType} (${commodity})`);
      used.add('ERTSerialNumber');
      put('PACKET TYPE', 'PacketTypeID'); put('PACKET LENGTH', 'PacketLength'); put('APPLICATION VERSION', 'ApplicationVersion');
      put('INTERVAL COUNTER', 'ConsumptionIntervalCount', `${d.ConsumptionIntervalCount} (steps once each interval, wraps at 255)`);
      put('PROGRAMMING STATE', 'ModuleProgrammingState');
      put('TAMPER COUNTERS', 'TamperCounters');
      if (net) {
        put('LAST GENERATION COUNT', 'LastGenerationCount', `${d.LastGenerationCount} (energy sent back to the grid)`);
        put('UNKNOWN 1', 'Unknown_field_1'); put('UNKNOWN 2', 'Unknown_field_2');
      } else {
        put('ASYNCHRONOUS COUNTERS', 'AsynchronousCounters');
        put('POWER OUTAGE FLAGS', 'PowerOutageFlags');
      }
      put('TRANSMIT TIME OFFSET', 'TransmitTimeOffset');
      put('METER ID CRC', 'MeterIdCRC'); put('PACKET CRC', 'PacketCRC');
      intervalCount = Number(d.ConsumptionIntervalCount);
      if (Array.isArray(d.DifferentialConsumptionIntervals)) {
        intervals = (d.DifferentialConsumptionIntervals as number[]).slice();
        intervalNote = `${intervals.length} intervals of use, newest first (${net ? '14' : '9'}-bit counts per interval)`;
        used.add('DifferentialConsumptionIntervals');
      }
      break;
    }
    case 'Neptune-R900': case 'Neptune-R900BCD': {
      protocol = 'Neptune R900'; maker = 'Neptune'; family = 'r900'; commodity = 'water';
      cons = Number(d.consumption); used.add('consumption');
      if (model === 'Neptune-R900BCD') put('REGISTER', null, 'packed decimal (T-10 and similar)');
      put('LEAK', 'leak', `${R900_DAYS[Number(d.leak) & 7]} of leaking in the last 35 days`);
      put('LEAKING NOW', 'leaknow', ['no', 'intermittent in the last 24 h', 'continuous: water used in every 15-minute interval of the last 24 h', 'code 3'][Number(d.leaknow) & 3]);
      put('BACKFLOW', 'backflow', `${['none', 'low', 'high', 'code 3'][Number(d.backflow) & 3]} (last 35 days)`);
      put('NO USE', 'nouse', `${R900_DAYS[Number(d.nouse) & 7]} without use in the last 35 days`);
      put('METER TYPE', 'metertype');
      put('UNKNOWN', null, `${d.unkn1} · ${d.unkn2} · ${d.extra}`); used.add('unkn1'); used.add('unkn2'); used.add('extra');
      break;
    }
    case 'Badger-ORION': {
      protocol = 'Badger ORION'; maker = 'Badger Meter'; family = 'orion'; commodity = 'water';
      cons = Number(d.volume_gal); unit = 'gal'; used.add('volume_gal');
      put('FLAGS 1', 'flags_1'); put('FLAGS 2', 'flags_2');
      break;
    }
    case 'Orion-Endpoint': {
      protocol = 'Badger ORION endpoint'; maker = 'Badger Meter'; family = 'orionep'; commodity = 'water';
      cons = Number(d.reading); used.add('reading');
      put('ENDPOINT MODEL', 'endpoint_model');
      put('LEAKING', 'leaking', yes(d.leaking));
      put('DAILY READING', 'daily_reading');
      put('FLAGS 1', 'flags_1', hexId(d.flags_1)); put('FLAGS 2', 'flags_2', hexId(d.flags_2));
      break;
    }
    case 'AradMsMeter-Dialog3G': {
      protocol = 'Arad / Master Meter Dialog3G'; maker = 'Master Meter'; family = 'dialog3g'; commodity = 'water';
      cons = Number(d.volume); unit = String(d.unit ?? ''); used.add('volume'); used.add('unit');
      put('LEAKING', 'leaking', yes(d.leaking));
      put('GEAR', 'gear', `${d.gear} ${unit} a count`);
      put('UID', 'uid'); put('FLAGS 1', 'flags1'); put('FLAGS 2', 'flags2');
      put('BITS CORRECTED', 'corrections');
      break;
    }
    case 'ApatorMetra-ERM30': case 'ApatorMetra-EITN30': {
      const heat = model.endsWith('EITN30');
      protocol = heat ? 'Apator Metra E-ITN 30' : 'Apator Metra E-RM 30'; maker = 'Apator'; family = 'apator';
      commodity = heat ? 'heat' : 'water';
      if (heat) { cons = Number(d.current_heating); used.add('current_heating'); put('LAST YEAR', 'last_yr_heating'); unit = 'units'; }
      else { cons = Number(d.volume_m3); unit = 'm³'; used.add('volume_m3'); }
      put('DATE', 'date');
      break;
    }
    case 'Wireless-MBus': case 'KNX-RF': {
      protocol = model === 'KNX-RF' ? 'KNX-RF' : `Wireless M-Bus mode ${d.mode ?? '?'}`;
      maker = String(d.manufacturer ?? ''); family = 'wmbus';
      const t = String(d.device_type_string ?? '').toLowerCase();
      commodity = /electric/.test(t) ? 'electric' : /gas/.test(t) ? 'gas' : /water/.test(t) ? 'water' : /heat|cooling|steam/.test(t) ? 'heat' : t || 'unknown';
      put('MANUFACTURER', 'manufacturer', `${d.manufacturer ?? ''}`);
      put('DEVICE TYPE', 'device_type', `${d.device_type} (${d.device_type_string || 'unlisted'})`); used.add('device_type_string');
      put('VERSION', 'version');
      if (Number(d.payload_encrypted)) put('PAYLOAD', 'payload_encrypted', 'encrypted (AES with the meter\'s own key): not read');
      if (Array.isArray(d.records)) {
        used.add('records');
        for (const r of d.records as string[]) {
          const i = r.indexOf(': ');
          f.push([r.slice(0, i).toUpperCase(), r.slice(i + 2)]);
          // the first plain volume or energy record is the register
          if (cons === null && /^(Volume|Energy|Heat cost allocator units)(:| \(tariff)/.test(r) && !/stored/.test(r)) {
            const m = /: (-?[0-9.]+) ?(.*)$/.exec(r);
            if (m) { cons = Number(m[1]); unit = m[2]; }
          }
        }
      }
      break;
    }
    case 'RADIAN': {
      protocol = 'RADIAN'; maker = 'Itron / Sappel'; family = 'radian';
      break;
    }
    default: return null;
  }
  for (const [k, v] of Object.entries(d)) if (!HIDDEN.has(k) && !used.has(k) && v !== undefined && v !== '') f.push([fieldName(k), str(v)]);
  if (cons !== null && !unit) f.unshift(['UNITS', REGISTER_NOTE]);
  const raw = typeof d.raw === 'string' ? d.raw : '';
  let num = Number(id);
  if (!Number.isFinite(num)) { num = 0; for (const c of id) num = (num * 31 + c.charCodeAt(0)) >>> 0; }
  return { key: `${family}/${id}`, id, num: num >>> 0, protocol, maker, commodity, cons: cons !== null && Number.isFinite(cons) ? cons : null, unit, fields: f, intervals, intervalNote, intervalCount, raw };
}

/**
 * The rtl_433 meter protocols the Utility Meters app runs on every burst. Gridstream and Neptune R900 have their own
 * receivers there (Gridstream's reads more of the frame; R900's checks the Reed-Solomon parity rtl_433 skips).
 */
export const METER_PROTOCOLS = [
  149, 154, 160, 161,          // Itron ERT SCM, SCM+, IDM, NetIDM
  223, 282, 290,               // Badger ORION, ORION endpoint (2014, 2020)
  260,                         // Arad / Master Meter Dialog3G
  104, 105, 238, 106, 107,     // wireless M-Bus modes C/T, S, T downlink, R, F
  277, 296,                    // Apator Metra water, heat
  379,                         // RADIAN
];
