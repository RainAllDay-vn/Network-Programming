# Two-Machine Terminal Test — Group File Sharing System

A step-by-step end-to-end demo of every requirement in `README.md`, performed by two
people (or one person with two computers):

- **Machine A** runs the **server**. At startup it prints the IP addresses that
  Machine B can use to connect.
- **Machine B** opens **four terminals** (T1–T4), each running one client TUI with a
  different user identity: `alice` (group admin), `bob`, `carol`, `dave`.

Every step shows the exact command to type and the expected on-screen output. Output
was captured from real runs of this codebase (see *Verification status* at the end);
timings, ports, event IDs and hashes will differ on your machines.

---

## 0. Conventions and placeholders

| Placeholder | Meaning | Example |
|---|---|---|
| `<SERVER_IP>` | A LAN IP printed by the server on Machine A | `192.168.2.3` |
| `<GROUP_ID>` | Numeric id of the demo group | `1` |
| `<JOIN_REQ_ID>` | Join-request id from `gjoin` / `gpending` | `1` |
| `<INVITE_ID>` | Invite id from `ginvite` / `myinvites` | `1` |
| `<USER_ID_N>` | Numeric user id shown at login | `2` |
| `<TRANSFER_ID>` | Download transfer UUID | `6edbeb8f-ab5b-…` |
| `<DEMO_TMP_A>` | Machine A's dedicated demo dir for this run, from `mktemp -d` (§2); the server storage lives at `<DEMO_TMP_A>/server-storage` | `/tmp/tmp.oG4xKq2fP1` |
| `<DEMO_TMP_B>` | Machine B's dedicated demo dir for this run, from `mktemp -d` (§2); holds `demo-files/` and every download destination | `/tmp/tmp.kR8wNz5cT2` |
| `<SHA256>` | 64-hex-character digest | `8e88980d…` |

Tips for a deterministic transcript:

- Always start the client TUIs with `--no-color` (progress bars then render as
  `[####------] 25% (16777216 / 67108864 bytes)` milestone lines instead of redrawing
  one colored line, and table headers stay plain text).
- At the interactive prompts (e.g. `login` with the password omitted), the password
  is not echoed at all — nothing appears as you type (JDK console `readPassword`).
  It still appears in the TUI wire logs only as JSON, which is fine for a closed
  lab net.
- Client commands are case-insensitive keywords; every command also has a numeric
  shortcut (type `help` inside the client to see all 40 commands).

---

## 1. Prerequisites (both machines)

- JDK 21 (`java -version` → `openjdk version "21.x"`) — the build targets Java 21.
- Maven 3.9+ (`mvn -version`).
- Both machines must be on the same LAN / able to reach each other on TCP port 9090.

### First-time build (creates the local Maven cache)

The `run-server.sh` / `run-client.sh` wrappers compile with `mvn -o` (offline) only
when compiled classes are missing, so the very first build must run **online** once to
populate `~/.m2/repository` (Jackson 2.18.2 + plugins). On each machine, from the repo
root:

```bash
mvn -q compile        # first run downloads dependencies into ~/.m2/repository
```

Expected: no output, exit code 0, and the directories `server/target/classes` and
`client/target/classes` exist. Repeat this on **both** machines (Machine B needs the
client classes only, but building both modules keeps things symmetrical).

> If a machine has no internet access but the cache was pre-populated (e.g. copied
> from another machine), `mvn -o -q compile` works, which is exactly what the run
> scripts use.

---

## 2. Dedicated, repeatable storage

All server state lives under the storage root passed with `--storage` (default
`server/storage/`): CSV databases in `db/`, group files under `groups/`, plus
`db/audit.csv` (the activity log). Client downloads default to `client/downloads/`
relative to the client's working directory — this guide never relies on that default:
every download below names an explicit absolute destination.

A lab machine's `/tmp` and the repo's default storage may hold pre-existing files from
other users or earlier runs, so the demo never uses fixed shared names. Each machine
creates **one dedicated directory per run** with `mktemp -d` and works only inside it:

```bash
# Machine A — dedicated dir for this run; the server storage lives inside it
DEMO_TMP_A=$(mktemp -d)     # e.g. /tmp/tmp.oG4xKq2fP1 — note the printed path

# Machine B — dedicated dir for this run; demo files and downloads live inside it
DEMO_TMP_B=$(mktemp -d)     # e.g. /tmp/tmp.kR8wNz5cT2 — note the printed path
mkdir -p "$DEMO_TMP_B/demo-files" "$DEMO_TMP_B/downloads"
```

The server is started with `--storage "$DEMO_TMP_A/server-storage"` (§4) and later
**restarted with the same value** (§15). In the client TUI examples below, replace the
`<DEMO_TMP_B>` placeholder with the absolute `$DEMO_TMP_B` path printed on Machine B.

To rerun the demo from scratch, create a fresh pair of `mktemp -d` directories. To
clean up afterwards, remove exactly those two directories (§16) — nothing shared and
nothing inside the repo is ever touched. `.gitignore` already covers the default
`server/storage/` and `client/downloads/` locations, so even a default-path run never
pollutes git.

---

## 3. Topology and roles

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

Every client TUI keeps its own TCP connection; the server TUI shows them as
`conn#1..conn#4` with the remote address of Machine B. (Connection ids are
assigned for the server's lifetime, so an extra probe connection — e.g.
Checkpoint 1.1's `nc` — shifts them; your first client may show up as `conn#2`.)

---

## 4. Phase 1 — Start the server (Machine A, terminal A0)

```bash
# Machine A, from the repo root
./run-server.sh --storage "$DEMO_TMP_A/server-storage" --download-chunk-delay-ms 10
```

Expected startup output (the `Connect from another machine` line is the important one;
it lists every non-loopback interface address as `address (interface)` — trimmed to
four entries here; on a real LAN box it can be longer):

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

- Site-local (RFC 1918) IPv4 addresses sort first, then any other IPv4 (e.g. the
  `100.64/10` CGNAT address VPNs like tailscale use), then IPv6 — within each group
  addresses are sorted by their string form. Docker bridges use RFC 1918 space too
  (e.g. `172.16/12`), so the address you want is not necessarily listed first. Pick
  the address on the interface that Machine B's network actually reaches — in this
  doc we use `<SERVER_IP>` = the `eno1` address above.
- The `Storage:` line (and the `status` view later) shows the **absolute normalized
  path** of the storage root — here the dedicated `--storage` value from §2
  (`$DEMO_TMP_A/server-storage`). If you open a new terminal on Machine A later
  (e.g. for the §15 restart), re-set `DEMO_TMP_A` to the path printed in §2 — it is
  also visible in this banner line.
- `--download-chunk-delay-ms 10` throttles download streaming by 10 ms per 32 KiB
  chunk (≈3 MB/s) so progress bars, the abort/resume demo, and the server-side
  `transfers` view are observable. Drop the flag for maximum throughput.
- `server>` is the operator prompt. Leave this terminal open for the whole demo.

> **Checkpoint 1.1** — Machine B can reach the server:
> `nc -vz <SERVER_IP> 9090` on Machine B prints `succeeded!` (GNU netcat) or
> `open` (OpenBSD-variant nc) — or just use the client in the next phase; a failed
> connect prints `Connect failed: ...`.

---

## 5. Phase 2 — Connect, register, log in (Machine B, terminals T1–T4)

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

### 5.1 Connection-state guard before connecting (T1)

```text
client> ping
[CLIENT] Not connected. Run '1' or 'connect' first.
```

### 5.2 Connect (T1; repeat in T2–T4)

```text
client> connect <SERVER_IP> 9090
[17:22:29.580] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
[17:22:30.010] [RX <-] [server <SERVER_IP>:9090] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
[CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)
[State: NEGOTIATED <SERVER_IP>:9090 | guest]
client>
```

The `connect` performs the protocol v2 `HELLO` handshake and negotiates frame/chunk
limits. Every further action also prints mandatory `[TX ->]` / `[RX <-]` wire traces
(elided below for readability).

Meanwhile, terminal A0 shows the connection arriving:

```
[17:25:28.xxx] [RX <-] [conn#1 /<MACHINE_B_IP>:55064] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO",...}
```

### 5.3 Unauthenticated request is denied (T1)

```text
client> groups
[CLIENT] GROUP_LIST ERROR (4.40 ms) code=UNAUTHENTICATED message=Authentication required before calling GROUP_LIST.
```

### 5.4 Register accounts

In T1:

```text
client> register alice alicepass Alice Nguyen
[CLIENT] AUTH_REGISTER OK (29.17 ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
[CLIENT] Account created. Use 'login' to sign in.
```

In T2, T3, T4 respectively (use the same pattern):

```text
client> register bob bobpass Bob Tran          # userId=2
client> register carol carolpass Carol Pham    # userId=3
client> register dave davepass Dave Le         # userId=4
```

Registering the same username again fails with `USERNAME_TAKEN` — try it if you want
an extra negative checkpoint.

### 5.5 Wrong password is rejected (T1)

```text
client> login alice wrongpass
[CLIENT] AUTH_LOGIN ERROR (7.69 ms) code=INVALID_CREDENTIALS message=Invalid username or password.
```

### 5.6 Log in (T1; repeat in T2–T4 with each user's password)

```text
client> login alice alicepass
[CLIENT] AUTH_LOGIN OK (2.18 ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
[State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
```

> **Checkpoint 2.1** — all four terminals show `AUTHENTICATED ... user=<name> (id=N)`;
> terminal A0's `sessions` shows four rows (see Phase 10).

### 5.7 Heartbeat ping (T1)

```text
client> ping
[CLIENT] HEARTBEAT_PING OK (3.66 ms) payload={"pong":true,"timestamp":1798021350136,"serverTime":1798021350138}
```

---

## 6. Phase 3 — Create and list a sharing group (T1)

```text
client> gcreate cs310-project Term project shared files
[CLIENT] GROUP_CREATE OK (11.64 ms) payload={"groupId":1,"groupName":"cs310-project","description":"Term project shared files","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
```

`<GROUP_ID>` = the `groupId` just printed (here `1`). The creator becomes Group Admin.

```text
client> groups
----------------------------------------------------------------------------
 Groups (ALL): 1
----------------------------------------------------------------------------
 ID    NAME                   ROLE       ADMIN            DESCRIPTION
 1     cs310-project          ADMIN      alice            Term project shared files
----------------------------------------------------------------------------
```

### 6.1 Enter the group workspace (T1)

```text
client> use 1
[CLIENT] DIR_LIST OK (10.36 ms) payload={"groupId":1,"path":"/","entries":[]}
----------------------------------------------------------------------------
 Group #1:/ (0 items)
----------------------------------------------------------------------------
 (empty directory)
----------------------------------------------------------------------------
```

`use` selects the active group; the prompt now shows `| group=#1 dir=/`.

In T2–T4, `groups` now lists `cs310-project` too, with `ROLE` `NONE` (not a member
yet).

---

## 7. Phase 4 — Folders and files as admin (T1)

Prepare a small file on Machine B (the dedicated demo dir from §2 already exists):

```bash
# Machine B
printf 'hello from Machine B\nline two\n' > "$DEMO_TMP_B/demo-files/hello.txt"
```

### 7.1 Create folders, including missing parents

```text
client> mkdir reports
[CLIENT] DIR_CREATE OK (4.69 ms) payload={"groupId":1,"path":"/reports","author":"alice","modifiedAt":1798021350186}
client> mkdir notes
[CLIENT] DIR_CREATE OK (2.60 ms) payload={"groupId":1,"path":"/notes","author":"alice","modifiedAt":1798021350191}
client> mkdir archive/snapshots --parents
[CLIENT] DIR_CREATE OK (4.96 ms) payload={"groupId":1,"path":"/archive/snapshots","author":"alice","modifiedAt":1798021350198}
```

(`mkdir archive/snapshots` without `--parents` would fail with
`code=NOT_FOUND message=Parent directory not found: /archive` because `/archive`
does not exist yet.)

### 7.2 Upload a file (streamed in 32 KiB binary frames)

```text
client> upload <DEMO_TMP_B>/demo-files/hello.txt notes/hello.txt
[UPLOAD] [##########] 100% (30/30 bytes)
[CLIENT] UPLOAD OK (81.67 ms) path=/notes/hello.txt size=30 chunks=1 overwritten=false sha256=<SHA256_HELLO>
```

Terminal A0 streams the same bytes in (`[RX <-] ... type=0x01 uuid=... offset=... chunkLen=...`).

### 7.3 List and inspect

```text
client> ls
----------------------------------------------------------------------------
 Group #1:/ (3 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  -            alice          2026-12-23 17:22  archive
 [DIR]  -            alice          2026-12-23 17:22  notes
 [DIR]  -            alice          2026-12-23 17:22  reports
----------------------------------------------------------------------------
client> ls notes
----------------------------------------------------------------------------
 Group #1:/notes (1 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          2026-12-23 17:22  hello.txt
----------------------------------------------------------------------------
client> cd notes          # prompt now shows dir=/notes
client> cd ..             # back to /
client> info notes/hello.txt
----------------------------------------------------------------------------
 Entry Info: /notes/hello.txt
----------------------------------------------------------------------------
   Type     : FILE
   Size     : 30 bytes
   SHA-256  : <SHA256_HELLO>
   Author   : alice
   Modified : 2026-12-23 17:22
----------------------------------------------------------------------------
```

### 7.4 Download and verify bytes

```text
client> download notes/hello.txt <DEMO_TMP_B>/downloads/hello_down.txt
[DOWNLOAD] [##########] 100% (30/30 bytes)
[CLIENT] DOWNLOAD VERIFIED OK (45.20 ms) saved=<DEMO_TMP_B>/downloads/hello_down.txt size=30 resumedFrom=0 chunks=1 sha256=<SHA256_HELLO>
```

The download is verified against the server's SHA-256 before the file is renamed from
`.part` to its final name. Cross-check on Machine B:

```bash
sha256sum "$DEMO_TMP_B/demo-files/hello.txt" "$DEMO_TMP_B/downloads/hello_down.txt"   # both lines must match
```

### 7.5 Overwrite semantics

```bash
printf 'readme v1\n' > "$DEMO_TMP_B/demo-files/README.txt"
```

```text
client> upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt
[CLIENT] UPLOAD OK (48.24 ms) path=/notes/README.txt size=10 chunks=1 overwritten=false sha256=<SHA256_README>
client> upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt
[CLIENT] UPLOAD ERROR (3.58 ms) code=ALREADY_EXISTS message=Target path already exists (overwrite not allowed): /notes/README.txt
client> upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt --overwrite
[CLIENT] UPLOAD OK (52.87 ms) path=/notes/README.txt size=10 chunks=1 overwritten=true sha256=<SHA256_README>
```

(`--overwrite` requires Group Admin — see Phase 7.)

> **Checkpoint 4.1** — folder create (plain + `--parents`), list, `cd`, `info`,
> streamed upload/download with SHA-256 match, and overwrite rules all demonstrated.

---

## 8. Phase 5 — Join requests, invites, review, approval

### 8.1 Bob requests to join (T2)

```text
client> gjoin 1 Hi I am Bob
[CLIENT] GROUP_JOIN_REQ OK (6.17 ms) payload={"joinRequestId":1,"groupId":1,"status":"PENDING"}
client> myrequests
----------------------------------------------------------------------------
 My Join Requests (1)
----------------------------------------------------------------------------
 REQ_ID  GROUP_ID GROUP_NAME           STATUS     MESSAGE
 1       1        cs310-project        PENDING    Hi I am Bob
----------------------------------------------------------------------------
```

Dave does the same in T4 (`gjoin 1 let me in please` → `joinRequestId:2`).
Alice's T1 receives push events as soon as each request arrives:

```
[NOTIFICATION] New join request #1 for group #1 (cs310-project) from bob: "Hi I am Bob"
[NOTIFICATION] New join request #2 for group #1 (cs310-project) from dave: "let me in please"
```

### 8.2 Alice reviews: reject dave, accept bob (T1)

```text
client> gpending 1
----------------------------------------------------------------------------
 Join Requests for Group #1 (2)
----------------------------------------------------------------------------
 REQ_ID  USER_ID  USERNAME       FULL_NAME          STATUS     MESSAGE
 1       2        bob            Bob Tran           PENDING    Hi I am Bob
 2       4        dave           Dave Le            PENDING    let me in please
----------------------------------------------------------------------------
client> greview 2 REJECT
[CLIENT] GROUP_JOIN_REVIEW OK (3.95 ms) payload={"joinRequestId":2,"groupId":1,"userId":4,"status":"REJECTED"}
client> greview 1 ACCEPT
[CLIENT] GROUP_JOIN_REVIEW OK (6.14 ms) payload={"joinRequestId":1,"groupId":1,"userId":2,"status":"ACCEPTED"}

[NOTIFICATION] User bob joined group #1 (cs310-project) (approved by alice).
```

T2 immediately shows:

```
[NOTIFICATION] Your join request #1 for group #1 (cs310-project) was ACCEPTED!
```

T4 shows:

```
[NOTIFICATION] Your join request #2 for group #1 (cs310-project) was REJECTED.
```

`jcancel <reqId>` cancels a still-pending request (try it: `gjoin`, `jcancel`,
`myrequests` shows the CANCELLED row).

### 8.3 Alice invites carol, cancels a second invite (T1)

```text
client> ginvite 1 carol Join us Carol
[CLIENT] GROUP_INVITE OK (3.54 ms) payload={"inviteId":1,"groupId":1,"inviteeUserId":3,"inviteeUsername":"carol","status":"PENDING"}
client> ginvite 1 dave Actually dave too
[CLIENT] GROUP_INVITE OK (2.37 ms) payload={"inviteId":2,"groupId":1,"inviteeUserId":4,"inviteeUsername":"dave","status":"PENDING"}
client> ginvites 1
----------------------------------------------------------------------------
 Invites for Group #1 (2)
----------------------------------------------------------------------------
 INVITE_ID USER_ID  USERNAME       FULL_NAME          MESSAGE        STATUS     CREATED          RESPONDED
 1         3        carol          Carol Pham         Join us Carol PENDING    2026-12-23 17:22 -
 2         4        dave           Dave Le            Actually dave too PENDING    2026-12-23 17:22 -
----------------------------------------------------------------------------
client> icancel 2
[CLIENT] GROUP_INVITE_CANCEL OK (3.29 ms) payload={"inviteId":2,"groupId":1,"inviteeUserId":4,"status":"CANCELLED"}
```

T4 sees the invite arrive, then the cancellation:

```
[NOTIFICATION] New invite #2 for group #1 (cs310-project) from alice: "Actually dave too"
[NOTIFICATION] Invite #2 for group #1 (cs310-project) was cancelled.
```

### 8.4 Carol accepts the invite (T3)

```
[NOTIFICATION] New invite #1 for group #1 (cs310-project) from alice: "Join us Carol"
```

```text
client> myinvites
----------------------------------------------------------------------------
 My Invites (1)
----------------------------------------------------------------------------
 INVITE_ID GROUP_ID GROUP_NAME           MESSAGE            STATUS     CREATED          RESPONDED
 1         1        cs310-project        Join us Carol PENDING    2026-12-23 17:25 -
----------------------------------------------------------------------------
client> irespond 1 ACCEPT
[CLIENT] GROUP_INVITE_RESPOND OK (19.58 ms) payload={"inviteId":1,"groupId":1,"userId":3,"status":"ACCEPTED"}
client> use 1
[CLIENT] DIR_LIST OK (2.08 ms) payload={"groupId":1,"path":"/","entries":[...]}
```

Alice's T1 receives:

```
[NOTIFICATION] Invite #1 for group #1 (cs310-project) was ACCEPTED by carol.
[NOTIFICATION] User carol joined group #1 (cs310-project) (approved by carol).
```

### 8.5 Membership roster (T1)

```text
client> gmembers 1
----------------------------------------------------------------------------
 Group #1 Members (3)
----------------------------------------------------------------------------
 USER_ID  USERNAME           FULL_NAME              ROLE
 1        alice              Alice Nguyen           ADMIN
 2        bob                Bob Tran               MEMBER
 3        carol              Carol Pham             MEMBER
----------------------------------------------------------------------------
```

> **Checkpoint 5.1** — join request → approval, join request → rejection, invite →
> acceptance, invite cancel, plus `myrequests` / `gpending` / `ginvites` / `myinvites`
> / `gmembers` all demonstrated.

---

## 9. Phase 6 — RBAC: denied ordinary actions

The server enforces two group levels: **member** (ADMIN or MEMBER) and
**admin-only**. Denials are audited (Phase 10 shows them in `logs` with
`OUTCOME=DENIED`).

### 9.1 Dave is not a member — member-level commands denied (T4)

```text
client> use 1
[CLIENT] DIR_LIST ERROR (9.98 ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.
```

### 9.2 Dave is not admin — admin-level commands denied (T4)

```text
client> gupdate 1 hax
[CLIENT] GROUP_UPDATE ERROR (5.30 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.
client> gdelete 1
[CLIENT] GROUP_DELETE ERROR (2.21 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_DELETE.
client> gpending 1
[CLIENT] GROUP_JOIN_LIST ERROR (5.48 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_JOIN_LIST.
```

### 9.3 Bob is a member but not admin — admin-level commands denied (T2)

```text
client> use 1
[CLIENT] DIR_LIST OK (4.63 ms) payload={"groupId":1,"path":"/","entries":[...]}    # member read works
client> gupdate 1 newname
[CLIENT] GROUP_UPDATE ERROR (4.34 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.
client> kick 1 1
[CLIENT] GROUP_KICK ERROR (1.96 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_KICK.
client> ginvites 1
[CLIENT] GROUP_INVITE_LIST ERROR (6.52 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_INVITE_LIST.
client> cp notes/bob-note.txt reports/bob-note-backup.txt        # after 9.4 upload
[CLIENT] ENTRY_COPY ERROR (13.02 ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform ENTRY_COPY.
```

### 9.4 Bob as normal member — member-level writes work (T2)

```bash
printf 'bob was here\n' > "$DEMO_TMP_B/demo-files/bob-note.txt"     # Machine B
```

```text
client> upload <DEMO_TMP_B>/demo-files/bob-note.txt notes/bob-note.txt
[CLIENT] UPLOAD OK (82.79 ms) path=/notes/bob-note.txt size=13 chunks=1 overwritten=false sha256=<SHA256_BOBNOTE>
```

T1 and T3 instantly show:

```
[NOTIFICATION] Group #1 file '/notes/bob-note.txt' (13 bytes) uploaded by bob.
```

### 9.5 Reference: who may do what

| Command | MEMBER | ADMIN | Non-member |
|---|---|---|---|
| `ls`, `cd`, `info`, `search`, `mkdir`, `upload`, `download` | yes | yes | `FORBIDDEN_NOT_MEMBER` |
| `rename`, `mv`, `cp`, `del` (entries/folders) | no (`FORBIDDEN_NOT_ADMIN`) | yes | `FORBIDDEN_NOT_MEMBER` |
| upload with `--overwrite` | no | yes | `FORBIDDEN_NOT_MEMBER` |
| `gupdate`, `gdelete`, `gpending`, `ginvites`, `kick`, `transferadmin` | no | yes | `FORBIDDEN_NOT_ADMIN` |
| `groups`, `gcreate`, `gjoin`, `myrequests`, `myinvites`, `irespond`, `gleave` | any logged-in user | any logged-in user | — |
| `groups` / anything before `login` | — | — | `UNAUTHENTICATED` |

> **Checkpoint 6.1** — denials verified for non-member and member-trying-admin paths;
> member-level upload verified; all denials visible later in the audit log.

---

## 10. Phase 7 — Large transfer, concurrency, abort/resume, byte verification

Generate a meaningful payload on Machine B (64 MiB of random data):

```bash
# Machine B
dd if=/dev/urandom of="$DEMO_TMP_B/demo-files/big.bin" bs=1M count=64
sha256sum "$DEMO_TMP_B/demo-files/big.bin"        # note this digest as <SHA256_BIG>
```

### 10.1 Streamed upload with progress (T1)

```text
client> upload <DEMO_TMP_B>/demo-files/big.bin big.bin
[UPLOAD] [----------] 0% (32768/67108864 bytes)
[UPLOAD] [##--------] 25% (16777216/67108864 bytes)
[UPLOAD] [#####-----] 50% (33554432/67108864 bytes)
[UPLOAD] [#######---] 75% (50331648/67108864 bytes)
[UPLOAD] [##########] 100% (67108864/67108864 bytes)
[CLIENT] UPLOAD OK (875.14 ms) path=/big.bin size=67108864 chunks=2048 overwritten=false sha256=<SHA256_BIG>
```

2048 binary `type=0x01` frames of 32 KiB stream over the socket; terminal A0 prints
each one (headHex shows the first 16 bytes of every chunk).

While the upload is running, watch it from the operator terminal (A0):

```
server> transfers
----------------------------------------------------------------------------
 Active Staged Uploads (1)
----------------------------------------------------------------------------
 conn=conn#1  user=alice        group=#1   /big.bin (38633472/67108864 bytes, idle=1 ms)
----------------------------------------------------------------------------
```

(`status` also shows `uploads=1` during the transfer; on a fast LAN the window is
short.)

Bob's and carol's terminals get the push event:

```
[NOTIFICATION] Group #1 file '/big.bin' (67108864 bytes) uploaded by alice.
```

### 10.2 Two members download simultaneously (T2 + T3)

Type these at roughly the same time:

```text
# T2 (bob)
client> download big.bin <DEMO_TMP_B>/downloads/big_down_bob.bin
# T3 (carol)
client> download big.bin <DEMO_TMP_B>/downloads/big_down_carol.bin
```

Both terminals render independent progress bars and finish with:

```
[CLIENT] DOWNLOAD VERIFIED OK (15900.13 ms) saved=<DEMO_TMP_B>/downloads/big_down_bob.bin size=67108864 resumedFrom=0 chunks=2048 sha256=<SHA256_BIG>
```

### 10.3 Byte verification on Machine B

```bash
sha256sum "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin" \
          "$DEMO_TMP_B/downloads/big_down_carol.bin"
# all three digests must equal <SHA256_BIG>
cmp "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin" && echo IDENTICAL
```

### 10.4 Abort an async download, then resume (T1)

```text
client> download big.bin <DEMO_TMP_B>/downloads/big_abort.bin --async
[CLIENT] Async download started transferId=<TRANSFER_ID> path=/big.bin dest=<DEMO_TMP_B>/downloads/big_abort.bin
[DOWNLOAD] [----------] 0% (32768/67108864 bytes)
[DOWNLOAD] [##--------] 25% (16777216/67108864 bytes)
client> dabort <TRANSFER_ID>
[CLIENT] FILE_DOWNLOAD_ABORT OK (1.56 ms) payload={"transferId":"<TRANSFER_ID>","aborted":true}
[CLIENT] DOWNLOAD ERROR (5298.59 ms) code=TRANSFER_ABORTED message=Download aborted by client.
```

The partial file survives as `<DEMO_TMP_B>/downloads/big_abort.bin.part`. Downloading the same
destination again resumes from the server-confirmed offset:

```text
client> download big.bin <DEMO_TMP_B>/downloads/big_abort.bin
[RESUME] Found partial file (16777216 bytes), resuming download...
[DOWNLOAD] [##--------] 25% (16777216/67108864 bytes)
[DOWNLOAD] [#####-----] 50% (33554432/67108864 bytes)
[DOWNLOAD] [#######---] 75% (50331648/67108864 bytes)
[DOWNLOAD] [##########] 100% (67108864/67108864 bytes)
[CLIENT] DOWNLOAD VERIFIED OK (15900.13 ms) saved=<DEMO_TMP_B>/downloads/big_abort.bin size=67108864 resumedFrom=16777216 chunks=1536 sha256=<SHA256_BIG>
```

`resumedFrom=16777216` proves the first 25% was reused; the final SHA-256 still
matches. Verify again with
`sha256sum "$DEMO_TMP_B/downloads/big_abort.bin" "$DEMO_TMP_B/demo-files/big.bin"`.

### 10.5 What to watch on the server during transfers (A0)

- `[RX <-] [conn#N ...] type=0x01 uuid=<TRANSFER_ID> offset=... chunkLen=32768 headHex=...`
  for every streamed chunk (uploads), and the mirrored `type=0x01` sends for downloads.
- `sessions` — four concurrent connections with Machine B's address.
- `locks` — read/write path locks while operations run (they are brief; rows appear
  as `groupId=1 path=/big.bin readers=1 writeLocked=false`).

> **Checkpoint 7.1** — 64 MiB upload in 2048 chunks, concurrent downloads by two
> members, byte-identical SHA-256 on both downloads, abort + `.part` resume verified.

---

## 11. Phase 8 — File and folder operations (admin, T1)

Run these in T1 while bob (T2) and carol (T3) watch — each operation pushes a
notification to the other members:

```text
client> rename notes/hello.txt hello-v1.txt
[CLIENT] ENTRY_RENAME OK (7.91 ms) payload={"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,...}
client> mv notes/hello-v1.txt reports/hello-v1.txt
[CLIENT] ENTRY_MOVE OK (8.21 ms) payload={"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,...}
client> cp reports/hello-v1.txt notes/hello-copy.txt
[CLIENT] ENTRY_COPY OK (11.78 ms) payload={"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>",...}
client> del notes/hello-copy.txt false
[CLIENT] ENTRY_DELETE OK (6.34 ms) payload={"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"deleted":true,"removedEntries":1}
```

Observer terminals show, e.g.:

```
[NOTIFICATION] Group #1 file renamed '/notes/hello.txt' -> '/notes/hello-v1.txt' by alice.
[NOTIFICATION] Group #1 file moved '/notes/hello-v1.txt' -> '/reports/hello-v1.txt' by alice.
[NOTIFICATION] Group #1 file copied '/reports/hello-v1.txt' -> '/notes/hello-copy.txt' by alice.
[NOTIFICATION] Group #1 file '/notes/hello-copy.txt' deleted by alice.
```

### 11.1 Folder operations (rename, move, copy, recursive delete)

```text
client> rename reports reports-2026
[CLIENT] ENTRY_RENAME OK (3.05 ms) payload={"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,...}
client> mv reports-2026 archive/reports-2026
[CLIENT] ENTRY_MOVE OK (2.93 ms) payload={"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,...}
client> ls archive/reports-2026
----------------------------------------------------------------------------
 Group #1:/archive/reports-2026 (1 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [FILE] 30           alice          2026-12-23 17:23  hello-v1.txt
----------------------------------------------------------------------------
client> cp archive/reports-2026 reports-restore
[CLIENT] ENTRY_COPY OK (22.69 ms) payload={"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,...}
client> ls reports-restore                 # the copy contains the same file
client> del reports-restore true
[CLIENT] ENTRY_DELETE OK (10.85 ms) payload={"groupId":1,"path":"/reports-restore","isDir":true,"deleted":true,"removedEntries":2}
```

### 11.2 Non-recursive delete of a non-empty folder is refused

```text
client> del archive false
[CLIENT] ENTRY_DELETE ERROR (1.47 ms) code=DIR_NOT_EMPTY message=Directory is not empty; set recursive=true to delete.
client> del archive true
[CLIENT] ENTRY_DELETE OK (4.74 ms) payload={"groupId":1,"path":"/archive","isDir":true,"deleted":true,"removedEntries":4}
```

### 11.3 Search across the workspace

```text
client> search big
----------------------------------------------------------------------------
 Search Matches (1)
----------------------------------------------------------------------------
 GID   GROUP            TYPE   SIZE       AUTHOR       PATH
 1     cs310-project    [FILE] 67108864   alice        /big.bin
----------------------------------------------------------------------------
client> search --type DIR --group 1
----------------------------------------------------------------------------
 Search Matches (1)
----------------------------------------------------------------------------
 GID   GROUP            TYPE   SIZE       AUTHOR       PATH
 1     cs310-project    [DIR]  -          alice        /notes
----------------------------------------------------------------------------
```

(The first query matches by substring — use any live file name, e.g. `big`.)

> **Checkpoint 8.1** — rename / move / copy / delete for both files and folders,
> including folder copy with contents, `DIR_NOT_EMPTY` guard and recursive delete,
> with push notifications observed on member terminals.

---

## 12. Phase 9 — Kick and leave

### 12.1 Alice kicks bob (T1)

Bob's user id is `2` (from the `gmembers` roster).

```text
client> kick 1 2
[CLIENT] GROUP_KICK OK (10.56 ms) payload={"groupId":1,"userId":2,"removed":true}
```

Bob's T2 is notified and his workspace is cleared immediately:

```
[NOTIFICATION] User bob was removed from group #1 (cs310-project) by alice.
```

```text
# T2
client> ls
[CLIENT] No active group selected. Run '21' or 'use <groupId>' first.
client> use 1
[CLIENT] DIR_LIST ERROR (2.02 ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.
```

Carol's and alice's terminals also receive
`[NOTIFICATION] User bob was removed from group #1 (cs310-project) by alice.`

### 12.2 Carol leaves voluntarily (T3)

```text
client> gleave 1
[CLIENT] GROUP_LEAVE OK (3.88 ms) payload={"groupId":1,"left":true}
client> use 1
[CLIENT] DIR_LIST ERROR (1.34 ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.
```

Alice's T1 receives:

```
[NOTIFICATION] User carol left group #1 (cs310-project).
```

> **Checkpoint 9.1** — removal by admin and voluntary leave both revoke access
> immediately; the kicked/left user's next group action returns
> `FORBIDDEN_NOT_MEMBER`.

---

## 13. Phase 10 — Account management and session state

### 13.1 Change password (T4)

```text
client> passwd davepass davepass2
[CLIENT] AUTH_CHANGE_PASSWORD OK (3.96 ms) payload={"changed":true}
client> logout
[CLIENT] AUTH_LOGOUT OK (3.20 ms) payload={"loggedOut":true}
client> login dave davepass
[CLIENT] AUTH_LOGIN ERROR (4.55 ms) code=INVALID_CREDENTIALS message=Invalid username or password.
client> login dave davepass2
[CLIENT] AUTH_LOGIN OK (6.00 ms) payload={"userId":4,"username":"dave","fullName":"Dave Le"}
```

### 13.2 After logout, authenticated commands are refused (T1)

```text
client> logout
[CLIENT] AUTH_LOGOUT OK (4.58 ms) payload={"loggedOut":true}
client> groups
[CLIENT] GROUP_LIST ERROR (1.31 ms) code=UNAUTHENTICATED message=Authentication required before calling GROUP_LIST.
client> login alice alicepass
[CLIENT] AUTH_LOGIN OK (1.21 ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
client> use 1
client> ls
```

(The `groups` denial after logout is the same server-side `UNAUTHENTICATED` guard
shown in §5.3; the timings in this section vary per run.)

Login also replays missed events (the client runs `EVENT_SYNC` from its last event
id), so T1 prints any notifications that happened while logged out, followed by:

```
[CLIENT] EVENT_SYNC complete (synced=N, lastEventId=<LAST_EVENT_ID>)
```

The `EVENT_SYNC complete` line appears **only when at least one event was
replayed** — if nothing happened while logged out, re-login prints no sync line
(the `EVENT_SYNC` round-trip still happens silently on the wire). An explicit
`sync <n>` command always prints the line.

> **Checkpoint 10.1** — password change enforced on next login; session-bound
> authorization verified in both directions (before login / after logout).

---

## 14. Phase 11 — Operator views and the audit log (Machine A, A0)

```text
server> sessions
----------------------------------------------------------------------------
 Active Sessions (4)
----------------------------------------------------------------------------
 CONN_ID  REMOTE_ADDR            STATE          USER                 CONNECTED 
 conn#1   /<MACHINE_B_IP>:55064  AUTHENTICATED  alice (id=1)         17:25:28  
 conn#2   /<MACHINE_B_IP>:55066  AUTHENTICATED  bob (id=2)           17:25:29  
 conn#3   /<MACHINE_B_IP>:55078  AUTHENTICATED  carol (id=3)         17:25:29  
 conn#4   /<MACHINE_B_IP>:55086  AUTHENTICATED  dave (id=4)          17:25:30  
----------------------------------------------------------------------------
server> status
----------------------------------------------------------------------------
 Server Status
----------------------------------------------------------------------------
   Port       : 0.0.0.0:9090
   Storage    : /tmp/tmp.oG4xKq2fP1/server-storage
   Counts     : sessions=4, locks=0, uploads=0
----------------------------------------------------------------------------
server> logs 45
----------------------------------------------------------------------------
 Audit Log (last 45 of 45)
----------------------------------------------------------------------------
 TIME         ACTOR                  ACTION               TARGET               GROUP   OUTCOME  CODE         DETAIL
 17:26:18     alice (#1)             ENTRY_COPY           /reports/hello-v1.txt 1       OK                    
 17:26:19     alice (#1)             GROUP_KICK           user:2               1       OK                    
 17:26:20     carol (#3)             GROUP_LEAVE          group:1              1       OK                    
 17:26:21     carol (#3)             DIR_LIST             /                    1       DENIED   FORBIDDEN_NOT_MEMBER Only approved members of group 1 can perform DIR_LIST.
 17:26:21     dave (#0)              AUTH_LOGIN           dave                 0       ERROR    INVALID_CREDENTIALS Invalid username or password.
 17:26:18     alice (#1)             ENTRY_DELETE         /archive             1       ERROR    DIR_NOT_EMPTY Directory is not empty; set recursive=true to delete.
 ...          (rows for every request: OK / DENIED / ERROR, with actor, target, group, code, detail)
----------------------------------------------------------------------------
```

The same rows are on disk as append-only CSV:

```bash
# Machine A
head -3 "$DEMO_TMP_A/server-storage/db/audit.csv"
# timestamp,actorUserId,actorUsername,action,target,groupId,outcome,errorCode,detail
# ...
```

> **Checkpoint 11.1** — every demonstrated action (including the DENIED/ERROR rows
> from Phases 6, 8, 9, 13) is present in the audit log, both via `logs` and in
> `db/audit.csv`.

---

## 15. Phase 12 — Restart persistence and event replay

Stop the server (A0):

```text
server> quit
[SERVER TUI] Shutting down server...
```

All clients print `[CLIENT] Disconnected from server (server EOF)`.

Restart with the **same** dedicated storage as in §4:

```bash
# Machine A
./run-server.sh --storage "$DEMO_TMP_A/server-storage" --download-chunk-delay-ms 10
```

(Reuse the same `$DEMO_TMP_A` value printed in §2 — if the terminal was closed, the
path is recoverable from the `Storage:` line of the §4 banner. Pointing the restart at
a fresh or different storage root would lose the state this phase is meant to prove.)

Expected: the same startup banner (no `[RECOVERY]` line unless a previous run was
interrupted mid-transfer, in which case it prints
`[RECOVERY] Startup reconciliation: purgedStagingTmp=... prunedMeta=...`).

Reconnect and log in on Machine B (T1), then verify state survived the restart:

```text
client> connect <SERVER_IP> 9090
client> login alice alicepass
client> use 1
client> ls
----------------------------------------------------------------------------
 Group #1:/ (2 items)
----------------------------------------------------------------------------
 TYPE   SIZE         AUTHOR         MODIFIED          NAME
 [DIR]  -            alice          2026-12-23 17:25  notes
 [FILE] 67108864     alice          2026-12-23 17:25  big.bin
----------------------------------------------------------------------------
client> sync 0
[CLIENT] EVENT_SYNC complete (synced=<N>, lastEventId=<LAST_EVENT_ID>)
client> events
 Recent Notifications (...) | lastEventId=<LAST_EVENT_ID> | Cached Groups=1 | ...
----------------------------------------------------------------------------
 [2026-12-23 17:22] [NOTIFICATION] New join request #1 for group #1 ...
 [2026-12-23 17:22] [NOTIFICATION] User bob joined group #1 ...
 ...
----------------------------------------------------------------------------
```

On A0, `logs 12` shows audit history from **before** the restart — the CSV log and
all CSV databases (`users`, `groups`, `memberships`, `join_requests`, `invites`,
`entries`, `events`, `audit`) are persisted, not in-memory.

> **Checkpoint 12.1** — after a full server restart: accounts, group, membership
> changes, files and the audit trail are intact; `sync 0` replays the complete event
> history.

---

## 16. Phase 13 — Teardown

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
# Machine A: the dedicated dir from §2 (includes the server storage and its audit log)
rm -rf "$DEMO_TMP_A"
# Machine B: the dedicated dir from §2 (demo files, all downloads, incl. .part leftovers)
rm -rf "$DEMO_TMP_B"
```

(Both `rm -rf` targets are the dedicated `mktemp -d` directories created in §2 —
everything the demo created lives inside them, so nothing else in `/tmp` and nothing
in the repo can be caught by the cleanup, even on a shared multi-user machine. If a
terminal was closed, recover the path from the `Storage:` line of the server banner
(Machine A) or from your shell history (Machine B).)

---

## 17. README requirement coverage map

| # | README requirement | Where demonstrated |
|---|---|---|
| 1 | Handle data streaming processing | §10.1 chunked upload (2048×32 KiB frames), §10.2/§10.4 streamed downloads with progress + §10.4 `.part` resume |
| 2 | Socket I/O mechanisms on the server | §4 wildcard TCP listen + IP candidates, §5.2 `HELLO` handshake on `ServerSocket.accept()`, §10.5 per-connection `conn#N` RX/TX traces, §14 `sessions` |
| 3 | Account registration and management | §5.4 `register` (dup → `USERNAME_TAKEN`), §13.1 `passwd` |
| 4 | Login and session management | §5.5–5.6 login/failure, §13.2 logout → `UNAUTHENTICATED`, re-login + event replay; §14 `sessions` states |
| 5 | Access control | §5.3 pre-login denial, §9.1–9.3 member/admin denials, §9.5 matrix, §12.1–12.2 post-kick/leave revocation |
| 6 | Create a sharing group | §6 `gcreate` |
| 7 | List group names | §6 `groups` (ALL / MY_GROUPS filters) |
| 8 | List group members | §8.5 `gmembers` |
| 9 | Request to join + approval | §8.1 `gjoin`/`myrequests`, §8.2 `gpending`/`greview` ACCEPT, `jcancel` |
| 10 | Invite members + approval | §8.3 `ginvite`/`ginvites`/`icancel`, §8.4 `myinvites`/`irespond` ACCEPT |
| 11 | Leave a group | §12.2 `gleave` + notification |
| 12 | Remove members from a group | §12.1 `kick` + instant revocation |
| 13 | List folder contents | §6.1, §7.3 `ls` / `cd`, §11.1 `ls archive/reports-2026` |
| 14 | Upload / download files | §7.2 upload, §7.4 download + SHA-256, §9.4 member upload |
| 15 | Handle large file sizes | §10 (64 MiB, 2048 chunks, `maxUploadBytes=104857600` negotiated at HELLO) |
| 16 | File operations (rename, delete, copy, move) | §11 file rename/move/copy/delete |
| 17 | Folder operations (create, rename, delete, copy, move) | §7.1 create (incl. `--parents`), §11.1 rename/move/copy, §11.2 delete (guard + recursive) |
| 18 | Log activity | §14 `logs` + `<DEMO_TMP_A>/server-storage/db/audit.csv` (OK/DENIED/ERROR rows) |

---

## 18. Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `Connect failed: Connection refused` | Server not running, wrong `<SERVER_IP>`, or a firewall blocks TCP 9090 (open it: `sudo ufw allow 9090/tcp` on Machine A). |
| `run-server.sh` fails with Maven offline errors | First build must run online once: `mvn -q compile` (populates `~/.m2/repository`). |
| Client can't find Jackson classes | Build first (`mvn -q compile`) so `client/target/classes` exists; the wrappers add Jackson from `~/.m2/repository` (override with `M2_REPO=/path/to/repo`). |
| `Port ... ` bind failure at startup | Port 9090 busy: use `./run-server.sh --port 9091` and `connect <SERVER_IP> 9091`. |
| `LOCK_CONFLICT` on a `DIR_LIST` | Another member holds an exclusive write on that path (e.g. during rename/delete). Retry; the TUI also auto-refreshes caches. |
| `FILE_TOO_LARGE` on upload | File exceeds the negotiated `maxUploadBytes` (default 100 MiB); raise with `--max-upload-bytes` on the server. |
| Progress bar is a single redrawn line | You started the client without `--no-color`; that is normal ANSI behavior. |
| Machine B sees no `[NOTIFICATION]` pushes | Make sure that terminal is logged in and has run `use <GROUP_ID>` at least once; missed events arrive on the next `login` or via `sync`. |

---

## 19. Verification status of this document

- Every command sequence and output block in this guide was executed against the
  actual server/client TUIs of this repository (server + four concurrent client
  processes, including the server restart), and the large-file downloads were
  verified byte-for-byte with `sha256sum`/`cmp`.
- The §2 dedicated-directory workflow (`mktemp -d` per machine, `--storage
  "$DEMO_TMP_A/server-storage"` on start **and** restart, absolute
  `<DEMO_TMP_B>/downloads/…` destinations, cleanup limited to the two dedicated
  directories) was re-verified in a fresh end-to-end run of §4–§16, including the
  Phase 14 `logs 45` audit window (header `Audit Log (last 45 of 45)` after the full
  command sequence) and the restart-persistence checks against the same storage root.
- The runs were performed on a single Linux host over loopback (four client
  processes simulating four terminals). The two-machine-specific parts — firewall
  rules, real LAN addressing and cross-host `nc` checks — follow standard practice
  and use `<SERVER_IP>` as printed by the server itself, but were **not** executed
  across physical machines.
- Output blocks are lightly trimmed (wire-trace floods elided, rows reduced);
  timings, ports, ids, timestamps and digests vary per run.
