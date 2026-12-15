/**
 * HAM+ on the page: the channel tiles, the live bar, the conversations as threads, the band timeline, the 24-hour
 * activity map and the log, built from the receiver's snapshot. No state of its own beyond what the page passes in.
 */
import { HP_BANDS, hpBandOf } from './dsp/hamplus/plan.js';
import { serviceTitle } from './bands.js';
import type { HpSnap } from './dsp/hamplus/engine.js';
import type { HpTile, HpTxRow } from './dsp/hamplus/tracker.js';
import { HEAT_SLOTS, cwCallsign } from './dsp/hamplus/tracker.js';
import { MODE_BADGE, codeText, identWho, isDigital, type HamIdent } from './dsp/hamid/ident.js';
import type { HamIdResolver, Resolved } from './dsp/hamid/resolve.js';
import { hasRadio, orDash } from './util/live.js';

/** A station's color, by its letter (A is 0): the same color everywhere it shows. */
export const HP_COLORS = ['#4C8DFF', '#FFAF00', '#3DDC84', '#FF5BD2', '#00D5FF', '#FF7A45', '#B18CFF', '#E8E14A', '#FF5B52', '#52FFB8'];
export const hpColor = (i: number) => i < 0 ? 'var(--muted)' : HP_COLORS[i % HP_COLORS.length];
const esc = (s: string) => s.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]!));

/** 146.52 as 146.520, 442.0125 as 442.0125: at least three decimals, a fourth only when it is there. */
/** MHz as the tiles show it: '146.52', '146.5225', and a 6.25 kHz channel in full, '451.15625'. */
export function hpMhz(hz: number): string { const s = (hz / 1e6).toFixed(hz % 500 ? 5 : 4); return s.endsWith('0') ? s.slice(0, -1) : s; }
export function hpDur(ms: number): string {
  const t = Math.max(0, Math.round(ms / 1000));
  return t < 3600 ? `${Math.floor(t / 60)}:${String(t % 60).padStart(2, '0')}` : `${Math.floor(t / 3600)}:${String(Math.floor(t / 60) % 60).padStart(2, '0')}:${String(t % 60).padStart(2, '0')}`;
}
export const hpAgo = (ms: number) => ms < 2_000 ? 'now' : ms < 60_000 ? `${Math.floor(ms / 1000)} s ago` : ms < 3_600_000 ? `${Math.floor(ms / 60_000)} min ago` : `${Math.floor(ms / 3_600_000)} h ago`;
/** When a channel was last heard, from its last-heard time: 'not heard yet' when it never was (a 0 time is no time). */
export const hpHeard = (now: number, lastMs: number) => lastMs > 0 ? hpAgo(Math.max(0, now - lastMs)) : 'not heard yet';
export const hpClock = (ms: number) => new Date(ms).toTimeString().slice(0, 8);
export const hpTone = (tone: number, dcs: number) => tone > 0 ? `PL ${tone.toFixed(1)}` : dcs > 0 ? `DCS ${String(dcs).padStart(3, '0')}` : '';
/** A tile's name: the CW ID callsign, else the band plan's name for the frequency, else what kind of channel it is. */
export const hpName = (t: HpTile) => t.callsign || t.label || serviceTitle(t.hz) || t.kind || (hpBandOf(t.hz) ? `${hpBandOf(t.hz)!.name.toUpperCase()} FM` : '');
/**
 * How a screen names what it shows, so CB reuses the live bar, the threads, the log and the timeline: a channel's
 * title (HAM+ its frequency, CB its number), a tile's name, and what a transmission carries (HAM+ its tone, CB its mode).
 */
export interface HpNamer { chan(hz: number): string; name(t: HpTile): string; meta(r: HpTxRow): string; waiting(hold: string): string }
export const HAM_NAMER: HpNamer = { chan: hpMhz, name: t => hpName(t), meta: r => hpTone(r.tone, r.dcs), waiting: hold => `${hpMhz(Number(hold))} MHz` };
const pill = (text: string, cls = '') => `<em class="hp-pill ${cls}">${esc(text)}</em>`;

/** What the directories say about a transmission's identity (null without a resolver or an identity). */
export function hpResolve(res: HamIdResolver | null | undefined, id: HamIdent | null, hz: number): Resolved | null {
  return res && id ? res.resolveIdent(id, { hz }) : null;
}
/** A talker as a line names them: the callsign (with the radio ID when both are known), else the alias, else the ID. */
export function hpIdentWho(id: HamIdent, r: Resolved | null = null): string {
  const call = r?.station?.callsign || id.callsign, rid = id.radioId;
  if (call) return rid && String(rid) !== call ? `${call} ${rid}` : call;
  return identWho(id);
}
/** Where a call goes: the talkgroup with its name, the radio called, or the destination the signal names. */
export function hpIdentTarget(id: HamIdent, r: Resolved | null = null): string {
  if (id.mode === 'DMR' || id.mode === 'P25' || id.mode === 'P25P2' || id.mode === 'NXDN') {
    if (!id.tg) return '';
    if (id.group) return `TG ${id.tg}${r?.talkgroup ? ' ' + r.talkgroup : ''}`;
    const c = r?.called?.callsign;
    return `TO ${c ? `${c} ${id.tg}` : id.tg}`;
  }
  const d = id.dest.trim();
  return d && !/^(CQCQCQ|@?ALL|\*+)$/i.test(d) ? `TO ${d}` : '';
}
/**
 * A transmission's identity in one line, for the bubble, the live bar and the log: the mode, who (with their name and
 * place once a directory knows them), the talkgroup or the radio called, the slot and code, the repeater and network
 * the signal names, encryption and an emergency, what it was doing when it carried no voice, and analog signaling.
 */
export function hpIdentLine(id: HamIdent, r: Resolved | null = null): string {
  const parts: string[] = [];
  if (isDigital(id.mode)) parts.push(MODE_BADGE[id.mode] ?? id.mode);
  const who = hpIdentWho(id, r); if (who) parts.push(who);
  const st = r?.station;
  if (st?.name) parts.push([st.name, st.city, st.state].filter(Boolean).join(', '));
  const to = hpIdentTarget(id, r); if (to) parts.push(to);
  if (id.mode === 'DMR' && id.slot) parts.push(`TS ${id.slot}`);
  const code = codeText(id); if (code) parts.push(code);
  if (id.repeater) parts.push(`VIA ${id.repeater}`);
  if (id.network) parts.push(id.network);
  else if (r?.network) parts.push(r.network);
  if (id.encrypted) parts.push('ENCRYPTED');
  if (id.emergency) parts.push('EMERGENCY');
  if (!who && id.activity === 'idle') parts.push('IDLE');
  else if (!who && id.activity === 'data') parts.push('DATA');
  if (id.text) parts.push(`"${id.text}"`);
  for (const l of id.signaling) parts.push(l);
  return parts.join(' · ');
}
/** The mode badge and code a tile shows ('' for analog). */
export const hpModeText = (t: HpTile) => t.mode ? [MODE_BADGE[t.mode] ?? t.mode, t.code >= 0 ? codeText({ mode: t.mode, code: t.code } as HamIdent) : ''].filter(Boolean).join(' · ') : '';

export const HP_SPAN_MS = 600_000;

/**
 * What the head line says the scan is doing: [n] windows, AUTO or one band, AUTO's mode, the window and the seconds
 * left in its turn; and the HAM+ scan's own [phase] (following, staying for a conversation, a look away) with its
 * channel and the seconds left in it.
 */
export function hpScanText(n: number, autoBand: boolean, mode: string, idx: number, left: number, phase = '', hz = 0, phaseLeft = 0): string {
  if (n < 2) return 'WHOLE BAND';
  const a = autoBand ? 'AUTO' : 'SCAN';
  switch (phase) {
    case 'follow': return `FOLLOWING ${hpMhz(hz)} · ${a} PAUSED`;
    case 'live': return `${a} · STAYING FOR THE CONVERSATION ON ${hpMhz(hz)}`;
    case 'hang': case 'home': return `${a} · STAYING FOR THE CONVERSATION ON ${hpMhz(hz)} · ${phaseLeft} s`;
    case 'look': return `${a} · LOOKING AROUND · BACK IN ${phaseLeft} s`;
    case 'visit': return `${a} · EVERY WINDOW IN TURN · ${idx + 1}/${n} · ${phaseLeft} s`;
  }
  switch (mode) {
    case 'hold': return `${a} · HOLDING WHERE THE VOICE IS`;
    case 'survey': return `${a} · FIRST PASS · ${idx + 1}/${n} · NEXT ${left} s`;
    case 'look': return `${a} · LOOKING AROUND · BACK IN ${left} s`;
    default: return `${autoBand ? 'AUTO SCAN' : 'SCAN'} · ${idx + 1}/${n} · NEXT ${left} s`;
  }
}
/**
 * The AUTO tab's label. While AUTO is the band it is also the scan's control: RESUME while a channel is followed (a tap
 * unfollows), SCAN ON while the scan stays for traffic (a tap moves on), else AUTO. With a single band picked it is only
 * the AUTO band, so one tap always selects AUTO.
 */
export function hpAutoLabel(n: number, phase: string, band = 'AUTO'): string {
  if (n < 2 || band !== 'AUTO') return 'AUTO';
  return phase === 'follow' ? 'RESUME' : phase === 'live' || phase === 'hang' || phase === 'home' ? 'SCAN ON' : 'AUTO';
}
/** Every label the AUTO tab can show: the tab keeps the width of the longest, so the row never moves. */
export const HP_AUTO_LABELS = ['AUTO', 'SCAN ON', 'RESUME'];

/** The counters, the span and the scan, and the demodulators in use against what the device keeps up with. */
export function hpHeadHtml(s: HpSnap | null, scan: string): string {
  const c = s?.centerHz ?? 0, band = hpBandOf(c) ?? HP_BANDS.find(b => c >= b.lo - 4e6 && c <= b.hi + 4e6);
  const tiles = s?.tiles ?? [], onAir = s?.stats.onAir ?? 0, nets = tiles.filter(t => t.net).length;
  const cell = (n: string | number, l: string, on = false) => `<div class="${on ? 'on' : ''}"><b>${orDash(n)}</b><small>${l}</small></div>`;
  return `<div class="hp-hl"><b>${band ? esc(band.name.toUpperCase()) : ''}</b>${s && s.rate ? `<span>${(s.spanLo / 1e6).toFixed(3)}–${(s.spanHi / 1e6).toFixed(3)} MHz</span>` : ''}<span class="hp-scan">${esc(scan)}</span></div>`
    + `<div class="hp-stats">${cell(tiles.length, 'CHANNELS')}${cell(onAir, 'ON AIR', onAir > 0 && hasRadio())}${cell(s?.stats.stations ?? 0, 'STATIONS')}${cell(s?.convs.length ?? 0, 'CONVOS')}${cell(nets, 'NETS')}${cell(Math.floor((s?.stats.clipS ?? 0) / 60), 'MIN KEPT')}</div>`
    + (s ? `<div class="hp-cost">demodulating ${s.stats.probes} now · this device keeps up with ${s.stats.cap} at once${s.stats.costMs > 0 ? ` (${Math.round(s.stats.costMs)} ms a channel a second)` : ''} · time machine ${s.stats.clipMB} of ${s.stats.capMB} MB${hpSteadyText(s.stats.steady ?? 0, s.stats.own ?? [])}</div>` : '');
}
/** The carriers open with no voice on them, as the cost line names them ('' when none). */
export const hpSteadyText = (n: number, own: number[] = []) => (n > 0 ? ` · ${n} steady carrier${n === 1 ? '' : 's'} with no voice, not counted` : '')
  + (own.length ? ` · ${own.map(h => (h / 1e6).toFixed(3)).join(', ')} steady, the radio's own` : '');
/**
 * A wideband event on the air (one signal opening many channels at once, see the engine's checkFlood), as the listen
 * line shows it, once: how many channels, from where to where and the tone they share. null when there is none.
 */
export function hpFloodText(f: { channels: number; loHz: number; hiHz: number; tone: number } | null): { head: string; sub: string } | null {
  if (!f) return null;
  return { head: `one signal across ${f.channels} channels`, sub: `${(f.loHz / 1e6).toFixed(3)} to ${(f.hiHz / 1e6).toFixed(3)} MHz${f.tone ? ` · PL ${f.tone.toFixed(1)}` : ' · the same audio'} · shown once, not counted as talk` };
}
/** What the readout's caption counts: the transmissions logged, so it agrees with the channels heard. */
export function hpCountText(s: { tiles: { txs: number }[] } | null): string {
  const n = (s?.tiles ?? []).reduce((a, t) => a + t.txs, 0);
  return n ? `${n} transmission${n === 1 ? '' : 's'} logged` : 'no transmissions logged yet';
}

/** What is heard: ALL or the one followed, and MIX or NEWEST. */
export function hpListenHtml(hold: string, mode: 'mix' | 'newest'): string {
  const on = !!hold;
  return `<div class="fl-listen ${on ? 'on' : ''}"><small>${on ? 'FOLLOWING' : 'HEARING'}</small><b>${on ? hpMhz(Number(hold)) : 'ALL'}</b><span>${on ? 'only this channel is heard' : mode === 'mix' ? 'every channel at once' : 'the newest to key up'}</span>${on ? '<button class="chip" data-hpfollow="">ALL</button>' : ''}</div>`
    + `<div class="seg hp-mode"><button data-hpmode="mix" class="${mode === 'mix' ? 'on' : ''}">MIX</button><button data-hpmode="newest" class="${mode === 'newest' ? 'on' : ''}">NEWEST</button></div>`;
}

/** The live bar: a replay (with STOP), else a short note (a tap with nothing to replay), else what is heard right now, else LISTENING. Always one height. */
export function hpLiveHtml(s: HpSnap | null, now: number, audioOn: boolean, hold: string, note = '', nm: HpNamer = HAM_NAMER, res: HamIdResolver | null = null, connected = true): { cls: string; html: string; col: string } {
  const rp = s?.replay;
  if (note && !rp?.active) return { cls: 'on note', col: 'var(--accent2)', html: `<div class="hp-lb1"><span class="fl-np-l">REPLAY</span><b>${esc(note)}</b></div><div class="hp-lb2"><span class="hp-lbt">a transmission can be replayed as soon as it ends</span></div>` };
  if (rp?.active) {
    const f = Math.min(100, 100 * rp.pos / Math.max(0.1, rp.total));
    return { cls: 'on replay', col: 'var(--accent2)', html: `<div class="hp-lb1"><span class="fl-np-l"><i></i>REPLAYING</span><b>${esc(rp.label)}</b><button class="chip on" data-hpstop="1">STOP</button></div>`
      + `<div class="hp-lb2"><span class="fl-vu"><span><i style="width:${f.toFixed(0)}%"></i></span></span><span class="hp-lbt">${hpDur(rp.pos * 1000)} / ${hpDur(rp.total * 1000)}</span></div>` };
  }
  const heard = s && audioOn ? s.rows.filter(r => r.live && s.playing.includes(String(r.hz))) : [];
  const r = heard.sort((a, b) => b.startMs - a.startMs)[0];
  if (!r) {
    const fl = hpFloodText(s?.flood ?? null);
    if (fl) return { cls: 'on note', col: 'var(--accent2)', html: `<div class="hp-lb1"><span class="fl-np-l">WIDEBAND</span><b>${esc(fl.head)}</b></div><div class="hp-lb2"><span class="hp-lbt">${esc(fl.sub)}</span></div>` };
    if (!connected) return { cls: '', col: 'var(--line)', html: `<div class="hp-lb1"><span class="fl-np-l">NO RADIO</span></div><div class="hp-lb2"><span class="hp-lbt">${!audioOn ? 'audio is off · every channel is still recorded' : ''}</span></div>` };
    return { cls: '', col: 'var(--line)', html: `<div class="hp-lb1"><span class="fl-np-l">LISTENING</span></div><div class="hp-lb2"><span class="hp-lbt">${!audioOn ? 'audio is off · every channel is still recorded' : hold ? `waiting for ${nm.waiting(hold)} to key up` : 'nothing on the air · every channel is heard the moment it keys up'}</span></div>` };
  }
  const t = s!.tiles.find(x => x.hz === r.hz);
  const who = [t ? nm.name(t) : '', r.stationLabel ? `${r.stationLabel} talking` : '', heard.length > 1 ? `+${heard.length - 1} more` : ''].filter(Boolean).join(' · ');
  const meta = [r.ident ? hpIdentLine(r.ident, hpResolve(res, r.ident, r.hz)) : '', nm.meta(r), r.direct ? 'HEARD DIRECT, NEARBY' : '', t?.kind === 'REPEATER' && t.offset ? `REPEATER ${t.offset}` : ''].filter(Boolean).join(' · ');
  const lvl = Math.max(5, Math.min(100, r.peakDb * 2.5));
  const key = t?.key ?? String(r.hz), following = hold === key;
  const acts = `<span class="hp-np-acts">`
    + `<button class="chip ${following ? 'on' : ''}" data-hpfollow="${esc(key)}" title="hold only this channel">${following ? 'FOLLOWING' : 'FOLLOW'}</button>`
    + `<button class="chip" data-hppref="mute:${esc(key)}" title="silence this frequency">MUTE</button>`
    + `<button class="chip" data-hpnext="1" title="skip to the next channel on the air">NEXT ›</button>`
    + `</span>`;
  return { cls: 'on', col: r.color >= 0 ? hpColor(r.color) : 'var(--ok)', html: `<div class="hp-lb1"><span class="fl-np-l"><i></i>NOW PLAYING</span><b>${esc(nm.chan(r.hz))}</b><span class="hp-lbw">${esc(who)}</span><span class="fl-np-d">${hpDur(now - r.startMs)}</span>${acts}</div>`
    + `<div class="hp-lb2"><span class="hp-lbt">${esc(meta)}</span><span class="fl-vu"><span><i style="width:${lvl.toFixed(0)}%"></i></span></span></div>` };
}

/** A sparkline of seconds on the air each minute, the last 30 minutes, newest on the right. */
export function sparkSvg(spark: number[], live: boolean): string {
  const n = Math.max(1, spark.length), top = Math.max(10, ...spark);
  let r = '';
  spark.forEach((v, i) => { if (v > 0) { const h = Math.max(2, 14 * Math.min(1, v / top)); r += `<rect x="${(i * 100 / n + 0.3).toFixed(2)}" y="${(14 - h).toFixed(1)}" width="${(100 / n - 0.6).toFixed(2)}" height="${h.toFixed(1)}" opacity="${(0.45 + 0.55 * i / n).toFixed(2)}"/>`; } });
  return `<svg class="hp-spark ${live ? 'live' : ''}" viewBox="0 0 100 14" preserveAspectRatio="none"><line x1="0" y1="13.6" x2="100" y2="13.6"/>${r}</svg>`;
}

/** The channel tiles: ALL first, then every channel heard (live first). A tap follows one, the i opens its card. */
export function hpTilesHtml(s: HpSnap | null, now: number, hold: string, emptyHtml: string, res: HamIdResolver | null = null): string {
  const tiles = s?.tiles ?? [];
  const all = `<div class="fl-tile all hp-tile ${hold ? '' : 'fol'}" role="button" data-hpfollow=""><b>ALL</b><small>EVERY CHANNEL</small><span>${hold ? 'tap to hear them all' : `hearing all ${orDash(tiles.length)}`}</span></div>`;
  return `<div class="fl-tilegrid hp-grid">${all}${tiles.map(t => {
    const playing = s?.playing.includes(t.key);
    const line = [hpModeText(t), hpTone(t.tone, t.dcs), t.kind === 'REPEATER' || t.use === 'output' ? t.offset : ''].filter(Boolean).join(' · ');
    // who is talking now (or talked last) as the signal names them
    const lid = t.liveIdent ?? (t.talkers[0]?.ident ?? null), lr = lid ? hpResolve(res, lid, t.hz) : null;
    const idLine = lid && identWho(lid) ? [hpIdentWho(lid, lr), hpIdentTarget(lid, lr)].filter(Boolean).join(' · ') : '';
    const badges = [t.net ? pill(`NET · ${t.net.control}`, 'acc') : '', t.link ? pill(t.linkWith ? `LINKED WITH ${hpMhz(t.linkWith)}` : `LINKED ${t.link}`, 'warm') : '', t.inputHz && now - t.nearMs < 600_000 ? pill('NEARBY', 'ok') : '',
      t.followed ? pill('FOLLOWING', 'acc') : '', t.prio ? pill('PRIORITY', 'warm') : '', t.muted ? pill('MUTED') : '', t.unrecorded ? pill(`${t.unrecorded} NOT RECORDED`, 'bad') + pill('DEVICE BUSY', 'bad') : ''].join('');
    return `<div class="fl-tile hp-tile ${t.live ? 'live' : ''} ${t.followed ? 'fol' : ''} ${t.muted ? 'muted' : ''} ${t.prio ? 'prio' : ''}" role="button" data-hpfollow="${t.key}">`
      + `<b>${hpMhz(t.hz)}${playing ? '<i class="hp-note">♪</i>' : ''}</b><small class="${t.callsign ? 'call' : ''}">${esc(hpName(t))}</small>`
      + (line ? `<span class="hp-line">${esc(line)}</span>` : '')
      + (idLine ? `<span class="hp-idl ${t.live && t.liveIdent ? 'ok' : ''}">${esc(idLine)}</span>` : '')
      + (t.live ? `<span class="hp-air">ON AIR ${hpDur(t.openMs)}<span class="fl-vu"><span><i style="width:${Math.max(5, Math.min(100, t.snrDb * 2.5)).toFixed(0)}%"></i></span></span></span>` : `<span>${hpHeard(now, t.lastMs)} · ${t.txs} tx · ${hpDur(t.talkMs)}</span>`)
      + sparkSvg(t.spark, t.live) + (badges ? `<div class="hp-badges">${badges}</div>` : '')
      + `<button class="fl-ti" data-hpinfo="${t.key}" title="details" aria-label="details">i</button></div>`;
  }).join('')}</div>${tiles.length ? '' : emptyHtml}`;
}

/** One transmission as a chat bubble: the first talker on the left, the others on the right, each in its own color. */
function bubbleHtml(r: HpTxRow, side: number, repeater: boolean, now: number, nm: HpNamer, res: HamIdResolver | null = null): string {
  const c = r.color >= 0 ? hpColor(r.color) : 'var(--ink)';
  const rr = r.ident ? hpResolve(res, r.ident, r.hz) : null;
  const named = r.ident && rr?.station?.callsign && r.stationLabel === identWho(r.ident) ? hpIdentWho(r.ident, rr) : '';
  const who = named || r.stationLabel || (repeater ? 'VIA REPEATER' : 'UNKNOWN');
  const idl = r.ident ? hpIdentLine(r.ident, rr).split(' · ').filter(x => x !== hpIdentWho(r.ident!, rr)).join(' · ') : '';
  const meta = [hpClock(r.startMs), idl, nm.meta(r), Number.isFinite(r.offsetHz) ? `${r.offsetHz >= 0 ? '+' : ''}${Math.round(r.offsetHz)} Hz` : '', r.direct ? 'NEARBY' : '', cwCallsign(r.cw) ? `CW ID ${cwCallsign(r.cw)}` : '', r.recorded ? '' : 'NO AUDIO KEPT'].filter(Boolean).join(' · ');
  const play = r.recorded && !r.live;
  return `<div class="hp-bub ${side > 0 ? 'r' : ''} ${r.live ? 'live' : ''} ${play ? 'tap' : ''}" style="--st:${c}" ${play ? `data-hpplay="${r.id}" data-hplabel="${esc(`${nm.chan(r.hz)} at ${hpClock(r.startMs)}`)}"` : ''}>`
    + `<div><b ${r.station ? `data-hpname="${esc(r.station)}" data-hpcur="${esc(r.stationLabel.length > 1 ? r.stationLabel : '')}"` : ''}>${esc(who)}</b><span class="${r.live ? 'ok' : ''}">${r.live ? `TALKING ${hpDur(now - r.startMs)}` : hpDur(r.endMs - r.startMs)}</span>${play ? '<i>▶</i>' : ''}</div>`
    + `<small>${esc(meta)}</small></div>`;
}

/** A conversation: its channel and name, NET when it is one, replay of all of it, and the last bubbles (or all). */
export function hpConvHtml(s: HpSnap, convId: number, now: number, all: boolean, nm: HpNamer = HAM_NAMER, res: HamIdResolver | null = null): string {
  const c = s.convs.find(x => x.id === convId); if (!c) return '';
  // a transmission heard on two linked repeaters is one bubble (the echo row is the other copy)
  const rows = s.rows.filter(r => r.conv === convId && !r.echo).sort((a, b) => a.startMs - b.startMs);
  const t = s.tiles.find(x => x.hz === c.hz), rep = t?.kind === 'REPEATER';
  const shown = all ? rows : rows.slice(-8);
  const order = [...new Set(rows.map(r => r.station).filter(Boolean))];
  const ids = rows.filter(r => r.recorded && !r.live).map(r => r.id);
  return `<div class="hp-conv ${c.live ? 'live' : ''}"><div class="hp-ch"><b>${esc(nm.chan(c.hz))}</b><span class="${c.live ? 'ok' : ''}">${esc([t ? nm.name(t) : '', c.live ? 'ON THE AIR' : hpHeard(now, c.endMs)].filter(Boolean).join(' · '))}</span>${c.net ? pill('NET', 'acc') : ''}`
    + (ids.length ? `<button class="chip" data-hpconv="${ids.join(',')}" data-hplabel="${esc(`${nm.chan(c.hz)} conversation from ${hpClock(c.startMs)}`)}">▶ ${hpDur(c.talkMs)}</button>` : '') + '</div>'
    + (rows.length > shown.length ? `<button class="hp-more" data-hpall="${convId}">${rows.length - shown.length} earlier · show all</button>` : '')
    + shown.map(r => bubbleHtml(r, order.indexOf(r.station), rep, now, nm, res)).join('') + '</div>';
}
export function hpConvsHtml(s: HpSnap | null, now: number, open: Set<number>, max: number, nm: HpNamer = HAM_NAMER, res: HamIdResolver | null = null): string {
  if (!s || !s.convs.length) return '<div class="fl-dim">conversations show here as a thread, a bubble per talker, each radio told apart by its own carrier</div>';
  return s.convs.slice(0, max).map(c => hpConvHtml(s, c.id, now, open.has(c.id), nm, res)).join('');
}

/** The 24 hours per band: a quarter hour a cell, brighter the more of it was on the air; never listened stays a dot. */
export function hpHeatHtml(s: HpSnap | null, now: number): string {
  const heat = s?.heat;
  const bands = HP_BANDS.filter(b => heat?.bands.some(x => x.id === b.id && x.slots.some(v => v > 0)));
  if (!heat || !bands.length) return '<div class="hp-heat"><div class="fl-dim">each band\'s busy hours fill in here as the day goes on, kept between sessions</div></div>';
  const d = new Date(now), nowSlot = Math.floor((d.getHours() * 60 + d.getMinutes()) / (1440 / HEAT_SLOTS));
  const rows = bands.map(b => {
    const slots = heat.bands.find(x => x.id === b.id)!.slots;
    const cells = slots.map((v, i) => {
      const cover = heat.cover[i];
      if (cover < 1 && v <= 0) return `<i class="none${i === nowSlot ? ' now' : ''}"></i>`;
      const f = cover > 0 ? Math.min(1, v / Math.max(cover, 1) * 4) : 1;
      return `<i class="${i === nowSlot ? 'now' : ''}" style="--f:${(0.08 + 0.92 * f).toFixed(2)}" title="${String(Math.floor(i / 4)).padStart(2, '0')}:${String((i % 4) * 15).padStart(2, '0')} · ${Math.round(v)} s on the air"></i>`;
    }).join('');
    return `<div class="hp-hr"><small>${esc(b.name.toUpperCase())}</small><div class="hp-cells">${cells}</div></div>`;
  }).join('');
  return `<div class="hp-heat">${rows}<div class="hp-hx"><span>0</span><span>6</span><span>12</span><span>18</span><span>24</span></div></div>`;
}

/** Every transmission, newest first. */
export function hpLogHtml(s: HpSnap | null, nm: HpNamer = HAM_NAMER, res: HamIdResolver | null = null): string {
  const rows = s?.rows.slice(0, 200) ?? [];
  if (!rows.length) return '<div class="fl-dim">every transmission is logged here with its time, channel, length, tone and carrier offset</div>';
  return rows.map(r => `<div class="hp-log"><span>${hpClock(r.startMs)}</span><b>${esc(nm.chan(r.hz))}</b><span class="${r.live ? 'ok' : ''}">${r.live ? 'LIVE' : hpDur(r.endMs - r.startMs)}</span>`
    + `<em style="color:${hpColor(r.color)}">${esc([r.ident ? hpIdentLine(r.ident, hpResolve(res, r.ident, r.hz)) : r.stationLabel, nm.meta(r), Number.isFinite(r.offsetHz) ? `${r.offsetHz >= 0 ? '+' : ''}${Math.round(r.offsetHz)} Hz` : '', r.recorded ? '' : 'NO AUDIO KEPT'].filter(Boolean).join(' · '))}</em></div>`).join('');
}

/** A value for a CSV cell: quoted when it holds a comma, a quote or a line break. */
const csvCell = (v: string | number) => { const t = String(v); return /[",\n\r]/.test(t) ? `"${t.replace(/"/g, '""')}"` : t; };
/**
 * The log as CSV, oldest first, one row a transmission: when, the channel, how long, the mode, who (callsign, radio
 * ID, alias, name and place once a directory knows them), the talkgroup or radio called and its name, the slot and
 * code, the repeater and network, encryption, an emergency, the tone, the carrier offset, the CW ID and analog
 * signaling.
 */
export function hpExportCsv(s: HpSnap | null, res: HamIdResolver | null = null): string {
  const head = ['time', 'mhz', 'seconds', 'mode', 'callsign', 'radio_id', 'alias', 'name', 'place', 'talkgroup', 'talkgroup_name', 'called', 'slot', 'code', 'repeater', 'network', 'encrypted', 'emergency', 'tone', 'offset_hz', 'cw_id', 'signaling', 'station'];
  const rows = [...(s?.rows ?? [])].filter(r => !r.live).sort((a, b) => a.startMs - b.startMs).map(r => {
    const id = r.ident, rr = id ? hpResolve(res, id, r.hz) : null, st = rr?.station;
    const digital = !!id && isDigital(id.mode);
    return [new Date(r.startMs).toISOString(), (r.hz / 1e6).toFixed(5), ((r.endMs - r.startMs) / 1000).toFixed(1), digital ? id!.mode : 'FM',
      st?.callsign || id?.callsign || '', id?.radioId || '', id?.alias || '', st?.name || '', [st?.city, st?.state, st?.country].filter(Boolean).join(', '),
      id && id.group && id.tg ? id.tg : '', rr?.talkgroup || (id && !id.group ? '' : id?.dest || ''), id && !id.group ? (rr?.called?.callsign || id.tg || id.dest) : '',
      id?.slot || '', id ? codeText(id).replace(/^\S+ /, '') : '', id?.repeater || rr?.listed || '', id?.network || rr?.network || '',
      id?.encrypted ? 'yes' : '', id?.emergency ? 'yes' : '', hpTone(r.tone, r.dcs), Number.isFinite(r.offsetHz) ? Math.round(r.offsetHz) : '', cwCallsign(r.cw),
      (id?.signaling ?? []).join('; '), r.stationLabel].map(csvCell).join(',');
  });
  return [head.join(','), ...rows].join('\n') + '\n';
}

/** A channel's card: what it is known by, follow / mute / priority, its stations (tap to name) and its last conversation. */
export function hpCardHtml(s: HpSnap, key: string, now: number, prefs: { hold: string; mute: string[]; prio: string[] }, open: Set<number>, res: HamIdResolver | null = null): string {
  const t = s.tiles.find(x => x.key === key); if (!t) return '';
  const kv: [string, string][] = [];
  if (t.label) kv.push(['BAND PLAN', t.label]);
  if (t.kind) kv.push(['KIND', t.kind]);
  if (t.mode) kv.push(['MODE', hpModeText(t)]);
  if (t.idRepeater) kv.push(['REPEATER', t.idRepeater]);
  const lr = t.talkers[0] ? hpResolve(res, t.talkers[0].ident, t.hz) : null;
  if (lr?.listed) kv.push(['LISTED AS', [lr.listed, lr.repeaterSite].filter(Boolean).join(', ')]);
  if (t.idNetwork || lr?.network) kv.push(['NETWORK', t.idNetwork || lr!.network]);
  if (t.inputHz) kv.push(['INPUT', `${hpMhz(t.inputHz)} MHz heard, talkers there are nearby`]); else if (t.offset) kv.push(['OFFSET', `${t.offset} (band plan)`]);
  if (hpTone(t.tone, t.dcs)) kv.push(['TONE', hpTone(t.tone, t.dcs)]);
  kv.push(['HEARD', `${t.txs} transmissions · ${hpDur(t.talkMs)} on the air · ${t.live ? 'on the air now' : hpHeard(now, t.lastMs)}`]);
  if (t.net) kv.push(['NET', `net control ${t.net.control}, ${t.net.checkins} check-ins`]);
  if (t.link) kv.push(['LINKED', s.tiles.filter(x => x.link === t.link && x.key !== t.key).map(x => hpMhz(x.hz)).join(', ') || `network ${t.link}`]);
  if (t.unrecorded) kv.push(['NOT RECORDED', `${t.unrecorded} transmissions were heard but their audio was not kept, because every demodulator this device runs at once was busy with other channels; a narrower SPAN leaves fewer channels to share them`]);
  const conv = s.convs.find(c => c.hz === t.hz);
  const ids = conv ? s.rows.filter(r => r.conv === conv.id && r.recorded && !r.live).map(r => r.id) : [];
  return `<div class="hp-card"><div class="hp-ch"><b class="big">${hpMhz(t.hz)}</b><span class="acc">${esc(hpName(t))}</span><button class="chip" data-hpclose="1">CLOSE</button></div>`
    + `<div class="hp-kv">${kv.map(([k, v]) => `<small>${k}</small><span>${esc(v)}</span>`).join('')}</div>`
    + `<div class="hp-acts"><button class="chip ${prefs.hold === key ? 'on' : ''}" data-hpfollow="${key}">${prefs.hold === key ? 'FOLLOWING' : 'FOLLOW'}</button><button class="chip ${prefs.mute.includes(key) ? 'on' : ''}" data-hppref="mute:${key}">${prefs.mute.includes(key) ? 'MUTED' : 'MUTE'}</button><button class="chip ${prefs.prio.includes(key) ? 'on' : ''}" data-hppref="prio:${key}">PRIORITY</button>`
    + (ids.length ? `<button class="chip" data-hpconv="${ids.join(',')}" data-hplabel="${esc(`${hpMhz(t.hz)} conversation from ${hpClock(conv!.startMs)}`)}">▶ LAST CONVERSATION</button>` : '') + '</div>'
    + (t.talkers.length ? `<small class="hp-sth">TALKERS THE SIGNAL NAMED · TAP TO NAME</small><div class="hp-sts">${t.talkers.map(x => { const r = hpResolve(res, x.ident, t.hz), name = r?.station?.name; return `<button class="hp-st" style="--st:${hpColor(x.color)}" data-hpname="${esc(x.key)}" data-hpcur="${esc(x.who !== identWho(x.ident) ? x.who : '')}"><b>${esc(x.who === identWho(x.ident) ? hpIdentWho(x.ident, r) : x.who)}</b><span>${esc([name, hpIdentTarget(x.ident, r), `${x.txs} tx`].filter(Boolean).join(' · '))}</span></button>`; }).join('')}</div>` : '')
    + (t.stations.length ? `<small class="hp-sth">${t.kind === 'REPEATER' ? 'TALKERS HEARD ON THE INPUT · TAP TO NAME' : 'STATIONS BY THEIR CARRIER · TAP TO NAME'}</small><div class="hp-sts">${t.stations.map(st => `<button class="hp-st" style="--st:${hpColor(st.color)}" data-hpname="${esc(st.key)}" data-hpcur="${esc(st.label !== st.letter && st.label !== st.callsign ? st.label : '')}"><b>${esc(st.label)}</b><span>${st.txs} tx · ${st.offsetHz >= 0 ? '+' : ''}${st.offsetHz} Hz</span></button>`).join('')}</div>` : '')
    + (conv ? hpConvHtml(s, conv.id, now, open.has(conv.id), HAM_NAMER, res) : '') + '</div>';
}

/** The transmission on lane [hz] nearest [ms], when it is within [tolMs] of its bar; else none (the tap is on empty time). */
export function hpTapTx(rows: HpTxRow[], hz: number, ms: number, now: number, tolMs: number): HpTxRow | undefined {
  let best: HpTxRow | undefined, bd = Infinity;
  for (const r of rows) {
    if (r.hz !== hz) continue;
    const e = r.live ? now : r.endMs, d = ms < r.startMs ? r.startMs - ms : ms > e ? ms - e : 0;
    if (d <= tolMs && d < bd) { bd = d; best = r; }
  }
  return best;
}

/** The lanes the timeline draws: channels heard in the window, the most recently active first, at most [max]. */
export function hpLanes(s: HpSnap | null, now: number, max: number): { lanes: number[]; rows: HpTxRow[]; t0: number; span: number } {
  const first = Math.min(...(s?.rows ?? []).filter(r => r.live || r.endMs > now - HP_SPAN_MS).map(r => r.startMs), now);
  const quiet = !(s?.rows ?? []).some(r => r.live || r.endMs > now - HP_SPAN_MS);
  const span = quiet ? HP_SPAN_MS : Math.min(HP_SPAN_MS, Math.max(120_000, now - first + 10_000)), t0 = now - span;
  const rows = (s?.rows ?? []).filter(r => r.live || r.endMs > t0);
  const last = new Map<number, number>();
  for (const r of rows) last.set(r.hz, Math.max(last.get(r.hz) ?? 0, r.live ? now : r.endMs));
  const lanes = [...last.keys()].sort((a, b) => last.get(b)! - last.get(a)!).slice(0, max).sort((a, b) => a - b);
  return { lanes, rows, t0, span };
}

/**
 * What the quiet timeline says: nothing on the air right now and the last channel heard (a tap replays from its last
 * transmission when that was kept), from the log or, after a restart, the channels heard before. "Yet" only when
 * nothing at all has been heard.
 */
export function hpQuietText(s: HpSnap | null, now: number, nm: HpNamer = HAM_NAMER): { head: string; sub: string } {
  const last = (s?.rows ?? []).filter(r => !r.live).sort((a, b) => b.endMs - a.endMs)[0];
  const tile = (s?.tiles ?? []).filter(t => !t.live && t.lastMs > 0).sort((a, b) => b.lastMs - a.lastMs)[0];
  if (!last && !tile) return { head: 'nothing on the air yet', sub: 'every transmission shows here as it happens' };
  const fromLog = !!last && (!tile || last.endMs >= tile.lastMs), hz = fromLog ? last!.hz : tile!.hz, at = fromLog ? last!.endMs : tile!.lastMs;
  return { head: 'nothing on the air right now', sub: `last heard ${nm.chan(hz)}, ${hpHeard(now, at)}${fromLog && last!.recorded ? ', tap to replay from there' : ''}` };
}

/** A tap within this many pixels of a transmission's bar replays that transmission. */
export const HP_TAP_PX = 10;

/**
 * The band timeline on a canvas: a lane per channel, each transmission a bar in its talker's color, the live ones
 * growing at the right edge and pulsing, the one replaying outlined. Quiet, it keeps one lane's height on a phone (so
 * the first channel to key up moves nothing) and the grid with a line on what was last heard. Returns what a tap at
 * (x, y) hits.
 */
export function hpPaintTimeline(cv: HTMLCanvasElement, s: HpSnap | null, now: number, max: number, colors: { ink: string; muted: string; line: string; ok: string; accent: string }, nm: HpNamer = HAM_NAMER): (x: number, y: number) => { tx?: HpTxRow; ms: number; hz?: number } {
  const { lanes, rows, t0, span } = hpLanes(s, now, max);
  const dpr = window.devicePixelRatio || 1, W = cv.clientWidth || 300, labelW = 84, laneH = 24, axis = 16;
  const H = Math.max(1, lanes.length) * laneH + axis;
  if (cv.dataset.fill !== '1') cv.style.height = `${H}px`;
  const HH = cv.dataset.fill === '1' ? (cv.clientHeight || H) : H;
  if (cv.width !== Math.round(W * dpr) || cv.height !== Math.round(HH * dpr)) { cv.width = Math.round(W * dpr); cv.height = Math.round(HH * dpr); }
  const g = cv.getContext('2d')!; g.setTransform(dpr, 0, 0, dpr, 0, 0); g.clearRect(0, 0, W, HH);
  const lh = lanes.length ? Math.min(laneH * 1.6, Math.max(laneH, (HH - axis) / lanes.length)) : laneH;
  const pw = W - labelW - 4, px = (ms: number) => labelW + Math.max(0, Math.min(1, (ms - t0) / span)) * pw;
  g.font = '600 10px ui-monospace, Menlo, Consolas, monospace'; g.textBaseline = 'middle';
  // the big view keeps its grid and axis at the bottom however few channels there are, so it reads as a timeline
  const gridH = lanes.length && cv.dataset.fill !== '1' ? lanes.length * lh : HH - axis;
  for (let m = 0; m <= 10; m++) { const x = labelW + pw * m / 10; g.strokeStyle = colors.line; g.globalAlpha = m % 5 === 0 ? 0.9 : 0.35; g.beginPath(); g.moveTo(x, 0); g.lineTo(x, gridH); g.stroke(); }
  g.globalAlpha = 1;
  const pulse = 0.55 + 0.45 * Math.abs(Math.sin(now / 320));
  const replayClip = s?.replay.active ? s.replay.clip : -1;
  lanes.forEach((h, li) => {
    const y = li * lh, t = s?.tiles.find(x => x.hz === h);
    g.fillStyle = rows.some(r => r.live && r.hz === h) ? colors.ok : colors.ink; g.font = '700 10px ui-monospace, Menlo, Consolas, monospace';
    g.fillText(nm.chan(h), 2, y + lh * (t ? 0.36 : 0.5));
    if (t) { g.fillStyle = colors.muted; g.font = '7px ui-monospace, Menlo, Consolas, monospace'; g.fillText(nm.name(t).slice(0, 13), 2, y + lh * 0.74); }
    g.strokeStyle = colors.line; g.globalAlpha = 0.3; g.beginPath(); g.moveTo(labelW, y + lh); g.lineTo(W, y + lh); g.stroke(); g.globalAlpha = 1;
    for (const r of rows) {
      if (r.hz !== h) continue;
      const a = px(r.startMs), b = px(r.live ? now : r.endMs), top = y + lh * 0.18, hh = lh * 0.64;
      g.fillStyle = r.color >= 0 ? hpColor(r.color) : colors.accent;
      g.globalAlpha = r.live ? pulse : r.recorded ? 0.85 : 0.35;
      g.beginPath(); g.roundRect(a, top, Math.max(2.5, b - a), hh, 3); g.fill(); g.globalAlpha = 1;
      if (r.id === replayClip) { g.strokeStyle = colors.ink; g.lineWidth = 2; g.beginPath(); g.roundRect(a - 1, top - 1, Math.max(2.5, b - a) + 2, hh + 2, 3); g.stroke(); g.lineWidth = 1; }
      if (r.live) { g.fillStyle = colors.ok; g.beginPath(); g.arc(b, y + lh / 2, lh * 0.12, 0, 2 * Math.PI); g.fill(); }
    }
  });
  if (!lanes.length) {
    const q = hpQuietText(s, now, nm), fit = (t: string, w: number) => { while (t.length > 4 && g.measureText(t).width > w) t = t.slice(0, -2).trimEnd() + '…'; return t; };
    if (cv.dataset.fill === '1') {
      // the big view: two lines in the middle of the grid
      g.textAlign = 'center'; g.fillStyle = colors.ink; g.font = '700 12px ui-monospace, Menlo, Consolas, monospace';
      g.fillText(fit(q.head.toUpperCase(), pw - 16), labelW + pw / 2, gridH / 2 - 9);
      g.fillStyle = colors.muted; g.font = '10px ui-monospace, Menlo, Consolas, monospace';
      g.fillText(fit(q.sub, pw - 16), labelW + pw / 2, gridH / 2 + 9); g.textAlign = 'left';
    } else {
      // one lane: QUIET where the frequencies go, the line on what was last heard beside it
      g.fillStyle = colors.muted; g.font = '700 10px ui-monospace, Menlo, Consolas, monospace'; g.fillText('QUIET', 2, lh / 2);
      g.font = '10px ui-monospace, Menlo, Consolas, monospace'; g.fillStyle = colors.ink; g.fillText(fit(q.sub, pw - 12), labelW + 6, lh / 2);
    }
  }
  g.strokeStyle = colors.muted; g.lineWidth = 2; g.beginPath(); g.moveTo(W - 5, 0); g.lineTo(W - 5, gridH); g.stroke(); g.lineWidth = 1;
  const mins = Math.round(span / 60_000);
  g.fillStyle = colors.muted; g.font = '9px ui-monospace, Menlo, Consolas, monospace';
  g.textAlign = 'left'; g.fillText(`−${mins} min`, labelW, gridH + axis / 2 + 2);
  g.textAlign = 'center'; g.fillText(`−${mins % 2 ? (mins / 2).toFixed(1) : mins / 2} min`, labelW + pw / 2, gridH + axis / 2 + 2);
  g.textAlign = 'right'; g.fillText('now', W - 5, gridH + axis / 2 + 2); g.textAlign = 'left';
  return (x: number, yy: number) => {
    const ms = t0 + span * Math.max(0, Math.min(1, (x - labelW) / pw));
    if (!lanes.length) return { ms };
    const h = lanes[Math.max(0, Math.min(lanes.length - 1, Math.floor(yy / lh)))];
    if (x < labelW) return { ms, hz: h };
    return { tx: hpTapTx(rows, h, ms, now, HP_TAP_PX * span / pw), ms };
  };
}
