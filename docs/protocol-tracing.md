# Protocol Payload Tracing (`common` module)

Payload-level tracing of LTV protocol frames for every entry mode: client `--ping` CLI, client
and server terminal TUIs, and the Swing GUI modes. All of these share the same transport
(`ServerConnection` / `ClientSession`), which emits **exactly one log line per frame** through
its module's `WireLogger` — the frame TX/RX log points are unchanged and no caller duplicates
them. The formatting of that line's payload section lives in the shared `common` module
(`com.fileshare.common.PayloadTracer`), so both sides redact, escape, and truncate identically.

- **No protocol changes.** Tracing only formats what is already on the wire; frame bytes,
  framing rules, and behavior are unchanged.
- **Off by default.** Tracing knobs only take effect with `-Dfileshare.trace.payload=true`
  (or a programmatic `PayloadTracer.configure(...)`). Default frame logging keeps its
  existing one-line `[HH:mm:ss.SSS] [TX ->] [peer]` header and the 16-byte binary `headHex`
  summary.
- **Secrets redacted even from default logs.** `password` / `token` / `secret` JSON values
  never appear in any log line, tracing enabled or not.

## Enabling (verified invocation — no code or CLI-flag changes needed)

| Mode | Mechanism |
|------|-----------|
| Client TUI/CLI, server TUI/CLI | JVM properties on launch, e.g. `JAVA_TOOL_OPTIONS="-Dfileshare.trace.payload=true" ./run-client.sh` / `./run-server.sh`, or `java -Dfileshare.trace.payload=true -cp ... <MainClass>` |
| Swing GUI | Same JVM properties (the GUI runs the same transport), or `PayloadTracer.configure(...)` from GUI code |
| Tests | `PayloadTracer.configure(PayloadTraceConfig...)` / `PayloadTracer.disable()` |

JVM properties (parsed by `PayloadTracer.configureFromSystemProperties()`, which also runs at
class initialization; invalid values fall back to defaults and never fail startup):

| Property | Meaning | Default |
|----------|---------|---------|
| `fileshare.trace.payload` | `true` enables payload tracing | off |
| `fileshare.trace.payload.hexdump` | `true` replaces the binary chunk `headHex` summary with a hex dump (`hexdump -C` style) | off |
| `fileshare.trace.payload.max-dump-bytes` | Cap on dumped chunk bytes; `-1` = complete dump of every chunk | 256 |
| `fileshare.trace.payload.max-json-chars` | Cap on displayed JSON characters | 2048 |

Example — complete payload logging including full chunk dumps:

```bash
JAVA_TOOL_OPTIONS="-Dfileshare.trace.payload=true \
  -Dfileshare.trace.payload.hexdump=true \
  -Dfileshare.trace.payload.max-dump-bytes=-1" ./run-server.sh --port 9090
```

## Output format

One sink call per frame, so hex dumps (embedded newlines) stay attached to their frame and
TUI prompt-safe rendering is preserved. The existing one-line header is kept; `len` is the LTV
frame length N (1 type byte + payload):

```
[23:59:39.306] [TX ->] [server 127.0.0.1:9090] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"HEARTBEAT_PING","payload":{"timestamp":1798390779305}}
[23:59:39.308] [RX <-] [server 127.0.0.1:9090] len=110 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"pong":true,...}}
[00:12:01.001] [TX ->] [conn#1 /127.0.0.1:51000 user=alice] len=54 type=0x01 transferId=12345678-9abc-def0-0fed-cba987654321 offset=1024 chunkLen=29
  00000000  68 65 6c 6c 6f 20 62 69  6e 61 72 79 20 63 68 75  |hello binary chu|
  00000010  6e 6b 20 64 61 74 61 20  68 65 72 65 21           |nk data here!   |
```

- JSON payloads show `json=` with the (redacted) payload text; binary chunks show
  `transferId=` (the wire log previously used `uuid=`; the name now matches the shared
  formatter), `offset=`, `chunkLen=`, then either `headHex=` (16-byte summary, default) or a
  full hex dump with an ASCII gutter (non-printables rendered as `.`).
- The frame direction (`TX ->` / `RX <-`) is in the line header, so dumped bytes are always
  attributable to a direction even when several connections log concurrently.
- For direct callers (tests, GUI rendering its own capture) `PayloadTracer.traceTx` /
  `traceRx` emit a standalone `[PAYLOAD TX ->]` / `[PAYLOAD RX <-]` line through
  `PayloadTracer`'s own sink; the client/server transports do **not** use this path, which is
  why no duplicate frame log can occur.

## Redaction

JSON payloads are parsed before display. If any key anywhere in the tree matches
(case-insensitive substring) `password`, `token`, or `secret`, the whole payload is
re-serialized with every matching value replaced by `[REDACTED]` (keys stay visible).
`AUTH_LOGIN` / `AUTH_REGISTER` / `AUTH_CHANGE_PASSWORD` payloads therefore never display
credential values — in default logs as well as traced logs. Payloads without secret-like keys
are shown as the exact wire text.

## Limits (all documented behaviors, none accidental)

1. **Binary chunk data is not redacted** — it is file content; secret scanning applies to
   JSON payloads only. Byte representation (headHex / hex dump) of chunk data is only shown
   beyond the default summary when tracing (`hexdump=true`) is explicitly enabled.
2. **Unparseable JSON is never shown.** Malformed JSON cannot be scanned for secrets, so its
   content is suppressed entirely: the line carries `json-raw=<unparseable: N bytes>`. Only
   malformed/attacker-controlled input hits this path; well-formed protocol messages always
   parse.
3. **Control characters are escaped** in displayed JSON text (C0, DEL, and C1 render as
   `\n`, `\r`, `\t`, or `\uXXXX`), so a malicious payload cannot inject terminal escapes or
   forge log lines. Truncation is applied before escaping, so escape sequences never split.
4. **Truncation caps**: JSON display is capped at `max-json-chars` (default 2048, also in
   default logs — previously unbounded) with a `...( +N chars truncated)` marker; hex dumps at
   `max-dump-bytes` (default 256) with a `...( +N bytes truncated)` marker; `-1` lifts the
   dump cap entirely. A 1 MiB JSON frame or 32 KiB chunk never floods the terminal unless the
   operator explicitly raises the caps.
5. **Re-serialized redacted JSON** preserves key order but is not guaranteed byte-identical
   to the wire text (duplicate JSON keys collapse to the last value). Clean payloads show the
   exact wire text.
6. **Redaction key list is substring-based** on `password`, `token`, `secret` (case-insensitive).
   A payload storing a credential under an unrelated key name (e.g. `pwd`) would not be
   redacted; extend `PayloadTracer.isSecretKey` if new fields appear.
7. **Timestamps are wall-clock** (`HH:mm:ss.SSS`); not monotonic, may reorder across processes.
8. **Sink failures are isolated**: a throwing log sink (TUI, GUI, or test capture) is swallowed
   by `WireLogger` and `PayloadTracer` and can never break frame send/receive.
9. **Sink thread-safety**: the default sinks synchronize on the module `WireLogger.CONSOLE_LOCK`
   (the same lock the TUIs, audit log, and staging manager print under); custom sinks (Swing)
   must handle threading themselves (e.g. `invokeLater`).

## Public API (`com.fileshare.common`)

- `LtvProtocol` — shared LTV constants (`TYPE_JSON`, `TYPE_BINARY_CHUNK`, `BINARY_SUBHEADER_BYTES`).
- `PayloadTraceConfig` — immutable config record (`defaults()`, `withBinaryHexDump(bool)`,
  `withMaxBinaryDumpBytes(int)`, `withMaxJsonChars(int)`).
- `PayloadTracer` — `isEnabled()`, `activeConfig()`, `configure(config)`, `disable()`,
  `configureFromSystemProperties()` (also run at class init), `setSink(Consumer<String>)`,
  `resetSink()`, `traceTx(peer, frameType, payload)` / `traceRx(peer, frameType, payload)`
  (standalone `[PAYLOAD ...]` lines), and the shared formatters `formatPayloadSection`,
  `formatJsonPayload`, `formatBinaryPayload`, `formatUnknownPayload`. `payload` is the N-1
  payload bytes (without the 4-byte length and 1-byte type).
- Property name constants: `PayloadTracer.PROP_ENABLED`, `PROP_HEX_DUMP`, `PROP_MAX_DUMP_BYTES`,
  `PROP_MAX_JSON_CHARS`.

## Wiring (what actually ships)

- `client/pom.xml` and `server/pom.xml` depend on `com.fileshare:common`; `run-client.sh` /
  `run-server.sh` put `common/target/classes` on the classpath (and build it if missing).
- The four transport log points are the only frame emitters (unchanged call sites):
  - client TX `ServerConnection.sendFrame` → `WireLogger.logTx`
  - client RX `ServerConnection.readerLoop` → `WireLogger.logRx`
  - server TX `ClientSession.sendFrame` → `WireLogger.logTx`
  - server RX `ClientSession.run` → `WireLogger.logRx`
- Both `WireLogger` classes build the one-line header themselves and delegate the payload
  section to `PayloadTracer.formatPayloadSection(..., PayloadTracer.activeConfig())` — with
  tracing disabled this uses `PayloadTraceConfig.defaults()` (redacted, bounded JSON, binary
  headHex summary); with tracing enabled it follows the configured knobs.
- TUI prompt safety comes for free: `ClientTui` / `ServerTui` already wrap
  `WireLogger.setSink(...)` with `CONSOLE_LOCK` + prompt re-printing, and traced multi-line hex
  dumps arrive as a single sink call. A GUI that wants the lines in its own pane can use the
  same `WireLogger.setSink(...)` hook.

## Tests

- `common/src/test/java/com/fileshare/common/PayloadTracerTest.java` — redaction
  (flat/nested/case-insensitive), control-char escaping (clean and redacted paths), malformed
  JSON suppression, binary summary vs hex dump, truncation caps, unknown frame types,
  disable toggle, shared formatter outputs, throwing-sink isolation.
- `common/src/test/java/com/fileshare/common/PayloadTracerPropertiesTest.java` — property
  parsing: master switch, hexdump knob, `-1` complete-dump sentinel, capped dumps, JSON cap,
  invalid-value fallbacks, knobs ignored while disabled.
- `client/src/test/java/com/fileshare/client/net/WireLoggerPayloadTest.java` — default-log
  redaction and bounding, `transferId=` naming, single traced line with complete dump,
  throwing sink, plus an end-to-end loopback run of `ServerConnection` (TX login redacted,
  RX chunk dumped, exactly one line per frame).
- `server/src/test/java/com/fileshare/server/net/ServerWireLoggerPayloadTest.java` — server
  mirror: RX login redaction, TX chunk hex dump, bounded JSON, sink isolation.
- A manual smoke test (`JAVA_TOOL_OPTIONS=-Dfileshare.trace.payload=true ./run-server.sh` +
  `./run-client.sh --ping`) shows the lines above on both processes.
