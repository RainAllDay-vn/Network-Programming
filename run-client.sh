#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLASSES_DIR="$ROOT_DIR/client/target/classes"
M2_REPO="${M2_REPO:-$HOME/.m2/repository}"
JACKSON_VER="2.18.2"

JACKSON_CP="\
$M2_REPO/com/fasterxml/jackson/core/jackson-databind/$JACKSON_VER/jackson-databind-$JACKSON_VER.jar:\
$M2_REPO/com/fasterxml/jackson/core/jackson-core/$JACKSON_VER/jackson-core-$JACKSON_VER.jar:\
$M2_REPO/com/fasterxml/jackson/core/jackson-annotations/$JACKSON_VER/jackson-annotations-$JACKSON_VER.jar"

if [[ ! -d "$CLASSES_DIR" ]]; then
    echo "Compiled classes not found; building client module..."
    mvn -f "$ROOT_DIR/pom.xml" -o -pl client compile -q
fi

exec java -cp "$CLASSES_DIR:$JACKSON_CP" com.fileshare.client.ClientMain "$@"
