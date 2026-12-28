#!/usr/bin/env bash
# GUI on the top half of the screen, live wire log (this terminal) on the bottom half.
#   ./demo/run-split.sh server [full|left|right]
#   ./demo/run-split.sh client <SERVER_IP> [name] [full|left|right]
# full|left|right: which part of the bottom half the log takes (default: full).
set -euo pipefail

usage() { echo "Cách dùng: $0 server [full|left|right] | $0 client <IP_SERVER> [tên] [full|left|right]" >&2; exit 1; }

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(dirname "$SCRIPT_DIR")"
DATA_DIR="${DEMO_DATA_DIR:-$HOME/netprog-demo}"
PORT="${DEMO_PORT:-9090}"
# The app default (1.5) squeezes the login fields to nothing at this window size.
FONT_SCALE="${DEMO_FONT_SCALE:-1.2}"
ROLE="${1:-}"

case "$ROLE" in
    server)
        NAME=server
        SLOT="${2:-full}"
        ARGS=(--gui --port "$PORT" --storage "$DATA_DIR/storage"
              --max-upload-bytes 1073741824 --chunk-delay-ms 2) ;;
    client)
        [[ -n "${2:-}" ]] || usage
        NAME="${3:-client}"
        SLOT="${4:-full}"
        ARGS=(--gui --host "$2" --port "$PORT") ;;
    *) usage ;;
esac
[[ "$SLOT" =~ ^(full|left|right)$ ]] || usage

if [[ ! -d "$APP_DIR/$ROLE/target/classes" || ! -d "$APP_DIR/common/target/classes" ]]; then
    echo "Đang biên dịch..."
    mvn -f "$APP_DIR/pom.xml" -q compile
fi

J="${M2_REPO:-$HOME/.m2/repository}/com/fasterxml/jackson/core"
V=2.18.2
CP="$APP_DIR/$ROLE/target/classes:$APP_DIR/common/target/classes"
CP="$CP:$J/jackson-databind/$V/jackson-databind-$V.jar:$J/jackson-core/$V/jackson-core-$V.jar:$J/jackson-annotations/$V/jackson-annotations-$V.jar"

printf '\033]0;LOG %s\007' "$NAME"
MAC_OPTS=()
[[ "$(uname)" == Darwin ]] && MAC_OPTS=("-Xdock:name=$NAME")

exec java ${MAC_OPTS[@]+"${MAC_OPTS[@]}"} "-Dfileshare.gui.fontScale=$FONT_SCALE" \
    -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CP" "$SCRIPT_DIR/DemoSplit.java" \
    "$ROLE" "$NAME" "$SLOT" "${ARGS[@]}"
