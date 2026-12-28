The program must  include the following functionalities:
- Handle data streaming processing: 1 point
- Implement socket input/output mechanisms on the server: 2 points
- Account registration and management: 2 points
- Login and session management: 2 points
- Access control: 2 points
- Create a sharing group: 1 point
- List group names: 1 point
- List group members: 1 point
- Request to join a group and approval: 2 points
- Invite members to join a group and approval: 2 points
- Leave a group: 1 point
- Remove members from a group: 1 point
- List folder contents: 2 points
- Upload/Download files: 2 points
- Handle large file sizes: 2 points
- File operations (rename, delete, copy, move): 2 points
- Folder operations (create, rename, delete, copy, move): 3 points
- Log activity: 1 point

## Quickstart — Swing GUIs with terminal TX/RX logs

Build once (first run downloads dependencies into `~/.m2/repository`):

```bash
mvn -q compile
```

Run each frontend in its own terminal — every LTV frame's TX/RX wire log keeps streaming to
that terminal next to the GUI:

```bash
# Terminal 1 — server (Swing operator console)
./run-server.sh --gui

# Terminal 2 — client (Swing client GUI); add --host <SERVER_IP> for a remote server
./run-client.sh --gui
```

Omit `--gui` for the terminal TUIs (two-machine TUI quickstart: [docs/test-setup.md](docs/test-setup.md)).

The wire log prints one line per frame — `[HH:mm:ss.SSS] [TX ->] [peer] len=N type=0x00 json=...`
or, for binary chunks, `type=0x01 transferId=... offset=... chunkLen=... headHex=...`. Credential
values (`password`/`token`/`secret` JSON keys) are always redacted as `[REDACTED]`, in default
logs too.

Full binary and JSON display (complete hex dumps instead of the 16-byte `headHex` summary):

```bash
JAVA_TOOL_OPTIONS="-Dfileshare.trace.payload=true \
  -Dfileshare.trace.payload.hexdump=true \
  -Dfileshare.trace.payload.max-dump-bytes=-1" ./run-server.sh --gui
```

Same for `./run-client.sh` (TUIs and the `--ping` CLI as well). All knobs —
`fileshare.trace.payload`, `.hexdump`, `.max-dump-bytes` (`-1` = complete), `.max-json-chars` —
are documented in [docs/protocol-tracing.md](docs/protocol-tracing.md).
