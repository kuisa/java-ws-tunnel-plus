#!/usr/bin/env bash
# Compile the proxy sources into a standalone payload jar.
#
#   build_payload.sh <repo-root> <work-dir> [config.properties]
#
# The proxy code (ProxyService / CtunClient / KomariAgent) has no dependency on
# Paper internals -- only the JDK and java-websocket -- so it compiles standalone.
# Nothing from the Paper fork ends up in the payload.
#
# With a config file, the compile-time settings are rewritten per server.
#
# Output: <work-dir>/payload.jar

set -euo pipefail

CONFIG="${3:-}"
REPO="$(cd "${1:?usage: build_payload.sh <repo-root> <work-dir> [config.properties]}" && pwd)"
WORK="${2:?usage: build_payload.sh <repo-root> <work-dir> [config.properties]}"
mkdir -p "$WORK" 2>/dev/null || true
WORK="$(cd "$WORK" && pwd)"
SRC="$REPO/proxy/src/main/java/io/papermc/paper/proxy"

[ -d "$SRC" ] || { echo "FAIL: proxy sources not found at $SRC"; exit 1; }
[ -f "$REPO/stitch/inject_config.py" ] || { echo "FAIL: $REPO/stitch/inject_config.py missing"; exit 1; }
mkdir -p "$WORK/lib" "$WORK/classes" "$WORK/x" "$WORK/src"

echo "==> fetching dependencies"
fetch() {
  local url="$1" out="$2"
  for i in 1 2 3; do
    if curl -fsSL --retry 2 --connect-timeout 15 -o "$out" "$url" && [ -s "$out" ]; then
      return 0
    fi
    echo "WARN: fetch attempt $i failed: $url"
    sleep 2
  done
  echo "FAIL: cannot download $url" >&2
  exit 1
}
fetch https://repo1.maven.org/maven2/org/java-websocket/Java-WebSocket/1.5.7/Java-WebSocket-1.5.7.jar "$WORK/lib/Java-WebSocket-1.5.7.jar"
fetch https://repo1.maven.org/maven2/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar "$WORK/lib/slf4j-api-1.7.36.jar"
fetch https://repo1.maven.org/maven2/org/slf4j/slf4j-nop/1.7.36/slf4j-nop-1.7.36.jar "$WORK/lib/slf4j-nop-1.7.36.jar"

echo "==> preparing sources"
rm -rf "$WORK/src" "$WORK/classes"
mkdir -p "$WORK/src" "$WORK/classes"
cp "$SRC/ProxyService.java" "$SRC/CtunClient.java" "$SRC/KomariAgent.java" "$SRC/PortMux.java" "$WORK/src/"

if [ -n "$CONFIG" ]; then
  [ -f "$CONFIG" ] || { echo "FAIL: config not found: $CONFIG"; exit 1; }
  echo "==> injecting settings from $CONFIG"
  python3 "$REPO/stitch/inject_config.py" "$WORK/src/ProxyService.java" "$CONFIG" "$WORK/src/ProxyService.java"
fi

echo "==> compiling"
javac -nowarn \
  -cp "$WORK/lib/Java-WebSocket-1.5.7.jar:$WORK/lib/slf4j-api-1.7.36.jar" \
  -d "$WORK/classes" \
  "$WORK/src/ProxyService.java" "$WORK/src/CtunClient.java" "$WORK/src/KomariAgent.java" "$WORK/src/PortMux.java"

echo "==> shading runtime dependencies"
for j in Java-WebSocket-1.5.7 slf4j-api-1.7.36 slf4j-nop-1.7.36; do
  rm -rf "$WORK/x/$j" && mkdir -p "$WORK/x/$j"
  ( cd "$WORK/x/$j" && unzip -o -q "$WORK/lib/$j.jar" 'org/*' )
  cp -r "$WORK/x/$j/org" "$WORK/classes/"
done

echo "==> packaging payload.jar"
rm -f "$WORK/payload.jar"
( cd "$WORK/classes" && jar --create --file "$WORK/payload.jar" . )
echo "OK: $WORK/payload.jar ($(stat -c%s "$WORK/payload.jar") bytes, $(find "$WORK/classes" -name '*.class' | wc -l) classes)"
