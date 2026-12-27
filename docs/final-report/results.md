# Final Report — Expected Terminal Output Reference (Happy-Path Ground Truth, 1:1)

1-to-1 mirror of the happy-path live demo script in [docs/final-report/demo.md](demo.md) (full-audit
source: [docs/test-interaction.md](../test-interaction.md); environment setup, launch and teardown:
[docs/test-setup.md](../test-setup.md)). Stage and step numbering (`D0`, then `D1.1`–`D9.1`, steps
`D1.1.1`, `D1.1.2`, …) matches demo.md exactly.

**Happy-path capture note** — negative/error/redundant steps of the archived full-audit run were
omitted from this script. The outputs below are pulled verbatim from that archived full-run capture;
because the omitted steps no longer execute, the `reqId` numbers (e.g. `r1`, `r2`), `eventId` values,
and `db/audit.csv` row counts in a live happy-path run will be **slightly smaller** than the numbers
shown here (each client's `reqId` counter increments only for its own commands, and only happy-path
events are stored). Flow-structural identifiers (`joinRequestId`, `inviteId`) are aligned to the
happy path (single join request #1, single invite #1).

**Logger-format note (historical capture)** — the archived run predates the shared wire-log
formatter ([docs/protocol-tracing.md](../protocol-tracing.md)). Current builds display binary
chunk fields as `transferId=` (below shows the older `uuid=` name) and always redact
`password`/`token`/`secret` JSON values as `[REDACTED]` (below shows clear text); frame
lengths, framing, and behavior are unchanged.

**Actors**

| Actor | Terminal | Machine | Identity |
|---|---|---|---|
| `S` | `A0` | Machine A | server operator — runs the server TUI and live wire log |
| `A` | `T1` | Machine B | `alice` — `userId=1`, group admin |
| `B` | `T2` | Machine B | `bob` — `userId=2`, outsider → member |

Steps labeled `Machine B shell` / `Machine A shell` are plain shell commands outside the TUIs.

**Colored TUI rendering** — every client TUI is launched with `./run-client.sh` (color on). For
readability, the progress bars below are shown in the plain milestone-line form
(`[######----] 66% (65536/98304 bytes)`) that the same TUI prints with `--no-color`; in the
colored TUI the identical bar redraws one colored line in place at the same milestones. Table
headers stay plain text.

**Machine-dependent values** — timestamps (`HH:mm:ss.SSS`, `<ts>`, `<YYYY-MM-DD HH:mm>`), latencies (`<t> ms`), runtime ids (`<TRANSFER_ID>`, `<JOIN_REQ_ID>`, `<INVITE_ID>`), digests (`<SHA256_*>`), addresses (`<SERVER_IP>`, `<MACHINE_B_IP>:<port>`) and the server's absolute `Storage:` banner path vary across machines and runs; the shapes below are the authoritative ground truth, not byte-identical captures. All demo file paths are repo-local `.tmp/...` relative paths (created by `./init-demo.sh`; shell commands and client JVMs run from the repo root).

**Reading this report** — every step presents separate fenced blocks: the **command issued** (actor + exact command), the **client `A` (`T1`)** output, the **client `B` (`T2`)** output (when applicable, including async push notifications and silent auto cache refreshes), the **server `S` (`A0`)** output / wire trace (when applicable), and the **`db/audit.csv`** line(s) produced (`none` where nothing is written, e.g. `HELLO`).

---

## D0. Server Socket I/O — Cross-Cutting (2 pts)

> **No standalone steps** — `D0` is observed passively across all stages D1–D9. Framed LTV socket I/O (`type=0x00` JSON control/events and `type=0x01` binary transfer chunks) runs continuously beneath every stage:
> - **Handshake & JSON control (`0x00`):** `HELLO` negotiation and `AUTH_*` / `GROUP_*` / `DIR_*` / `ENTRY_*` requests on `conn#1`–`conn#2` (D1–D8), shown in client logs and `S` (`A0`) `[RX <-]` / `[TX ->]` wire traces.
> - **Async server pushes (`0x00` EVENT):** join requests, invites, file changes, and membership updates pushed over open sockets (D4–D8).
> - **Binary chunk streaming (`0x01`):** upload/download chunks in D3.2/D3.4 and 96 KiB concurrent streaming in D6.

---

## D1. Accounts, Auth & Sessions (4 pts)

### D1.1 Connect & register accounts

**Assumes:** server running; both client TUIs (`T1`, `T2`) open in `DISCONNECTED` state; no account registered yet.

#### D1.1.1 — `A, B: connect <SERVER_IP> 9090`

**Command issued** (connect `A` first, then `B`):

```text
A, B: connect <SERVER_IP> 9090
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
[CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)
[State: NEGOTIATED <SERVER_IP>:9090 | guest]
```

**Client B (`T2`):** *(identical output on `B`'s own connect; `B` produces no output during `A`'s connect, and vice versa)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
[CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)
[State: NEGOTIATED <SERVER_IP>:9090 | guest]
```

**Server S (`A0`):**

```text
[HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
[HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
[HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port>] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
```

**`db/audit.csv`:** none (`HELLO` skipped)

#### D1.1.2 — `A: register alice alicepass Alice Nguyen`

**Command issued** (`A`, `T1`):

```text
A: register alice alicepass Alice Nguyen
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=134 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"alice","password":"alicepass","fullName":"Alice Nguyen"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
[CLIENT] AUTH_REGISTER OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
[CLIENT] Account created. Use 'login' to sign in.
[State: NEGOTIATED <SERVER_IP>:9090 | guest]
```

**Server S (`A0`):**

```text
[HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=134 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"alice","password":"alicepass","fullName":"Alice Nguyen"}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
```

**`db/audit.csv`:**

```csv
<ts>,0,alice,AUTH_REGISTER,alice,0,OK,,
```

#### D1.1.3 — `B: register bob bobpass Bob Tran`

**Command issued** (`B`, `T2`):

```text
B: register bob bobpass Bob Tran
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=126 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"bob","password":"bobpass","fullName":"Bob Tran"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
[CLIENT] AUTH_REGISTER OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}
[CLIENT] Account created. Use 'login' to sign in.
[State: NEGOTIATED <SERVER_IP>:9090 | guest]
```

**Server S (`A0`):**

```text
[HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=126 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"bob","password":"bobpass","fullName":"Bob Tran"}}
[HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port>] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
```

**`db/audit.csv`:**

```csv
<ts>,0,bob,AUTH_REGISTER,bob,0,OK,,
```

### D1.2 Login (session established)

**Assumes:** accounts from D1.1 exist; clients connected, not logged in. The authenticated session established here persists across every later stage (D2–D9).

#### D1.2.1 — `A: login alice alicepass`

**Command issued** (`A`, `T1`):

```text
A: login alice alicepass
```

**Client A (`T1`):** *(silent `EVENT_SYNC` runs automatically on login; no `[NOTIFICATION]` lines printed)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r5","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"alicepass"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r5","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
[CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r6","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r6","payload":{"events":[],"latestEventId":0,"hasMore":false}}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
```

**Server S (`A0`):** *(tag gains `user=alice` starting on the `AUTH_LOGIN` response)*

```text
[HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r5","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"alicepass"}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r5","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
[HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r6","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r6","payload":{"events":[],"latestEventId":0,"hasMore":false}}
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,AUTH_LOGIN,alice,0,OK,,
<ts>,1,alice,EVENT_SYNC,,0,OK,,
```

#### D1.2.2 — `B: login bob bobpass`

**Command issued** (`B`, `T2`):

```text
B: login bob bobpass
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"REQUEST","reqId":"r3","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"bobpass"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r3","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
[CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r4","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r4","payload":{"events":[],"latestEventId":0,"hasMore":false}}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Server S (`A0`):**

```text
[HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=101 type=0x00 json={"kind":"REQUEST","reqId":"r3","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"bobpass"}}
[HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r3","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
[HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r4","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
[HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r4","payload":{"events":[],"latestEventId":0,"hasMore":false}}
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,AUTH_LOGIN,bob,0,OK,,
<ts>,2,bob,EVENT_SYNC,,0,OK,,
```

---

## D2. Create & List Sharing Group (2 pts)

### D2.1 Create sharing group & list group names

**Assumes:** A and B logged in (D1.2); no group created yet.

#### D2.1.1 — `A: gcreate cs310-project Term project shared files`

**Command issued** (`A`, `T1`):

```text
A: gcreate cs310-project Term project shared files
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=136 type=0x00 json={"kind":"REQUEST","reqId":"r12","cmd":"GROUP_CREATE","payload":{"groupName":"cs310-project","description":"Term project shared files"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=183 type=0x00 json={"kind":"RESPONSE","reqId":"r12","payload":{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}}
[CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":1,"groupName":"cs310-project","description":"Term project shared files","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=136 GROUP_CREATE → [TX ->] len=183 GROUP_CREATE
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_CREATE,cs310-project,0,OK,,
```

#### D2.1.2 — `A: groups`

**Command issued** (`A`, `T1`):

```text
A: groups
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r13","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=211 type=0x00 json={"kind":"RESPONSE","reqId":"r13","payload":{"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"ADMIN","adminUserId":1,"adminUsername":"alice"}]}}
[CLIENT] GROUP_LIST OK (<t> ms) payload={"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"ADMIN","adminUserId":1,"adminUsername":"alice"}]}
----------------------------------------------------------------------------
 Groups (ALL): 1
----------------------------------------------------------------------------
 ID    NAME                   ROLE       ADMIN            DESCRIPTION
 1     cs310-project          ADMIN      alice            Term project shared files
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=79 GROUP_LIST → [TX ->] len=211 GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_LIST,,0,OK,,
```

#### D2.1.3 — `B: groups`

**Command issued** (`B`, `T2`):

```text
B: groups
```

**Client B (`T2`):** *(role `NONE` — the join precondition for D4.1)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r11","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=210 type=0x00 json={"kind":"RESPONSE","reqId":"r11","payload":{"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"NONE","adminUserId":1,"adminUsername":"alice"}]}}
[CLIENT] GROUP_LIST OK (<t> ms) payload={"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"NONE","adminUserId":1,"adminUsername":"alice"}]}
----------------------------------------------------------------------------
 Groups (ALL): 1
----------------------------------------------------------------------------
 ID    NAME                   ROLE       ADMIN            DESCRIPTION
 1     cs310-project          NONE       alice            Term project shared files
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=79 GROUP_LIST → [TX ->] len=210 GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_LIST,,0,OK,,
```

---

## D3. Folders, Uploads, Browse & Download (4 pts)

### D3.1 Create folders (mkdir)

**Assumes:** A logged in, group #1 exists (D2.1).

#### D3.1.1 — `A: use 1`

**Command issued** (`A`, `T1`):

```text
A: use 1
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r14","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=82 type=0x00 json={"kind":"RESPONSE","reqId":"r14","payload":{"groupId":1,"path":"/","entries":[]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[]}
----------------------------------------------------------------------------
 Group #1:/ (0 items)
----------------------------------------------------------------------------
 (empty directory)
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=85 DIR_LIST → [TX ->] len=82 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```

#### D3.1.2 — `A: mkdir reports`

**Command issued** (`A`, `T1`):

```text
A: mkdir reports
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=94 type=0x00 json={"kind":"REQUEST","reqId":"r15","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/reports"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=120 type=0x00 json={"kind":"RESPONSE","reqId":"r15","payload":{"groupId":1,"path":"/reports","author":"alice","modifiedAt":<ts>}}
[CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/reports","author":"alice","modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=94 DIR_CREATE → [TX ->] len=120 DIR_CREATE
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_CREATE,/reports,1,OK,,
```

#### D3.1.3 — `A: mkdir notes`

**Command issued** (`A`, `T1`):

```text
A: mkdir notes
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r16","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/notes"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=118 type=0x00 json={"kind":"RESPONSE","reqId":"r16","payload":{"groupId":1,"path":"/notes","author":"alice","modifiedAt":<ts>}}
[CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/notes","author":"alice","modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=92 DIR_CREATE → [TX ->] len=118 DIR_CREATE
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_CREATE,/notes,1,OK,,
```

#### D3.1.4 — `A: mkdir archive/snapshots --parents`

**Command issued** (`A`, `T1`):

```text
A: mkdir archive/snapshots --parents
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=125 type=0x00 json={"kind":"REQUEST","reqId":"r18","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/archive/snapshots","createParents":true}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=130 type=0x00 json={"kind":"RESPONSE","reqId":"r18","payload":{"groupId":1,"path":"/archive/snapshots","author":"alice","modifiedAt":<ts>}}
[CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/archive/snapshots","author":"alice","modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=125 DIR_CREATE → [TX ->] len=130 DIR_CREATE
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_CREATE,/archive/snapshots,1,OK,,
```


#### D3.1.5 — `A: ls`

**Command issued** (`A`, `T1`):

```text
A: ls
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/ (3 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  archive
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  notes
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  reports
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```
### D3.2 Upload files

**Assumes:** A has `use 1` active and `/notes` exists (D3.1); `hello.txt` (30 B) and `README.txt` (10 B) exist in `.tmp/demo-files/` (seeded by `./init-demo.sh`).

#### D3.2.1 — `A: upload .tmp/demo-files/hello.txt notes/hello.txt`

**Command issued** (`A`, `T1`):

```text
A: upload .tmp/demo-files/hello.txt notes/hello.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=122 type=0x00 json={"kind":"REQUEST","reqId":"r19","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/hello.txt","fileSize":30}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r19","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=55 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=30 headHex=68656c6c6f2066726f6d204d61636869
[UPLOAD] [##########] 100% (30/30 bytes)
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r20","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_HELLO>"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=234 type=0x00 json={"kind":"RESPONSE","reqId":"r20","payload":{"groupId":1,"path":"/notes/hello.txt","size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>,"overwritten":false}}
[CLIENT] UPLOAD OK (<t> ms) path=/notes/hello.txt size=30 chunks=1 overwritten=false sha256=<SHA256_HELLO>
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=122 FILE_UPLOAD_INIT → [TX ->] len=116 FILE_UPLOAD_INIT → [RX <-] len=55 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=30 → [RX <-] len=200 FILE_UPLOAD_FINISH → [TX ->] len=234 FILE_UPLOAD_FINISH
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,FILE_UPLOAD_INIT,/notes/hello.txt,1,OK,,
<ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
```

#### D3.2.2 — `A: upload .tmp/demo-files/README.txt notes/README.txt`

**Command issued** (`A`, `T1`):

```text
A: upload .tmp/demo-files/README.txt notes/README.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"REQUEST","reqId":"r21","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/README.txt","fileSize":10}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r21","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=35 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=10 headHex=726561646d652076310a
[UPLOAD] [##########] 100% (10/10 bytes)
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r22","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_README>"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=235 type=0x00 json={"kind":"RESPONSE","reqId":"r22","payload":{"groupId":1,"path":"/notes/README.txt","size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>,"overwritten":false}}
[CLIENT] UPLOAD OK (<t> ms) path=/notes/README.txt size=10 chunks=1 overwritten=false sha256=<SHA256_README>
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=123 FILE_UPLOAD_INIT → [TX ->] len=116 FILE_UPLOAD_INIT → [RX <-] len=35 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=10 → [RX <-] len=200 FILE_UPLOAD_FINISH → [TX ->] len=235 FILE_UPLOAD_FINISH
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,FILE_UPLOAD_INIT,/notes/README.txt,1,OK,,
<ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
```

### D3.3 Browse folders & inspect metadata (ls, cd, info)

**Assumes:** A has `use 1` active; `/notes/hello.txt` (30 B) and `/notes/README.txt` (10 B) exist (D3.2).

#### D3.3.1 — `A: ls notes`

**Command issued** (`A`, `T1`):

```text
A: ls notes
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=90 type=0x00 json={"kind":"REQUEST","reqId":"r26","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/notes"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=417 type=0x00 json={"kind":"RESPONSE","reqId":"r26","payload":{"groupId":1,"path":"/notes","entries":[{"name":"hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>},{"name":"README.txt","isDir":false,"size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>}]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/notes","entries":[{"name":"hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>},{"name":"README.txt","isDir":false,"size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>}]}
----------------------------------------------------------------------------
 Group #1:/notes (2 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello.txt
 [FILE] 10           alice          <YYYY-MM-DD HH:mm>  README.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=90 DIR_LIST → [TX ->] len=417 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/notes,1,OK,,
```

#### D3.3.2 — `A: cd notes`

**Command issued** (`A`, `T1`):

```text
A: cd notes
```

**Client A (`T1`):** *(state gains `dir=/notes`)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=90 type=0x00 json={"kind":"REQUEST","reqId":"r27","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/notes"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=417 type=0x00 json={"kind":"RESPONSE","reqId":"r27","payload":{"groupId":1,"path":"/notes","entries":[{"name":"hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>},{"name":"README.txt","isDir":false,"size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>}]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/notes","entries":[{"name":"hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>},{"name":"README.txt","isDir":false,"size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>}]}
----------------------------------------------------------------------------
 Group #1:/notes (2 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello.txt
 [FILE] 10           alice          <YYYY-MM-DD HH:mm>  README.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/notes]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=90 DIR_LIST → [TX ->] len=417 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/notes,1,OK,,
```

#### D3.3.3 — `A: cd ..`

**Command issued** (`A`, `T1`):

```text
A: cd ..
```

**Client A (`T1`):** *(state back to `dir=/`)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r28","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=370 type=0x00 json={"kind":"RESPONSE","reqId":"r28","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}
----------------------------------------------------------------------------
 Group #1:/ (3 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  -            alice          <YYYY-MM-DD HH:mm>  archive
 [DIR]  -            alice          <YYYY-MM-DD HH:mm>  notes
 [DIR]  -            alice          <YYYY-MM-DD HH:mm>  reports
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=85 DIR_LIST → [TX ->] len=370 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```

#### D3.3.4 — `A: info notes/hello.txt`

**Command issued** (`A`, `T1`):

```text
A: info notes/hello.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=102 type=0x00 json={"kind":"REQUEST","reqId":"r29","cmd":"ENTRY_INFO","payload":{"groupId":1,"path":"/notes/hello.txt"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=228 type=0x00 json={"kind":"RESPONSE","reqId":"r29","payload":{"groupId":1,"path":"/notes/hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}}
[CLIENT] ENTRY_INFO OK (<t> ms) payload={"groupId":1,"path":"/notes/hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}
----------------------------------------------------------------------------
 Entry Info: /notes/hello.txt
----------------------------------------------------------------------------
   Type     : FILE
   Size     : 30 bytes
   SHA-256  : <SHA256_HELLO>
   Author   : alice
   Modified : <YYYY-MM-DD HH:mm>
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=102 ENTRY_INFO → [TX ->] len=228 ENTRY_INFO
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_INFO,/notes/hello.txt,1,OK,,
```

### D3.4 Download file with SHA-256 verification

**Assumes:** A is a member of group #1; `/notes/hello.txt` exists (D3.2); `.tmp/downloads/hello_down.txt` does not exist.

#### D3.4.1 — `A: download notes/hello.txt .tmp/downloads/hello_down.txt`

**Command issued** (`A`, `T1`):

```text
A: download notes/hello.txt .tmp/downloads/hello_down.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r30","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/notes/hello.txt","offset":0}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=199 type=0x00 json={"kind":"RESPONSE","reqId":"r30","payload":{"transferId":"<TRANSFER_ID>","fileSize":30,"sha256":"<SHA256_HELLO>","offset":0}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=55 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=30 headHex=68656c6c6f2066726f6d204d61636869
[DOWNLOAD] [##########] 100% (30/30 bytes)
[CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=.tmp/downloads/hello_down.txt size=30 resumedFrom=0 chunks=1 sha256=<SHA256_HELLO>
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=121 FILE_DOWNLOAD_INIT → [TX ->] len=199 FILE_DOWNLOAD_INIT → [TX ->] len=55 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=30
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,FILE_DOWNLOAD_INIT,/notes/hello.txt,1,OK,,
```

---

## D4. Membership: Join Requests, Invites & Roster (5 pts)

### D4.1 Join requests: request, list, approve

**Assumes:** group #1 exists (admin A); B registered, logged in, not a member yet (D2.1.3 showed B's role `NONE`).

#### D4.1.1 — `B: gjoin 1 Hi I am Bob`

**Command issued** (`B`, `T2`):

```text
B: gjoin 1 Hi I am Bob
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=104 type=0x00 json={"kind":"REQUEST","reqId":"r12","cmd":"GROUP_JOIN_REQ","payload":{"groupId":1,"message":"Hi I am Bob"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r12","payload":{"joinRequestId":1,"groupId":1,"status":"PENDING"}}
[CLIENT] GROUP_JOIN_REQ OK (<t> ms) payload={"joinRequestId":1,"groupId":1,"status":"PENDING"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Client A (`T1`)** *(async push notification)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=194 type=0x00 json={"kind":"EVENT","event":"JOIN_REQUESTED","eventId":1,"payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"Hi I am Bob"}}

[NOTIFICATION] New join request #1 for group #1 (cs310-project) from bob: "Hi I am Bob"
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=104 GROUP_JOIN_REQ → [TX ->] len=95 GROUP_JOIN_REQ → [TX ->] [conn#1 ... user=alice] len=194 EVENT JOIN_REQUESTED
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_JOIN_REQ,group:1,1,OK,,
```

#### D4.1.2 — `A: gpending 1`

**Command issued** (`A`, `T1`):

```text
A: gpending 1
```

**Client A (`T1`):** *(single pending request — join request #1 from bob)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=81 type=0x00 json={"kind":"REQUEST","reqId":"r33","cmd":"GROUP_JOIN_LIST","payload":{"groupId":1}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=226 type=0x00 json={"kind":"RESPONSE","reqId":"r33","payload":{"groupId":1,"requests":[{"joinRequestId":1,"userId":2,"username":"bob","fullName":"Bob Tran","message":"Hi I am Bob","status":"PENDING","createdAt":<ts>,"reviewedAt":null}]}}
[CLIENT] GROUP_JOIN_LIST OK (<t> ms) payload={"groupId":1,"requests":[{"joinRequestId":1,"userId":2,"username":"bob","fullName":"Bob Tran","message":"Hi I am Bob","status":"PENDING","createdAt":<ts>,"reviewedAt":null}]}
----------------------------------------------------------------------------
 Join Requests for Group #1 (1)
----------------------------------------------------------------------------
 REQ_ID  USER_ID  USERNAME       FULL_NAME          STATUS     MESSAGE
 1       2        bob            Bob Tran           PENDING    Hi I am Bob
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=81 GROUP_JOIN_LIST → [TX ->] len=226 GROUP_JOIN_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_JOIN_LIST,group:1,1,OK,,
```

#### D4.1.3 — `A: greview 1 ACCEPT`

**Command issued** (`A`, `T1`):

```text
A: greview 1 ACCEPT
```

**Client A (`T1`):** *(RX `GROUP_MEMBER_JOINED` event arrives inline between the `RESPONSE` and `[CLIENT]` lines)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=109 type=0x00 json={"kind":"REQUEST","reqId":"r35","cmd":"GROUP_JOIN_REVIEW","payload":{"joinRequestId":1,"decision":"ACCEPT"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=107 type=0x00 json={"kind":"RESPONSE","reqId":"r35","payload":{"joinRequestId":1,"groupId":1,"userId":2,"status":"ACCEPTED"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=156 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_JOINED","eventId":7,"payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob","byUser":"alice"}}
[CLIENT] GROUP_JOIN_REVIEW OK (<t> ms) payload={"joinRequestId":1,"groupId":1,"userId":2,"status":"ACCEPTED"}
[NOTIFICATION] User bob joined group #1 (cs310-project) (approved by alice).
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"EVENT","event":"JOIN_ACCEPTED","eventId":6,"payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project"}}

[NOTIFICATION] Your join request #1 for group #1 (cs310-project) was ACCEPTED!
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r17","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=212 type=0x00 json={"kind":"RESPONSE","reqId":"r17","payload":{"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"MEMBER","adminUserId":1,"adminUsername":"alice"}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=109 GROUP_JOIN_REVIEW → [TX ->] len=107 GROUP_JOIN_REVIEW → [TX ->] [conn#2 ... user=bob] len=123 EVENT JOIN_ACCEPTED → [TX ->] [conn#1 ... user=alice] len=156 EVENT GROUP_MEMBER_JOINED → [RX <-] [conn#2 ... user=bob] len=79 GROUP_LIST (auto cache refresh) → [TX ->] len=212 GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_JOIN_REVIEW,joinRequest:1,0,OK,,
<ts>,2,bob,GROUP_LIST,,0,OK,,
```


#### D4.1.4 — `A: gmembers 1`

**Command issued** (`A`, `T1`):

```text
A: gmembers 1
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r42","cmd":"GROUP_MEMBERS","payload":{"groupId":1}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=261 type=0x00 json={"kind":"RESPONSE","reqId":"r42","payload":{"groupId":1,"members":[{"userId":1,"username":"alice","fullName":"Alice Nguyen","role":"ADMIN","joinedAt":<ts>},{"userId":2,"username":"bob","fullName":"Bob Tran","role":"MEMBER","joinedAt":<ts>}]}}
[CLIENT] GROUP_MEMBERS OK (<t> ms) payload={"groupId":1,"members":[{"userId":1,"username":"alice","fullName":"Alice Nguyen","role":"ADMIN","joinedAt":<ts>},{"userId":2,"username":"bob","fullName":"Bob Tran","role":"MEMBER","joinedAt":<ts>}]}
### D4.2 Invites: create, list, respond/accept

**Assumes:** B is already a member of group #1 (D4.1), so A creates a second group (`cs310-lab`, `groupId=2`) to invite B into.

#### D4.2.1 — `A: gcreate cs310-lab Lab shared workspace`

**Command issued** (`A`, `T1`):

```text
A: gcreate cs310-lab Lab shared workspace
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=127 type=0x00 json={"kind":"REQUEST","reqId":"r36","cmd":"GROUP_CREATE","payload":{"groupName":"cs310-lab","description":"Lab shared workspace"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=174 type=0x00 json={"kind":"RESPONSE","reqId":"r36","payload":{"groupId":2,"groupName":"cs310-lab","description":"Lab shared workspace","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}}
[CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":2,"groupName":"cs310-lab","description":"Lab shared workspace","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=127 GROUP_CREATE → [TX ->] len=174 GROUP_CREATE
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_CREATE,cs310-lab,0,OK,,
```


#### D4.2.2 — `A: groups`

**Command issued** (`A`, `T1`):

```text
A: groups
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"filter":"ALL","groups":[...]}}
[CLIENT] GROUP_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Groups (ALL): 2
----------------------------------------------------------------------------
 ID    NAME                   ROLE       ADMIN            DESCRIPTION
 1     cs310-project          ADMIN      alice            Term project shared files
 2     cs310-lab              ADMIN      alice            Lab shared workspace
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_LIST → [TX ->] len=<len> GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_LIST,,0,OK,,
```
#### D4.2.3 — `A: ginvite 2 bob Join Lab too`

**Command issued** (`A`, `T1`):

```text
A: ginvite 2 bob Join Lab too
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=120 type=0x00 json={"kind":"REQUEST","reqId":"r37","cmd":"GROUP_INVITE","payload":{"groupId":2,"username":"bob","message":"Join Lab too"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=132 type=0x00 json={"kind":"RESPONSE","reqId":"r37","payload":{"inviteId":1,"groupId":2,"inviteeUserId":2,"inviteeUsername":"bob","status":"PENDING"}}
[CLIENT] GROUP_INVITE OK (<t> ms) payload={"inviteId":1,"groupId":2,"inviteeUserId":2,"inviteeUsername":"bob","status":"PENDING"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push notification)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=167 type=0x00 json={"kind":"EVENT","event":"INVITE_RECEIVED","eventId":8,"payload":{"inviteId":1,"groupId":2,"groupName":"cs310-lab","inviterUsername":"alice","message":"Join Lab too"}}

[NOTIFICATION] New invite #1 for group #2 (cs310-lab) from alice: "Join Lab too"
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=120 GROUP_INVITE → [TX ->] len=132 GROUP_INVITE → [TX ->] [conn#2 ... user=bob] len=167 EVENT INVITE_RECEIVED
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_INVITE,bob,2,OK,,
```

#### D4.2.4 — `A: ginvites 2`

**Command issued** (`A`, `T1`):

```text
A: ginvites 2
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=83 type=0x00 json={"kind":"REQUEST","reqId":"r38","cmd":"GROUP_INVITE_LIST","payload":{"groupId":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=231 type=0x00 json={"kind":"RESPONSE","reqId":"r38","payload":{"groupId":2,"invites":[{"inviteId":1,"inviteeUserId":2,"username":"bob","fullName":"Bob Tran","message":"Join Lab too","status":"PENDING","createdAt":<ts>,"respondedAt":null}]}}
[CLIENT] GROUP_INVITE_LIST OK (<t> ms) payload={"groupId":2,"invites":[{"inviteId":1,"inviteeUserId":2,"username":"bob","fullName":"Bob Tran","message":"Join Lab too","status":"PENDING","createdAt":<ts>,"respondedAt":null}]}
----------------------------------------------------------------------------
 Invites for Group #2 (1)
----------------------------------------------------------------------------
 INVITE_ID USER_ID  USERNAME       FULL_NAME          MESSAGE        STATUS     CREATED          RESPONDED
 1         2        bob            Bob Tran           Join Lab too PENDING    <YYYY-MM-DD HH:mm> -
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=83 GROUP_INVITE_LIST → [TX ->] len=231 GROUP_INVITE_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_INVITE_LIST,group:2,2,OK,,
```

#### D4.2.5 — `B: myinvites`

**Command issued** (`B`, `T2`):

```text
B: myinvites
```

**Client B (`T2`):** *(one `PENDING` invite — invite #1)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=72 type=0x00 json={"kind":"REQUEST","reqId":"r18","cmd":"GROUP_INVITE_MINE","payload":{}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=354 type=0x00 json={"kind":"RESPONSE","reqId":"r18","payload":{"invites":[{"inviteId":1,"groupId":2,"groupName":"cs310-lab","message":"Join Lab too","status":"PENDING","createdAt":<ts>,"respondedAt":null}]}}
[CLIENT] GROUP_INVITE_MINE OK (<t> ms) payload={"invites":[{"inviteId":1,"groupId":2,"groupName":"cs310-lab","message":"Join Lab too","status":"PENDING","createdAt":<ts>,"respondedAt":null}]}
----------------------------------------------------------------------------
 My Invites (1)
----------------------------------------------------------------------------
 INVITE_ID GROUP_ID GROUP_NAME           MESSAGE            STATUS     CREATED          RESPONDED
 1         2        cs310-lab            Join Lab too PENDING    <YYYY-MM-DD HH:mm> -
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=72 GROUP_INVITE_MINE → [TX ->] len=354 GROUP_INVITE_MINE
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_INVITE_MINE,,0,OK,,
```

#### D4.2.6 — `B: irespond 1 ACCEPT`

**Command issued** (`B`, `T2`):

```text
B: irespond 1 ACCEPT
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=107 type=0x00 json={"kind":"REQUEST","reqId":"r19","cmd":"GROUP_INVITE_RESPOND","payload":{"inviteId":1,"decision":"ACCEPT"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=102 type=0x00 json={"kind":"RESPONSE","reqId":"r19","payload":{"inviteId":1,"groupId":2,"userId":2,"status":"ACCEPTED"}}
[CLIENT] GROUP_INVITE_RESPOND OK (<t> ms) payload={"inviteId":1,"groupId":2,"userId":2,"status":"ACCEPTED"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Client A (`T1`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=159 type=0x00 json={"kind":"EVENT","event":"INVITE_ACCEPTED","eventId":11,"payload":{"inviteId":1,"groupId":2,"groupName":"cs310-lab","inviteeUserId":2,"inviteeUsername":"bob"}}

[NOTIFICATION] Invite #1 for group #2 (cs310-lab) was ACCEPTED by bob.
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=151 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_JOINED","eventId":12,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"bob"}}
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r41","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}

[NOTIFICATION] User bob joined group #2 (cs310-lab) (approved by bob).
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=341 type=0x00 json={"kind":"RESPONSE","reqId":"r41","payload":{"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"ADMIN","adminUserId":1,"adminUsername":"alice"},{"groupId":2,"groupName":"cs310-lab","description":"Lab shared workspace","role":"ADMIN","adminUserId":1,"adminUsername":"alice"}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=107 GROUP_INVITE_RESPOND → [TX ->] len=102 GROUP_INVITE_RESPOND → [TX ->] [conn#1 ... user=alice] len=159 EVENT INVITE_ACCEPTED → [TX ->] [conn#1 ... user=alice] len=151 EVENT GROUP_MEMBER_JOINED → [RX <-] [conn#1 ... user=alice] len=79 GROUP_LIST (auto cache refresh) → [TX ->] len=341 GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_INVITE_RESPOND,,0,OK,,
<ts>,1,alice,GROUP_LIST,,0,OK,,
```


#### D4.2.7 — `A: gmembers 2`

**Command issued** (`A`, `T1`):

```text
A: gmembers 2
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_MEMBERS","payload":{"groupId":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":2,"members":[...]}}
[CLIENT] GROUP_MEMBERS OK (<t> ms)
----------------------------------------------------------------------------
 Group #2 Members (2)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
 2        bob                Bob Tran               MEMBER
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_MEMBERS → [TX ->] len=<len> GROUP_MEMBERS
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_MEMBERS,group:2,2,OK,,
```
----------------------------------------------------------------------------
 Group #1 Members (2)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
 2        bob                Bob Tran               MEMBER
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=79 GROUP_MEMBERS → [TX ->] len=261 GROUP_MEMBERS
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_MEMBERS,group:1,1,OK,,
```

---

## D5. Access Control (RBAC) (2 pts)

### D5.1 RBAC — non-member denial (bob on unjoined group #3)

**Assumes:** B is logged in and **not** a member of group #3 created in step 1.

#### D5.1.1 — `A: gcreate private-vault Admin only`

**Command issued** (`A`, `T1`):

```text
A: gcreate private-vault Admin only
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r43","cmd":"GROUP_CREATE","payload":{"groupName":"private-vault","description":"Admin only"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=168 type=0x00 json={"kind":"RESPONSE","reqId":"r43","payload":{"groupId":3,"groupName":"private-vault","description":"Admin only","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}}
[CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":3,"groupName":"private-vault","description":"Admin only","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=121 GROUP_CREATE → [TX ->] len=168 GROUP_CREATE
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_CREATE,private-vault,0,OK,,
```


#### D5.1.2 — `A: groups`

**Command issued** (`A`, `T1`):

```text
A: groups
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"filter":"ALL","groups":[...]}}
[CLIENT] GROUP_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Groups (ALL): 3
----------------------------------------------------------------------------
 ID    NAME                   ROLE       ADMIN            DESCRIPTION
 1     cs310-project          ADMIN      alice            Term project shared files
 2     cs310-lab              ADMIN      alice            Lab shared workspace
 3     private-vault          ADMIN      alice            Admin only
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_LIST → [TX ->] len=<len> GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_LIST,,0,OK,,
```
#### D5.1.3 — `B: use 3`

**Command issued** (`B`, `T2`):

```text
B: use 3
```

**Client B (`T2`):** *(state stays without `group=`)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r20","cmd":"DIR_LIST","payload":{"groupId":3,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=141 type=0x00 json={"kind":"RESPONSE","reqId":"r20","error":{"code":"FORBIDDEN_NOT_MEMBER","message":"Only approved members of group 3 can perform DIR_LIST."}}
[CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 3 can perform DIR_LIST.
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST → [TX ->] len=141 DIR_LIST (error FORBIDDEN_NOT_MEMBER)
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,DIR_LIST,/,3,DENIED,FORBIDDEN_NOT_MEMBER,Only approved members of group 3 can perform DIR_LIST.
```

### D5.2 RBAC — member vs admin (member access + non-admin denial on group #1)

**Assumes:** B is a MEMBER of group #1 (not admin, D4.1).

#### D5.2.1 — `B: use 1`

**Command issued** (`B`, `T2`):

```text
B: use 1
```

**Client B (`T2`):** *(member read works; state gains `group=#1 dir=/` — also B's workspace for D6.2.2)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r24","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=370 type=0x00 json={"kind":"RESPONSE","reqId":"r24","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}
----------------------------------------------------------------------------
 Group #1:/ (3 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  -            alice          <YYYY-MM-DD HH:mm>  archive
 [DIR]  -            alice          <YYYY-MM-DD HH:mm>  notes
 [DIR]  -            alice          <YYYY-MM-DD HH:mm>  reports
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST → [TX ->] len=370 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,DIR_LIST,/,1,OK,,
```

#### D5.2.2 — `B: gupdate 1 newname`

**Command issued** (`B`, `T2`):

```text
B: gupdate 1 newname
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=100 type=0x00 json={"kind":"REQUEST","reqId":"r27","cmd":"GROUP_UPDATE","payload":{"groupId":1,"groupName":"newname"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=128 type=0x00 json={"kind":"RESPONSE","reqId":"r27","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_UPDATE."}}
[CLIENT] GROUP_UPDATE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=100 GROUP_UPDATE → [TX ->] len=128 GROUP_UPDATE (error FORBIDDEN_NOT_ADMIN)
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_UPDATE,newname,1,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_UPDATE.
```

---

## D6. Streaming & Large File Transfers (3 pts)

### D6.1 Large streamed upload with progress

**Assumes:** A logged in with `use 1` active (D3.1); `.tmp/demo-files/big.bin` (96 KiB, exactly 3 × 32 KiB chunks) and `<SHA256_BIG>` printed by `./init-demo.sh`; B is a member of group #1 (D4.1).

> Both uploads **and** downloads are paced by `--chunk-delay-ms 3000` (3 s per 32 KiB chunk; `--download-chunk-delay-ms` is the legacy alias), so the 3-chunk `big.bin` stays visible in flight for `transfers`/`status` — in a live smoke test the upload finished in ≈9 s (3 × 3 s ingest pauses, the last one just before `FILE_UPLOAD_FINISH`) and download chunks arrived 3 s apart (last chunk ≈6 s).

#### D6.1.1 — `A: upload .tmp/demo-files/big.bin big.bin`

**Command issued** (`A`, `T1`):

```text
A: upload .tmp/demo-files/big.bin big.bin
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=117 type=0x00 json={"kind":"REQUEST","reqId":"r45","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","fileSize":98304}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r45","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
[UPLOAD] [###-------] 33% (32768/98304 bytes)
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
[UPLOAD] [######----] 66% (65536/98304 bytes)
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=65536 chunkLen=32768 headHex=<32 hex chars>
[UPLOAD] [##########] 100% (98304/98304 bytes)
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r46","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_BIG>"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=229 type=0x00 json={"kind":"RESPONSE","reqId":"r46","payload":{"groupId":1,"path":"/big.bin","size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>,"overwritten":false}}
[CLIENT] UPLOAD OK (<t> ms) path=/big.bin size=98304 chunks=3 overwritten=false sha256=<SHA256_BIG>
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=225 type=0x00 json={"kind":"EVENT","event":"GROUP_FILE_ADDED","eventId":14,"payload":{"groupId":1,"path":"/big.bin","byUser":"alice","size":98304,"sha256":"<SHA256_BIG>","overwritten":false}}

[NOTIFICATION] Group #1 file '/big.bin' (98304 bytes) uploaded by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r31","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=536 type=0x00 json={"kind":"RESPONSE","reqId":"r31","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-]/[TX ->] [conn#1 ... user=alice] FILE_UPLOAD_INIT, 0x01 ×3, FILE_UPLOAD_FINISH → [TX ->] [conn#2 ... user=bob] EVENT GROUP_FILE_ADDED → conn#2 DIR_LIST (auto cache refresh)
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,FILE_UPLOAD_INIT,/big.bin,1,OK,,
<ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D6.1.2 — `A: ls`

**Command issued** (`A`, `T1`):

```text
A: ls
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/ (4 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  archive
 [FILE] 98304        alice          <YYYY-MM-DD HH:mm>  big.bin
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  notes
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  reports
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```
### D6.2 Concurrent downloads with byte/SHA-256 verification

**Assumes:** `/big.bin` exists in group #1 (D6.1); both A and B have `use 1` active; destinations do not exist.

#### D6.2.1 — `A: download big.bin .tmp/downloads/big_down_alice.bin`

**Command issued** (`A`, `T1`):

```text
A: download big.bin .tmp/downloads/big_down_alice.bin
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r49","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","offset":0}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=202 type=0x00 json={"kind":"RESPONSE","reqId":"r49","payload":{"transferId":"<TRANSFER_ID>","fileSize":98304,"sha256":"<SHA256_BIG>","offset":0}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
[DOWNLOAD] [###-------] 33% (32768/98304 bytes)
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
[DOWNLOAD] [######----] 66% (65536/98304 bytes)
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=65536 chunkLen=32768 headHex=<32 hex chars>
[DOWNLOAD] [##########] 100% (98304/98304 bytes)
[CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=.tmp/downloads/big_down_alice.bin size=98304 resumedFrom=0 chunks=3 sha256=<SHA256_BIG>
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-]/[TX ->] [conn#1 ... user=alice] FILE_DOWNLOAD_INIT + 0x01 ×3 ([TX ->])
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,FILE_DOWNLOAD_INIT,/big.bin,1,OK,,
```

#### D6.2.2 — `B: download big.bin .tmp/downloads/big_down_bob.bin` (roughly at the same time as D6.2.1)

**Command issued** (`B`, `T2`):

```text
B: download big.bin .tmp/downloads/big_down_bob.bin
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r33","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","offset":0}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=202 type=0x00 json={"kind":"RESPONSE","reqId":"r33","payload":{"transferId":"<TRANSFER_ID>","fileSize":98304,"sha256":"<SHA256_BIG>","offset":0}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
[DOWNLOAD] [###-------] 33% (32768/98304 bytes)
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
[DOWNLOAD] [######----] 66% (65536/98304 bytes)
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 uuid=<TRANSFER_ID> offset=65536 chunkLen=32768 headHex=<32 hex chars>
[DOWNLOAD] [##########] 100% (98304/98304 bytes)
[CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=.tmp/downloads/big_down_bob.bin size=98304 resumedFrom=0 chunks=3 sha256=<SHA256_BIG>
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-]/[TX ->] [conn#2 ... user=bob] FILE_DOWNLOAD_INIT + 0x01 ×3 ([TX ->])
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,FILE_DOWNLOAD_INIT,/big.bin,1,OK,,
```

---

## D7. File & Folder Operations (5 pts)

### D7.1 File operations: rename, move, copy, delete

**Assumes:** A is admin of group #1 with `use 1` active; `/notes/hello.txt` exists (D3.2); B is a member online to observe pushes.

#### D7.1.1 — `A: rename notes/hello.txt hello-v1.txt`

**Command issued** (`A`, `T1`):

```text
A: rename notes/hello.txt hello-v1.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=129 type=0x00 json={"kind":"REQUEST","reqId":"r53","cmd":"ENTRY_RENAME","payload":{"groupId":1,"path":"/notes/hello.txt","newName":"hello-v1.txt"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=160 type=0x00 json={"kind":"RESPONSE","reqId":"r53","payload":{"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,"modifiedAt":<ts>}}
[CLIENT] ENTRY_RENAME OK (<t> ms) payload={"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,"modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=176 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_RENAMED","eventId":16,"payload":{"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,"byUser":"alice"}}

[NOTIFICATION] Group #1 file renamed '/notes/hello.txt' -> '/notes/hello-v1.txt' by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r34","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=536 type=0x00 json={"kind":"RESPONSE","reqId":"r34","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=129 ENTRY_RENAME → [TX ->] len=160 ENTRY_RENAME → [TX ->] [conn#2 ... user=bob] len=176 EVENT GROUP_ENTRY_RENAMED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=539 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_RENAME,/notes/hello.txt,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.1.2 — `A: ls notes`

**Command issued** (`A`, `T1`):

```text
A: ls notes
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/notes"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/notes","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/notes (2 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 10           alice          <YYYY-MM-DD HH:mm>  README.txt
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello-v1.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/notes,1,OK,,
```
#### D7.1.3 — `A: mv notes/hello-v1.txt reports/hello-v1.txt`

**Command issued** (`A`, `T1`):

```text
A: mv notes/hello-v1.txt reports/hello-v1.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=140 type=0x00 json={"kind":"REQUEST","reqId":"r54","cmd":"ENTRY_MOVE","payload":{"groupId":1,"path":"/notes/hello-v1.txt","destPath":"/reports/hello-v1.txt"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=165 type=0x00 json={"kind":"RESPONSE","reqId":"r54","payload":{"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,"modifiedAt":<ts>}}
[CLIENT] ENTRY_MOVE OK (<t> ms) payload={"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,"modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=179 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_MOVED","eventId":17,"payload":{"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,"byUser":"alice"}}

[NOTIFICATION] Group #1 file moved '/notes/hello-v1.txt' -> '/reports/hello-v1.txt' by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r35","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=536 type=0x00 json={"kind":"RESPONSE","reqId":"r35","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=140 ENTRY_MOVE → [TX ->] len=165 ENTRY_MOVE → [TX ->] [conn#2 ... user=bob] len=179 EVENT GROUP_ENTRY_MOVED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=539 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_MOVE,/notes/hello-v1.txt,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.1.4 — `A: ls reports`

**Command issued** (`A`, `T1`):

```text
A: ls reports
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/reports"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/reports","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/reports (1 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello-v1.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/reports,1,OK,,
```
#### D7.1.5 — `A: cp reports/hello-v1.txt notes/hello-copy.txt`

**Command issued** (`A`, `T1`):

```text
A: cp reports/hello-v1.txt notes/hello-copy.txt
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=142 type=0x00 json={"kind":"REQUEST","reqId":"r55","cmd":"ENTRY_COPY","payload":{"groupId":1,"path":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=254 type=0x00 json={"kind":"RESPONSE","reqId":"r55","payload":{"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","modifiedAt":<ts>}}
[CLIENT] ENTRY_COPY OK (<t> ms) payload={"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=269 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_COPIED","eventId":18,"payload":{"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","byUser":"alice"}}

[NOTIFICATION] Group #1 file copied '/reports/hello-v1.txt' -> '/notes/hello-copy.txt' by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r36","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=536 type=0x00 json={"kind":"RESPONSE","reqId":"r36","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=142 ENTRY_COPY → [TX ->] len=254 ENTRY_COPY → [TX ->] [conn#2 ... user=bob] len=269 EVENT GROUP_ENTRY_COPIED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=539 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_COPY,/reports/hello-v1.txt,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.1.6 — `A: ls notes`

**Command issued** (`A`, `T1`):

```text
A: ls notes
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/notes"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/notes","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/notes (2 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 10           alice          <YYYY-MM-DD HH:mm>  README.txt
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello-copy.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/notes,1,OK,,
```
#### D7.1.7 — `A: del notes/hello-copy.txt false`

**Command issued** (`A`, `T1`):

```text
A: del notes/hello-copy.txt false
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=127 type=0x00 json={"kind":"REQUEST","reqId":"r56","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/notes/hello-copy.txt","recursive":false}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=137 type=0x00 json={"kind":"RESPONSE","reqId":"r56","payload":{"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"deleted":true,"removedEntries":1}}
[CLIENT] ENTRY_DELETE OK (<t> ms) payload={"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"deleted":true,"removedEntries":1}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=183 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_DELETED","eventId":19,"payload":{"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"recursive":false,"removedEntries":1,"byUser":"alice"}}

[NOTIFICATION] Group #1 file '/notes/hello-copy.txt' deleted by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r37","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=536 type=0x00 json={"kind":"RESPONSE","reqId":"r37","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=127 ENTRY_DELETE → [TX ->] len=137 ENTRY_DELETE → [TX ->] [conn#2 ... user=bob] len=183 EVENT GROUP_ENTRY_DELETED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=539 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_DELETE,/notes/hello-copy.txt,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.1.8 — `A: ls notes`

**Command issued** (`A`, `T1`):

```text
A: ls notes
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/notes"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/notes","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/notes (1 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 10           alice          <YYYY-MM-DD HH:mm>  README.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/notes,1,OK,,
```
### D7.2 Folder operations: rename, move, copy, recursive delete

**Assumes:** A is admin; `/reports/hello-v1.txt` exists (D7.1); `/archive/snapshots` exists (D3.1); B is online as observer. (*create* was demonstrated in D3.1 via `mkdir`)

#### D7.2.1 — `A: rename reports reports-2026`

**Command issued** (`A`, `T1`):

```text
A: rename reports reports-2026
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r57","cmd":"ENTRY_RENAME","payload":{"groupId":1,"path":"/reports","newName":"reports-2026"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=145 type=0x00 json={"kind":"RESPONSE","reqId":"r57","payload":{"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,"modifiedAt":<ts>}}
[CLIENT] ENTRY_RENAME OK (<t> ms) payload={"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,"modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=161 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_RENAMED","eventId":20,"payload":{"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,"byUser":"alice"}}

[NOTIFICATION] Group #1 folder renamed '/reports' -> '/reports-2026' by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r38","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=541 type=0x00 json={"kind":"RESPONSE","reqId":"r38","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports-2026","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=121 ENTRY_RENAME → [TX ->] len=145 ENTRY_RENAME → [TX ->] [conn#2 ... user=bob] len=161 EVENT GROUP_ENTRY_RENAMED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=544 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_RENAME,/reports,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.2.2 — `A: ls`

**Command issued** (`A`, `T1`):

```text
A: ls
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/ (4 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  archive
 [FILE] 98304        alice          <YYYY-MM-DD HH:mm>  big.bin
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  notes
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  reports-2026
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```
#### D7.2.3 — `A: mv reports-2026 archive/reports-2026`

**Command issued** (`A`, `T1`):

```text
A: mv reports-2026 archive/reports-2026
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=134 type=0x00 json={"kind":"REQUEST","reqId":"r58","cmd":"ENTRY_MOVE","payload":{"groupId":1,"path":"/reports-2026","destPath":"/archive/reports-2026"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=158 type=0x00 json={"kind":"RESPONSE","reqId":"r58","payload":{"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,"modifiedAt":<ts>}}
[CLIENT] ENTRY_MOVE OK (<t> ms) payload={"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,"modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=172 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_MOVED","eventId":21,"payload":{"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,"byUser":"alice"}}

[NOTIFICATION] Group #1 folder moved '/reports-2026' -> '/archive/reports-2026' by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r39","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=439 type=0x00 json={"kind":"RESPONSE","reqId":"r39","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=134 ENTRY_MOVE → [TX ->] len=158 ENTRY_MOVE → [TX ->] [conn#2 ... user=bob] len=172 EVENT GROUP_ENTRY_MOVED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=442 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_MOVE,/reports-2026,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```

#### D7.2.4 — `A: ls archive/reports-2026`

**Command issued** (`A`, `T1`):

```text
A: ls archive/reports-2026
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r59","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/archive/reports-2026"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=269 type=0x00 json={"kind":"RESPONSE","reqId":"r59","payload":{"groupId":1,"path":"/archive/reports-2026","entries":[{"name":"hello-v1.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/archive/reports-2026","entries":[{"name":"hello-v1.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}]}
----------------------------------------------------------------------------
 Group #1:/archive/reports-2026 (1 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello-v1.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=105 DIR_LIST → [TX ->] len=269 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/archive/reports-2026,1,OK,,
```

#### D7.2.5 — `A: cp archive/reports-2026 reports-restore`

**Command issued** (`A`, `T1`):

```text
A: cp archive/reports-2026 reports-restore
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=137 type=0x00 json={"kind":"REQUEST","reqId":"r60","cmd":"ENTRY_COPY","payload":{"groupId":1,"path":"/archive/reports-2026","destPath":"/reports-restore"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=183 type=0x00 json={"kind":"RESPONSE","reqId":"r60","payload":{"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,"size":0,"sha256":"","modifiedAt":<ts>}}
[CLIENT] ENTRY_COPY OK (<t> ms) payload={"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,"size":0,"sha256":"","modifiedAt":<ts>}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=198 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_COPIED","eventId":22,"payload":{"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,"size":0,"sha256":"","byUser":"alice"}}

[NOTIFICATION] Group #1 folder copied '/archive/reports-2026' -> '/reports-restore' by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r40","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=544 type=0x00 json={"kind":"RESPONSE","reqId":"r40","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports-restore","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=137 ENTRY_COPY → [TX ->] len=183 ENTRY_COPY → [TX ->] [conn#2 ... user=bob] len=198 EVENT GROUP_ENTRY_COPIED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=547 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_COPY,/archive/reports-2026,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```

#### D7.2.6 — `A: ls reports-restore`

**Command issued** (`A`, `T1`):

```text
A: ls reports-restore
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=100 type=0x00 json={"kind":"REQUEST","reqId":"r61","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/reports-restore"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=264 type=0x00 json={"kind":"RESPONSE","reqId":"r61","payload":{"groupId":1,"path":"/reports-restore","entries":[{"name":"hello-v1.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}]}}
[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/reports-restore","entries":[{"name":"hello-v1.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}]}
----------------------------------------------------------------------------
 Group #1:/reports-restore (1 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          <YYYY-MM-DD HH:mm>  hello-v1.txt
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=100 DIR_LIST → [TX ->] len=264 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/reports-restore,1,OK,,
```

#### D7.2.7 — `A: del reports-restore true`

**Command issued** (`A`, `T1`):

```text
A: del reports-restore true
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r62","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/reports-restore","recursive":true}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=131 type=0x00 json={"kind":"RESPONSE","reqId":"r62","payload":{"groupId":1,"path":"/reports-restore","isDir":true,"deleted":true,"removedEntries":2}}
[CLIENT] ENTRY_DELETE OK (<t> ms) payload={"groupId":1,"path":"/reports-restore","isDir":true,"deleted":true,"removedEntries":2}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=176 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_DELETED","eventId":23,"payload":{"groupId":1,"path":"/reports-restore","isDir":true,"recursive":true,"removedEntries":2,"byUser":"alice"}}

[NOTIFICATION] Group #1 folder '/reports-restore' deleted by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r41","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=439 type=0x00 json={"kind":"RESPONSE","reqId":"r41","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=121 ENTRY_DELETE → [TX ->] len=131 ENTRY_DELETE → [TX ->] [conn#2 ... user=bob] len=176 EVENT GROUP_ENTRY_DELETED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=442 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_DELETE,/reports-restore,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.2.8 — `A: ls`

**Command issued** (`A`, `T1`):

```text
A: ls
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/ (3 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  archive
 [FILE] 98304        alice          <YYYY-MM-DD HH:mm>  big.bin
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  notes
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```
#### D7.2.9 — `A: del archive true`

**Command issued** (`A`, `T1`):

```text
A: del archive true
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r64","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/archive","recursive":true}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"RESPONSE","reqId":"r64","payload":{"groupId":1,"path":"/archive","isDir":true,"deleted":true,"removedEntries":4}}
[CLIENT] ENTRY_DELETE OK (<t> ms) payload={"groupId":1,"path":"/archive","isDir":true,"deleted":true,"removedEntries":4}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async push + auto cache refresh)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=168 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_DELETED","eventId":24,"payload":{"groupId":1,"path":"/archive","isDir":true,"recursive":true,"removedEntries":4,"byUser":"alice"}}

[NOTIFICATION] Group #1 folder '/archive' deleted by alice.
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r42","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=342 type=0x00 json={"kind":"RESPONSE","reqId":"r42","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":98304,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=113 ENTRY_DELETE → [TX ->] len=123 ENTRY_DELETE → [TX ->] [conn#2 ... user=bob] len=168 EVENT GROUP_ENTRY_DELETED → [RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh) → [TX ->] len=345 DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,ENTRY_DELETE,/archive,1,OK,,
<ts>,2,bob,DIR_LIST,/,1,OK,,
```


#### D7.2.10 — `A: ls`

**Command issued** (`A`, `T1`):

```text
A: ls
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"path":"/","entries":[...]}}
[CLIENT] DIR_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Group #1:/ (2 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 98304        alice          <YYYY-MM-DD HH:mm>  big.bin
 [DIR]  0            alice          <YYYY-MM-DD HH:mm>  notes
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> DIR_LIST → [TX ->] len=<len> DIR_LIST
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,DIR_LIST,/,1,OK,,
```
---

## D8. Remove & Leave Group (2 pts)

### D8.1 Kick member (bob from group #2)

**Assumes:** B (id=2) is a member of group #2 (`cs310-lab`, joined via invite in D4.2); A is admin.

#### D8.1.1 — `A: gmembers 2` *(before kick)*

**Command issued** (`A`, `T1`):

```text
A: gmembers 2
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_MEMBERS","payload":{"groupId":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":2,"members":[...]}}
[CLIENT] GROUP_MEMBERS OK (<t> ms)
----------------------------------------------------------------------------
 Group #2 Members (2)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
 2        bob                Bob Tran               MEMBER
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_MEMBERS → [TX ->] len=<len> GROUP_MEMBERS
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_MEMBERS,group:2,2,OK,,
```

#### D8.1.2 — `A: kick 2 2`

**Command issued** (`A`, `T1`):

```text
A: kick 2 2
```

**Client A (`T1`):** *(kick response + A's own copy of the removal event)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r65","cmd":"GROUP_KICK","payload":{"groupId":2,"targetUserId":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=84 type=0x00 json={"kind":"RESPONSE","reqId":"r65","payload":{"groupId":2,"userId":2,"removed":true}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":26,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
[NOTIFICATION] User bob was removed from group #2 (cs310-lab) by alice.
[CLIENT] GROUP_KICK OK (<t> ms) payload={"groupId":2,"userId":2,"removed":true}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Client B (`T2`)** *(async during A's kick; `bob`'s membership in group #2 ends)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":25,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
[NOTIFICATION] User bob was removed from group #2 (cs310-lab) by alice.
```

**Server S (`A0`):** *(one stored event copy per recipient — each gets its own `eventId`)*

```text
[HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r65","cmd":"GROUP_KICK","payload":{"groupId":2,"targetUserId":2}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=84 type=0x00 json={"kind":"RESPONSE","reqId":"r65","payload":{"groupId":2,"userId":2,"removed":true}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":26,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
[HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":25,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_KICK,user:2,2,OK,,
```


#### D8.1.3 — `A: gmembers 2`

**Command issued** (`A`, `T1`):

```text
A: gmembers 2
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_MEMBERS","payload":{"groupId":2}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":2,"members":[...]}}
[CLIENT] GROUP_MEMBERS OK (<t> ms)
----------------------------------------------------------------------------
 Group #2 Members (1)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_MEMBERS → [TX ->] len=<len> GROUP_MEMBERS
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_MEMBERS,group:2,2,OK,,
```
### D8.2 Leave group (bob leaves group #1)

**Assumes:** B is a member of group #1 (D4.1); A is the group admin.

#### D8.2.1 — `A: gmembers 1` *(before leave)*

**Command issued** (`A`, `T1`):

```text
A: gmembers 1
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_MEMBERS","payload":{"groupId":1}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"members":[...]}}
[CLIENT] GROUP_MEMBERS OK (<t> ms)
----------------------------------------------------------------------------
 Group #1 Members (2)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
 2        bob                Bob Tran               MEMBER
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_MEMBERS → [TX ->] len=<len> GROUP_MEMBERS
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_MEMBERS,group:1,1,OK,,
```

#### D8.2.2 — `B: gleave 1`

**Command issued** (`B`, `T2`):

```text
B: gleave 1
```

**Client B (`T2`):** *(state drops `group=#1`)*

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=77 type=0x00 json={"kind":"REQUEST","reqId":"r46","cmd":"GROUP_LEAVE","payload":{"groupId":1}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=70 type=0x00 json={"kind":"RESPONSE","reqId":"r46","payload":{"groupId":1,"left":true}}
[CLIENT] GROUP_LEAVE OK (<t> ms) payload={"groupId":1,"left":true}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Client A (`T1`)** *(async during B's leave)*:

```text
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=138 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_LEFT","eventId":27,"payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob"}}
[NOTIFICATION] User bob left group #1 (cs310-project).
```

**Server S (`A0`):**

```text
[HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=77 type=0x00 json={"kind":"REQUEST","reqId":"r46","cmd":"GROUP_LEAVE","payload":{"groupId":1}}
[HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=70 type=0x00 json={"kind":"RESPONSE","reqId":"r46","payload":{"groupId":1,"left":true}}
[HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=138 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_LEFT","eventId":27,"payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob"}}
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_LEAVE,group:1,1,OK,,
```


#### D8.2.3 — `A: gmembers 1`

**Command issued** (`A`, `T1`):

```text
A: gmembers 1
```

**Client A (`T1`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_MEMBERS","payload":{"groupId":1}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"groupId":1,"members":[...]}}
[CLIENT] GROUP_MEMBERS OK (<t> ms)
----------------------------------------------------------------------------
 Group #1 Members (1)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
```

**Server S (`A0`):**

```text
[RX <-] [conn#1 ... user=alice] len=<len> GROUP_MEMBERS → [TX ->] len=<len> GROUP_MEMBERS
```

**`db/audit.csv`:**

```csv
<ts>,1,alice,GROUP_MEMBERS,group:1,1,OK,,
```

#### D8.2.4 — `B: groups`

**Command issued** (`B`, `T2`):

```text
B: groups
```

**Client B (`T2`):**

```text
[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"REQUEST","reqId":"<reqId>","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
[HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=<len> type=0x00 json={"kind":"RESPONSE","reqId":"<reqId>","payload":{"filter":"ALL","groups":[...]}}
[CLIENT] GROUP_LIST OK (<t> ms)
----------------------------------------------------------------------------
 Groups (ALL): 3
----------------------------------------------------------------------------
 ID    NAME                   ROLE       ADMIN            DESCRIPTION
 1     cs310-project          NONE       alice            Term project shared files
 2     cs310-lab              NONE       alice            Lab shared workspace
 3     private-vault          NONE       alice            Admin only
----------------------------------------------------------------------------
[State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
```

**Server S (`A0`):**

```text
[RX <-] [conn#2 ... user=bob] len=<len> GROUP_LIST → [TX ->] len=<len> GROUP_LIST
```

**`db/audit.csv`:**

```csv
<ts>,2,bob,GROUP_LIST,,0,OK,,
```
---

## D9. Activity Logging (1 pt)

### D9.1 Activity audit log (`logs [n]` + `db/audit.csv`)

**Assumes:** prior stages produced `OK` audit rows (plus legitimate implicit `GROUP_LIST`/`DIR_LIST` auto cache-refresh rows on push events); S on Machine A with access to `.tmp/server-storage/db/audit.csv`. (Requesting 200 covers the full session history.)

#### D9.1.1 — `S: logs 200`

**Command issued** (`S`, `A0`):

```text
S: logs 200
```

**Server S (`A0`):** *(`...` elides rows omitted here; the archived full-run capture rendered ` Audit Log (last 111 of 200)` and includes `DENIED`/`ERROR` rows from the negative steps that this happy-path script omits — see the capture note at the top of this document. In a live happy-path run every row shows `OK`, the table is shorter (`last <M> of 200` with a smaller `<M>`), and only `OK` outcomes appear.)*

```text
server> logs 200
----------------------------------------------------------------------------
 Audit Log (last <M> of 200)
----------------------------------------------------------------------------
 TIME         ACTOR                  ACTION               TARGET               GROUP   OUTCOME  CODE         DETAIL
 <HH:mm:ss>   alice (#0)             AUTH_REGISTER        alice                0       OK
 <HH:mm:ss>   bob (#0)               AUTH_REGISTER        bob                  0       OK
 <HH:mm:ss>   alice (#0)             AUTH_REGISTER        alice                0       ERROR    USERNAME_TAKEN Username already taken: alice
 <HH:mm:ss>   alice (#0)             AUTH_LOGIN           alice                0       ERROR    INVALID_CREDENTIALS Invalid username or password.
 ...
 <HH:mm:ss>   bob (#2)               DIR_LIST             /                    3       DENIED   FORBIDDEN_NOT_MEMBER Only approved members of group 3 can perform DIR_LIST.
 ...
 <HH:mm:ss>   bob (#2)               GROUP_KICK           user:1               1       DENIED   FORBIDDEN_NOT_ADMIN Only Group Admin can perform GROUP_KICK.
 ...
 <HH:mm:ss>   alice (#1)             ENTRY_COPY           /reports/hello-v1.txt 1       OK
 ...
 <HH:mm:ss>   alice (#1)             ENTRY_DELETE         /archive             1       ERROR    DIR_NOT_EMPTY Directory is not empty; set recursive=true to delete.
 ...
 <HH:mm:ss>   alice (#1)             GROUP_LEAVE          group:1              1       ERROR    ADMIN_CANNOT_LEAVE Group Admin cannot leave their own group.
----------------------------------------------------------------------------
```

*(the rows between the elisions are from the archived full-run capture and prove the table shape; in the happy-path run the corresponding rows are the same commands with `OK` outcomes — e.g. `GROUP_JOIN_REVIEW` OK (D4.1), `GROUP_INVITE_RESPOND` OK (D4.2), `FILE_UPLOAD_FINISH` OK (D3.2/D6.1), `ENTRY_RENAME`/`ENTRY_MOVE`/`ENTRY_COPY`/`ENTRY_DELETE` OK (D7), `GROUP_KICK` OK (D8.1), `GROUP_LEAVE` OK (D8.2, the final command row) — plus `OK` auto cache-refresh `GROUP_LIST`/`DIR_LIST` rows; no `HELLO`/`HEARTBEAT_PING` rows)*

**`db/audit.csv`:** none (operator local view — `logs` writes no audit rows)

> End of demo. Perform final teardown as specified in [docs/final-report/demo.md](demo.md) (Teardown block) and [docs/test-setup.md](../test-setup.md) §8.
