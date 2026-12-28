#!/usr/bin/env bash
# Builds Mayhem TPP for each Flipper firmware Mayhem bundles a build for, always against that firmware's latest
# release SDK, and copies the .fap files into the Android assets and the web's public folder.
# Needs ufbt (pip install ufbt). Each firmware gets its own SDK home so they never mix.
# After a build, re-pin the API levels it prints in FlipperLink.kt (BUILDS) and flipper.ts (TPP_BUILDS).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
sdks="${TPP_SDK_ROOT:-$HOME/.ufbt-tpp}"   # keep this path free of parentheses and spaces
py="${PYTHON:-python3}"

build() {   # name index-url
  local name="$1" index="$2"
  export UFBT_HOME="$sdks/$name"
  if [ -n "$index" ]; then "$py" -m ufbt update --index-url="$index" --channel=release
  else "$py" -m ufbt update --channel=release; fi
  (cd "$here" && "$py" -m ufbt) | grep -E "API:|error" || true
  grep '^Version' "$UFBT_HOME/current/sdk_headers/f7_sdk/targets/f7/api_symbols.csv"
  cp "$here/dist/mayhem_tpp.fap" "$repo/app/src/main/assets/flipper/mayhem_tpp-$name.fap"
  cp "$here/dist/mayhem_tpp.fap" "$repo/web/assets/flipper/mayhem_tpp-$name.fap"
}

mkdir -p "$repo/app/src/main/assets/flipper" "$repo/web/assets/flipper"
build mntm  https://up.momentum-fw.dev/firmware/directory.json
build unlsh https://up.unleashedflip.com/directory.json
build ofw   ""
rm -rf "$here/dist" "$here/.vscode"
