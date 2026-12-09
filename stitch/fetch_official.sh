#!/usr/bin/env bash
# Fetch the official PaperMC launcher jar for a Minecraft version and verify its sha256.
#
#   fetch_official.sh <mc-version> [out-dir]
#
# Resolves the newest STABLE build for <mc-version> through the PaperMC fill API,
# downloads the official paperclip jar and checks the checksum the API publishes.
#
#   -> ./official/paper-1.21.11-132.jar

set -euo pipefail

MC="${1:?usage: fetch_official.sh <mc-version> [out-dir]}"
OUTDIR="$(cd "${2:-./official}" 2>/dev/null && pwd || { mkdir -p "${2:-./official}"; cd "${2:-./official}" && pwd; })"
mkdir -p "$OUTDIR"

API="https://fill.papermc.io/v3/projects/paper/versions/$MC/builds"

read -r NAME URL SHA <<EOF
$(python3 - "$API" <<'PY'
import json, sys, urllib.request
with urllib.request.urlopen(sys.argv[1]) as r:
    builds = json.load(r)
stable = [b for b in builds if b.get("channel") == "STABLE"] or builds
d = stable[0]["downloads"]["server:default"]
print(d["name"], d["url"], d["checksums"]["sha256"])
PY
)
EOF

echo "official build: $NAME"
echo "sha256        : $SHA"
DEST="$OUTDIR/$NAME"

if [ -f "$DEST" ] && [ "$(sha256sum "$DEST" | awk '{print $1}')" = "$SHA" ]; then
  echo "already present and verified: $DEST"
else
  echo "downloading..."
  curl -fSL -o "$DEST" "$URL"
fi

GOT="$(sha256sum "$DEST" | awk '{print $1}')"
if [ "$GOT" != "$SHA" ]; then
  echo "FAIL: checksum mismatch (got $GOT)"; exit 1
fi
echo "OK: $DEST"
