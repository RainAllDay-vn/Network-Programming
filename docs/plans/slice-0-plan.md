# Slice 0 Implementation Plan: Transport Core, Jackson Envelope, Wire Tracer & TUI Skeleton

**Goal**: Deliver a runnable, end-to-end **Client $\leftrightarrow$ Server** vertical slice over **pure TCP** (`java.net.Socket` / `ServerSocket`) implementing the exact 5-byte **LTV Framing** and **JSON Envelope Schema** from [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex), mandatory **TX/RX wire printing** on both modules, and a **TUI** supporting `HEARTBEAT_PING`.

**Scope (From Master Plan)**:
- Build setup: Maven 2-module project (`server/`, `client/`) + `jackson-databind` (`2.18.2`)
- Wire layer: `LtvFrame`, `LtvCodec` (`0x00` JSON + `0x01` Binary layout), `JsonCodec`, `WireLogger`
- Transport & concurrency: `ServerSocket` accept loop, per-connection worker, serialized outbound writer, async client reader demuxer
- Use case / Command: `HEARTBEAT_PING` (`Any connected` $\to$ `pong`)
- UI: `ServerTui` and `ClientTui`

---

## Step-by-Step Implementation Plan

### Step 1: Initialize Maven Two-Module Workspace
1. Create root aggregator [pom.xml](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/pom.xml) declaring:
   - `<packaging>pom</packaging>`
   - `<modules>`: `server` and `client`
   - Java version `21` (compatible with JDK 25 installed locally) and `UTF-8` source encoding
   - Dependency management for `com.fasterxml.jackson.core:jackson-databind:2.18.2`
2. Create [server/pom.xml](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/pom.xml) and [client/pom.xml](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/client/pom.xml) depending **only** on `jackson-databind` (zero networking, concurrency, or TUI libraries).
3. Add a `.gitignore` covering `target/`, `server/storage/`, `*.class`, and IDE files.
4. **Verify**: Run `mvn -o compile` to confirm offline compilation succeeds with cached Jackson artifacts.

---

### Step 2: Implement LTV Frame Model & Byte-Stream Codec (Both Modules)
Implement `LtvFrame.java` and `LtvCodec.java` in `com.fileshare.server.net` and `com.fileshare.client.net` matching **Slides 6 & 7** of `Slide_HUST.tex`:
1. Constants:
   - `MAX_FRAME_LENGTH = 1_048_576` (1 MiB)
   - `MIN_FRAME_LENGTH = 1`
   - `TYPE_JSON = 0x00`
   - `TYPE_BINARY_CHUNK = 0x01`
   - `MAX_CHUNK_LEN = 32_768` (32 KiB)
2. Frame encoding (`writeFrame(OutputStream out, LtvFrame frame)`):
   - Validate payload size so `N = 1 + payloadLen` is within `[1, 1_048_576]`.
   - Write 4-byte Big-Endian integer `N`, 1-byte `Type`, and payload bytes, then `flush()`.
   - For `Type 0x01`, pack `Transfer UUID (16B)` + `Offset (8B BE)` + `ChunkLen (4B BE)` + `Raw Bytes (ChunkLen)` so `N = 29 + ChunkLen`.
3. Frame decoding (`readFrame(InputStream in)`):
   - Read exactly 4 bytes for `N` using a `readFully` loop (return `null` on clean EOF before the 1st byte; throw `EOFException` on mid-header EOF).
   - **Bounds Guard**: If `N < 1 || N > 1_048_576`, throw `ProtocolException("Invalid LTV length: " + N)` so the caller immediately closes the socket.
   - Read exact `N` bytes (1 byte `Type` + `N - 1` payload bytes) via `readFully` loop—cleanly handling both **fragmented** TCP reads and **concatenated** frames.
   - Validate `Type` is `0x00` or `0x01`; otherwise throw `ProtocolException` and close the socket.

---

### Step 3: Implement Envelope Schema & Jackson Codec (Both Modules)
Implement `Envelope.java` and `JsonCodec.java` matching **Slide 8** of `Slide_HUST.tex`:
1. `Envelope` fields:
   - `v` (`int`, always `1`)
   - `kind` (`"REQUEST"`, `"RESPONSE"`, `"EVENT"`)
   - `reqId` (`String`, present on `REQUEST` and `RESPONSE`)
   - `cmd` (`String`, present on `REQUEST` and `RESPONSE`)
   - `ok` (`Boolean`, present on `RESPONSE`)
   - `event` (`String`, present on `EVENT`)
   - `payload` (`JsonNode` / `ObjectNode`, optional/present per message)
   - `error` (`ErrorInfo { String code; String message; }`, present on `RESPONSE` when `ok == false`)
2. Configure `ObjectMapper` with `JsonInclude.Include.NON_NULL` so serialized JSON matches the `.tex` examples verbatim (no extraneous `null` fields).
3. Factory helpers:
   - `Envelope.request(reqId, cmd, payload)`
   - `Envelope.ok(reqId, cmd, payload)`
   - `Envelope.error(reqId, cmd, code, message)`
   - `Envelope.event(event, payload)`
4. Strict decode validation: verify `v == 1`, valid `kind`, and non-blank `cmd` / `reqId` on requests and responses.

---

### Step 4: Implement Mandatory TX / RX Wire Logger (Both Modules)
Implement `WireLogger.java` in both `server` and `client` to satisfy the requirement that **every sender prints before sending and every receiver prints what it receives**:
1. Thread-safe console printing (synchronizing on a shared output lock with the TUI so log lines never tear mid-line).
2. `logTx(String peerLabel, LtvFrame frame, String rawJsonOrMeta)`:
   - Called **immediately before** `LtvCodec.writeFrame(...)` writes bytes to the socket.
   - Format for `0x00`:
     `[HH:mm:ss.SSS] [TX ->] [<peer>] len=<N> type=0x00 json=<rawJson>`
   - Format for `0x01`:
     `[HH:mm:ss.SSS] [TX ->] [<peer>] len=<N> type=0x01 uuid=<uuid> offset=<offset> chunkLen=<len> headHex=<first16BytesHex>`
3. `logRx(String peerLabel, LtvFrame frame, String rawJsonOrMeta)`:
   - Called **immediately after** `LtvCodec.readFrame(...)` decodes a frame.
   - Format mirrors `logTx` with `[RX <-]`.
4. Also log protocol violations / disconnects (`[WIRE CLOSE] [<peer>] reason=...`) when invalid framing triggers a socket close.

---

### Step 5: Build Server TCP Engine, `ClientSession` & `HEARTBEAT_PING`
Implement the minimal vertical server pipeline (**Slides 5, 9, 12, 14**):
1. `ConnectionState` enum: `DISCONNECTED`, `CONNECTED` (unauthenticated), `AUTHENTICATED` (used in Slice 1).
2. `ClientSession.java` (one worker `Runnable` per accepted `Socket`):
   - Assigns sequential connection ID (`conn#1`, `conn#2`, ...), tracks `remoteAddress`, `ConnectionState.CONNECTED`, and `connectedAt`.
   - **Serialized Outbound Writer**: `private final Object sendLock = new Object();` wrapping `WireLogger.logTx(...)` + `LtvCodec.writeFrame(...)` so concurrent responses or push events on the same socket never interleave.
   - Sequential reader loop: reads next `LtvFrame` $\to$ `WireLogger.logRx(...)` $\to$ dispatches `Type 0x00` JSON to `RequestRouter` (rejecting unexpected `Type 0x01` in Slice 0 with `BAD_REQUEST`) $\to$ sends response.
   - `finally` cleanup block: removes session from `SessionRegistry`, closes socket, logs disconnect.
3. `RequestRouter.java`:
   - Stage 1 (Validate): ensure `kind == "REQUEST"`, `reqId != null`, `cmd != null`.
   - Stage 2 (Dispatch):
     - `HEARTBEAT_PING`: echoes `timestamp` from request payload (if present) and returns `{"pong": true, "timestamp": <ts>, "serverTime": <nowMillis>}` per **Slide 9**.
     - Unknown `cmd`: returns `RESPONSE` with `ok: false`, `error: {"code": "UNKNOWN_COMMAND", "message": "Unsupported command: ..."}`.
4. `ServerMain.java`:
   - Parses optional `--port <port>` (default `9090`).
   - Starts `ServerSocket(port)`, `ExecutorService` (`Executors.newCachedThreadPool()` or virtual/worker pool), and accepts connections into `ClientSession`.

---

### Step 6: Build Client TCP Connection & Async Demuxer
Implement `ServerConnection.java` and `ClientMain.java`:
1. `ConnectionState` tracking: `DISCONNECTED` $\leftrightarrow$ `CONNECTED`.
2. `connect(String host, int port)`:
   - Opens `java.net.Socket(host, port)`.
   - Spawns daemon `ReaderThread` looping on `LtvCodec.readFrame(in)`:
     - Immediately calls `WireLogger.logRx("server", frame, ...)`.
     - If `kind == "RESPONSE"`, completes and removes the matching `CompletableFuture<Envelope>` from `ConcurrentHashMap<String, CompletableFuture<Envelope>> pendingRequests` by `reqId`.
     - If `kind == "EVENT"`, forwards to `Consumer<Envelope> eventListener` (ready for Slice 2+ push events).
   - On EOF / `IOException`: transitions to `DISCONNECTED` and fails all in-flight futures cleanly.
3. `sendRequest(String cmd, ObjectNode payload)`:
   - Generates sequential `reqId` (`r1`, `r2`, ...).
   - Registers `CompletableFuture<Envelope>` in `pendingRequests` **before** sending.
   - Acquires outbound `sendLock`, calls `WireLogger.logTx("server", frame, json)`, writes frame via `LtvCodec.writeFrame(...)`.
   - Awaits response with a configurable timeout (e.g. `10s`).
4. `disconnect()`: cleanly closes socket and stops reader thread.

---

### Step 7: Build Server TUI & Client TUI
Implement pure-Java console TUIs with synchronized `System.out` access so TX/RX traces remain readable alongside user prompts:
1. **`ServerTui.java`**:
   - Prints clean startup banner (`Listening on 0.0.0.0:9090 | Protocol v1 LTV`).
   - Reads console commands on main/TUI thread:
     - `sessions` — prints table of active connections (`connId`, `remoteAddr`, `state`, `connectedSince`).
     - `ping-test` / `help` — prints available server operator commands.
     - `quit` — closes `ServerSocket`, closes active sessions, shuts down thread pool cleanly.
   - Live `[RX <-]` and `[TX ->]` wire logs stream clearly with timestamps and `conn#id`.
2. **`ClientTui.java`**:
   - Displays compact status bar before each prompt: `[State: DISCONNECTED]` or `[State: CONNECTED 127.0.0.1:9090]`.
   - Menu / command loop:
     - `1` / `connect [host] [port]` (default `127.0.0.1 9090`)
     - `2` / `ping` — sends `HEARTBEAT_PING` with `System.currentTimeMillis()`, prints RTT and response payload
     - `3` / `unknown` — sends an unsupported command (e.g., `NOOP_TEST`) to verify structured `ok: false` error envelope + TX/RX trace
     - `4` / `disconnect`
     - `0` / `quit`
   - Ensures all TX/RX traces print cleanly before the next prompt is drawn.

---

### Step 8: Verify Slice 0 End-to-End & Edge Cases
1. **Compile**:
   - Run `mvn -o clean compile` from repository root.
2. **Automated Pure-Java Wire & Protocol Verification** (run via `mvn -o test` or a standalone verification `main` in `server` test scope):
   - **Test 1 — `HEARTBEAT_PING` round-trip**: Client connects, sends `HEARTBEAT_PING`, receives `ok: true` with `pong: true`; verify TX/RX order on both sides.
   - **Test 2 — TCP Fragmentation**: Raw `Socket` writes a valid `HEARTBEAT_PING` LTV frame **1 byte at a time** across multiple `write()` + `flush()` calls; verify server reassembles and replies with valid `HEARTBEAT_PING` response.
   - **Test 3 — TCP Concatenation**: Raw `Socket` writes **two** `HEARTBEAT_PING` frames in a single `byte[]` `write()` call; verify server decodes and replies to both frames in order.
   - **Test 4 — Oversized / Zero Length Bounds**: Raw `Socket` sends `Length = 0` and `Length = 1_048_577`; verify server closes the connection (`read() == -1`) without crashing.
   - **Test 5 — Unknown Frame Type**: Raw `Socket` sends `Length = 5, Type = 0x02`; verify server closes the connection.
3. **Interactive Two-Terminal Demo**:
   - Terminal 1: launch `ServerMain` (`9090`).
   - Terminal 2: launch `ClientMain`, run `connect`, `ping`, `unknown`, `disconnect`, `quit`, and visually confirm all 4 wire prints (`CLIENT TX ->`, `SERVER RX <-`, `SERVER TX ->`, `CLIENT RX <-`) match the `.tex` envelope schema.

---

## Deliverable Checklist for Slice 0
- [x] `pom.xml`, `server/pom.xml`, `client/pom.xml` compiling cleanly offline with `mvn -o compile`
- [x] `LtvFrame` + `LtvCodec` (`0x00` & `0x01`, `1 <= N <= 1_048_576`) in both `server` and `client`
- [x] `Envelope` + `JsonCodec` (Jackson `2.18.2`) matching Slide 8 schema verbatim
- [x] `WireLogger` printing pre-send `[TX ->]` and post-receive `[RX <-]` in both `server` and `client`
- [x] `ServerMain` + `ClientSession` + `RequestRouter` handling `HEARTBEAT_PING`
- [x] `ClientMain` + `ServerConnection` with async `ReaderThread` + `reqId` correlation
- [x] `ServerTui` + `ClientTui` interactive consoles
- [x] Passing fragmentation, concatenation, invalid-length, and `HEARTBEAT_PING` tests
