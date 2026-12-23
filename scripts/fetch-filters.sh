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
# uBO's own lists come from uAssetsCDN, where every "!#include" is filled in: the source files in
# uAssets are mostly an index of other files, which adblock-rust doesn't follow.
fetch easylist          "$GH/easylist/easylist/gh-pages/easylist.txt"
fetch easyprivacy       "$GH/easylist/easylist/gh-pages/easyprivacy.txt"
fetch ubo-filters       "$GH/uBlockOrigin/uAssetsCDN/main/filters/filters.min.txt"
fetch ubo-privacy       "$GH/uBlockOrigin/uAssetsCDN/main/filters/privacy.min.txt"
fetch ubo-quick-fixes   "$GH/uBlockOrigin/uAssetsCDN/main/filters/quick-fixes.min.txt"
fetch ubo-unbreak       "$GH/uBlockOrigin/uAssetsCDN/main/filters/unbreak.min.txt"
fetch ubo-badware       "$GH/uBlockOrigin/uAssetsCDN/main/filters/badware.min.txt"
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
clone_ubo() {
  rm -rf "$UBO"
  git clone --depth 1 --filter=blob:none --sparse https://github.com/gorhill/uBlock "$UBO"
}
[ -d "$UBO/.git" ] || clone_ubo
git -C "$UBO" sparse-checkout set --no-cone /src/js/resources/ /src/web_accessible_resources/ "/src/js/*.js"
# Submodules are never needed (and one uBlock added can't be fetched sparsely); a cached checkout that
# can't be brought up to date is cloned again rather than used stale.
git -C "$UBO" pull --ff-only -q --no-recurse-submodules || {
  clone_ubo
  git -C "$UBO" sparse-checkout set --no-cone /src/js/resources/ /src/web_accessible_resources/ "/src/js/*.js"
}
curl -fsSL --retry 3 --max-time 120 -o "$WORK/brave-resources.json.tmp" "$GH/brave/adblock-resources/master/dist/resources.json" &&
  mv "$WORK/brave-resources.json.tmp" "$WORK/brave-resources.json" || {
  # Brave's lists use a few scriptlets only it has. A local rebuild goes on with the last good copy.
  echo "warning: could not fetch Brave's resources" >&2
  [ -z "${CI:-}" ] || exit 1
}
(cd "$ROOT/scripts" && [ -d node_modules/acorn ] || npm ci --no-audit --no-fund --silent)
node "$ROOT/scripts/build-ubo-resources.mjs" "$UBO" "$OUT/resources.json" "$WORK/brave-resources.json"
date -u +%Y-%m-%dT%H:%M:%SZ > "$OUT/VERSION"

# Tidy's embedding model: Model2Vec potion-base-8M (MIT), pinned and checked, packed to int8.
# Optional: without it the app simply offers no Tidy (a Hugging Face outage never stops a build).
TIDY="$ROOT/app/src/main/assets/tidy"
TIDY_REV=bf8b056651a2c21b8d2565580b8569da283cab23
TIDY_SHA=f65d0f325faadc1e121c319e2faa41170d3fa07d8c89abd48ca5358d9a223de2
VOCAB_SHA=1394523a67ddd404a825428018c0582a6998bcfa044ecbcbf1f4d71adb94c61c
HF="https://huggingface.co/minishlab/potion-base-8M/resolve/$TIDY_REV"
if [ -f "$TIDY/model.bin" ] && [ "$(cat "$TIDY/REVISION" 2>/dev/null)" = "$TIDY_REV" ]; then
  echo "tidy model: up to date"
elif curl -fsSL --retry 3 --max-time 300 -o "$WORK/potion.safetensors" "$HF/model.safetensors" &&
     curl -fsSL --retry 3 --max-time 120 -o "$WORK/potion-vocab.txt" "$HF/vocab.txt" &&
     echo "$TIDY_SHA  $WORK/potion.safetensors" | sha256sum -c --quiet - &&
     echo "$VOCAB_SHA  $WORK/potion-vocab.txt" | sha256sum -c --quiet -; then
  node "$ROOT/scripts/build-tidy-model.mjs" "$WORK/potion.safetensors" "$WORK/potion-vocab.txt" "$TIDY"
  echo "$TIDY_REV" > "$TIDY/REVISION"
else
  echo "warning: Tidy's model could not be fetched or didn't match its checksum: Tidy is left out" >&2
fi
