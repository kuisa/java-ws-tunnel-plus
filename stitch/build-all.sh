#!/usr/bin/env bash
# Build the stitched Paper server jar for one server.
#
#   build-all.sh <repo-root> <mc-version> [out-dir] [config.properties]
#
# Steps:
#   1. fetch the official PaperMC launcher for <mc-version>, verify its sha256
#   2. compile the proxy sources into a payload jar (settings injected from config)
#   3. stitch: official launcher + bootstrap + encrypted payload -> server.jar
#   4. verify: generated file must hash equal to upstream's published value
#
# Examples:
#   ./build-all.sh .. 1.21.11 ./out
#   ./build-all.sh .. 1.21.11 ./out ./stitch/configs/alpha.properties

set -euo pipefail

REPO="$(cd "${1:?usage: build-all.sh <repo-root> <mc-version> [out-dir] [config.properties]}" && pwd)"
MC="${2:?usage: build-all.sh <repo-root> <mc-version> [out-dir] [config.properties]}"
OUTDIR="${3:-./out}"
CONFIG="${4:-}"
[ -n "$CONFIG" ] && CONFIG="$(cd "$(dirname "$CONFIG")" && pwd)/$(basename "$CONFIG")"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WORK="$OUTDIR/work"
mkdir -p "$OUTDIR" "$WORK"

echo "########## 1. official launcher ##########"
"$HERE/fetch_official.sh" "$MC" "$OUTDIR/official"
OFFICIAL="$(ls -1 "$OUTDIR"/official/paper-$MC-*.jar | head -1)"

echo
echo "########## 2. proxy payload ##########"
"$HERE/build_payload.sh" "$REPO" "$WORK" $CONFIG

echo
echo "########## 3. compile bootstrap ##########"
rm -rf "$WORK/bootstrap"
mkdir -p "$WORK/bootstrap/src/io/papermc/paperclip" "$WORK/bootstrap/classes"
cp "$HERE/io/papermc/paperclip/Main.java" "$WORK/bootstrap/src/io/papermc/paperclip/"
javac -nowarn -d "$WORK/bootstrap/classes" "$WORK/bootstrap/src/io/papermc/paperclip/Main.java"
echo "bootstrap classes: $(find "$WORK/bootstrap/classes" -name '*.class' | wc -l)"

echo
echo "########## 4. stitch ##########"
python3 "$HERE/assemble.py" \
  --official "$OFFICIAL" \
  --bootstrap-classes "$WORK/bootstrap/classes" \
  --payload "$WORK/payload.jar" \
  --out "$OUTDIR/server.jar"

echo
echo "########## 5. verify ##########"
"$HERE/verify.sh" "$OFFICIAL" "$OUTDIR/server.jar" "$MC"

echo
echo "DONE: $OUTDIR/server.jar"
