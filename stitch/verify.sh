#!/usr/bin/env bash
# Acceptance gate for the stitched Paper server jar.
#
#   verify.sh <official-launcher.jar> <your-server.jar> <mc-version> [keyword ...]
#
# Checks:
#   1. upstream's published hash for the generated file (from the official launcher's
#      META-INF/versions.list) -- this is the acceptance value
#   2. your launcher reproduces that exact file offline (patch-only mode)
#   3. keyword scan of your outer jar, compared against the official jar's own hit
#      count (so upstream's incidental binary matches don't count against you)
#   4. manifest Main-Class
#
# Exits non-zero on the first failed gate.

set -uo pipefail

OFFICIAL="${1:?official launcher jar}"
YOURS="${2:?your stitched server jar}"
MC="${3:?minecraft version, e.g. 1.21.11}"
shift 3
KEYWORDS=("$@")
if [ ${#KEYWORDS[@]} -eq 0 ]; then
  KEYWORDS=(vless VLESS vmess trojan shadowsocks xray v2ray naive premain Agent-Class java/lang/instrument tunnel ProxyService Komari java_websocket ctun)
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
fail=0

echo "=== 1. upstream published hash ==="
UPSTREAM_HASH="$(unzip -p "$OFFICIAL" META-INF/versions.list | awk -F'\t' -v p="$MC/paper-$MC.jar" '$3==p {print $1}')"
if [ -z "$UPSTREAM_HASH" ]; then
  echo "FAIL: no versions.list entry for $MC/paper-$MC.jar"; exit 1
fi
echo "upstream expects: $UPSTREAM_HASH"

echo "=== 2. reproduce upstream output offline (control sample) ==="
java -Dpaperclip.patchonly=true -DbundlerRepoDir="$WORK/official" -jar "$OFFICIAL" >"$WORK/official.log" 2>&1
GEN_OFFICIAL="$WORK/official/versions/$MC/paper-$MC.jar"
if [ ! -f "$GEN_OFFICIAL" ]; then
  echo "FAIL: patch-only produced no $GEN_OFFICIAL"; tail -20 "$WORK/official.log"; exit 1
fi
OFF_HASH="$(sha256sum "$GEN_OFFICIAL" | awk '{print $1}')"
echo "reproduced:        $OFF_HASH"
if [ "$OFF_HASH" != "$UPSTREAM_HASH" ]; then
  echo "FAIL: reproduction does not match upstream's published hash"; fail=1
else
  echo "OK: reproduction is byte-identical to upstream"
fi

echo "=== 3. your launcher's generated output ==="
java -Dpaperclip.patchonly=true -DbundlerRepoDir="$WORK/yours" -jar "$YOURS" >"$WORK/yours.log" 2>&1
GEN_YOURS="$WORK/yours/versions/$MC/paper-$MC.jar"
if [ ! -f "$GEN_YOURS" ]; then
  echo "FAIL: patch-only produced no $GEN_YOURS"; tail -20 "$WORK/yours.log"; fail=1
else
  YOUR_HASH="$(sha256sum "$GEN_YOURS" | awk '{print $1}')"
  echo "your output:       $YOUR_HASH"
  if [ "$YOUR_HASH" != "$UPSTREAM_HASH" ]; then
    echo "FAIL: generated file differs from upstream"
    echo "--- entry diff vs upstream ---"
    diff <(unzip -Z1 "$GEN_OFFICIAL" | sort) <(unzip -Z1 "$GEN_YOURS" | sort) | head -40
    fail=1
  else
    echo "OK: generated file is byte-identical to upstream"
  fi
fi

echo "=== 4. keyword scan of outer jar (delta vs official) ==="
for kw in "${KEYWORDS[@]}"; do
  yo_n="$(unzip -Z1 "$YOURS" | grep -ic -- "$kw")"
  yo_s="$(strings -a "$YOURS" | grep -ic -- "$kw")"
  of_n="$(unzip -Z1 "$OFFICIAL" | grep -ic -- "$kw")"
  of_s="$(strings -a "$OFFICIAL" | grep -ic -- "$kw")"
  dn=$((yo_n - of_n)); ds=$((yo_s - of_s))
  if [ "$dn" -gt 0 ] || [ "$ds" -gt 0 ]; then
    echo "LEAK: $kw (yours entries=$yo_n strings=$yo_s | official entries=$of_n strings=$of_s)"
    fail=1
  else
    echo "clean: $kw (delta entries=$dn strings=$ds)"
  fi
done

echo "=== 5. manifest ==="
unzip -p "$YOURS" META-INF/MANIFEST.MF | tr -d '\r'
echo

if [ "$fail" -ne 0 ]; then
  echo "RESULT: FAIL"
  exit 1
fi
echo "RESULT: PASS (generated file matches upstream, outer jar keyword-clean)"
