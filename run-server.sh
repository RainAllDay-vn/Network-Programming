#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLASSES_DIR="$ROOT_DIR/server/target/classes"
COMMON_CLASSES_DIR="$ROOT_DIR/common/target/classes"
M2_REPO="${M2_REPO:-$HOME/.m2/repository}"
JACKSON_VER="2.18.2"

JACKSON_CP="\
$M2_REPO/com/fasterxml/jackson/core/jackson-databind/$JACKSON_VER/jackson-databind-$JACKSON_VER.jar:\
$M2_REPO/com/fasterxml/jackson/core/jackson-core/$JACKSON_VER/jackson-core-$JACKSON_VER.jar:\
$M2_REPO/com/fasterxml/jackson/core/jackson-annotations/$JACKSON_VER/jackson-annotations-$JACKSON_VER.jar"

if [[ ! -d "$CLASSES_DIR" || ! -d "$COMMON_CLASSES_DIR" ]]; then
    echo "Compiled classes not found; building server module..."
    mvn -f "$ROOT_DIR/pom.xml" -o -pl common,server compile -q
fi

# Payload tracing is off by default; enable with JVM properties, e.g.:
#   JAVA_TOOL_OPTIONS=-Dfileshare.trace.payload=true ./run-server.sh
cd "$ROOT_DIR"
exec java -cp "$CLASSES_DIR:$COMMON_CLASSES_DIR:$JACKSON_CP" com.fileshare.server.ServerMain "$@"
