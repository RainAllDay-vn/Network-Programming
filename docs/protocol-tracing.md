# Opt-in Protocol Payload Tracing (`common` module)

Opt-in, UI-agnostic payload-level tracing of LTV protocol frames for all client/server UI
modes (existing terminal TUI/CLI and the Swing GUI modes). Shared implementation lives in the
new `common` Maven module (`com.fileshare.common`); client and server keep their existing
`WireLogger` summary lines untouched.

- **No protocol changes.** Tracing only formats what is already on the wire; frame bytes,
  framing rules, and behavior are unchanged.
- **No default overhead.** Tracing is off by default. Disabled cost is one volatile read per
  call site guard; no formatting, no copying, no allocation.
- **Secrets redacted.** See "Redaction" below.

## Enabling (after integration)

| Mode | Flags / mechanism |
|------|-------------------|
| Client TUI/CLI | proposed CLI flags `--trace-payload`, `--trace-binary-bytes` |
| Server TUI/CLI | proposed CLI flags `--trace-payload`, `--trace-binary-bytes` |
| Swing modes | call `PayloadTracer.configure(...)` from a settings/menu action; no CLI needed |

`--trace-payload` enables tracing; `--trace-binary-bytes` additionally replaces the 16-byte
`headHex` summary of binary chunks with a full hex dump (`hexdump -C` style, capped).

## Output format

One sink call per frame (hex dumps are embedded newlines, so a sink that appends lines stays
consistent):

```
[23:38:29.090] [PAYLOAD TX ->] [server 127.0.0.1:9090] type=0x00 len=103 json={"kind":"REQUEST","reqId":"r1","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
[23:38:29.091] [PAYLOAD RX <-] [server 127.0.0.1:9090] type=0x01 len=54 transferId=12345678-9abc-def0-0fed-cba987654321 offset=1024 chunkLen=29 headHex=68656c6c6f2062696e61727920636875
[23:38:29.092] [PAYLOAD RX <-] [server 127.0.0.1:9090] type=0x01 len=54 transferId=... offset=1024 chunkLen=29
  00000000  68 65 6c 6c 6f 20 62 69  6e 61 72 79 20 63 68 75  |hello binary chu|
  00000010  6e 6b 20 64 61 74 61 20  68 65 72 65 21           |nk data here!   |
```

- `len` is the LTV frame length N (1 type byte + payload), matching `WireLogger`.
- JSON payloads show the exact wire text; values are truncated per config.
- Binary chunks show `transferId`, `offset`, `chunkLen`; with `--trace-binary-bytes` a hex
  dump of the chunk data with an ASCII gutter (non-printables rendered as `.`).

## Redaction

JSON payloads are parsed before display. If any key anywhere in the tree matches
(case-insensitive substring) `password`, `token`, or `secret`, the whole payload is
re-serialized with every matching value replaced by `[REDACTED]` (keys stay visible).
`AUTH_LOGIN`/`AUTH_REGISTER`/`AUTH_CHANGE_PASSWORD` payloads therefore never display
credential values. Payloads without secret-like keys are shown as the exact wire text.

## Limits (all documented behaviors, none accidental)

1. **Binary chunk data is not redacted** — it is file content; secret scanning applies to
   JSON payloads only. Byte representation (headHex / hex dump) of chunk data is only shown
   when tracing (and, for full dumps, `--trace-binary-bytes`) is explicitly enabled.
2. **Unparseable JSON** (`json-raw=` prefix) is shown control-char-escaped and truncated;
   redaction cannot be applied because there is no parseable tree. Well-formed protocol
   messages always parse; only malformed/attacker-controlled input hits this path.
3. **Truncation caps**: JSON display is capped at `maxJsonChars` (default 2048) with a
   `...( +N chars truncated)` marker; hex dumps at `maxBinaryDumpBytes` (default 256) with a
   `...( +N bytes truncated)` marker. A 1 MiB JSON frame or 32 KiB chunk never floods the
   terminal by default.
4. **Re-serialized redacted JSON** preserves key order but is not guaranteed byte-identical
   to the wire text (duplicate JSON keys collapse to the last value). Clean payloads show the
   exact wire text.
5. **Redaction key list is substring-based** on `password`, `token`, `secret` (case-insensitive).
   A payload storing a credential under an unrelated key name (e.g. `pwd`) would not be
   redacted; extend `PayloadTracer.isSecretKey` if new fields appear.
6. **Timestamps are wall-clock** (`HH:mm:ss.SSS`), like `WireLogger`; not monotonic, may
   reorder across processes.
7. **Sink thread-safety**: the default sink synchronizes on `PayloadTracer.CONSOLE_LOCK`;
   custom sinks (Swing) must handle threading themselves (e.g. `invokeLater`).

## Public API (`com.fileshare.common`)

- `LtvProtocol` — shared LTV constants (`TYPE_JSON`, `TYPE_BINARY_CHUNK`, `BINARY_SUBHEADER_BYTES`).
- `PayloadTraceConfig` — immutable config record (`defaults()`, `withBinaryHexDump(bool)`,
  `withMaxBinaryDumpBytes(int)`, `withMaxJsonChars(int)`).
- `PayloadTracer` — `isEnabled()`, `configure(config)`, `disable()`, `setSink(Consumer<String>)`,
  `resetSink()`, `traceTx(peer, frameType, payload)`, `traceRx(peer, frameType, payload)`.
  `payload` is the N-1 payload bytes (without the 4-byte length and 1-byte type).

## Integration hooks (require client/server module edits — not done here)

1. **Module dependency** (client and server `pom.xml`):
   ```xml
   <dependency>
       <groupId>com.fileshare</groupId>
       <artifactId>common</artifactId>
       <version>1.0.0-SNAPSHOT</version>
   </dependency>
   ```
2. **Client TX** — `client/src/main/java/com/fileshare/client/net/ServerConnection.java`,
   in `sendFrame(LtvFrame)` immediately after `WireLogger.logTx(peerLabel, frame);` (~line 304):
   ```java
   if (PayloadTracer.isEnabled()) {
       PayloadTracer.traceTx(peerLabel, frame.type(), frame.payloadCopy());
   }
   ```
3. **Client RX** — same file, `readerLoop()`, immediately after `WireLogger.logRx(peerLabel, frame);`
   (~line 328): same two lines with `traceRx`.
4. **Server TX** — `server/src/main/java/com/fileshare/server/net/ClientSession.java`,
   in `sendFrame(LtvFrame)` after `WireLogger.logTx(peerLabel(), frame);` (~line 299):
   same pattern with `peerLabel()`.
5. **Server RX** — same file, `run()` loop after `WireLogger.logRx(peerLabel(), frame);`
   (~line 338): same pattern with `traceRx`.
6. **Client CLI** — `client/src/main/java/com/fileshare/client/ClientMain.java`, argument loop
   (~lines 29–41): accept `--trace-payload` and `--trace-binary-bytes`; before
   `new ServerConnection()`:
   ```java
   if (tracePayload) {
       PayloadTracer.configure(PayloadTraceConfig.defaults().withBinaryHexDump(traceBinaryBytes));
   }
   ```
7. **Server CLI** — `server/src/main/java/com/fileshare/server/ServerMain.java`: same flags in
   `parseArgs`/flag handling (~lines 205–258), `PayloadTracer.configure(...)` before the
   accept loop / TUI start.
8. **Swing modes** — after constructing the Swing shell:
   ```java
   PayloadTracer.setSink(line -> javax.swing.SwingUtilities.invokeLater(
           () -> tracePane.append(line + System.lineSeparator())));
   PayloadTracer.configure(PayloadTraceConfig.defaults().withBinaryHexDump(includeBytes));
   ```
   The tracer is UI-agnostic; Swing decides enable/disable and rendering.

The `if (PayloadTracer.isEnabled())` guard keeps the disabled path allocation-free
(`payloadCopy()` is only evaluated when tracing is on).

## Tests

`common/src/test/java/com/fileshare/common/PayloadTracerTest.java` — 12 tests covering:
disabled-by-default, TX/RX direction + exact JSON payload, flat/nested/case-insensitive
redaction, malformed-JSON fallback, binary summary + opt-in hex dump, both truncation caps,
unknown frame types, disable toggle, and config validation.
