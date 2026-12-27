#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TMP_DIR="$SCRIPT_DIR/.tmp"

rm -rf "$TMP_DIR"
mkdir -p "$TMP_DIR/server-storage" "$TMP_DIR/demo-files" "$TMP_DIR/downloads"

printf 'hello from Machine B\nline two\n' > "$TMP_DIR/demo-files/hello.txt"
printf 'readme v1\n' > "$TMP_DIR/demo-files/README.txt"
printf 'bob was here\n' > "$TMP_DIR/demo-files/bob-note.txt"
dd if=/dev/urandom of="$TMP_DIR/demo-files/big.bin" bs=32K count=3 status=none

echo "Demo workspace initialized at $TMP_DIR"
echo "  server-storage/  empty (server writes its DB, files and audit log here)"
echo "  demo-files/      hello.txt (30 B), README.txt (10 B), bob-note.txt (13 B), big.bin (98304 B = 96 KiB, 3 chunks)"
echo "  downloads/       empty (client download destination)"
echo "Digests (note down):"
sha256sum "$TMP_DIR/demo-files/hello.txt" "$TMP_DIR/demo-files/big.bin"
