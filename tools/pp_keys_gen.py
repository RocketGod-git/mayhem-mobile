#!/usr/bin/env python3
"""Build-time manufacturer-key embedder for the KeeLoq / car-key decoders.

This script contains NO keys. It obtains the manufacturer key list at build time
from, in order:

  1. the PP_KEYS environment variable  - base64 of plain lines "name,type,hex"
     (one per line; this is the CI secret), or
  2. a build-time fetch from the private repo RocketGod-git/mayhem-keys with the
     GitHub CLI when it is installed and logged in
     (`gh api repos/RocketGod-git/mayhem-keys/contents/pp_keys.txt
       -H "Accept: application/vnd.github.raw"`), kept in memory only, or
  3. nothing - an empty key set, so the decoders behave exactly as before.

It writes a gitignored generated source file per platform holding the keys as one
obfuscated base64 blob (never plaintext key strings). The matching per-platform
loader deobfuscates it in memory at runtime into a map of manufacturer name/type
to 64-bit key. The shipped app never fetches keys at runtime.

Strict mode (release / store builds): set PP_KEYS_REQUIRE=1. The build then FAILS
if no key source is available or the parsed count is not EXPECTED_COUNT, so a
keyless store build can never ship by accident. Local dev builds and forks leave
PP_KEYS_REQUIRE unset and fall back to an empty key set without failing.
"""
import argparse
import base64
import os
import subprocess
import sys

EXPECTED_COUNT = 133

# Obfuscation constants. This is obfuscation at rest (so the bundle holds no plain
# key strings), not cryptographic protection; the matching loaders use the same
# values. The keystream seed is assembled at runtime from several pieces.
MASK64 = (1 << 64) - 1
SM64_GAMMA = 0x9E3779B97F4A7C15
SM64_MIX1 = 0xBF58476D1CE4E5B9
SM64_MIX2 = 0x94D049BB133111EB
SEED_A = 0x4D41594845524655
SEED_B = 0x50504B4559533031
SEED_C = 0x9E3779B97F4A7C15


def _rotl64(x, r):
    return ((x << r) | (x >> (64 - r))) & MASK64


def _seed():
    return (SEED_A ^ _rotl64(SEED_B, 17) ^ _rotl64(SEED_C, 41)) & MASK64


def _sm64_next(state):
    state = (state + SM64_GAMMA) & MASK64
    z = state
    z = ((z ^ (z >> 30)) * SM64_MIX1) & MASK64
    z = ((z ^ (z >> 27)) * SM64_MIX2) & MASK64
    z = z ^ (z >> 31)
    return state, z


def _keystream(n):
    out = bytearray()
    state = _seed()
    while len(out) < n:
        state, z = _sm64_next(state)
        for j in range(8):
            out.append((z >> (56 - 8 * j)) & 0xFF)
    return bytes(out[:n])


def _obfuscate(plain):
    ks = _keystream(len(plain))
    return bytes(p ^ k for p, k in zip(plain, ks))


def _source_lines():
    """Return the raw key lines and a label for where they came from, or (None, label)."""
    env = os.environ.get("PP_KEYS", "").strip()
    if env:
        try:
            text = base64.b64decode(env).decode("utf-8")
        except Exception as exc:  # noqa: BLE001
            print(f"pp_keys_gen: PP_KEYS is set but is not valid base64: {exc}", file=sys.stderr)
            return None, "env(invalid)"
        return text.splitlines(), "env PP_KEYS"
    # Fall back to a build-time fetch via the GitHub CLI (local/dev convenience only).
    try:
        res = subprocess.run(
            ["gh", "api", "repos/RocketGod-git/mayhem-keys/contents/pp_keys.txt",
             "-H", "Accept: application/vnd.github.raw"],
            capture_output=True, text=True, timeout=30,
        )
        if res.returncode == 0 and res.stdout.strip():
            return res.stdout.splitlines(), "gh api mayhem-keys"
    except (FileNotFoundError, subprocess.SubprocessError):
        pass
    return None, "none"


def _parse(lines):
    """Parse "name,type,hex" lines. Names may contain commas, so split from the right."""
    entries = []
    for raw in lines:
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.rsplit(",", 2)
        if len(parts) != 3:
            continue
        name, type_s, hex_s = parts[0].strip(), parts[1].strip(), parts[2].strip()
        try:
            t = int(type_s)
            key = int(hex_s, 16)
        except ValueError:
            continue
        if not (0 <= t <= 255) or not (0 <= key <= MASK64):
            continue
        entries.append((name, t, key))
    return entries


def _build_blob(entries):
    """Plaintext layout: [u16 count][ per entry: u8 type, 8 key bytes BE, u8 nameLen, name UTF-8 ]."""
    out = bytearray()
    out.append((len(entries) >> 8) & 0xFF)
    out.append(len(entries) & 0xFF)
    for name, t, key in entries:
        nb = name.encode("utf-8")
        out.append(t & 0xFF)
        for j in range(8):
            out.append((key >> (56 - 8 * j)) & 0xFF)
        out.append(len(nb) & 0xFF)
        out.extend(nb)
    return bytes(out)


TS_TEMPLATE = (
    "// GENERATED - DO NOT EDIT, DO NOT COMMIT. Written by tools/pp_keys_gen.py at build time.\n"
    "// Obfuscated manufacturer-key blob (no plaintext keys). Empty string when no key source was available.\n"
    "export const PP_KEYS_B64 = '{b64}';\n"
)

KT_TEMPLATE = (
    "// GENERATED - DO NOT EDIT, DO NOT COMMIT. Written by tools/pp_keys_gen.py at build time.\n"
    "// Obfuscated manufacturer-key blob (no plaintext keys). Empty string when no key source was available.\n"
    "package com.rocketgod.mayhem.core.apps.ism.pirate\n\n"
    "object PPKeysGen {{\n    const val BLOB_B64: String = \"{b64}\"\n}}\n"
)


def _write(path, text):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)


def main():
    ap = argparse.ArgumentParser(description="Generate obfuscated KeeLoq key blobs (no keys in this script).")
    ap.add_argument("--web", help="output path for the web TypeScript blob")
    ap.add_argument("--android", help="output path for the Android Kotlin blob")
    args = ap.parse_args()

    require = os.environ.get("PP_KEYS_REQUIRE", "").strip().lower() in ("1", "true", "yes")

    lines, label = _source_lines()
    entries = _parse(lines) if lines else []

    if require:
        if lines is None:
            print("pp_keys_gen: PP_KEYS_REQUIRE is set but no key source is available "
                  "(PP_KEYS unset and gh fetch unavailable). Refusing to build a keyless release.",
                  file=sys.stderr)
            return 2
        if len(entries) != EXPECTED_COUNT:
            print(f"pp_keys_gen: PP_KEYS_REQUIRE is set but parsed {len(entries)} keys from {label}, "
                  f"expected {EXPECTED_COUNT}. Refusing to build.", file=sys.stderr)
            return 2

    blob = _build_blob(entries)
    b64 = base64.b64encode(_obfuscate(blob)).decode("ascii") if entries else ""

    if args.web:
        _write(args.web, TS_TEMPLATE.format(b64=b64))
    if args.android:
        _write(args.android, KT_TEMPLATE.format(b64=b64))

    print(f"pp_keys_gen: source={label} keys={len(entries)} require={require} "
          f"web={'yes' if args.web else 'no'} android={'yes' if args.android else 'no'}",
          file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
