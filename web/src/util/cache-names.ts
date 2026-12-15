// sw.js cannot import this file, so it repeats these names: test/sw.test.mjs fails when the two lists differ
export const APP_CACHE = 'mayhem-mobile-v3';
export const TILE_CACHE = 'mayhem-tiles-v1';
export const ATLAS_CACHE = 'atlas';
export const HAMID_CACHE = 'hamid';
export const CACHE_NAMES = [APP_CACHE, TILE_CACHE, ATLAS_CACHE, HAMID_CACHE];
