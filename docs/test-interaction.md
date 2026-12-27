# Interaction Test Script

> Setup and teardown live in [docs/test-setup.md](test-setup.md). Actors: `S` = server operator (`A0`), `A` = `alice` (`T1`, `userId=1`, admin), `B` = `bob` (`T2`, `userId=2`).

## Demo Flow Table

| Stage | Demo Focus | README requirement(s) covered (points) | Points |
|---|---|---|---|
| D0 | Server Socket I/O *(cross-cutting, no standalone steps)* | *Implement socket input/output mechanisms on the server* (2) | **2 pts** |
| D1 | Accounts, Auth & Sessions | *Account registration and management* (2) + *Login and session management* (2) | **4 pts** |
| D2 | Create & List Sharing Group | *Create a sharing group* (1) + *List group names* (1) | **2 pts** |
| D3 | Folders, Uploads, Browse & Download | *List folder contents* (2) + *Upload/Download files* (2) | **4 pts** |
| D4 | Membership: Join Requests, Invites & Roster | *Request to join a group and approval* (2) + *Invite members to join a group and approval* (2) + *List group members* (1) | **5 pts** |
| D5 | Access Control (RBAC) | *Access control* (2) | **2 pts** |
| D6 | Streaming & Large File Transfers | *Handle data streaming processing* (1) + *Handle large file sizes* (2) | **3 pts** |
| D7 | File & Folder Operations | *File operations (rename, delete, copy, move)* (2) + *Folder operations (create, rename, delete, copy, move)* (3) | **5 pts** |
| D8 | Remove & Leave Group | *Remove members from a group* (1) + *Leave a group* (1) | **2 pts** |
| D9 | Activity Logging & Ops Persistence | *Log activity* (1) | **1 pt** |
| — | **Total** | **18/18 README requirements** | **30/30 pts** |

Execute stages **strictly in order D1 → D9** on a fresh server (`D0` is observed passively across all stages); every precondition is established by an earlier step.

---

## D0. Server Socket I/O — Cross-Cutting (2 pts)

> README requirement: *Implement socket input/output mechanisms on the server* (2 pts) — **no standalone steps**. Framed LTV socket I/O (`type=0x00` JSON control/events and `type=0x01` binary transfer chunks) runs continuously beneath every stage:
> - **Handshake & JSON control (`0x00`):** `HELLO` negotiation and `AUTH_*` / `GROUP_*` / `DIR_*` / `ENTRY_*` requests on `conn#1`–`conn#2` (D1–D8) shown in client logs and `A0` `[RX <-]`/`[TX ->]` wire traces.
> - **Async server pushes (`0x00` EVENT):** join requests, invites, file changes, and membership updates pushed over open sockets (D4–D8).
> - **Binary chunk streaming (`0x01`):** upload/download chunks in D3.2/D3.4 and 64 MiB concurrent/resumed streaming in D6.
> - **Unauthenticated guard:** verified in D1.4 (`A: logout` → `A: groups` → `UNAUTHENTICATED`).

---

## D1. Accounts, Auth & Sessions (4 pts)

> README requirements: *Account registration and management* (2 pts) + *Login and session management* (2 pts)

### D1.1 Connect, register accounts + duplicate check

**Requirement(s):** *Account registration and management* (2 pts)

**Assumes:** server running; both client TUIs (`T1`, `T2`) open in `DISCONNECTED` state; no account registered yet.

#### 1. Testing Steps
1. `A, B: connect <SERVER_IP> 9090` (connect `A` first, then `B`)
2. `A: register alice alicepass Alice Nguyen`
3. `B: register bob bobpass Bob Tran`
4. `A: register alice otherpass Alice Again`

#### 2. Expected Results

1. **`A, B: connect <SERVER_IP> 9090`**
   - **A (`T1`) & B (`T2`)** (identical output on each; `B` produces no output during `A`'s connect, and vice versa):
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
     [CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port>] len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
     ```
   - **`db/audit.csv`:** none (`HELLO` skipped)

2. **`A: register alice alicepass Alice Nguyen`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=134 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"alice","password":"[REDACTED]","fullName":"Alice Nguyen"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [CLIENT] AUTH_REGISTER OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
     [CLIENT] Account created. Use 'login' to sign in.
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=134 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"alice","password":"[REDACTED]","fullName":"Alice Nguyen"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     ```
   - **`db/audit.csv`:** `<ts>,0,alice,AUTH_REGISTER,alice,0,OK,,`

3. **`B: register bob bobpass Bob Tran`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=126 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"bob","password":"[REDACTED]","fullName":"Bob Tran"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
     [CLIENT] AUTH_REGISTER OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}
     [CLIENT] Account created. Use 'login' to sign in.
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=126 type=0x00 json={"kind":"REQUEST","reqId":"r2","cmd":"AUTH_REGISTER","payload":{"username":"bob","password":"[REDACTED]","fullName":"Bob Tran"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port>] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r2","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
     ```
   - **`db/audit.csv`:** `<ts>,0,bob,AUTH_REGISTER,bob,0,OK,,`

4. **`A: register alice otherpass Alice Again`**
   - **A (`T1`):** *(no "Account created" line)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=133 type=0x00 json={"kind":"REQUEST","reqId":"r3","cmd":"AUTH_REGISTER","payload":{"username":"alice","password":"[REDACTED]","fullName":"Alice Again"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=109 type=0x00 json={"kind":"RESPONSE","reqId":"r3","error":{"code":"USERNAME_TAKEN","message":"Username already taken: alice"}}
     [CLIENT] AUTH_REGISTER ERROR (<t> ms) code=USERNAME_TAKEN message=Username already taken: alice
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=133 type=0x00 json={"kind":"REQUEST","reqId":"r3","cmd":"AUTH_REGISTER","payload":{"username":"alice","password":"[REDACTED]","fullName":"Alice Again"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=109 type=0x00 json={"kind":"RESPONSE","reqId":"r3","error":{"code":"USERNAME_TAKEN","message":"Username already taken: alice"}}
     ```
   - **`db/audit.csv`:** `<ts>,0,alice,AUTH_REGISTER,alice,0,ERROR,USERNAME_TAKEN,Username already taken: alice`

### D1.2 Login, wrong-password denial & session state

**Requirement(s):** *Login and session management* (2 pts)

**Assumes:** accounts from D1.1 exist; clients connected, not logged in.

#### 1. Testing Steps
1. `A: login alice wrongpass`
2. `A: login alice alicepass`
3. `B: login bob bobpass`

#### 2. Expected Results

1. **`A: login alice wrongpass`**
   - **A (`T1`):** *(state stays `| guest`)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r4","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=114 type=0x00 json={"kind":"RESPONSE","reqId":"r4","error":{"code":"INVALID_CREDENTIALS","message":"Invalid username or password."}}
     [CLIENT] AUTH_LOGIN ERROR (<t> ms) code=INVALID_CREDENTIALS message=Invalid username or password.
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r4","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=114 type=0x00 json={"kind":"RESPONSE","reqId":"r4","error":{"code":"INVALID_CREDENTIALS","message":"Invalid username or password."}}
     ```
   - **`db/audit.csv`:** `<ts>,0,alice,AUTH_LOGIN,alice,0,ERROR,INVALID_CREDENTIALS,Invalid username or password.`

2. **`A: login alice alicepass`**
   - **A (`T1`):** *(silent `EVENT_SYNC` runs automatically on login; no `[NOTIFICATION]` lines printed)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r5","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r5","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r6","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r6","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
     ```
   - **Server (`A0`):** *(tag gains `user=alice` starting on `AUTH_LOGIN` response)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r5","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r5","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r6","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r6","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     ```
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,AUTH_LOGIN,alice,0,OK,,
     <ts>,1,alice,EVENT_SYNC,,0,OK,,
     ```

3. **`B: login bob bobpass`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"REQUEST","reqId":"r3","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r3","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
     [CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r4","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r4","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=101 type=0x00 json={"kind":"REQUEST","reqId":"r3","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r3","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r4","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r4","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     ```
   - **`db/audit.csv`:**
     ```csv
     <ts>,2,bob,AUTH_LOGIN,bob,0,OK,,
     <ts>,2,bob,EVENT_SYNC,,0,OK,,
     ```

### D1.3 Change password (bob) & revert

**Requirement(s):** *Account registration and management* (2 pts — password change; *Login and session management* 2 pts — re-login proof)

**Assumes:** B logged in as `bob` with `bobpass` (D1.2). Password is **reverted at step 5** so later stages keep using `bobpass`, and B stays logged in.

#### 1. Testing Steps
1. `B: passwd bobpass bobpass2`
2. `B: logout`
3. `B: login bob bobpass`
4. `B: login bob bobpass2`
5. `B: passwd bobpass2 bobpass`

#### 2. Expected Results

1. **`B: passwd bobpass bobpass2`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=122 type=0x00 json={"kind":"REQUEST","reqId":"r5","cmd":"AUTH_CHANGE_PASSWORD","payload":{"oldPassword":"[REDACTED]","newPassword":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=60 type=0x00 json={"kind":"RESPONSE","reqId":"r5","payload":{"changed":true}}
     [CLIENT] AUTH_CHANGE_PASSWORD OK (<t> ms) payload={"changed":true}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=122 type=0x00 json={"kind":"REQUEST","reqId":"r5","cmd":"AUTH_CHANGE_PASSWORD","payload":{"oldPassword":"[REDACTED]","newPassword":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=60 type=0x00 json={"kind":"RESPONSE","reqId":"r5","payload":{"changed":true}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,AUTH_CHANGE_PASSWORD,,0,OK,,`

2. **`B: logout`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=65 type=0x00 json={"kind":"REQUEST","reqId":"r6","cmd":"AUTH_LOGOUT","payload":{}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=62 type=0x00 json={"kind":"RESPONSE","reqId":"r6","payload":{"loggedOut":true}}
     [CLIENT] AUTH_LOGOUT OK (<t> ms) payload={"loggedOut":true}
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):** *(tag drops `user=bob` on `AUTH_LOGOUT` response)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=65 type=0x00 json={"kind":"REQUEST","reqId":"r6","cmd":"AUTH_LOGOUT","payload":{}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port>] len=62 type=0x00 json={"kind":"RESPONSE","reqId":"r6","payload":{"loggedOut":true}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,AUTH_LOGOUT,,0,OK,,`

3. **`B: login bob bobpass`**
   - **B (`T2`):** *(state stays `| guest`)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"REQUEST","reqId":"r7","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=114 type=0x00 json={"kind":"RESPONSE","reqId":"r7","error":{"code":"INVALID_CREDENTIALS","message":"Invalid username or password."}}
     [CLIENT] AUTH_LOGIN ERROR (<t> ms) code=INVALID_CREDENTIALS message=Invalid username or password.
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=101 type=0x00 json={"kind":"REQUEST","reqId":"r7","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port>] len=114 type=0x00 json={"kind":"RESPONSE","reqId":"r7","error":{"code":"INVALID_CREDENTIALS","message":"Invalid username or password."}}
     ```
   - **`db/audit.csv`:** `<ts>,0,bob,AUTH_LOGIN,bob,0,ERROR,INVALID_CREDENTIALS,Invalid username or password.`

4. **`B: login bob bobpass2`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=102 type=0x00 json={"kind":"REQUEST","reqId":"r8","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r8","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
     [CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r9","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r9","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port>] len=102 type=0x00 json={"kind":"REQUEST","reqId":"r8","cmd":"AUTH_LOGIN","payload":{"username":"bob","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r8","payload":{"userId":2,"username":"bob","fullName":"Bob Tran"}}
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r9","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=91 type=0x00 json={"kind":"RESPONSE","reqId":"r9","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     ```
   - **`db/audit.csv`:**
     ```csv
     <ts>,2,bob,AUTH_LOGIN,bob,0,OK,,
     <ts>,2,bob,EVENT_SYNC,,0,OK,,
     ```

5. **`B: passwd bobpass2 bobpass`**
   - **B (`T2`):** *(remains logged in with `bobpass` restored)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"REQUEST","reqId":"r10","cmd":"AUTH_CHANGE_PASSWORD","payload":{"oldPassword":"[REDACTED]","newPassword":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=61 type=0x00 json={"kind":"RESPONSE","reqId":"r10","payload":{"changed":true}}
     [CLIENT] AUTH_CHANGE_PASSWORD OK (<t> ms) payload={"changed":true}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=123 type=0x00 json={"kind":"REQUEST","reqId":"r10","cmd":"AUTH_CHANGE_PASSWORD","payload":{"oldPassword":"[REDACTED]","newPassword":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=61 type=0x00 json={"kind":"RESPONSE","reqId":"r10","payload":{"changed":true}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,AUTH_CHANGE_PASSWORD,,0,OK,,`

### D1.4 Logout guard & re-login session check

**Requirement(s):** *Login and session management* (2 pts — logout state guard and session restoration)

**Assumes:** A logged in (D1.2); 0 events recorded so far (login-time `EVENT_SYNC` stays silent).

#### 1. Testing Steps
1. `A: logout`
2. `A: groups`
3. `A: login alice alicepass`
4. `A: groups`

#### 2. Expected Results

1. **`A: logout`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=65 type=0x00 json={"kind":"REQUEST","reqId":"r7","cmd":"AUTH_LOGOUT","payload":{}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=62 type=0x00 json={"kind":"RESPONSE","reqId":"r7","payload":{"loggedOut":true}}
     [CLIENT] AUTH_LOGOUT OK (<t> ms) payload={"loggedOut":true}
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=65 type=0x00 json={"kind":"REQUEST","reqId":"r7","cmd":"AUTH_LOGOUT","payload":{}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=62 type=0x00 json={"kind":"RESPONSE","reqId":"r7","payload":{"loggedOut":true}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,AUTH_LOGOUT,,0,OK,,`

2. **`A: groups`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r8","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=131 type=0x00 json={"kind":"RESPONSE","reqId":"r8","error":{"code":"UNAUTHENTICATED","message":"Authentication required before calling GROUP_LIST."}}
     [CLIENT] GROUP_LIST ERROR (<t> ms) code=UNAUTHENTICATED message=Authentication required before calling GROUP_LIST.
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r8","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=131 type=0x00 json={"kind":"RESPONSE","reqId":"r8","error":{"code":"UNAUTHENTICATED","message":"Authentication required before calling GROUP_LIST."}}
     ```
   - **`db/audit.csv`:** `<ts>,0,,GROUP_LIST,,0,DENIED,UNAUTHENTICATED,Authentication required before calling GROUP_LIST.`

3. **`A: login alice alicepass`**
   - **A (`T1`):** *(no replayed `[NOTIFICATION]` lines)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r9","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r9","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r10","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"RESPONSE","reqId":"r10","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=105 type=0x00 json={"kind":"REQUEST","reqId":"r9","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=101 type=0x00 json={"kind":"RESPONSE","reqId":"r9","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r10","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=92 type=0x00 json={"kind":"RESPONSE","reqId":"r10","payload":{"events":[],"latestEventId":0,"hasMore":false}}
     ```
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,AUTH_LOGIN,alice,0,OK,,
     <ts>,1,alice,EVENT_SYNC,,0,OK,,
     ```

4. **`A: groups`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r11","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=73 type=0x00 json={"kind":"RESPONSE","reqId":"r11","payload":{"filter":"ALL","groups":[]}}
     [CLIENT] GROUP_LIST OK (<t> ms) payload={"filter":"ALL","groups":[]}
     ----------------------------------------------------------------------------
      Groups (ALL): 0
     ----------------------------------------------------------------------------
      (none)
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r11","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=73 type=0x00 json={"kind":"RESPONSE","reqId":"r11","payload":{"filter":"ALL","groups":[]}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_LIST,,0,OK,,`

---

## D2. Create & List Sharing Group (2 pts)

> README requirements: *Create a sharing group* (1 pt) + *List group names* (1 pt)

### D2.1 Create sharing group & list group names

**Requirement(s):** *Create a sharing group* (1 pt) + *List group names* (1 pt)

**Assumes:** A and B logged in (D1.3/D1.4); no group created yet.

#### 1. Testing Steps
1. `A: gcreate cs310-project Term project shared files`
2. `A: groups`
3. `B: groups`

#### 2. Expected Results

1. **`A: gcreate cs310-project Term project shared files`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=136 type=0x00 json={"kind":"REQUEST","reqId":"r12","cmd":"GROUP_CREATE","payload":{"groupName":"cs310-project","description":"Term project shared files"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=183 type=0x00 json={"kind":"RESPONSE","reqId":"r12","payload":{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}}
     [CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":1,"groupName":"cs310-project","description":"Term project shared files","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=136 GROUP_CREATE` → `[TX ->] len=183 GROUP_CREATE`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_CREATE,cs310-project,0,OK,,`

2. **`A: groups`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=79 GROUP_LIST` → `[TX ->] len=211 GROUP_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_LIST,,0,OK,,`

3. **`B: groups`**
   - **B (`T2`):**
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
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=79 GROUP_LIST` → `[TX ->] len=210 GROUP_LIST`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_LIST,,0,OK,,`

---

## D3. Folders, Uploads, Browse & Download (4 pts)

> README requirements: *List folder contents* (2 pts) + *Upload/Download files* (2 pts) (+ the *create* part of *Folder operations*, credited in D7.2)

### D3.1 Create folders (mkdir)

**Requirement(s):** *Folder operations (create, rename, delete, copy, move)* (3 pts — **create** here; rename/delete/copy/move in D7.2)

**Assumes:** A logged in, group #1 exists (D2.1); `/archive` does not exist yet.

#### 1. Testing Steps
1. `A: use 1`
2. `A: mkdir reports`
3. `A: mkdir notes`
4. `A: mkdir archive/snapshots`
5. `A: mkdir archive/snapshots --parents`

#### 2. Expected Results

1. **`A: use 1`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=85 DIR_LIST` → `[TX ->] len=82 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/,1,OK,,`

2. **`A: mkdir reports`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=94 type=0x00 json={"kind":"REQUEST","reqId":"r15","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/reports"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=120 type=0x00 json={"kind":"RESPONSE","reqId":"r15","payload":{"groupId":1,"path":"/reports","author":"alice","modifiedAt":<ts>}}
     [CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/reports","author":"alice","modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=94 DIR_CREATE` → `[TX ->] len=120 DIR_CREATE`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_CREATE,/reports,1,OK,,`

3. **`A: mkdir notes`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=92 type=0x00 json={"kind":"REQUEST","reqId":"r16","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/notes"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=118 type=0x00 json={"kind":"RESPONSE","reqId":"r16","payload":{"groupId":1,"path":"/notes","author":"alice","modifiedAt":<ts>}}
     [CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/notes","author":"alice","modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=92 DIR_CREATE` → `[TX ->] len=118 DIR_CREATE`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_CREATE,/notes,1,OK,,`

4. **`A: mkdir archive/snapshots`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=104 type=0x00 json={"kind":"REQUEST","reqId":"r17","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/archive/snapshots"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=112 type=0x00 json={"kind":"RESPONSE","reqId":"r17","error":{"code":"NOT_FOUND","message":"Parent directory not found: /archive"}}
     [CLIENT] DIR_CREATE ERROR (<t> ms) code=NOT_FOUND message=Parent directory not found: /archive
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=104 DIR_CREATE` → `[TX ->] len=112 DIR_CREATE` (error `NOT_FOUND`)
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_CREATE,/archive/snapshots,1,ERROR,NOT_FOUND,Parent directory not found: /archive`

5. **`A: mkdir archive/snapshots --parents`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=125 type=0x00 json={"kind":"REQUEST","reqId":"r18","cmd":"DIR_CREATE","payload":{"groupId":1,"path":"/archive/snapshots","createParents":true}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=130 type=0x00 json={"kind":"RESPONSE","reqId":"r18","payload":{"groupId":1,"path":"/archive/snapshots","author":"alice","modifiedAt":<ts>}}
     [CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/archive/snapshots","author":"alice","modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=125 DIR_CREATE` → `[TX ->] len=130 DIR_CREATE`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_CREATE,/archive/snapshots,1,OK,,`

### D3.2 Upload file & overwrite rules

**Requirement(s):** *Upload/Download files* (2 pts)

**Assumes:** A has `use 1` active and `/notes` exists (D3.1); `hello.txt` (30 B) and `README.txt` (10 B) exist in `$DEMO_TMP_B/demo-files/` ([docs/test-setup.md](test-setup.md) §3).

#### 1. Testing Steps
1. `A: upload <DEMO_TMP_B>/demo-files/hello.txt notes/hello.txt`
2. `A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt`
3. `A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt`
4. `A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt --overwrite`

#### 2. Expected Results

1. **`A: upload <DEMO_TMP_B>/demo-files/hello.txt notes/hello.txt`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=122 type=0x00 json={"kind":"REQUEST","reqId":"r19","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/hello.txt","fileSize":30}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r19","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=55 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=30 headHex=68656c6c6f2066726f6d204d61636869
     [UPLOAD] [##########] 100% (30/30 bytes)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r20","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_HELLO>"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=234 type=0x00 json={"kind":"RESPONSE","reqId":"r20","payload":{"groupId":1,"path":"/notes/hello.txt","size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>,"overwritten":false}}
     [CLIENT] UPLOAD OK (<t> ms) path=/notes/hello.txt size=30 chunks=1 overwritten=false sha256=<SHA256_HELLO>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=122 FILE_UPLOAD_INIT` → `[TX ->] len=116 FILE_UPLOAD_INIT` → `[RX <-] len=55 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=30` → `[RX <-] len=200 FILE_UPLOAD_FINISH` → `[TX ->] len=234 FILE_UPLOAD_FINISH`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,FILE_UPLOAD_INIT,/notes/hello.txt,1,OK,,
     <ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
     ```

2. **`A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"REQUEST","reqId":"r21","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/README.txt","fileSize":10}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r21","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=35 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=10 headHex=726561646d652076310a
     [UPLOAD] [##########] 100% (10/10 bytes)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r22","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_README>"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=235 type=0x00 json={"kind":"RESPONSE","reqId":"r22","payload":{"groupId":1,"path":"/notes/README.txt","size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>,"overwritten":false}}
     [CLIENT] UPLOAD OK (<t> ms) path=/notes/README.txt size=10 chunks=1 overwritten=false sha256=<SHA256_README>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=123 FILE_UPLOAD_INIT` → `[TX ->] len=116 FILE_UPLOAD_INIT` → `[RX <-] len=35 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=10` → `[RX <-] len=200 FILE_UPLOAD_FINISH` → `[TX ->] len=235 FILE_UPLOAD_FINISH`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,FILE_UPLOAD_INIT,/notes/README.txt,1,OK,,
     <ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
     ```

3. **`A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt`**
   - **A (`T1`):** *(fails at init — no `0x01` chunk frame, no `FILE_UPLOAD_FINISH`)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"REQUEST","reqId":"r23","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/README.txt","fileSize":10}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=150 type=0x00 json={"kind":"RESPONSE","reqId":"r23","error":{"code":"ALREADY_EXISTS","message":"Target path already exists (overwrite not allowed): /notes/README.txt"}}
     [CLIENT] UPLOAD ERROR (<t> ms) code=ALREADY_EXISTS message=Target path already exists (overwrite not allowed): /notes/README.txt
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=123 FILE_UPLOAD_INIT` → `[TX ->] len=150 FILE_UPLOAD_INIT` (error `ALREADY_EXISTS`)
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_UPLOAD_INIT,/notes/README.txt,1,ERROR,ALREADY_EXISTS,Target path already exists (overwrite not allowed): /notes/README.txt`

4. **`A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt --overwrite`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=140 type=0x00 json={"kind":"REQUEST","reqId":"r24","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/README.txt","fileSize":10,"overwrite":true}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r24","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=35 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=10 headHex=726561646d652076310a
     [UPLOAD] [##########] 100% (10/10 bytes)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r25","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_README>"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=234 type=0x00 json={"kind":"RESPONSE","reqId":"r25","payload":{"groupId":1,"path":"/notes/README.txt","size":10,"sha256":"<SHA256_README>","author":"alice","modifiedAt":<ts>,"overwritten":true}}
     [CLIENT] UPLOAD OK (<t> ms) path=/notes/README.txt size=10 chunks=1 overwritten=true sha256=<SHA256_README>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=140 FILE_UPLOAD_INIT` → `[TX ->] len=116 FILE_UPLOAD_INIT` → `[RX <-] len=35 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=10` → `[RX <-] len=200 FILE_UPLOAD_FINISH` → `[TX ->] len=234 FILE_UPLOAD_FINISH`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,FILE_UPLOAD_INIT,/notes/README.txt,1,OK,,
     <ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
     ```

### D3.3 Browse folders & inspect metadata (ls, cd, info)

**Requirement(s):** *List folder contents* (2 pts)

**Assumes:** A has `use 1` active; `/notes/hello.txt` (30 B) and `/notes/README.txt` (10 B) exist (D3.2).

#### 1. Testing Steps
1. `A: ls notes`
2. `A: cd notes`
3. `A: cd ..`
4. `A: info notes/hello.txt`

#### 2. Expected Results

1. **`A: ls notes`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=90 DIR_LIST` → `[TX ->] len=417 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/notes,1,OK,,`

2. **`A: cd notes`**
   - **A (`T1`):** *(state gains `dir=/notes`)*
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=90 DIR_LIST` → `[TX ->] len=417 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/notes,1,OK,,`

3. **`A: cd ..`**
   - **A (`T1`):** *(state back to `dir=/`)*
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=85 DIR_LIST` → `[TX ->] len=370 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/,1,OK,,`

4. **`A: info notes/hello.txt`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=102 ENTRY_INFO` → `[TX ->] len=228 ENTRY_INFO`
   - **`db/audit.csv`:** `<ts>,1,alice,ENTRY_INFO,/notes/hello.txt,1,OK,,`

### D3.4 Download file with SHA-256 verification

**Requirement(s):** *Upload/Download files* (2 pts)

**Assumes:** A is a member of group #1; `/notes/hello.txt` exists (D3.2); `<DEMO_TMP_B>/downloads/hello_down.txt` does not exist.

#### 1. Testing Steps
1. `A: download notes/hello.txt <DEMO_TMP_B>/downloads/hello_down.txt`
2. Machine B shell: `sha256sum "$DEMO_TMP_B/demo-files/hello.txt" "$DEMO_TMP_B/downloads/hello_down.txt"`

#### 2. Expected Results

1. **`A: download notes/hello.txt <DEMO_TMP_B>/downloads/hello_down.txt`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r30","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/notes/hello.txt","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=199 type=0x00 json={"kind":"RESPONSE","reqId":"r30","payload":{"transferId":"<TRANSFER_ID>","fileSize":30,"sha256":"<SHA256_HELLO>","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=55 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=30 headHex=68656c6c6f2066726f6d204d61636869
     [DOWNLOAD] [##########] 100% (30/30 bytes)
     [CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/hello_down.txt size=30 resumedFrom=0 chunks=1 sha256=<SHA256_HELLO>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=121 FILE_DOWNLOAD_INIT` → `[TX ->] len=199 FILE_DOWNLOAD_INIT` → `[TX ->] len=55 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=30`
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_DOWNLOAD_INIT,/notes/hello.txt,1,OK,,`

2. **Machine B shell: `sha256sum "$DEMO_TMP_B/demo-files/hello.txt" "$DEMO_TMP_B/downloads/hello_down.txt"`**
   - **Machine B shell:** *(both digests equal `<SHA256_HELLO>`)*
     ```text
     <SHA256_HELLO>  <DEMO_TMP_B>/demo-files/hello.txt
     <SHA256_HELLO>  <DEMO_TMP_B>/downloads/hello_down.txt
     ```
   - **`db/audit.csv`:** none

### D3.5 Search files

**Requirement(s):** `[0 pts — bonus / supports List folder contents]`

**Assumes:** A is a member of group #1 with `/notes`, `/reports`, `/archive`, `/archive/snapshots`, `/notes/hello.txt`, `/notes/README.txt` (D3.1–D3.2).

#### 1. Testing Steps
1. `A: search hello`
2. `A: search --type DIR --group 1`

#### 2. Expected Results

1. **`A: search hello`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=81 type=0x00 json={"kind":"REQUEST","reqId":"r31","cmd":"FILE_SEARCH","payload":{"query":"hello"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=270 type=0x00 json={"kind":"RESPONSE","reqId":"r31","payload":{"matches":[{"groupId":1,"groupName":"cs310-project","path":"/notes/hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}]}}
     [CLIENT] FILE_SEARCH OK (<t> ms) payload={"matches":[{"groupId":1,"groupName":"cs310-project","path":"/notes/hello.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","author":"alice","modifiedAt":<ts>}]}
     ----------------------------------------------------------------------------
      Search Matches (1)
     ----------------------------------------------------------------------------
      GID   GROUP            TYPE   SIZE       AUTHOR       PATH
      1     cs310-project    [FILE] 30         alice        /notes/hello.txt
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=81 FILE_SEARCH` → `[TX ->] len=270 FILE_SEARCH`
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_SEARCH,,0,OK,,`

2. **`A: search --type DIR --group 1`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=90 type=0x00 json={"kind":"REQUEST","reqId":"r32","cmd":"FILE_SEARCH","payload":{"groupId":1,"type":"DIR"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=618 type=0x00 json={"kind":"RESPONSE","reqId":"r32","payload":{"matches":[{"groupId":1,"groupName":"cs310-project","path":"/archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"groupId":1,"groupName":"cs310-project","path":"/archive/snapshots","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"groupId":1,"groupName":"cs310-project","path":"/notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"groupId":1,"groupName":"cs310-project","path":"/reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}}
     [CLIENT] FILE_SEARCH OK (<t> ms) payload={"matches":[{"groupId":1,"groupName":"cs310-project","path":"/archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"groupId":1,"groupName":"cs310-project","path":"/archive/snapshots","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"groupId":1,"groupName":"cs310-project","path":"/notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"groupId":1,"groupName":"cs310-project","path":"/reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}
     ----------------------------------------------------------------------------
      Search Matches (4)
     ----------------------------------------------------------------------------
      GID   GROUP            TYPE   SIZE       AUTHOR       PATH
      1     cs310-project    [DIR]  -          alice        /archive
      1     cs310-project    [DIR]  -          alice        /archive/snapshots
      1     cs310-project    [DIR]  -          alice        /notes
      1     cs310-project    [DIR]  -          alice        /reports
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=90 FILE_SEARCH` → `[TX ->] len=618 FILE_SEARCH`
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_SEARCH,group:1,1,OK,,`

---

## D4. Membership: Join Requests, Invites & Roster (5 pts)

> README requirements: *Request to join a group and approval* (2 pts) + *Invite members to join a group and approval* (2 pts) + *List group members* (1 pt)

### D4.1 Join requests: request, list, cancel, reject, approve

**Requirement(s):** *Request to join a group and approval* (2 pts)

**Assumes:** group #1 exists (admin A); B registered, logged in, not a member yet (D2.1 showed B's role `NONE`).

#### 1. Testing Steps
1. `B: gjoin 1 Hi I am Bob`
2. `B: myrequests`
3. `B: jcancel 1`
4. `B: gjoin 1 let me in`
5. `A: gpending 1`
6. `A: greview 2 REJECT`
7. `B: gjoin 1 second try`
8. `A: greview 3 ACCEPT`

#### 2. Expected Results

1. **`B: gjoin 1 Hi I am Bob`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=104 type=0x00 json={"kind":"REQUEST","reqId":"r12","cmd":"GROUP_JOIN_REQ","payload":{"groupId":1,"message":"Hi I am Bob"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r12","payload":{"joinRequestId":1,"groupId":1,"status":"PENDING"}}
     [CLIENT] GROUP_JOIN_REQ OK (<t> ms) payload={"joinRequestId":1,"groupId":1,"status":"PENDING"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **A (`T1`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=194 type=0x00 json={"kind":"EVENT","event":"JOIN_REQUESTED","eventId":1,"payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"Hi I am Bob"}}

     [NOTIFICATION] New join request #1 for group #1 (cs310-project) from bob: "Hi I am Bob"
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=104 GROUP_JOIN_REQ` → `[TX ->] len=95 GROUP_JOIN_REQ` → `[TX ->] [conn#1 ... user=alice] len=194 EVENT JOIN_REQUESTED`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_JOIN_REQ,group:1,1,OK,,`

2. **`B: myrequests`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=70 type=0x00 json={"kind":"REQUEST","reqId":"r13","cmd":"GROUP_JOIN_MINE","payload":{}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=206 type=0x00 json={"kind":"RESPONSE","reqId":"r13","payload":{"requests":[{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","message":"Hi I am Bob","status":"PENDING","createdAt":<ts>,"reviewedAt":null}]}}
     [CLIENT] GROUP_JOIN_MINE OK (<t> ms) payload={"requests":[{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","message":"Hi I am Bob","status":"PENDING","createdAt":<ts>,"reviewedAt":null}]}
     ----------------------------------------------------------------------------
      My Join Requests (1)
     ----------------------------------------------------------------------------
      REQ_ID  GROUP_ID GROUP_NAME           STATUS     MESSAGE
      1       1        cs310-project        PENDING    Hi I am Bob
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=70 GROUP_JOIN_MINE` → `[TX ->] len=206 GROUP_JOIN_MINE`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_JOIN_MINE,,0,OK,,`

3. **`B: jcancel 1`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=89 type=0x00 json={"kind":"REQUEST","reqId":"r14","cmd":"GROUP_JOIN_CANCEL","payload":{"joinRequestId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=97 type=0x00 json={"kind":"RESPONSE","reqId":"r14","payload":{"joinRequestId":1,"groupId":1,"status":"CANCELLED"}}
     [CLIENT] GROUP_JOIN_CANCEL OK (<t> ms) payload={"joinRequestId":1,"groupId":1,"status":"CANCELLED"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **A (`T1`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=170 type=0x00 json={"kind":"EVENT","event":"JOIN_CANCELLED","eventId":2,"payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob"}}

     [NOTIFICATION] Join request #1 for group #1 (cs310-project) was cancelled by bob.
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=89 GROUP_JOIN_CANCEL` → `[TX ->] len=97 GROUP_JOIN_CANCEL` → `[TX ->] [conn#1 ... user=alice] len=170 EVENT JOIN_CANCELLED`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_JOIN_CANCEL,joinRequest:1,0,OK,,`

4. **`B: gjoin 1 let me in`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=102 type=0x00 json={"kind":"REQUEST","reqId":"r15","cmd":"GROUP_JOIN_REQ","payload":{"groupId":1,"message":"let me in"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r15","payload":{"joinRequestId":2,"groupId":1,"status":"PENDING"}}
     [CLIENT] GROUP_JOIN_REQ OK (<t> ms) payload={"joinRequestId":2,"groupId":1,"status":"PENDING"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **A (`T1`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=192 type=0x00 json={"kind":"EVENT","event":"JOIN_REQUESTED","eventId":3,"payload":{"joinRequestId":2,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"let me in"}}

     [NOTIFICATION] New join request #2 for group #1 (cs310-project) from bob: "let me in"
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=102 GROUP_JOIN_REQ` → `[TX ->] len=95 GROUP_JOIN_REQ` → `[TX ->] [conn#1 ... user=alice] len=192 EVENT JOIN_REQUESTED`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_JOIN_REQ,group:1,1,OK,,`

5. **`A: gpending 1`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=81 type=0x00 json={"kind":"REQUEST","reqId":"r33","cmd":"GROUP_JOIN_LIST","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=226 type=0x00 json={"kind":"RESPONSE","reqId":"r33","payload":{"groupId":1,"requests":[{"joinRequestId":2,"userId":2,"username":"bob","fullName":"Bob Tran","message":"let me in","status":"PENDING","createdAt":<ts>,"reviewedAt":null}]}}
     [CLIENT] GROUP_JOIN_LIST OK (<t> ms) payload={"groupId":1,"requests":[{"joinRequestId":2,"userId":2,"username":"bob","fullName":"Bob Tran","message":"let me in","status":"PENDING","createdAt":<ts>,"reviewedAt":null}]}
     ----------------------------------------------------------------------------
      Join Requests for Group #1 (1)
     ----------------------------------------------------------------------------
      REQ_ID  USER_ID  USERNAME       FULL_NAME          STATUS     MESSAGE
      2       2        bob            Bob Tran           PENDING    let me in
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=81 GROUP_JOIN_LIST` → `[TX ->] len=226 GROUP_JOIN_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_JOIN_LIST,group:1,1,OK,,`

6. **`A: greview 2 REJECT`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=109 type=0x00 json={"kind":"REQUEST","reqId":"r34","cmd":"GROUP_JOIN_REVIEW","payload":{"joinRequestId":2,"decision":"REJECT"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=107 type=0x00 json={"kind":"RESPONSE","reqId":"r34","payload":{"joinRequestId":2,"groupId":1,"userId":2,"status":"REJECTED"}}
     [CLIENT] GROUP_JOIN_REVIEW OK (<t> ms) payload={"joinRequestId":2,"groupId":1,"userId":2,"status":"REJECTED"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"EVENT","event":"JOIN_REJECTED","eventId":4,"payload":{"joinRequestId":2,"groupId":1,"groupName":"cs310-project"}}

     [NOTIFICATION] Your join request #2 for group #1 (cs310-project) was REJECTED.
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=109 GROUP_JOIN_REVIEW` → `[TX ->] len=107 GROUP_JOIN_REVIEW` → `[TX ->] [conn#2 ... user=bob] len=123 EVENT JOIN_REJECTED`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_JOIN_REVIEW,joinRequest:2,0,OK,,`

7. **`B: gjoin 1 second try`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=103 type=0x00 json={"kind":"REQUEST","reqId":"r16","cmd":"GROUP_JOIN_REQ","payload":{"groupId":1,"message":"second try"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=95 type=0x00 json={"kind":"RESPONSE","reqId":"r16","payload":{"joinRequestId":3,"groupId":1,"status":"PENDING"}}
     [CLIENT] GROUP_JOIN_REQ OK (<t> ms) payload={"joinRequestId":3,"groupId":1,"status":"PENDING"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **A (`T1`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=193 type=0x00 json={"kind":"EVENT","event":"JOIN_REQUESTED","eventId":5,"payload":{"joinRequestId":3,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"second try"}}

     [NOTIFICATION] New join request #3 for group #1 (cs310-project) from bob: "second try"
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=103 GROUP_JOIN_REQ` → `[TX ->] len=95 GROUP_JOIN_REQ` → `[TX ->] [conn#1 ... user=alice] len=193 EVENT JOIN_REQUESTED`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_JOIN_REQ,group:1,1,OK,,`

8. **`A: greview 3 ACCEPT`**
   - **A (`T1`):** *(RX `GROUP_MEMBER_JOINED` event arrives inline between the `RESPONSE` and `[CLIENT]` lines)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=109 type=0x00 json={"kind":"REQUEST","reqId":"r35","cmd":"GROUP_JOIN_REVIEW","payload":{"joinRequestId":3,"decision":"ACCEPT"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=107 type=0x00 json={"kind":"RESPONSE","reqId":"r35","payload":{"joinRequestId":3,"groupId":1,"userId":2,"status":"ACCEPTED"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=156 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_JOINED","eventId":7,"payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob","byUser":"alice"}}
     [CLIENT] GROUP_JOIN_REVIEW OK (<t> ms) payload={"joinRequestId":3,"groupId":1,"userId":2,"status":"ACCEPTED"}
     [NOTIFICATION] User bob joined group #1 (cs310-project) (approved by alice).
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"EVENT","event":"JOIN_ACCEPTED","eventId":6,"payload":{"joinRequestId":3,"groupId":1,"groupName":"cs310-project"}}

     [NOTIFICATION] Your join request #3 for group #1 (cs310-project) was ACCEPTED!
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r17","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=212 type=0x00 json={"kind":"RESPONSE","reqId":"r17","payload":{"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"MEMBER","adminUserId":1,"adminUsername":"alice"}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=109 GROUP_JOIN_REVIEW` → `[TX ->] len=107 GROUP_JOIN_REVIEW` → `[TX ->] [conn#2 ... user=bob] len=123 EVENT JOIN_ACCEPTED` → `[TX ->] [conn#1 ... user=alice] len=156 EVENT GROUP_MEMBER_JOINED` → `[RX <-] [conn#2 ... user=bob] len=79 GROUP_LIST (auto cache refresh)` → `[TX ->] len=212 GROUP_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,GROUP_JOIN_REVIEW,joinRequest:3,0,OK,,
     <ts>,2,bob,GROUP_LIST,,0,OK,,
     ```

### D4.2 Invites: create, list, cancel, respond/accept

**Requirement(s):** *Invite members to join a group and approval* (2 pts)

**Assumes:** B is already a member of group #1 (D4.1), so A creates a second group (`cs310-lab`, `groupId=2`) to invite B into.

#### 1. Testing Steps
1. `A: gcreate cs310-lab Lab shared workspace`
2. `A: ginvite 2 bob Join Lab too`
3. `A: ginvites 2`
4. `A: icancel 1`
5. `A: ginvite 2 bob Actually join Lab`
6. `B: myinvites`
7. `B: irespond 2 ACCEPT`

#### 2. Expected Results

1. **`A: gcreate cs310-lab Lab shared workspace`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=127 type=0x00 json={"kind":"REQUEST","reqId":"r36","cmd":"GROUP_CREATE","payload":{"groupName":"cs310-lab","description":"Lab shared workspace"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=174 type=0x00 json={"kind":"RESPONSE","reqId":"r36","payload":{"groupId":2,"groupName":"cs310-lab","description":"Lab shared workspace","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}}
     [CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":2,"groupName":"cs310-lab","description":"Lab shared workspace","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=127 GROUP_CREATE` → `[TX ->] len=174 GROUP_CREATE`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_CREATE,cs310-lab,0,OK,,`

2. **`A: ginvite 2 bob Join Lab too`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=120 type=0x00 json={"kind":"REQUEST","reqId":"r37","cmd":"GROUP_INVITE","payload":{"groupId":2,"username":"bob","message":"Join Lab too"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=132 type=0x00 json={"kind":"RESPONSE","reqId":"r37","payload":{"inviteId":1,"groupId":2,"inviteeUserId":2,"inviteeUsername":"bob","status":"PENDING"}}
     [CLIENT] GROUP_INVITE OK (<t> ms) payload={"inviteId":1,"groupId":2,"inviteeUserId":2,"inviteeUsername":"bob","status":"PENDING"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=167 type=0x00 json={"kind":"EVENT","event":"INVITE_RECEIVED","eventId":8,"payload":{"inviteId":1,"groupId":2,"groupName":"cs310-lab","inviterUsername":"alice","message":"Join Lab too"}}

     [NOTIFICATION] New invite #1 for group #2 (cs310-lab) from alice: "Join Lab too"
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=120 GROUP_INVITE` → `[TX ->] len=132 GROUP_INVITE` → `[TX ->] [conn#2 ... user=bob] len=167 EVENT INVITE_RECEIVED`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_INVITE,bob,2,OK,,`

3. **`A: ginvites 2`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=83 GROUP_INVITE_LIST` → `[TX ->] len=231 GROUP_INVITE_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_INVITE_LIST,group:2,2,OK,,`

4. **`A: icancel 1`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=86 type=0x00 json={"kind":"REQUEST","reqId":"r39","cmd":"GROUP_INVITE_CANCEL","payload":{"inviteId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=110 type=0x00 json={"kind":"RESPONSE","reqId":"r39","payload":{"inviteId":1,"groupId":2,"inviteeUserId":2,"status":"CANCELLED"}}
     [CLIENT] GROUP_INVITE_CANCEL OK (<t> ms) payload={"inviteId":1,"groupId":2,"inviteeUserId":2,"status":"CANCELLED"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=117 type=0x00 json={"kind":"EVENT","event":"INVITE_CANCELLED","eventId":9,"payload":{"inviteId":1,"groupId":2,"groupName":"cs310-lab"}}

     [NOTIFICATION] Invite #1 for group #2 (cs310-lab) was cancelled.
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=86 GROUP_INVITE_CANCEL` → `[TX ->] len=110 GROUP_INVITE_CANCEL` → `[TX ->] [conn#2 ... user=bob] len=117 EVENT INVITE_CANCELLED`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_INVITE_CANCEL,,0,OK,,`

5. **`A: ginvite 2 bob Actually join Lab`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=125 type=0x00 json={"kind":"REQUEST","reqId":"r40","cmd":"GROUP_INVITE","payload":{"groupId":2,"username":"bob","message":"Actually join Lab"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=132 type=0x00 json={"kind":"RESPONSE","reqId":"r40","payload":{"inviteId":2,"groupId":2,"inviteeUserId":2,"inviteeUsername":"bob","status":"PENDING"}}
     [CLIENT] GROUP_INVITE OK (<t> ms) payload={"inviteId":2,"groupId":2,"inviteeUserId":2,"inviteeUsername":"bob","status":"PENDING"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push notification)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=173 type=0x00 json={"kind":"EVENT","event":"INVITE_RECEIVED","eventId":10,"payload":{"inviteId":2,"groupId":2,"groupName":"cs310-lab","inviterUsername":"alice","message":"Actually join Lab"}}

     [NOTIFICATION] New invite #2 for group #2 (cs310-lab) from alice: "Actually join Lab"
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=125 GROUP_INVITE` → `[TX ->] len=132 GROUP_INVITE` → `[TX ->] [conn#2 ... user=bob] len=173 EVENT INVITE_RECEIVED`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_INVITE,bob,2,OK,,`

6. **`B: myinvites`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=72 type=0x00 json={"kind":"REQUEST","reqId":"r18","cmd":"GROUP_INVITE_MINE","payload":{}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=354 type=0x00 json={"kind":"RESPONSE","reqId":"r18","payload":{"invites":[{"inviteId":1,"groupId":2,"groupName":"cs310-lab","message":"Join Lab too","status":"CANCELLED","createdAt":<ts>,"respondedAt":<ts>},{"inviteId":2,"groupId":2,"groupName":"cs310-lab","message":"Actually join Lab","status":"PENDING","createdAt":<ts>,"respondedAt":null}]}}
     [CLIENT] GROUP_INVITE_MINE OK (<t> ms) payload={"invites":[{"inviteId":1,"groupId":2,"groupName":"cs310-lab","message":"Join Lab too","status":"CANCELLED","createdAt":<ts>,"respondedAt":<ts>},{"inviteId":2,"groupId":2,"groupName":"cs310-lab","message":"Actually join Lab","status":"PENDING","createdAt":<ts>,"respondedAt":null}]}
     ----------------------------------------------------------------------------
      My Invites (2)
     ----------------------------------------------------------------------------
      INVITE_ID GROUP_ID GROUP_NAME           MESSAGE            STATUS     CREATED          RESPONDED
      1         2        cs310-lab            Join Lab too CANCELLED  <YYYY-MM-DD HH:mm> <YYYY-MM-DD HH:mm>
      2         2        cs310-lab            Actually join Lab PENDING    <YYYY-MM-DD HH:mm> -
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=72 GROUP_INVITE_MINE` → `[TX ->] len=354 GROUP_INVITE_MINE`
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_INVITE_MINE,,0,OK,,`

7. **`B: irespond 2 ACCEPT`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=107 type=0x00 json={"kind":"REQUEST","reqId":"r19","cmd":"GROUP_INVITE_RESPOND","payload":{"inviteId":2,"decision":"ACCEPT"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=102 type=0x00 json={"kind":"RESPONSE","reqId":"r19","payload":{"inviteId":2,"groupId":2,"userId":2,"status":"ACCEPTED"}}
     [CLIENT] GROUP_INVITE_RESPOND OK (<t> ms) payload={"inviteId":2,"groupId":2,"userId":2,"status":"ACCEPTED"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **A (`T1`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=159 type=0x00 json={"kind":"EVENT","event":"INVITE_ACCEPTED","eventId":11,"payload":{"inviteId":2,"groupId":2,"groupName":"cs310-lab","inviteeUserId":2,"inviteeUsername":"bob"}}

     [NOTIFICATION] Invite #2 for group #2 (cs310-lab) was ACCEPTED by bob.
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=151 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_JOINED","eventId":12,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"bob"}}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r41","cmd":"GROUP_LIST","payload":{"filter":"ALL"}}

     [NOTIFICATION] User bob joined group #2 (cs310-lab) (approved by bob).
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=341 type=0x00 json={"kind":"RESPONSE","reqId":"r41","payload":{"filter":"ALL","groups":[{"groupId":1,"groupName":"cs310-project","description":"Term project shared files","role":"ADMIN","adminUserId":1,"adminUsername":"alice"},{"groupId":2,"groupName":"cs310-lab","description":"Lab shared workspace","role":"ADMIN","adminUserId":1,"adminUsername":"alice"}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=107 GROUP_INVITE_RESPOND` → `[TX ->] len=102 GROUP_INVITE_RESPOND` → `[TX ->] [conn#1 ... user=alice] len=159 EVENT INVITE_ACCEPTED` → `[TX ->] [conn#1 ... user=alice] len=151 EVENT GROUP_MEMBER_JOINED` → `[RX <-] [conn#1 ... user=alice] len=79 GROUP_LIST (auto cache refresh)` → `[TX ->] len=341 GROUP_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,2,bob,GROUP_INVITE_RESPOND,,0,OK,,
     <ts>,1,alice,GROUP_LIST,,0,OK,,
     ```

### D4.3 Group members roster

**Requirement(s):** *List group members* (1 pt)

**Assumes:** group #1 has members `alice` (ADMIN) and `bob` (MEMBER, joined in D4.1).

#### 1. Testing Steps
1. `A: gmembers 1`

#### 2. Expected Results

1. **`A: gmembers 1`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r42","cmd":"GROUP_MEMBERS","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=261 type=0x00 json={"kind":"RESPONSE","reqId":"r42","payload":{"groupId":1,"members":[{"userId":1,"username":"alice","fullName":"Alice Nguyen","role":"ADMIN","joinedAt":<ts>},{"userId":2,"username":"bob","fullName":"Bob Tran","role":"MEMBER","joinedAt":<ts>}]}}
     [CLIENT] GROUP_MEMBERS OK (<t> ms) payload={"groupId":1,"members":[{"userId":1,"username":"alice","fullName":"Alice Nguyen","role":"ADMIN","joinedAt":<ts>},{"userId":2,"username":"bob","fullName":"Bob Tran","role":"MEMBER","joinedAt":<ts>}]}
     ----------------------------------------------------------------------------
      Group #1 Members (2)
     ----------------------------------------------------------------------------
      USER_ID  USERNAME           FULL_NAME              ROLE
      1        alice              Alice Nguyen           ADMIN
      2        bob                Bob Tran               MEMBER
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=79 GROUP_MEMBERS` → `[TX ->] len=261 GROUP_MEMBERS`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_MEMBERS,group:1,1,OK,,`

---

## D5. Access Control (RBAC) (2 pts)

> README requirement: *Access control* (2 pts)

### D5.1 RBAC — non-member denials (bob on unjoined group #3)

**Requirement(s):** *Access control* (2 pts)

**Assumes:** B is logged in and **not** a member of group #3 created in step 1.

#### 1. Testing Steps
1. `A: gcreate private-vault Admin only`
2. `B: use 3`
3. `B: gupdate 3 hax`
4. `B: gdelete 3`
5. `B: gpending 3`

#### 2. Expected Results

1. **`A: gcreate private-vault Admin only`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r43","cmd":"GROUP_CREATE","payload":{"groupName":"private-vault","description":"Admin only"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=168 type=0x00 json={"kind":"RESPONSE","reqId":"r43","payload":{"groupId":3,"groupName":"private-vault","description":"Admin only","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}}
     [CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":3,"groupName":"private-vault","description":"Admin only","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=121 GROUP_CREATE` → `[TX ->] len=168 GROUP_CREATE`
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_CREATE,private-vault,0,OK,,`

2. **`B: use 3`**
   - **B (`T2`):** *(state stays without `group=`)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r20","cmd":"DIR_LIST","payload":{"groupId":3,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=141 type=0x00 json={"kind":"RESPONSE","reqId":"r20","error":{"code":"FORBIDDEN_NOT_MEMBER","message":"Only approved members of group 3 can perform DIR_LIST."}}
     [CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 3 can perform DIR_LIST.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST` → `[TX ->] len=141 DIR_LIST` (error `FORBIDDEN_NOT_MEMBER`)
   - **`db/audit.csv`:** `<ts>,2,bob,DIR_LIST,/,3,DENIED,FORBIDDEN_NOT_MEMBER,Only approved members of group 3 can perform DIR_LIST.`

3. **`B: gupdate 3 hax`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=96 type=0x00 json={"kind":"REQUEST","reqId":"r21","cmd":"GROUP_UPDATE","payload":{"groupId":3,"groupName":"hax"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=128 type=0x00 json={"kind":"RESPONSE","reqId":"r21","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_UPDATE."}}
     [CLIENT] GROUP_UPDATE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=96 GROUP_UPDATE` → `[TX ->] len=128 GROUP_UPDATE` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_UPDATE,hax,3,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_UPDATE.`

4. **`B: gdelete 3`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r22","cmd":"GROUP_DELETE","payload":{"groupId":3}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=128 type=0x00 json={"kind":"RESPONSE","reqId":"r22","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_DELETE."}}
     [CLIENT] GROUP_DELETE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_DELETE.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=78 GROUP_DELETE` → `[TX ->] len=128 GROUP_DELETE` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_DELETE,group:3,3,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_DELETE.`

5. **`B: gpending 3`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=81 type=0x00 json={"kind":"REQUEST","reqId":"r23","cmd":"GROUP_JOIN_LIST","payload":{"groupId":3}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=131 type=0x00 json={"kind":"RESPONSE","reqId":"r23","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_JOIN_LIST."}}
     [CLIENT] GROUP_JOIN_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_JOIN_LIST.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=81 GROUP_JOIN_LIST` → `[TX ->] len=131 GROUP_JOIN_LIST` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_JOIN_LIST,group:3,3,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_JOIN_LIST.`

### D5.2 RBAC — member vs admin (denials + member upload on group #1)

**Requirement(s):** *Access control* (2 pts)

**Assumes:** B is a MEMBER of group #1 (not admin, D4.1); `/reports` exists (D3.1); `$DEMO_TMP_B/demo-files/bob-note.txt` (13 B) exists ([docs/test-setup.md](test-setup.md) §3).

#### 1. Testing Steps
1. `B: use 1`
2. `B: upload <DEMO_TMP_B>/demo-files/bob-note.txt notes/bob-note.txt`
3. `B: gupdate 1 newname`
4. `B: kick 1 1`
5. `B: ginvites 1`
6. `B: cp notes/bob-note.txt reports/bob-note-backup.txt`

#### 2. Expected Results

1. **`B: use 1`**
   - **B (`T2`):** *(member read works; state gains `group=#1 dir=/`)*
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
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST` → `[TX ->] len=370 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,2,bob,DIR_LIST,/,1,OK,,`

2. **`B: upload <DEMO_TMP_B>/demo-files/bob-note.txt notes/bob-note.txt`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=125 type=0x00 json={"kind":"REQUEST","reqId":"r25","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/notes/bob-note.txt","fileSize":13}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r25","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=38 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=13 headHex=626f622077617320686572650a
     [UPLOAD] [##########] 100% (13/13 bytes)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r26","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_BOBNOTE>"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=235 type=0x00 json={"kind":"RESPONSE","reqId":"r26","payload":{"groupId":1,"path":"/notes/bob-note.txt","size":13,"sha256":"<SHA256_BOBNOTE>","author":"bob","modifiedAt":<ts>,"overwritten":false}}
     [CLIENT] UPLOAD OK (<t> ms) path=/notes/bob-note.txt size=13 chunks=1 overwritten=false sha256=<SHA256_BOBNOTE>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **A (`T1`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=231 type=0x00 json={"kind":"EVENT","event":"GROUP_FILE_ADDED","eventId":13,"payload":{"groupId":1,"path":"/notes/bob-note.txt","byUser":"bob","size":13,"sha256":"<SHA256_BOBNOTE>","overwritten":false}}

     [NOTIFICATION] Group #1 file '/notes/bob-note.txt' (13 bytes) uploaded by bob.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r44","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=370 type=0x00 json={"kind":"RESPONSE","reqId":"r44","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=125 FILE_UPLOAD_INIT` → `[TX ->] len=116 FILE_UPLOAD_INIT` → `[RX <-] len=38 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=13` → `[RX <-] len=200 FILE_UPLOAD_FINISH` → `[TX ->] len=235 FILE_UPLOAD_FINISH` → `[TX ->] [conn#1 ... user=alice] len=231 EVENT GROUP_FILE_ADDED` → `[RX <-] [conn#1 ... user=alice] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=370 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,2,bob,FILE_UPLOAD_INIT,/notes/bob-note.txt,1,OK,,
     <ts>,2,bob,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
     <ts>,1,alice,DIR_LIST,/,1,OK,,
     ```

3. **`B: gupdate 1 newname`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=100 type=0x00 json={"kind":"REQUEST","reqId":"r27","cmd":"GROUP_UPDATE","payload":{"groupId":1,"groupName":"newname"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=128 type=0x00 json={"kind":"RESPONSE","reqId":"r27","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_UPDATE."}}
     [CLIENT] GROUP_UPDATE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=100 GROUP_UPDATE` → `[TX ->] len=128 GROUP_UPDATE` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_UPDATE,newname,1,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_UPDATE.`

4. **`B: kick 1 1`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r28","cmd":"GROUP_KICK","payload":{"groupId":1,"targetUserId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=126 type=0x00 json={"kind":"RESPONSE","reqId":"r28","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_KICK."}}
     [CLIENT] GROUP_KICK ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_KICK.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=93 GROUP_KICK` → `[TX ->] len=126 GROUP_KICK` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_KICK,user:1,1,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_KICK.`

5. **`B: ginvites 1`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=83 type=0x00 json={"kind":"REQUEST","reqId":"r29","cmd":"GROUP_INVITE_LIST","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=133 type=0x00 json={"kind":"RESPONSE","reqId":"r29","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform GROUP_INVITE_LIST."}}
     [CLIENT] GROUP_INVITE_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_INVITE_LIST.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=83 GROUP_INVITE_LIST` → `[TX ->] len=133 GROUP_INVITE_LIST` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_INVITE_LIST,group:1,1,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform GROUP_INVITE_LIST.`

6. **`B: cp notes/bob-note.txt reports/bob-note-backup.txt`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=147 type=0x00 json={"kind":"REQUEST","reqId":"r30","cmd":"ENTRY_COPY","payload":{"groupId":1,"path":"/notes/bob-note.txt","destPath":"/reports/bob-note-backup.txt"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=126 type=0x00 json={"kind":"RESPONSE","reqId":"r30","error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can perform ENTRY_COPY."}}
     [CLIENT] ENTRY_COPY ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform ENTRY_COPY.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#2 ... user=bob] len=147 ENTRY_COPY` → `[TX ->] len=126 ENTRY_COPY` (error `FORBIDDEN_NOT_ADMIN`)
   - **`db/audit.csv`:** `<ts>,2,bob,ENTRY_COPY,/notes/bob-note.txt,1,DENIED,FORBIDDEN_NOT_ADMIN,Only Group Admin can perform ENTRY_COPY.`

---

## D6. Streaming & Large File Transfers (3 pts)

> README requirements: *Handle data streaming processing* (1 pt) + *Handle large file sizes* (2 pts)

### D6.1 Large streamed upload with progress

**Requirement(s):** *Handle data streaming processing* (1 pt) + *Handle large file sizes* (2 pts)

**Assumes:** A logged in with `use 1` active (D3.1); `<DEMO_TMP_B>/demo-files/big.bin` (64 MiB) and `<SHA256_BIG>` prepared in [docs/test-setup.md](test-setup.md) §3; B is a member of group #1 (D4.1).

#### 1. Testing Steps
1. `A: upload <DEMO_TMP_B>/demo-files/big.bin big.bin`
2. `S: transfers` (while step 1 runs)
3. `S: status` (while step 1 runs)

> Uploads are **not** throttled by `--download-chunk-delay-ms` (that flag paces downloads only), so on fast loopback 64 MiB finishes quickly (~185 ms) and steps 2–3 can miss it in flight — if finished, re-run step 1 with `--overwrite` and run `transfers`/`status` immediately.

#### 2. Expected Results

1. **`A: upload <DEMO_TMP_B>/demo-files/big.bin big.bin`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=120 type=0x00 json={"kind":"REQUEST","reqId":"r45","cmd":"FILE_UPLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","fileSize":67108864}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=116 type=0x00 json={"kind":"RESPONSE","reqId":"r45","payload":{"transferId":"<TRANSFER_ID>","chunkSize":32768}}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
     [UPLOAD] [----------] 0% (32768/67108864 bytes)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
     ... (510 total 0x01 chunks omitted)
     [UPLOAD] [##--------] 25% (16777216/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [UPLOAD] [#####-----] 50% (33554432/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [UPLOAD] [#######---] 75% (50331648/67108864 bytes)
     ... (510 total 0x01 chunks omitted)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67043328 chunkLen=32768 headHex=<32 hex chars>
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67076096 chunkLen=32768 headHex=<32 hex chars>
     [UPLOAD] [##########] 100% (67108864/67108864 bytes)
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=200 type=0x00 json={"kind":"REQUEST","reqId":"r46","cmd":"FILE_UPLOAD_FINISH","payload":{"transferId":"<TRANSFER_ID>","sha256":"<SHA256_BIG>"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=232 type=0x00 json={"kind":"RESPONSE","reqId":"r46","payload":{"groupId":1,"path":"/big.bin","size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>,"overwritten":false}}
     [CLIENT] UPLOAD OK (<t> ms) path=/big.bin size=67108864 chunks=2048 overwritten=false sha256=<SHA256_BIG>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`)** *(push + auto cache refresh)*:
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=228 type=0x00 json={"kind":"EVENT","event":"GROUP_FILE_ADDED","eventId":14,"payload":{"groupId":1,"path":"/big.bin","byUser":"alice","size":67108864,"sha256":"<SHA256_BIG>","overwritten":false}}

     [NOTIFICATION] Group #1 file '/big.bin' (67108864 bytes) uploaded by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r31","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=539 type=0x00 json={"kind":"RESPONSE","reqId":"r31","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-]`/`[TX ->] [conn#1 ... user=alice]` `FILE_UPLOAD_INIT`, `0x01 ×2048`, `FILE_UPLOAD_FINISH` → `[TX ->] [conn#2 ... user=bob]` `EVENT GROUP_FILE_ADDED` → `conn#2` `DIR_LIST` (auto cache refresh)
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,FILE_UPLOAD_INIT,/big.bin,1,OK,,
     <ts>,1,alice,FILE_UPLOAD_FINISH,<TRANSFER_ID>,0,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

2. **`S: transfers` (while step 1 runs)**
   - **Server (`A0`):** *(captured during the `--overwrite` re-run ~10 ms after upload start; note concurrent `0x01` frames continue printing on `A0`)*
     ```text
     ----------------------------------------------------------------------------
      Active Staged Uploads (1)
     ----------------------------------------------------------------------------
      conn=conn#1  user=alice        group=#1   /big.bin (6324224/67108864 bytes, idle=0 ms)
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator local view; if step 1 was re-run with `--overwrite`, `B` prints `overwrote by alice.` and `db/audit.csv` records the second `FILE_UPLOAD_INIT`, `FILE_UPLOAD_FINISH`, and `B` `DIR_LIST` refresh)

3. **`S: status` (while step 1 runs)**
   - **Server (`A0`):** *(`uploads=1` while in flight; `uploads=0` after finish)*
     ```text
     ----------------------------------------------------------------------------
      Server Status
     ----------------------------------------------------------------------------
        Port       : 0.0.0.0:9090
        Storage    : <DEMO_TMP_A>/server-storage
        Counts     : sessions=2, locks=0, uploads=1
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator local view)

### D6.2 Concurrent downloads with byte/SHA-256 verification

**Requirement(s):** *Handle large file sizes* (2 pts; also supports *Handle data streaming processing*)

**Assumes:** `/big.bin` exists in group #1 (D6.1); both A and B have `use 1` active; destinations do not exist.

#### 1. Testing Steps
1. `A: download big.bin <DEMO_TMP_B>/downloads/big_down_alice.bin`
2. `B: download big.bin <DEMO_TMP_B>/downloads/big_down_bob.bin` (at roughly the same time; optionally run `S: locks` while both stream)
3. Machine B shell: `sha256sum "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_alice.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin"` then `cmp "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin" && echo IDENTICAL`

#### 2. Expected Results

1. **`A: download big.bin <DEMO_TMP_B>/downloads/big_down_alice.bin`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r49","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=205 type=0x00 json={"kind":"RESPONSE","reqId":"r49","payload":{"transferId":"<TRANSFER_ID>","fileSize":67108864,"sha256":"<SHA256_BIG>","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [----------] 0% (32768/67108864 bytes)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
     ... (510 total 0x01 chunks omitted)
     [DOWNLOAD] [##--------] 25% (16777216/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [DOWNLOAD] [#####-----] 50% (33554432/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [DOWNLOAD] [#######---] 75% (50331648/67108864 bytes)
     ... (510 total 0x01 chunks omitted)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67043328 chunkLen=32768 headHex=<32 hex chars>
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67076096 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [##########] 100% (67108864/67108864 bytes)
     [CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/big_down_alice.bin size=67108864 resumedFrom=0 chunks=2048 sha256=<SHA256_BIG>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-]`/`[TX ->] [conn#1 ... user=alice]` `FILE_DOWNLOAD_INIT` + `0x01 ×2048` (`[TX ->]`)
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_DOWNLOAD_INIT,/big.bin,1,OK,,`

2. **`B: download big.bin <DEMO_TMP_B>/downloads/big_down_bob.bin`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r33","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=205 type=0x00 json={"kind":"RESPONSE","reqId":"r33","payload":{"transferId":"<TRANSFER_ID>","fileSize":67108864,"sha256":"<SHA256_BIG>","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [----------] 0% (32768/67108864 bytes)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
     ... (510 total 0x01 chunks omitted)
     [DOWNLOAD] [##--------] 25% (16777216/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [DOWNLOAD] [#####-----] 50% (33554432/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [DOWNLOAD] [#######---] 75% (50331648/67108864 bytes)
     ... (510 total 0x01 chunks omitted)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67043328 chunkLen=32768 headHex=<32 hex chars>
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67076096 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [##########] 100% (67108864/67108864 bytes)
     [CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/big_down_bob.bin size=67108864 resumedFrom=0 chunks=2048 sha256=<SHA256_BIG>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-]`/`[TX ->] [conn#2 ... user=bob]` `FILE_DOWNLOAD_INIT` + `0x01 ×2048` (`[TX ->]`); running `S: locks` while both stream shows:
     ```text
     ----------------------------------------------------------------------------
      Active Path Locks (1)
     ----------------------------------------------------------------------------
      groupId=1      path=/big.bin                     readers=2    writeLocked=false
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,FILE_DOWNLOAD_INIT,/big.bin,1,OK,,`

3. **`Machine B shell: sha256sum "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_alice.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin"` then `cmp "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin" && echo IDENTICAL`**
   - **Machine B shell:**
     ```text
     <SHA256_BIG>  <DEMO_TMP_B>/demo-files/big.bin
     <SHA256_BIG>  <DEMO_TMP_B>/downloads/big_down_alice.bin
     <SHA256_BIG>  <DEMO_TMP_B>/downloads/big_down_bob.bin
     IDENTICAL
     ```
   - **`db/audit.csv`:** none

### D6.3 Async download abort & `.part` resume

**Requirement(s):** *Handle large file sizes* (2 pts — partial-transfer resume); `[0 pts — bonus / supports Handle data streaming processing]`

**Assumes:** `/big.bin` exists in group #1; A has `use 1` active; `<DEMO_TMP_B>/downloads/big_abort.bin` does not exist.

#### 1. Testing Steps
1. `A: download big.bin <DEMO_TMP_B>/downloads/big_abort.bin --async`
2. `A: dabort <TRANSFER_ID>`
3. `A: download big.bin <DEMO_TMP_B>/downloads/big_abort.bin`
4. Machine B shell: `sha256sum "$DEMO_TMP_B/downloads/big_abort.bin" "$DEMO_TMP_B/demo-files/big.bin"`

> Note: `resumedFrom` and remaining chunk count depend on abort timing relative to the next 32 KiB chunk — in the sample capture below, the abort landed at `16908288` bytes (516 chunks, 4 chunks past the 25% milestone), leaving `chunks=1532`; any offset is valid as long as step 4's digests match.

#### 2. Expected Results

1. **`A: download big.bin <DEMO_TMP_B>/downloads/big_abort.bin --async`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r50","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","offset":0}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=205 type=0x00 json={"kind":"RESPONSE","reqId":"r50","payload":{"transferId":"<TRANSFER_ID>","fileSize":67108864,"sha256":"<SHA256_BIG>","offset":0}}
     [CLIENT] Async download started transferId=<TRANSFER_ID> path=/big.bin dest=<DEMO_TMP_B>/downloads/big_abort.bin
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=0 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [----------] 0% (32768/67108864 bytes)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=32768 chunkLen=32768 headHex=<32 hex chars>
     ... (510 total 0x01 chunks omitted)
     [DOWNLOAD] [##--------] 25% (16777216/67108864 bytes)
     ... (2 total 0x01 chunks omitted)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=16842752 chunkLen=32768 headHex=<32 hex chars>
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=16875520 chunkLen=32768 headHex=<32 hex chars>
     ```
   - **Server (`A0`):** `[RX <-]`/`[TX ->] [conn#1 ... user=alice]` `FILE_DOWNLOAD_INIT` + `0x01` stream (`[TX ->]`)
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_DOWNLOAD_INIT,/big.bin,1,OK,,`

2. **`A: dabort <TRANSFER_ID>`**
   - **A (`T1`):** *(partial file stays at `<DEMO_TMP_B>/downloads/big_abort.bin.part`, 16908288 bytes)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=125 type=0x00 json={"kind":"REQUEST","reqId":"r51","cmd":"FILE_DOWNLOAD_ABORT","payload":{"transferId":"<TRANSFER_ID>"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"RESPONSE","reqId":"r51","payload":{"transferId":"<TRANSFER_ID>","aborted":true}}
     [CLIENT] FILE_DOWNLOAD_ABORT OK (<t> ms) payload={"transferId":"<TRANSFER_ID>","aborted":true}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     [CLIENT] DOWNLOAD ERROR (<t> ms) code=TRANSFER_ABORTED message=Download aborted by client.
     ```
   - **Server (`A0`):** `[RX <-]`/`[TX ->] [conn#1 ... user=alice]` `FILE_DOWNLOAD_ABORT`
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_DOWNLOAD_ABORT,<TRANSFER_ID>,0,OK,,`

3. **`A: download big.bin <DEMO_TMP_B>/downloads/big_abort.bin`**
   - **A (`T1`):**
     ```text
     [RESUME] Found partial file (16908288 bytes), resuming download...
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=120 type=0x00 json={"kind":"REQUEST","reqId":"r52","cmd":"FILE_DOWNLOAD_INIT","payload":{"groupId":1,"path":"/big.bin","offset":16908288}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=212 type=0x00 json={"kind":"RESPONSE","reqId":"r52","payload":{"transferId":"<TRANSFER_ID>","fileSize":67108864,"sha256":"<SHA256_BIG>","offset":16908288}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=16908288 chunkLen=32768 headHex=<32 hex chars>
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=16941056 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [##--------] 25% (16908288/67108864 bytes)
     ... (506 total 0x01 chunks omitted)
     [DOWNLOAD] [#####-----] 50% (33554432/67108864 bytes)
     ... (512 total 0x01 chunks omitted)
     [DOWNLOAD] [#######---] 75% (50331648/67108864 bytes)
     ... (510 total 0x01 chunks omitted)
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67043328 chunkLen=32768 headHex=<32 hex chars>
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=32793 type=0x01 transferId=<TRANSFER_ID> offset=67076096 chunkLen=32768 headHex=<32 hex chars>
     [DOWNLOAD] [##########] 100% (67108864/67108864 bytes)
     [CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/big_abort.bin size=67108864 resumedFrom=16908288 chunks=1532 sha256=<SHA256_BIG>
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-]`/`[TX ->] [conn#1 ... user=alice]` `FILE_DOWNLOAD_INIT` (`offset=16908288`) + `0x01 ×1532` (`[TX ->]`)
   - **`db/audit.csv`:** `<ts>,1,alice,FILE_DOWNLOAD_INIT,/big.bin,1,OK,,`

4. **`Machine B shell: sha256sum "$DEMO_TMP_B/downloads/big_abort.bin" "$DEMO_TMP_B/demo-files/big.bin"`**
   - **Machine B shell:**
     ```text
     <SHA256_BIG>  <DEMO_TMP_B>/downloads/big_abort.bin
     <SHA256_BIG>  <DEMO_TMP_B>/demo-files/big.bin
     ```
   - **`db/audit.csv`:** none

---

## D7. File & Folder Operations (5 pts)

> README requirements: *File operations (rename, delete, copy, move)* (2 pts) + *Folder operations (create, rename, delete, copy, move)* (3 pts — create was exercised in D3.1)

### D7.1 File operations: rename, move, copy, delete

**Requirement(s):** *File operations (rename, delete, copy, move)* (2 pts)

**Assumes:** A is admin of group #1 with `use 1` active; `/notes/hello.txt` exists (D3.2); B is a member online to observe pushes.

#### 1. Testing Steps
1. `A: rename notes/hello.txt hello-v1.txt`
2. `A: mv notes/hello-v1.txt reports/hello-v1.txt`
3. `A: cp reports/hello-v1.txt notes/hello-copy.txt`
4. `A: del notes/hello-copy.txt false`

#### 2. Expected Results

1. **`A: rename notes/hello.txt hello-v1.txt`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=129 type=0x00 json={"kind":"REQUEST","reqId":"r53","cmd":"ENTRY_RENAME","payload":{"groupId":1,"path":"/notes/hello.txt","newName":"hello-v1.txt"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=160 type=0x00 json={"kind":"RESPONSE","reqId":"r53","payload":{"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,"modifiedAt":<ts>}}
     [CLIENT] ENTRY_RENAME OK (<t> ms) payload={"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,"modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=176 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_RENAMED","eventId":16,"payload":{"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,"byUser":"alice"}}

     [NOTIFICATION] Group #1 file renamed '/notes/hello.txt' -> '/notes/hello-v1.txt' by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r34","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=539 type=0x00 json={"kind":"RESPONSE","reqId":"r34","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=129 ENTRY_RENAME` → `[TX ->] len=160 ENTRY_RENAME` → `[TX ->] [conn#2 ... user=bob] len=176 EVENT GROUP_ENTRY_RENAMED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=539 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_RENAME,/notes/hello.txt,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

2. **`A: mv notes/hello-v1.txt reports/hello-v1.txt`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=140 type=0x00 json={"kind":"REQUEST","reqId":"r54","cmd":"ENTRY_MOVE","payload":{"groupId":1,"path":"/notes/hello-v1.txt","destPath":"/reports/hello-v1.txt"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=165 type=0x00 json={"kind":"RESPONSE","reqId":"r54","payload":{"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,"modifiedAt":<ts>}}
     [CLIENT] ENTRY_MOVE OK (<t> ms) payload={"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,"modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=179 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_MOVED","eventId":17,"payload":{"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,"byUser":"alice"}}

     [NOTIFICATION] Group #1 file moved '/notes/hello-v1.txt' -> '/reports/hello-v1.txt' by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r35","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=539 type=0x00 json={"kind":"RESPONSE","reqId":"r35","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=140 ENTRY_MOVE` → `[TX ->] len=165 ENTRY_MOVE` → `[TX ->] [conn#2 ... user=bob] len=179 EVENT GROUP_ENTRY_MOVED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=539 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_MOVE,/notes/hello-v1.txt,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

3. **`A: cp reports/hello-v1.txt notes/hello-copy.txt`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=142 type=0x00 json={"kind":"REQUEST","reqId":"r55","cmd":"ENTRY_COPY","payload":{"groupId":1,"path":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=254 type=0x00 json={"kind":"RESPONSE","reqId":"r55","payload":{"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","modifiedAt":<ts>}}
     [CLIENT] ENTRY_COPY OK (<t> ms) payload={"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=269 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_COPIED","eventId":18,"payload":{"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>","byUser":"alice"}}

     [NOTIFICATION] Group #1 file copied '/reports/hello-v1.txt' -> '/notes/hello-copy.txt' by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r36","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=539 type=0x00 json={"kind":"RESPONSE","reqId":"r36","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=142 ENTRY_COPY` → `[TX ->] len=254 ENTRY_COPY` → `[TX ->] [conn#2 ... user=bob] len=269 EVENT GROUP_ENTRY_COPIED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=539 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_COPY,/reports/hello-v1.txt,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

4. **`A: del notes/hello-copy.txt false`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=127 type=0x00 json={"kind":"REQUEST","reqId":"r56","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/notes/hello-copy.txt","recursive":false}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=137 type=0x00 json={"kind":"RESPONSE","reqId":"r56","payload":{"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"deleted":true,"removedEntries":1}}
     [CLIENT] ENTRY_DELETE OK (<t> ms) payload={"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"deleted":true,"removedEntries":1}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=183 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_DELETED","eventId":19,"payload":{"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"recursive":false,"removedEntries":1,"byUser":"alice"}}

     [NOTIFICATION] Group #1 file '/notes/hello-copy.txt' deleted by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r37","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=539 type=0x00 json={"kind":"RESPONSE","reqId":"r37","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=127 ENTRY_DELETE` → `[TX ->] len=137 ENTRY_DELETE` → `[TX ->] [conn#2 ... user=bob] len=183 EVENT GROUP_ENTRY_DELETED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=539 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_DELETE,/notes/hello-copy.txt,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

### D7.2 Folder operations: rename, move, copy, guarded recursive delete

**Requirement(s):** *Folder operations (create, rename, delete, copy, move)* (3 pts; **create** was demonstrated in D3.1 via `mkdir`)

**Assumes:** A is admin; `/reports/hello-v1.txt` exists (D7.1); `/archive/snapshots` exists (D3.1); B is online as observer.

#### 1. Testing Steps
1. `A: rename reports reports-2026`
2. `A: mv reports-2026 archive/reports-2026`
3. `A: ls archive/reports-2026`
4. `A: cp archive/reports-2026 reports-restore`
5. `A: ls reports-restore`
6. `A: del reports-restore true`
7. `A: del archive false`
8. `A: del archive true`

#### 2. Expected Results

1. **`A: rename reports reports-2026`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r57","cmd":"ENTRY_RENAME","payload":{"groupId":1,"path":"/reports","newName":"reports-2026"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=145 type=0x00 json={"kind":"RESPONSE","reqId":"r57","payload":{"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,"modifiedAt":<ts>}}
     [CLIENT] ENTRY_RENAME OK (<t> ms) payload={"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,"modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=161 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_RENAMED","eventId":20,"payload":{"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,"byUser":"alice"}}

     [NOTIFICATION] Group #1 folder renamed '/reports' -> '/reports-2026' by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r38","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=544 type=0x00 json={"kind":"RESPONSE","reqId":"r38","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports-2026","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=121 ENTRY_RENAME` → `[TX ->] len=145 ENTRY_RENAME` → `[TX ->] [conn#2 ... user=bob] len=161 EVENT GROUP_ENTRY_RENAMED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=544 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_RENAME,/reports,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

2. **`A: mv reports-2026 archive/reports-2026`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=134 type=0x00 json={"kind":"REQUEST","reqId":"r58","cmd":"ENTRY_MOVE","payload":{"groupId":1,"path":"/reports-2026","destPath":"/archive/reports-2026"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=158 type=0x00 json={"kind":"RESPONSE","reqId":"r58","payload":{"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,"modifiedAt":<ts>}}
     [CLIENT] ENTRY_MOVE OK (<t> ms) payload={"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,"modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=172 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_MOVED","eventId":21,"payload":{"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,"byUser":"alice"}}

     [NOTIFICATION] Group #1 folder moved '/reports-2026' -> '/archive/reports-2026' by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r39","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=442 type=0x00 json={"kind":"RESPONSE","reqId":"r39","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=134 ENTRY_MOVE` → `[TX ->] len=158 ENTRY_MOVE` → `[TX ->] [conn#2 ... user=bob] len=172 EVENT GROUP_ENTRY_MOVED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=442 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_MOVE,/reports-2026,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

3. **`A: ls archive/reports-2026`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=105 DIR_LIST` → `[TX ->] len=269 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/archive/reports-2026,1,OK,,`

4. **`A: cp archive/reports-2026 reports-restore`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=137 type=0x00 json={"kind":"REQUEST","reqId":"r60","cmd":"ENTRY_COPY","payload":{"groupId":1,"path":"/archive/reports-2026","destPath":"/reports-restore"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=183 type=0x00 json={"kind":"RESPONSE","reqId":"r60","payload":{"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,"size":0,"sha256":"","modifiedAt":<ts>}}
     [CLIENT] ENTRY_COPY OK (<t> ms) payload={"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,"size":0,"sha256":"","modifiedAt":<ts>}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=198 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_COPIED","eventId":22,"payload":{"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,"size":0,"sha256":"","byUser":"alice"}}

     [NOTIFICATION] Group #1 folder copied '/archive/reports-2026' -> '/reports-restore' by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r40","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=547 type=0x00 json={"kind":"RESPONSE","reqId":"r40","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"reports-restore","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=137 ENTRY_COPY` → `[TX ->] len=183 ENTRY_COPY` → `[TX ->] [conn#2 ... user=bob] len=198 EVENT GROUP_ENTRY_COPIED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=547 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_COPY,/archive/reports-2026,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

5. **`A: ls reports-restore`**
   - **A (`T1`):**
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
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=100 DIR_LIST` → `[TX ->] len=264 DIR_LIST`
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/reports-restore,1,OK,,`

6. **`A: del reports-restore true`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=121 type=0x00 json={"kind":"REQUEST","reqId":"r62","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/reports-restore","recursive":true}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=131 type=0x00 json={"kind":"RESPONSE","reqId":"r62","payload":{"groupId":1,"path":"/reports-restore","isDir":true,"deleted":true,"removedEntries":2}}
     [CLIENT] ENTRY_DELETE OK (<t> ms) payload={"groupId":1,"path":"/reports-restore","isDir":true,"deleted":true,"removedEntries":2}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=176 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_DELETED","eventId":23,"payload":{"groupId":1,"path":"/reports-restore","isDir":true,"recursive":true,"removedEntries":2,"byUser":"alice"}}

     [NOTIFICATION] Group #1 folder '/reports-restore' deleted by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r41","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=442 type=0x00 json={"kind":"RESPONSE","reqId":"r41","payload":{"groupId":1,"path":"/","entries":[{"name":"archive","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=121 ENTRY_DELETE` → `[TX ->] len=131 ENTRY_DELETE` → `[TX ->] [conn#2 ... user=bob] len=176 EVENT GROUP_ENTRY_DELETED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=442 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_DELETE,/reports-restore,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

7. **`A: del archive false`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=114 type=0x00 json={"kind":"REQUEST","reqId":"r63","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/archive","recursive":false}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=133 type=0x00 json={"kind":"RESPONSE","reqId":"r63","error":{"code":"DIR_NOT_EMPTY","message":"Directory is not empty; set recursive=true to delete."}}
     [CLIENT] ENTRY_DELETE ERROR (<t> ms) code=DIR_NOT_EMPTY message=Directory is not empty; set recursive=true to delete.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=114 ENTRY_DELETE` → `[TX ->] len=133 ENTRY_DELETE` (error `DIR_NOT_EMPTY`)
   - **`db/audit.csv`:** `<ts>,1,alice,ENTRY_DELETE,/archive,1,ERROR,DIR_NOT_EMPTY,Directory is not empty; set recursive=true to delete.`

8. **`A: del archive true`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=113 type=0x00 json={"kind":"REQUEST","reqId":"r64","cmd":"ENTRY_DELETE","payload":{"groupId":1,"path":"/archive","recursive":true}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=123 type=0x00 json={"kind":"RESPONSE","reqId":"r64","payload":{"groupId":1,"path":"/archive","isDir":true,"deleted":true,"removedEntries":4}}
     [CLIENT] ENTRY_DELETE OK (<t> ms) payload={"groupId":1,"path":"/archive","isDir":true,"deleted":true,"removedEntries":4}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`):** *(push + auto cache refresh)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=168 type=0x00 json={"kind":"EVENT","event":"GROUP_ENTRY_DELETED","eventId":24,"payload":{"groupId":1,"path":"/archive","isDir":true,"recursive":true,"removedEntries":4,"byUser":"alice"}}

     [NOTIFICATION] Group #1 folder '/archive' deleted by alice.
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r42","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r42","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **Server (`A0`):** `[RX <-] [conn#1 ... user=alice] len=113 ENTRY_DELETE` → `[TX ->] len=123 ENTRY_DELETE` → `[TX ->] [conn#2 ... user=bob] len=168 EVENT GROUP_ENTRY_DELETED` → `[RX <-] [conn#2 ... user=bob] len=85 DIR_LIST (auto cache refresh)` → `[TX ->] len=345 DIR_LIST`
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,ENTRY_DELETE,/archive,1,OK,,
     <ts>,2,bob,DIR_LIST,/,1,OK,,
     ```

---

## D8. Remove & Leave Group (2 pts)

> README requirements: *Remove members from a group* (1 pt) + *Leave a group* (1 pt)

### D8.1 Kick member (bob from group #2)

**Requirement(s):** *Remove members from a group* (1 pt)

**Assumes:** B (id=2) is a member of group #2 (`cs310-lab`, joined via invite in D4.2); A is admin.

#### 1. Testing Steps
1. `B: use 2`
2. `A: kick 2 2`
3. `B: ls`
4. `B: use 2`

#### 2. Expected Results

1. **`B: use 2`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r43","cmd":"DIR_LIST","payload":{"groupId":2,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=82 type=0x00 json={"kind":"RESPONSE","reqId":"r43","payload":{"groupId":2,"path":"/","entries":[]}}
     [CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":2,"path":"/","entries":[]}
     ----------------------------------------------------------------------------
      Group #2:/ (0 items)
     ----------------------------------------------------------------------------
      (empty directory)
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#2 dir=/]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r43","cmd":"DIR_LIST","payload":{"groupId":2,"path":"/"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=82 type=0x00 json={"kind":"RESPONSE","reqId":"r43","payload":{"groupId":2,"path":"/","entries":[]}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,DIR_LIST,/,2,OK,,`

2. **`A: kick 2 2`**
   - **A (`T1`):** *(kick response + A's own copy of the removal event)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r65","cmd":"GROUP_KICK","payload":{"groupId":2,"targetUserId":2}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=84 type=0x00 json={"kind":"RESPONSE","reqId":"r65","payload":{"groupId":2,"userId":2,"removed":true}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":26,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
     [NOTIFICATION] User bob was removed from group #2 (cs310-lab) by alice.
     [CLIENT] GROUP_KICK OK (<t> ms) payload={"groupId":2,"userId":2,"removed":true}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **B (`T2`)** *(async during A's kick; active workspace cleared immediately — `group=#2` drops from B's state/prompt)*:
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":25,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
     [NOTIFICATION] User bob was removed from group #2 (cs310-lab) by alice.
     ```
   - **Server (`A0`):** *(one stored event copy per recipient — each gets its own `eventId`)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r65","cmd":"GROUP_KICK","payload":{"groupId":2,"targetUserId":2}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=84 type=0x00 json={"kind":"RESPONSE","reqId":"r65","payload":{"groupId":2,"userId":2,"removed":true}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":26,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=154 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_REMOVED","eventId":25,"payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_KICK,user:2,2,OK,,`

3. **`B: ls`**
   - **B (`T2`):** *(local check only — no wire traffic and no `db/audit.csv` row; state confirms `group=#2` is gone)*
     ```text
     [CLIENT] No active group selected. Run '21' or 'use <groupId>' first.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):** none (no frames received)
   - **`db/audit.csv`:** none

4. **`B: use 2`** *(re-selection attempt after the kick)*
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r44","cmd":"DIR_LIST","payload":{"groupId":2,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=141 type=0x00 json={"kind":"RESPONSE","reqId":"r44","error":{"code":"FORBIDDEN_NOT_MEMBER","message":"Only approved members of group 2 can perform DIR_LIST."}}
     [CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 2 can perform DIR_LIST.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r44","cmd":"DIR_LIST","payload":{"groupId":2,"path":"/"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=141 type=0x00 json={"kind":"RESPONSE","reqId":"r44","error":{"code":"FORBIDDEN_NOT_MEMBER","message":"Only approved members of group 2 can perform DIR_LIST."}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,DIR_LIST,/,2,DENIED,FORBIDDEN_NOT_MEMBER,Only approved members of group 2 can perform DIR_LIST.` (actor `bob (#2)`)

### D8.2 Leave group (bob leaves group #1) + admin-cannot-leave check

**Requirement(s):** *Leave a group* (1 pt)

**Assumes:** B is a member of group #1 (D4.1); A is the group admin.

#### 1. Testing Steps
1. `B: use 1`
2. `B: gleave 1`
3. `B: use 1`
4. `A: gleave 1`

#### 2. Expected Results

1. **`B: use 1`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r45","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r45","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     [CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}
     ----------------------------------------------------------------------------
      Group #1:/ (2 items)
     ----------------------------------------------------------------------------
      TYPE   SIZE         AUTHOR         MODIFIED          NAME
      [DIR]  -            alice          <YYYY-MM-DD HH:mm>  notes
      [FILE] 67108864     alice          <YYYY-MM-DD HH:mm>  big.bin
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2) | group=#1 dir=/]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r45","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r45","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,DIR_LIST,/,1,OK,,`

2. **`B: gleave 1`**
   - **B (`T2`):** *(state drops `group=#1`)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=77 type=0x00 json={"kind":"REQUEST","reqId":"r46","cmd":"GROUP_LEAVE","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=70 type=0x00 json={"kind":"RESPONSE","reqId":"r46","payload":{"groupId":1,"left":true}}
     [CLIENT] GROUP_LEAVE OK (<t> ms) payload={"groupId":1,"left":true}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **A (`T1`)** *(async during B's leave)*:
     ```text
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=138 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_LEFT","eventId":27,"payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob"}}
     [NOTIFICATION] User bob left group #1 (cs310-project).
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=77 type=0x00 json={"kind":"REQUEST","reqId":"r46","cmd":"GROUP_LEAVE","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=70 type=0x00 json={"kind":"RESPONSE","reqId":"r46","payload":{"groupId":1,"left":true}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=138 type=0x00 json={"kind":"EVENT","event":"GROUP_MEMBER_LEFT","eventId":27,"payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob"}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,GROUP_LEAVE,group:1,1,OK,,`

3. **`B: use 1`**
   - **B (`T2`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r47","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=141 type=0x00 json={"kind":"RESPONSE","reqId":"r47","error":{"code":"FORBIDDEN_NOT_MEMBER","message":"Only approved members of group 1 can perform DIR_LIST."}}
     [CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=bob (id=2)]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r47","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [TX ->] [conn#2 /<MACHINE_B_IP>:<port> user=bob] len=141 type=0x00 json={"kind":"RESPONSE","reqId":"r47","error":{"code":"FORBIDDEN_NOT_MEMBER","message":"Only approved members of group 1 can perform DIR_LIST."}}
     ```
   - **`db/audit.csv`:** `<ts>,2,bob,DIR_LIST,/,1,DENIED,FORBIDDEN_NOT_MEMBER,Only approved members of group 1 can perform DIR_LIST.` (actor `bob (#2)`)

4. **`A: gleave 1`**
   - **A (`T1`):** *(A stays in group #1 — admin cannot leave own group)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=77 type=0x00 json={"kind":"REQUEST","reqId":"r66","cmd":"GROUP_LEAVE","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=126 type=0x00 json={"kind":"RESPONSE","reqId":"r66","error":{"code":"ADMIN_CANNOT_LEAVE","message":"Group Admin cannot leave their own group."}}
     [CLIENT] GROUP_LEAVE ERROR (<t> ms) code=ADMIN_CANNOT_LEAVE message=Group Admin cannot leave their own group.
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=77 type=0x00 json={"kind":"REQUEST","reqId":"r66","cmd":"GROUP_LEAVE","payload":{"groupId":1}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=126 type=0x00 json={"kind":"RESPONSE","reqId":"r66","error":{"code":"ADMIN_CANNOT_LEAVE","message":"Group Admin cannot leave their own group."}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,GROUP_LEAVE,group:1,1,ERROR,ADMIN_CANNOT_LEAVE,Group Admin cannot leave their own group.`

---

## D9. Activity Logging & Ops Persistence (1 pt)

> README requirement: *Log activity* (1 pt) (+ operator diagnostics and restart replay as 0-pt supports)

### D9.1 Activity audit log (`logs [n]` + `db/audit.csv`)

**Requirement(s):** *Log activity* (1 pt)

**Assumes:** prior stages produced `OK`/`DENIED`/`ERROR` rows; S on Machine A with access to `<DEMO_TMP_A>/server-storage/db/audit.csv`.

#### 1. Testing Steps
1. `S: logs 200`
2. `S: head -3 "$DEMO_TMP_A/server-storage/db/audit.csv"`

(Requesting 200 covers the full session history — in the baseline 2-client run the table renders `last 111 of 200`, i.e. all scripted command rows plus 14 legitimate implicit `GROUP_LIST`/`DIR_LIST` cache refreshes triggered on push events.)

#### 2. Expected Results

1. **`S: logs 200`**
   - **Server (`A0`):** *(`...` elides rows omitted here; the baseline 2-client run rendered ` Audit Log (last 111 of 200)`)*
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
   - *(the five rows between the elisions are the key evidence — `GROUP_KICK` DENIED `FORBIDDEN_NOT_ADMIN` (D5.2), `DIR_LIST /` on group 3 DENIED `FORBIDDEN_NOT_MEMBER` (D5.1), `ENTRY_COPY /reports/hello-v1.txt` OK (D7.1), `ENTRY_DELETE /archive` ERROR `DIR_NOT_EMPTY` (D7.2), `GROUP_LEAVE` ERROR `ADMIN_CANNOT_LEAVE` (D8.2, also the final row) — proving `OK`/`DENIED`/`ERROR` rows; no `HELLO`/`HEARTBEAT_PING` rows)*
   - **`db/audit.csv`:** none (operator local view — `logs` writes no audit rows)

2. **`S: head -3 "$DEMO_TMP_A/server-storage/db/audit.csv"`**
   - **Machine A shell:**
     ```text
     $ head -3 "$DEMO_TMP_A/server-storage/db/audit.csv"
     timestamp,actorUserId,actorUsername,action,target,groupId,outcome,errorCode,detail
     <ts>,0,alice,AUTH_REGISTER,alice,0,OK,,
     <ts>,0,bob,AUTH_REGISTER,bob,0,OK,,
     ```
   - **`db/audit.csv`:** header line + the two earliest records (`D1.1 AUTH_REGISTER alice … OK`, `AUTH_REGISTER bob … OK`)

### D9.2 Operator views (sessions, status, locks, transfers)

**Requirement(s):** `[0 pts — operator diagnostics]`

**Assumes:** both clients connected and authenticated; no transfer in flight.

#### 1. Testing Steps
1. `S: sessions`
2. `S: status`
3. `S: locks`
4. `S: transfers`

#### 2. Expected Results

1. **`S: sessions`**
   - **Server (`A0`):**
     ```text
     server> sessions
     ----------------------------------------------------------------------------
      Active Sessions (2)
     ----------------------------------------------------------------------------
      CONN_ID  REMOTE_ADDR            STATE          USER                 CONNECTED
      conn#1   /<MACHINE_B_IP>:<port> AUTHENTICATED  alice (id=1)         <HH:mm:ss>
      conn#2   /<MACHINE_B_IP>:<port> AUTHENTICATED  bob (id=2)           <HH:mm:ss>
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator local view — no wire traffic)

2. **`S: status`**
   - **Server (`A0`):**
     ```text
     server> status
     ----------------------------------------------------------------------------
      Server Status
     ----------------------------------------------------------------------------
        Port       : 0.0.0.0:9090
        Storage    : <DEMO_TMP_A>/server-storage
        Counts     : sessions=2, locks=0, uploads=0
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator local view — no wire traffic)

3. **`S: locks`**
   - **Server (`A0`):**
     ```text
     server> locks
     ----------------------------------------------------------------------------
      Active Path Locks (0)
     ----------------------------------------------------------------------------
      (no locks held)
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator local view — no wire traffic)

4. **`S: transfers`**
   - **Server (`A0`):**
     ```text
     server> transfers
     ----------------------------------------------------------------------------
      Active Staged Uploads (0)
     ----------------------------------------------------------------------------
      (no active uploads)
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator local view — no wire traffic)

### D9.3 Restart persistence & `EVENT_SYNC` replay

**Requirement(s):** `[0 pts — supports Login and session management]` (persistence of accounts, groups, metadata, events, audit CSV across restart)

**Assumes:** server running with `<DEMO_TMP_A>/server-storage`; group #1 holds `/notes` (`README.txt`, `bob-note.txt`) and `/big.bin`; S on Machine A.

#### 1. Testing Steps
1. `S: quit` (both client TUIs observe EOF)
2. `S` restarts the server with the identical `--storage` root ([docs/test-setup.md](test-setup.md) §5)
3. `A: connect <SERVER_IP> 9090`
4. `A: login alice alicepass`
5. `A: use 1`
6. `A: ls`
7. `A: sync 0`
8. `A: events`
9. `S: logs 12`

#### 2. Expected Results

1. **`S: quit` (both client TUIs observe EOF)**
   - **Server (`A0`):**
     ```text
     server> quit
     [SERVER TUI] Shutting down server...
     [HH:mm:ss.SSS] [WIRE CLOSE] [conn#1 /<MACHINE_B_IP>:<port> user=alice] reason=server shutdown
     [HH:mm:ss.SSS] [WIRE CLOSE] [conn#2 /<MACHINE_B_IP>:<port> user=bob] reason=server shutdown
     ```
   - **A (`T1`) & B (`T2`)** (identical output on each):
     ```text
     [HH:mm:ss.SSS] [WIRE CLOSE] [server <SERVER_IP>:9090] reason=server EOF
     [CLIENT] Disconnected from server (server EOF)
     ```
   - **`db/audit.csv`:** none (shutdown writes no audit rows; the 111 rows so far stay on disk)

2. **`S` restarts the server with the identical `--storage` root ([docs/test-setup.md](test-setup.md) §5)**
   - **Server (`A0`):** *(same startup banner as the original run; `Storage:` line unchanged)*
     ```text
     [SERVER] Listening on 0.0.0.0:9090
     [SERVER] Connect from another machine using one of: <INTERFACE_IP_LIST>
     ============================================================================
      File Sharing Server (TUI) | Listening on 0.0.0.0:9090
      Storage: <DEMO_TMP_A>/server-storage | Protocol: v2 LTV Framing over TCP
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
     ```
   - **`db/audit.csv`:** unchanged — all pre-restart rows intact on disk

3. **`A: connect <SERVER_IP> 9090`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r67","cmd":"HELLO","payload":{"protocolVersion":2}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=139 type=0x00 json={"kind":"RESPONSE","reqId":"r67","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
     [CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)
     [State: NEGOTIATED <SERVER_IP>:9090 | guest]
     ```
   - **Server (`A0`):** *(connection ids renumber from `conn#1` after the restart; `len=79` is +1 vs D1's `78` because reqId `r67` is one char longer than `r1`)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=79 type=0x00 json={"kind":"REQUEST","reqId":"r67","cmd":"HELLO","payload":{"protocolVersion":2}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port>] len=139 type=0x00 json={"kind":"RESPONSE","reqId":"r67","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}
     ```
   - **`db/audit.csv`:** none (`HELLO` skipped)

4. **`A: login alice alicepass`**
   - **A (`T1`):** *(silent `EVENT_SYNC` resumes from the persisted `afterEventId=27` — empty replay, no `[NOTIFICATION]` reprints)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=106 type=0x00 json={"kind":"REQUEST","reqId":"r68","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=102 type=0x00 json={"kind":"RESPONSE","reqId":"r68","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=94 type=0x00 json={"kind":"REQUEST","reqId":"r69","cmd":"EVENT_SYNC","payload":{"afterEventId":27,"limit":100}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=93 type=0x00 json={"kind":"RESPONSE","reqId":"r69","payload":{"events":[],"latestEventId":27,"hasMore":false}}
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1)]
     ```
   - **Server (`A0`):** *(tag gains `user=alice` starting on the `AUTH_LOGIN` response)*
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port>] len=106 type=0x00 json={"kind":"REQUEST","reqId":"r68","cmd":"AUTH_LOGIN","payload":{"username":"alice","password":"[REDACTED]"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=102 type=0x00 json={"kind":"RESPONSE","reqId":"r68","payload":{"userId":1,"username":"alice","fullName":"Alice Nguyen"}}
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=94 type=0x00 json={"kind":"REQUEST","reqId":"r69","cmd":"EVENT_SYNC","payload":{"afterEventId":27,"limit":100}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=93 type=0x00 json={"kind":"RESPONSE","reqId":"r69","payload":{"events":[],"latestEventId":27,"hasMore":false}}
     ```
   - **`db/audit.csv`:**
     ```csv
     <ts>,1,alice,AUTH_LOGIN,alice,0,OK,,
     <ts>,1,alice,EVENT_SYNC,,0,OK,,
     ```

5. **`A: use 1`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r70","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r70","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     [CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}
     ----------------------------------------------------------------------------
      Group #1:/ (2 items)
     ----------------------------------------------------------------------------
      TYPE   SIZE         AUTHOR         MODIFIED          NAME
      [DIR]  -            alice          <YYYY-MM-DD HH:mm>  notes
      [FILE] 67108864     alice          <YYYY-MM-DD HH:mm>  big.bin
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r70","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r70","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/,1,OK,,` (group metadata persisted across the restart)

6. **`A: ls`**
   - **A (`T1`):**
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r71","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r71","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     [CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}
     ----------------------------------------------------------------------------
      Group #1:/ (2 items)
     ----------------------------------------------------------------------------
      TYPE   SIZE         AUTHOR         MODIFIED          NAME
      [DIR]  -            alice          <YYYY-MM-DD HH:mm>  notes
      [FILE] 67108864     alice          <YYYY-MM-DD HH:mm>  big.bin
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=85 type=0x00 json={"kind":"REQUEST","reqId":"r71","cmd":"DIR_LIST","payload":{"groupId":1,"path":"/"}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=345 type=0x00 json={"kind":"RESPONSE","reqId":"r71","payload":{"groupId":1,"path":"/","entries":[{"name":"notes","isDir":true,"size":0,"sha256":"","author":"alice","modifiedAt":<ts>},{"name":"big.bin","isDir":false,"size":67108864,"sha256":"<SHA256_BIG>","author":"alice","modifiedAt":<ts>}]}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,DIR_LIST,/,1,OK,,` (file metadata — `67108864`-byte `big.bin` — persisted across the restart)

7. **`A: sync 0`**
   - **A (`T1`):** *(full history replay from `afterEventId=0`: 10 stored event copies for alice, `latestEventId=27`; all were already seen live before the restart → no `[NOTIFICATION]` reprints)*
     ```text
     [HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r72","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [RX <-] [server <SERVER_IP>:9090] len=1940 type=0x00 json={"kind":"RESPONSE","reqId":"r72","payload":{"events":[{"eventId":1,"event":"JOIN_REQUESTED","payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"Hi I am Bob"},"createdAt":<ts>},{"eventId":2,"event":"JOIN_CANCELLED","payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob"},"createdAt":<ts>},{"eventId":3,"event":"JOIN_REQUESTED","payload":{"joinRequestId":2,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"let me in"},"createdAt":<ts>},{"eventId":5,"event":"JOIN_REQUESTED","payload":{"joinRequestId":3,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"second try"},"createdAt":<ts>},{"eventId":7,"event":"GROUP_MEMBER_JOINED","payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob","byUser":"alice"},"createdAt":<ts>},{"eventId":11,"event":"INVITE_ACCEPTED","payload":{"inviteId":2,"groupId":2,"groupName":"cs310-lab","inviteeUserId":2,"inviteeUsername":"bob"},"createdAt":<ts>},{"eventId":12,"event":"GROUP_MEMBER_JOINED","payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"bob"},"createdAt":<ts>},{"eventId":13,"event":"GROUP_FILE_ADDED","payload":{"groupId":1,"path":"/notes/bob-note.txt","byUser":"bob","size":13,"sha256":"<SHA256_BOBNOTE>","overwritten":false},"createdAt":<ts>},{"eventId":26,"event":"GROUP_MEMBER_REMOVED","payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"},"createdAt":<ts>},{"eventId":27,"event":"GROUP_MEMBER_LEFT","payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob"},"createdAt":<ts>}],"latestEventId":27,"hasMore":false}
     [CLIENT] EVENT_SYNC OK (<t> ms) payload={"events":[{"eventId":1,"event":"JOIN_REQUESTED","payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"Hi I am Bob"},"createdAt":<ts>},{"eventId":2,"event":"JOIN_CANCELLED","payload":{"joinRequestId":1,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob"},"createdAt":<ts>},{"eventId":3,"event":"JOIN_REQUESTED","payload":{"joinRequestId":2,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"let me in"},"createdAt":<ts>},{"eventId":5,"event":"JOIN_REQUESTED","payload":{"joinRequestId":3,"groupId":1,"groupName":"cs310-project","applicantUserId":2,"applicantUsername":"bob","message":"second try"},"createdAt":<ts>},{"eventId":7,"event":"GROUP_MEMBER_JOINED","payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob","byUser":"alice"},"createdAt":<ts>},{"eventId":11,"event":"INVITE_ACCEPTED","payload":{"inviteId":2,"groupId":2,"groupName":"cs310-lab","inviteeUserId":2,"inviteeUsername":"bob"},"createdAt":<ts>},{"eventId":12,"event":"GROUP_MEMBER_JOINED","payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"bob"},"createdAt":<ts>},{"eventId":13,"event":"GROUP_FILE_ADDED","payload":{"groupId":1,"path":"/notes/bob-note.txt","byUser":"bob","size":13,"sha256":"<SHA256_BOBNOTE>","overwritten":false},"createdAt":<ts>},{"eventId":26,"event":"GROUP_MEMBER_REMOVED","payload":{"groupId":2,"groupName":"cs310-lab","userId":2,"username":"bob","byUser":"alice"},"createdAt":<ts>},{"eventId":27,"event":"GROUP_MEMBER_LEFT","payload":{"groupId":1,"groupName":"cs310-project","userId":2,"username":"bob"},"createdAt":<ts>}],"latestEventId":27,"hasMore":false}
     [CLIENT] EVENT_SYNC complete (synced=10, lastEventId=27)
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **Server (`A0`):**
     ```text
     [HH:mm:ss.SSS] [RX <-] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=93 type=0x00 json={"kind":"REQUEST","reqId":"r72","cmd":"EVENT_SYNC","payload":{"afterEventId":0,"limit":100}}
     [HH:mm:ss.SSS] [TX ->] [conn#1 /<MACHINE_B_IP>:<port> user=alice] len=1940 type=0x00 json={"kind":"RESPONSE","reqId":"r72","payload":{"events":[…10 replayed event copies…],"latestEventId":27,"hasMore":false}}
     ```
   - **`db/audit.csv`:** `<ts>,1,alice,EVENT_SYNC,,0,OK,,` (stored events persisted across the restart)

8. **`A: events`**
   - **A (`T1`):**
     ```text
     ----------------------------------------------------------------------------
      Recent Notifications (10) | lastEventId=27 | Cached Groups=0 | Active Dir Cache (/)=2 items
     ----------------------------------------------------------------------------
      [YYYY-MM-DD HH:mm] [NOTIFICATION] New join request #1 for group #1 (cs310-project) from bob: "Hi I am Bob"
      [YYYY-MM-DD HH:mm] [NOTIFICATION] Join request #1 for group #1 (cs310-project) was cancelled by bob.
      [YYYY-MM-DD HH:mm] [NOTIFICATION] New join request #2 for group #1 (cs310-project) from bob: "let me in"
      [YYYY-MM-DD HH:mm] [NOTIFICATION] New join request #3 for group #1 (cs310-project) from bob: "second try"
      [YYYY-MM-DD HH:mm] [NOTIFICATION] User bob joined group #1 (cs310-project) (approved by alice).
      [YYYY-MM-DD HH:mm] [NOTIFICATION] Invite #2 for group #2 (cs310-lab) was ACCEPTED by bob.
      [YYYY-MM-DD HH:mm] [NOTIFICATION] User bob joined group #2 (cs310-lab) (approved by bob).
      [YYYY-MM-DD HH:mm] [NOTIFICATION] Group #1 file '/notes/bob-note.txt' (13 bytes) uploaded by bob.
      [YYYY-MM-DD HH:mm] [NOTIFICATION] User bob was removed from group #2 (cs310-lab) by alice.
      [YYYY-MM-DD HH:mm] [NOTIFICATION] User bob left group #1 (cs310-project).
     ----------------------------------------------------------------------------
     [State: AUTHENTICATED <SERVER_IP>:9090 | user=alice (id=1) | group=#1 dir=/]
     ```
   - **`db/audit.csv`:** none (local view of the client's notification history)

9. **`S: logs 12`**
   - **Server (`A0`):** *(rows 1–7 predate the restart — `db/audit.csv` persisted; rows 8–12 are the post-restart commands from steps 4–7)*
     ```text
     server> logs 12
     ----------------------------------------------------------------------------
      Audit Log (last 12 of 12)
     ----------------------------------------------------------------------------
      TIME         ACTOR                  ACTION               TARGET               GROUP   OUTCOME  CODE         DETAIL
      <HH:mm:ss>   bob (#2)               DIR_LIST             /                    2       OK
      <HH:mm:ss>   alice (#1)             GROUP_KICK           user:2               2       OK
      <HH:mm:ss>   bob (#2)               DIR_LIST             /                    2       DENIED   FORBIDDEN_NOT_MEMBER Only approved members of group 2 can perform DIR_LIST.
      <HH:mm:ss>   bob (#2)               DIR_LIST             /                    1       OK
      <HH:mm:ss>   bob (#2)               GROUP_LEAVE          group:1              1       OK
      <HH:mm:ss>   bob (#2)               DIR_LIST             /                    1       DENIED   FORBIDDEN_NOT_MEMBER Only approved members of group 1 can perform DIR_LIST.
      <HH:mm:ss>   alice (#1)             GROUP_LEAVE          group:1              1       ERROR    ADMIN_CANNOT_LEAVE Group Admin cannot leave their own group.
      <HH:mm:ss>   alice (#1)             AUTH_LOGIN           alice                0       OK
      <HH:mm:ss>   alice (#1)             EVENT_SYNC                                0       OK
      <HH:mm:ss>   alice (#1)             DIR_LIST             /                    1       OK
      <HH:mm:ss>   alice (#1)             DIR_LIST             /                    1       OK
      <HH:mm:ss>   alice (#1)             EVENT_SYNC                                0       OK
     ----------------------------------------------------------------------------
     ```
   - **`db/audit.csv`:** none (operator view — proves `db/audit.csv` and all CSV databases persisted: rows from **before** the restart are still listed, followed by the 5 new post-restart rows: `AUTH_LOGIN`, `EVENT_SYNC`, `DIR_LIST` ×2, `EVENT_SYNC`, all `alice … OK`)

> End of demo. Perform final teardown as specified in [docs/test-setup.md](test-setup.md) §8.
