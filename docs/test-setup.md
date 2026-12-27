# Test Setup Guide — Group File Sharing System

This document covers **only** environment setup, launch, sample-data preparation, teardown, and
troubleshooting for the two-machine demo. It contains **no** scored functionality walkthrough.
For the actual test execution — stages **D1 → D10**, which cover all **18/18 README requirements
(30/30 pts)** — follow [docs/test-interaction.md](test-interaction.md).

---

## 1. Conventions and placeholders

| Placeholder | Meaning | Example |
|---|---|---|
| `<SERVER_IP>` | A LAN IP printed by the server on Machine A | `192.168.2.3` |
| `<DEMO_TMP_A>` | Machine A's dedicated demo dir for this run, from `mktemp -d` (§3); the server storage lives at `<DEMO_TMP_A>/server-storage` | `/tmp/tmp.oG4xKq2fP1` |
| `<DEMO_TMP_B>` | Machine B's dedicated demo dir for this run, from `mktemp -d` (§3); holds `demo-files/` and every download destination | `/tmp/tmp.kR8wNz5cT2` |
| `<SHA256>` | 64-hex-character digest | `8e88980d…` |
| `<TRANSFER_ID>`, `<GROUP_ID>`, `<JOIN_REQ_ID>`, `<INVITE_ID>`, `<USER_ID_N>`, `<LAST_EVENT_ID>` | Runtime ids printed by the tools (see test-interaction.md) | `6edbeb8f-ab5b-…` |

Terminals and actors (Machine B unless stated otherwise):

| Terminal | Actor | Role |
|---|---|---|
| `A0` (Machine A) | server operator | Runs the server TUI and the live log |
| `T1` | `alice` | Group admin |
| `T2` | `bob` | Member (via join-request approval) |
| `T3` | `carol` | Member (via invite) |
| `T4` | `dave` | Outsider (denied) |

Deterministic-transcript tips:

- Always start client TUIs with `--no-color`: progress bars render as
  `[##--------] 25% (16777216/67108864 bytes)` milestone lines instead of redrawing one colored
  line, and table headers stay plain text.
- Passwords typed at interactive prompts (e.g. `login` with the password omitted) are not echoed
  at all (JDK console `readPassword`). They appear in the TUI wire logs only as JSON — fine for a
  closed lab net.
- Client commands are case-insensitive keywords; every command also has a numeric shortcut
  (type `help` inside the client to see all 40 commands).

---

## 2. Prerequisites (both machines)

- JDK 21 (`java -version` → `openjdk version "21.x"`) — the build targets Java 21.
- Maven 3.9+ (`mvn -version`).
- Both machines on the same LAN / able to reach each other on TCP port 9090.

### First-time build (populates the local Maven cache)

The `run-server.sh` / `run-client.sh` wrappers compile with `mvn -o` (offline) only when compiled
classes are missing, so the very first build must run **online** once to populate
`~/.m2/repository` (Jackson 2.18.2 + plugins). On each machine, from the repo root:

```bash
mvn -q compile        # first run downloads dependencies into ~/.m2/repository
```

Expected: no output, exit code 0, and `server/target/classes` + `client/target/classes` exist.
Repeat on **both** machines (Machine B needs the client classes only, but building both keeps
things symmetrical). If a machine has no internet but the cache was pre-populated (e.g. copied
from another machine), `mvn -o -q compile` works — exactly what the run scripts use.

---

## 3. Dedicated, repeatable storage and sample test files

All server state lives under the storage root passed with `--storage` (default `server/storage/`):
CSV databases in `db/`, group files under `groups/`, plus `db/audit.csv` (activity log). Client
downloads default to `client/downloads/` relative to the client's working directory — never rely
on that default: every download names an explicit absolute destination.

A lab machine's `/tmp` and the repo's default storage may hold pre-existing files from other users
or earlier runs, so the demo never uses fixed shared names. Each machine creates **one dedicated
directory per run** with `mktemp -d` and works only inside it:

```bash
# Machine A — dedicated dir for this run; the server storage lives inside it
DEMO_TMP_A=$(mktemp -d)     # e.g. /tmp/tmp.oG4xKq2fP1 — note the printed path

# Machine B — dedicated dir for this run; demo files and downloads live inside it
DEMO_TMP_B=$(mktemp -d)     # e.g. /tmp/tmp.kR8wNz5cT2 — note the printed path
mkdir -p "$DEMO_TMP_B/demo-files" "$DEMO_TMP_B/downloads"
```

The server is started with `--storage "$DEMO_TMP_A/server-storage"` (§5) and later **restarted with
the same value** (Stage D10 in test-interaction.md). If you open a new terminal later, re-set the
variable to the printed path — it is also visible in the server's `Storage:` banner line.

To rerun the demo from scratch, create a fresh pair of `mktemp -d` directories. To clean up,
remove exactly those two directories (§8) — nothing shared and nothing inside the repo is ever
touched. `.gitignore` already covers the default `server/storage/` and `client/downloads/`, so
even a default-path run never pollutes git.

### Sample test files (Machine B)

Create these **before** starting test-interaction.md — every filename below matches it exactly:

```bash
# Machine B — 30-byte hello file (upload / download / SHA-256 verification)
printf 'hello from Machine B\nline two\n' > "$DEMO_TMP_B/demo-files/hello.txt"

# Machine B — 10-byte file for the overwrite rules (plain vs --overwrite)
printf 'readme v1\n' > "$DEMO_TMP_B/demo-files/README.txt"

# Machine B — 13-byte file for the member-level upload checkpoint
printf 'bob was here\n' > "$DEMO_TMP_B/demo-files/bob-note.txt"

# Machine B — 64 MiB random payload for the streaming / concurrency / abort-resume demos
dd if=/dev/urandom of="$DEMO_TMP_B/demo-files/big.bin" bs=1M count=64
sha256sum "$DEMO_TMP_B/demo-files/big.bin"        # note this digest as <SHA256_BIG>
```

Keep `big.bin` at exactly 64 MiB: test-interaction.md's expected milestone lines, chunk counts
(2048 × 32 KiB), and byte totals (67108864) assume that size. Download destinations
(`hello_down.txt`, `big_down_bob.bin`, `big_down_carol.bin`, `big_abort.bin`) are created by the
client itself inside `$DEMO_TMP_B/downloads/` — do not pre-create them.

---

## 4. Two-machine topology and roles

```
Machine A                                   Machine B
+-----------------------------------+       +------------------------------------+
|  Terminal A0 (operator)           |       |  T1  alice  (group admin)          |
|    ./run-server.sh ...            |       |  T2  bob    (member via approval)  |
|    [SERVER] Listening 0.0.0.0:9090|  LAN  |  T3  carol  (member via invite)    |
|    [SERVER] Connect from another  | <---> |  T4  dave   (outsider, denied)     |
|      machine using one of: ...    |       |  ./run-client.sh --no-color        |
+-----------------------------------+       +------------------------------------+
```

Every client TUI keeps its own TCP connection; the server TUI shows them as `conn#1..conn#4` with
the remote address of Machine B. (Connection ids are assigned for the server's lifetime, so an
extra probe connection — e.g. a `nc` reachability check — shifts them; your first client may show
up as `conn#2`.) For a live demo, arrange the five terminals in a split-screen layout: A0 on one
machine, T1–T4 tiled on the other so push notifications are visible as they arrive.

---

## 5. Start the server (Machine A, terminal A0)

```bash
# Machine A, from the repo root
./run-server.sh --storage "$DEMO_TMP_A/server-storage" --download-chunk-delay-ms 10
```

Expected startup output (the `Connect from another machine` line is the important one; it lists
every non-loopback interface address as `address (interface)` — trimmed here; on a real LAN box it
can be longer):

```
[SERVER] Listening on 0.0.0.0:9090
[SERVER] Connect from another machine using one of: 172.18.0.1 (br-fe985b800d33), 192.168.2.3 (eno1), 100.95.46.43 (tailscale0), fd7a:115c:a1e0:0:0:0:313b:2e2c%tailscale0 (tailscale0)
 ============================================================================
  File Sharing Server (TUI) | Listening on 0.0.0.0:9090
  Storage: /tmp/tmp.oG4xKq2fP1/server-storage | Protocol: v2 LTV Framing over TCP
 ============================================================================
 Operator Commands:
   sessions (s)    - List active client connections
   locks (l)       - Show active path read/write locks
   transfers (t)   - Show active staged uploads
   logs (audit) [n]  - Show last n activity log entries
   status          - Show server summary
   clear (cls)     - Clear screen
   help (h, ?)     - Show this command list
   quit (q)        - Disconnect all clients and stop server
 server>
```

Notes:

- Site-local (RFC 1918) IPv4 addresses sort first, then other IPv4 (e.g. `100.64/10` CGNAT
  addresses used by VPNs like tailscale), then IPv6 — within each group sorted by string form.
  Docker bridges use RFC 1918 space too (e.g. `172.16/12`), so the address you want is not
  necessarily listed first. Pick the address on the interface Machine B's network actually
  reaches — below we use `<SERVER_IP>` = the `eno1` address.
- `--download-chunk-delay-ms 10` throttles download streaming by 10 ms per 32 KiB chunk
  (≈3 MB/s) so progress bars, the abort/resume demo, and the server-side `transfers` view are
  observable. Drop the flag for maximum throughput.
- `server>` is the operator prompt. Leave this terminal open for the whole demo.
- Verified server CLI flags (ServerMain.java): `--port` (default 9090), `--storage`
  (default `server/storage`), `--download-chunk-delay-ms`, `--max-upload-bytes`
  (default 104857600 = 100 MiB), `--upload-idle-timeout-ms`, `--upload-watchdog-interval-ms`,
  `--no-color` / `--color`.
- Reachability check (optional, from Machine B): `nc -vz <SERVER_IP> 9090` prints `succeeded!`
  (GNU netcat) or `open` (OpenBSD-variant nc) — or just use the client; a failed connect prints
  `Connect failed: ...`.

---

## 6. Launch the client TUIs (Machine B, terminals T1–T4)

Run in **each** of T1–T4:

```bash
# Machine B, from the repo root
./run-client.sh --no-color
```

Expected (identical in all four terminals):

```
 ============================================================================
  File Sharing Client (TUI) | Protocol: v2 LTV over pure TCP
 ============================================================================
 Menu:
   [Connection & Auth]
     1 connect [host] [port]      2 register [u] [p] [name]   3 login [user] [pass]
     ...
 [State: DISCONNECTED]
 client>
```

Verified client CLI flags (ClientMain.java): `--host` (default `127.0.0.1`), `--port` (default
9090), `--no-color` / `--color`, `--ping` (one-shot, exits immediately — not used in the demo).

**Stop here.** Do not connect, register, log in, or run any commands in this document — that is
the scored walkthrough. Hand off directly to the next section (Stage D1 in test-interaction.md).

---

## 7. Handoff to the interaction walkthrough

All setup is now complete: server running at `<SERVER_IP>:9090` with dedicated storage
`<DEMO_TMP_A>/server-storage`, four client TUIs open in `DISCONNECTED` state, and all sample
files in `$DEMO_TMP_B/demo-files/`. Open [docs/test-interaction.md](test-interaction.md) and
execute its stages in order:

| Stage | Demo Focus | README requirement(s) covered (points) | Points |
|---|---|---|---|
| D1 | Server I/O & Protocol Handshake | *Implement socket input/output mechanisms on the server* (2) | **2 pts** |
| D2 | Accounts, Auth & Sessions | *Account registration and management* (2) + *Login and session management* (2) | **4 pts** |
| D3 | Create & List Sharing Group | *Create a sharing group* (1) + *List group names* (1) | **2 pts** |
| D4 | Folders, Uploads, Browse & Download | *List folder contents* (2) + *Upload/Download files* (2) | **4 pts** |
| D5 | Membership: Join Requests, Invites & Roster | *Request to join a group and approval* (2) + *Invite members to join a group and approval* (2) + *List group members* (1) | **5 pts** |
| D6 | Access Control (RBAC) | *Access control* (2) | **2 pts** |
| D7 | Streaming & Large File Transfers | *Handle data streaming processing* (1) + *Handle large file sizes* (2) | **3 pts** |
| D8 | File & Folder Operations | *File operations (rename, delete, copy, move)* (2) + *Folder operations (create, rename, delete, copy, move)* (3) | **5 pts** |
| D9 | Remove & Leave Group | *Remove members from a group* (1) + *Leave a group* (1) | **2 pts** |
| D10 | Activity Logging & Ops Persistence | *Log activity* (1) | **1 pt** |
| — | **Total** | **18/18 README requirements** | **30/30 pts** |

Execute the stages **strictly in order D1 → D10**. test-interaction.md cites exact expected
screens, wire traces, and audit rows per step. Its actor ids (alice=1 … dave=4, group
`cs310-project`=1) assume the registration order of a fresh storage — exactly the state produced
by following this setup.

---

## 8. Teardown and cleanup

After the last stage (or to abandon a run):

```text
# Each client terminal (T1–T4)
client> quit
[CLIENT] Bye.
```

```text
# Machine A (A0)
server> quit
[SERVER TUI] Shutting down server...
```

Clean up demo data (optional — removes only this run's dedicated directories):

```bash
# Machine A: the dedicated dir from §3 (includes the server storage and its audit log)
rm -rf "$DEMO_TMP_A"
# Machine B: the dedicated dir from §3 (demo files, all downloads, incl. .part leftovers)
rm -rf "$DEMO_TMP_B"
```

Both `rm -rf` targets are the dedicated `mktemp -d` directories created in §3 — everything the
demo created lives inside them, so nothing else in `/tmp` and nothing in the repo can be caught by
the cleanup, even on a shared multi-user machine. If a terminal was closed, recover the path from
the `Storage:` line of the server banner (Machine A) or from your shell history (Machine B).

---

## 9. Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `Connect failed: Connection refused` | Server not running, wrong `<SERVER_IP>`, or a firewall blocks TCP 9090 (open it: `sudo ufw allow 9090/tcp` on Machine A). |
| `run-server.sh` fails with Maven offline errors | First build must run online once: `mvn -q compile` (populates `~/.m2/repository`). |
| Client can't find Jackson classes | Build first (`mvn -q compile`) so `client/target/classes` exists; the wrappers add Jackson from `~/.m2/repository` (override with `M2_REPO=/path/to/repo`). |
| `Port ...` bind failure at startup | Port 9090 busy: use `./run-server.sh --port 9091` and `connect <SERVER_IP> 9091`. |
| `LOCK_CONFLICT` on a `DIR_LIST` | Another member holds an exclusive write on that path (e.g. during rename/delete). Retry; the TUI also auto-refreshes caches. |
| `FILE_TOO_LARGE` on upload | File exceeds the negotiated `maxUploadBytes` (default 100 MiB); raise with `--max-upload-bytes` on the server. |
| Progress bar is a single redrawn line | You started the client without `--no-color`; that is normal ANSI behavior. |
| Machine B sees no `[NOTIFICATION]` pushes | Make sure that terminal is logged in and has run `use <GROUP_ID>` at least once; missed events arrive on the next `login` or via `sync`. |
| `[RECOVERY] Startup reconciliation: …` on server start | A previous run was interrupted mid-transfer; staging temp files were purged. Informational — safe to continue. |

---

## 10. Verification status of this document

- Every command sequence and output block here was executed against the actual server/client TUIs
  of this repository (server + four concurrent client processes, including the server restart);
  the large-file downloads were verified byte-for-byte with `sha256sum`/`cmp`.
- The dedicated-directory workflow (`mktemp -d` per machine, `--storage
  "$DEMO_TMP_A/server-storage"` on start **and** restart, absolute `<DEMO_TMP_B>/downloads/…`
  destinations, cleanup limited to the two dedicated directories) was re-verified in a fresh
  end-to-end run, including the audit-log window and the restart-persistence checks against the
  same storage root.
- The runs were performed on a single Linux host over loopback (four client processes simulating
  four terminals). The two-machine-specific parts — firewall rules, real LAN addressing and
  cross-host `nc` checks — follow standard practice and use `<SERVER_IP>` as printed by the
  server itself, but were **not** executed across physical machines.
- Server/client CLI flags were cross-checked against `ServerMain.java` and `ClientMain.java`;
  sample-file commands were cross-checked against the per-section **Assumes:** lines of
  test-interaction.md.
- Output blocks are lightly trimmed (wire-trace floods elided, rows reduced); timings, ports, ids,
  timestamps and digests vary per run.
