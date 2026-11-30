#!/bin/sh
set -eu
ROOT=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
if [ -z "${JAVA_HOME:-}" ] && [ "$(uname -s)" = Darwin ]; then
  JAVA_HOME=$(/usr/libexec/java_home -v 21); export JAVA_HOME
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
: "${DIAG_OUTPUT_DIR:=$ROOT/recordings}"
export DIAG_OUTPUT_DIR
if [ -z "${ASPROF_PATH:-}" ] && [ -f "$ROOT/.tools/asprof-path" ]; then
  ASPROF_PATH=$(cat "$ROOT/.tools/asprof-path"); export ASPROF_PATH
fi
if [ -z "${JFR_CONVERTER_JAR:-}" ] && [ -f "$ROOT/.tools/jfr-converter.jar" ]; then
  JFR_CONVERTER_JAR="$ROOT/.tools/jfr-converter.jar"; export JFR_CONVERTER_JAR
fi
if [ ! -f "$ROOT/target/java-diagnostics-mcp.jar" ]; then
  echo 'Build first: ./mvnw clean verify' >&2; exit 1
fi
exec "$JAVA" -Xmx512m -Dorg.slf4j.simpleLogger.defaultLogLevel=warn -jar "$ROOT/target/java-diagnostics-mcp.jar"
