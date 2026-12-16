export const NO_DATA = '—';

let radioOn = false;

export function setRadioOn(on: boolean): void { radioOn = on; }

export const hasRadio = (): boolean => radioOn;

export const orDash = <T>(v: T): T | string => radioOn ? v : NO_DATA;
