#!/bin/sh
# Installs pinned upstream binaries locally; never invokes sudo or modifies global paths.
set -eu
ROOT=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
VERSION=4.6
BASE="https://github.com/async-profiler/async-profiler/releases/download/v$VERSION"
case "$(uname -s)/$(uname -m)" in
  Darwin/arm64|Darwin/x86_64) ASSET="async-profiler-$VERSION-macos.zip"; HASH=646540c3c852d7fa7e43bbc4f090a193b7bfaf62d0954b42e98eae09edf36113; PLATFORM=macos ;;
  Linux/aarch64|Linux/arm64) ASSET="async-profiler-$VERSION-linux-arm64.tar.gz"; HASH=e9e26d2aae0d2935a0a676342c2e4612076ef15f04788c82f965d408a6659fbb; PLATFORM=linux-arm64 ;;
  Linux/x86_64) ASSET="async-profiler-$VERSION-linux-x64.tar.gz"; HASH=1e79ed54d8952889a2e74f993d22ee925e3322460d4f37a2ed95bfb88585da36; PLATFORM=linux-x64 ;;
  *) echo 'Supported: macOS arm64/x64, Linux arm64/x64' >&2; exit 1 ;;
esac
mkdir -p "$ROOT/.tools"
TMP=$(mktemp -d "$ROOT/.tools/install.XXXXXX")
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
  if command -v sha256sum >/dev/null 2>&1; then ACTUAL=$(sha256sum "$1" | cut -d ' ' -f1)
  else ACTUAL=$(shasum -a 256 "$1" | cut -d ' ' -f1); fi
  [ "$ACTUAL" = "$2" ] || { echo "SHA-256 mismatch: $1" >&2; exit 1; }
}
CACHE="$ROOT/.tools/$ASSET"
if [ ! -f "$CACHE" ]; then
  curl --http1.1 -fsSL --retry 2 --retry-all-errors --connect-timeout 15 --max-time 90 "$BASE/$ASSET" -o "$TMP/$ASSET"
  check "$TMP/$ASSET" "$HASH"
  mv "$TMP/$ASSET" "$CACHE"
fi
check "$CACHE" "$HASH"
case "$ASSET" in
  *.zip) unzip -q "$CACHE" -d "$TMP" ;;
  *) tar -xzf "$CACHE" -C "$TMP" ;;
esac
DEST="$ROOT/.tools/async-profiler-$VERSION-$PLATFORM"
if [ ! -d "$DEST" ]; then mv "$TMP/async-profiler-$VERSION-$PLATFORM" "$DEST"; fi
if [ ! -f "$ROOT/.tools/jfr-converter.jar" ]; then
  curl --http1.1 -fsSL --retry 2 --retry-all-errors --connect-timeout 15 --max-time 90 "$BASE/jfr-converter.jar" -o "$TMP/jfr-converter.jar"
  check "$TMP/jfr-converter.jar" d12072c704ab62dd942a47d4c452121311e2c9f528a05bce1a81f09143ab5047
  mv "$TMP/jfr-converter.jar" "$ROOT/.tools/jfr-converter.jar"
fi
check "$ROOT/.tools/jfr-converter.jar" d12072c704ab62dd942a47d4c452121311e2c9f528a05bce1a81f09143ab5047
printf '%s\n' "$DEST/bin/asprof" > "$ROOT/.tools/asprof-path"
"$DEST/bin/asprof" --version
