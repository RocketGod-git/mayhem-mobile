/**
 * When the app may read the location, and what an app that wants it shows instead. Nothing here touches the page,
 * so it loads in Node for the tests.
 */

/** What the browser's Permissions API says about geolocation; 'unknown' where the API is missing or fails. */
export type GeoPerm = 'granted' | 'prompt' | 'denied' | 'unknown';

/**
 * What an app that wants the location does on opening:
 * 'read' reads it now (already allowed, so the browser asks nothing),
 * 'ask' shows the card with its "Use my location" button,
 * 'blocked' shows the card saying the browser blocks location for this site,
 * 'none' shows nothing (no geolocation in this browser, a position already known, or "Not now" picked for this app).
 */
export type GeoStep = 'read' | 'ask' | 'blocked' | 'none';

export function geoStep(s: { api: boolean; perm: GeoPerm; known: boolean; notNow: boolean }): GeoStep {
  if (!s.api) return 'none';
  if (s.perm === 'granted') return 'read';
  if (s.known || s.notNow) return 'none';
  return s.perm === 'denied' ? 'blocked' : 'ask';
}

export function canUseCaptureLocation(app: string | null, perm: GeoPerm): boolean {
  return app === 'protopirate' && perm === 'granted';
}

/** Why each app wants the position and what happens to it, one or two sentences shown on its card. */
export const GEO_WHY: Record<string, string> = {
  adsb: 'Flights uses your position to place aircraft from a single position message, center the map and show how far each aircraft is. It stays on this device.',
  uat: 'Flight UAT uses your position to center the map and show how far each aircraft and airport is. It stays on this device.',
  acars: 'Flight Msgs uses your position to center the map and drop aircraft positions that cannot be right. It stays on this device.',
  vdl2: 'Flight Msgs uses your position to center the map and drop aircraft positions that cannot be right. It stays on this device.',
  hfdl: 'Flight Msgs uses your position to pick the HFDL ground stations you can hear and to center the map. It stays on this device.',
  ais: 'Ships uses your position to center the map and show how far each ship is. It stays on this device.',
  aprs: 'Ham Map uses your position to center the map and show how far each station is. It stays on this device.',
  airband: 'Airband uses your position to find the airports near you and name their channels. It downloads airport data for the one-degree squares around you (about 100 km) from rocketgod.dev, and your exact position stays on this device.',
  military: 'Military uses your position to name the UHF channels of the airfields near you. It downloads airfield data for the one-degree squares around you (about 100 km) from rocketgod.dev, and your exact position stays on this device.',
  fleet: 'Dispatch uses your position to name the agencies near you, place unit position reports and center the map. It downloads license data for the one-degree squares around you (about 100 km) from rocketgod.dev, and your exact position stays on this device.',
  hd: 'HD Radio uses your position to center the traffic and weather maps and show how far the station is. It stays on this device.',
  cell: 'Cell uses your position to pick the cell bands used in your region and show whether you are inside an alert area. It stays on this device.',
  sat: 'Satellites uses your position to work out passes, look angles and Doppler, and to sort satellites by what is overhead. It stays on this device.',
  sondes: 'Weather Balloons uses your position to list launch sites near you and show how far each balloon is. To find balloons in the air near you, it sends your position (to about 10 m) to SondeHub once, and again after you move about 1 km.',
};

/** The apps that picked "Not now", as kept in storage (a JSON list of app ids). */
export function readNotNow(raw: string | null): Set<string> {
  try { const v: unknown = JSON.parse(raw ?? '[]'); return new Set(Array.isArray(v) ? v.filter((x): x is string => typeof x === 'string') : []); } catch { return new Set(); }
}
export function writeNotNow(set: Set<string>, app: string, on: boolean): string {
  const next = new Set(set);
  if (on) next.add(app); else next.delete(app);
  return JSON.stringify([...next].sort());
}

/** The card's line when the browser gave no position: what failed, and where it is changed. */
export function geoFailText(code: number): string {
  if (code === 1) return 'Location was not allowed. Your browser\'s site settings control it.';
  if (code === 3) return 'Finding your position took too long. Try again, or check location in your browser\'s site settings.';
  return 'Your device could not find its position. Check that location is on, and allowed in your browser\'s site settings.';
}
export const GEO_BLOCKED_TEXT = 'Location is blocked for this site. Your browser\'s site settings control it.';
export const geoRoughText = (km: number) => `Your browser gave only an approximate position (about ${km} km), so it is not used. Allow precise location in your browser's site settings.`;

/** The parts of `navigator` this uses, so the tests can give a stand-in. */
export interface GeoNav {
  geolocation?: Pick<Geolocation, 'getCurrentPosition'>;
  permissions?: Pick<Permissions, 'query'>;
  userActivation?: { isActive: boolean };
}

/**
 * The only place the app reads the location. Without permission already granted it reads only for a tap: [tapped]
 * from the caller, checked against the browser's own record of a recent tap where it keeps one. Returns whether it read.
 */
export function geoRead(nav: GeoNav, perm: GeoPerm, tapped: boolean, ok: PositionCallback, fail: PositionErrorCallback, opts: PositionOptions): boolean {
  if (!nav.geolocation) return false;
  const tap = tapped && (nav.userActivation ? nav.userActivation.isActive : true);
  if (perm !== 'granted' && !tap) return false;
  nav.geolocation.getCurrentPosition(ok, fail, opts);
  return true;
}

/** The permission state now, and on every change after. Missing or failing API: 'unknown', once. */
export async function watchGeoPerm(nav: GeoNav, onChange: (p: GeoPerm) => void): Promise<GeoPerm> {
  const norm = (s: string): GeoPerm => s === 'granted' || s === 'prompt' || s === 'denied' ? s : 'unknown';
  if (!nav.permissions) return 'unknown';
  try {
    const st = await nav.permissions.query({ name: 'geolocation' as PermissionName });
    st.onchange = () => onChange(norm(st.state));
    return norm(st.state);
  } catch { return 'unknown'; }
}
