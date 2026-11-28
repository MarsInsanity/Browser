#!/usr/bin/env bash
# Downloads the filter lists bundled into the APK and builds the uBO scriptlet resources.
# Lists are refreshed on-device every few days; the bundled copies make blocking work offline
# from the very first launch. Safe to re-run; failures leave existing files in place, but a list
# with no copy at all (always the case on a fresh CI runner, or any failure with CI set) is an error.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/assets/filters"
WORK="${TMPDIR:-/tmp}/strata-filters"
mkdir -p "$OUT" "$WORK"

FAILED=""
fetch() { # id url
  local tmp="$WORK/$1.txt"
  if curl -fsSL --retry 3 --max-time 120 -o "$tmp" "$2"; then
    mv "$tmp" "$OUT/$1.txt"
    echo "fetched $1 ($(wc -c < "$OUT/$1.txt") bytes)"
  else
    echo "warning: could not fetch $1 from $2" >&2
    FAILED="$FAILED $1"
  fi
}

GH=https://raw.githubusercontent.com
fetch easylist          "$GH/easylist/easylist/gh-pages/easylist.txt"
fetch easyprivacy       "$GH/easylist/easylist/gh-pages/easyprivacy.txt"
fetch ubo-filters       "$GH/uBlockOrigin/uAssets/master/filters/filters.txt"
fetch ubo-privacy       "$GH/uBlockOrigin/uAssets/master/filters/privacy.txt"
fetch ubo-quick-fixes   "$GH/uBlockOrigin/uAssets/master/filters/quick-fixes.txt"
fetch ubo-unbreak       "$GH/uBlockOrigin/uAssets/master/filters/unbreak.txt"
fetch ubo-badware       "$GH/uBlockOrigin/uAssets/master/filters/badware.txt"
fetch ubo-cookies       "$GH/uBlockOrigin/uAssets/master/filters/annoyances-cookies.txt"
fetch brave-unbreak     "$GH/brave/adblock-lists/master/brave-unbreak.txt"

# A release without a bundled list blocks less on fresh installs until the first list update (6 h+).
MISSING=""
for id in $FAILED; do [ -s "$OUT/$id.txt" ] || MISSING="$MISSING $id"; done
if [ -n "$MISSING" ] || { [ -n "${CI:-}" ] && [ -n "$FAILED" ]; }; then
  echo "error: filter lists not fetched:$FAILED" >&2
  exit 1
fi

# Scriptlets and redirect resources from uBlock Origin (parsed statically, never executed).
UBO="$WORK/uBlock"
if [ ! -d "$UBO/.git" ]; then
  rm -rf "$UBO"
  git clone --depth 1 --filter=blob:none --sparse https://github.com/gorhill/uBlock "$UBO"
fi
git -C "$UBO" sparse-checkout set --no-cone /src/js/resources/ /src/web_accessible_resources/ "/src/js/*.js"
git -C "$UBO" pull --ff-only -q || true
curl -fsSL --retry 3 -o "$WORK/brave-resources.json" "$GH/brave/adblock-resources/master/dist/resources.json" || true
(cd "$ROOT/scripts" && [ -d node_modules/acorn ] || npm install --no-audit --no-fund --silent)
node "$ROOT/scripts/build-ubo-resources.mjs" "$UBO" "$OUT/resources.json" "$WORK/brave-resources.json"
date -u +%Y-%m-%dT%H:%M:%SZ > "$OUT/VERSION"
