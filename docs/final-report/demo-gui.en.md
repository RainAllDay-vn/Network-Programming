# GUI Demo Script: 18/18 features, 30 points, about 22 minutes

| Machine | Runs | Operator |
|---|---|---|
| **Machine A** | Server GUI | Person 1, who also explains the server side |
| **Machine B** | 2 client GUIs: **alice** (group admin) and **bob** (member) | Person 2 |

The result of every client action appears in the **Notifications** tab. There are no pop-ups:

- Results and errors of the command you just ran are at the **top** of the list.
- Notifications pushed by the server (`[NOTIFICATION]`) are at the **bottom** of the list.
- Click **Clear** before each part so the teacher can follow easily.

**Split screen:** the top half is the GUI, and the bottom half is the program's full original log, with one line per packet sent through the socket.

| In the log | Meaning |
|---|---|
| `[TX ->]` / `[RX <-]` | Sent / received |
| `[conn#1 ... user=alice]` | Which connection, and whose it is |
| `type=0x00 json=...` | Control packet: `REQUEST` is a request, `RESPONSE` is the reply (with `error` if refused), `EVENT` is a notification pushed by the server |
| `type=0x01 transferId=... offset=... chunkLen=...` | One chunk of file data |

**How to prove the program is really running:** after each click, point to the client log (`[TX ->]`), then to the server log on Machine A (`[RX <-]`). The two lines have the same `reqId` and `cmd`.

---

## 1. Preparation (finish before the demo)

### Both machines

You need JDK 21, Maven, and macOS or Linux. On Windows, use WSL, because the `.sh` scripts do not run directly.

```bash
git switch main && git pull
mvn -q compile
```

### Machine A: server

```bash
rm -rf ~/netprog-demo/storage      # delete rehearsal data so IDs start from 1 again
./demo/run-split.sh server
```

Run this in the Terminal app, not in the VS Code terminal, so the windows arrange themselves. The script already sets these flags:

- `--max-upload-bytes`: raises the limit to 1 GiB. The default is 100 MiB, so without this flag the 200 MiB file is refused.
- `--chunk-delay-ms 2`: slows each chunk by 2 ms so the progress bar is visible. If asked, say openly that this delay is deliberate, for the demo.

Write down the IP from the line `Connect from another machine using one of: ...`. It is called `<IP_A>` below.

### Machine B: sample files and 2 clients

```bash
rm -rf ~/netprog-demo && mkdir -p ~/netprog-demo/files ~/netprog-demo/downloads
printf 'hello from Machine B\n' > ~/netprog-demo/files/hello.txt
printf 'bob was here\n'         > ~/netprog-demo/files/bob-note.txt
head -c 209715200 /dev/urandom  > ~/netprog-demo/files/big.bin    # 200 MiB
nc -vz <IP_A> 9090                 # must report succeeded/open

./demo/run-split.sh client <IP_A> alice left     # Terminal window 1
./demo/run-split.sh client <IP_A> bob right      # Terminal window 2
```

Alice's log is at the bottom left and bob's is at the bottom right, so both are always visible. The two GUIs overlap in the top half: switch with **Cmd+Tab**. The window title shows `ALICE` or `BOB`.

### Final check

- [ ] Both machines are on the same network. School Wi-Fi may block connections between machines, so **have a phone hotspot ready**.
- [ ] Machine A's firewall allows Java to accept connections.
- [ ] macOS: **turn off Stage Manager** (Control Center → Stage Manager). Otherwise the GUI and the log will not show at the same time.
- [ ] You have done one full timed rehearsal on the same 2 machines and the same network.
- [ ] After rehearsing: stop the server and run the preparation commands again on both machines.

---

## 2. Script

### Part 0. Introduction (1 minute)

**Say:** "This is a group file sharing system, written in Java using TCP sockets. The server runs on this machine. The two clients, alice and bob, run on the other machine."

Point to Machine A's IP in the server window to show that these are two different machines.

### Part 1. Sockets, accounts, login (3.5 minutes, 6 points)

| # | Who | Action | Result to point out |
|---|---|---|---|
| 1 | alice, bob | Check that Host = `<IP_A>`, click **Connect** | Server, **Sessions** tab: 2 connections from Machine B's IP |
| 2 | Server | Point to the log in the bottom half | `HELLO` packets received (`RX`) and sent (`TX`) for each connection. **→ Socket I/O (2 pts)** |
| 3 | alice | User `alice`, Password `alicepass`, Full name `Alice Nguyen`, click **Register** | `AUTH_REGISTER OK`, `userId=1` |
| 4 | bob | Enter `alice` / `123456` / `Bob Tran`, click **Register** | Error `USERNAME_TAKEN` |
| 5 | bob | Change to `bob` / `bobpass`, click **Register** | OK, `userId=2` |
| 6 | alice | Change the password to `wrong123`, click **Login** | Error `INVALID_CREDENTIALS` |
| 7 | alice, bob | Enter the correct password, click **Login** | Status bar shows `user=alice (id=1)`; the **Sessions** tab shows both usernames |
| 8 | bob | **Change Password**: `bobpass` → `bobpass2` | `AUTH_CHANGE_PASSWORD OK`. **→ Account management (2 pts)** |
| 9 | bob | **Logout**, change the Password field to `bobpass2`, **Login** | The session is ended, then created again. **→ Login and sessions (2 pts)** |

### Part 2. Groups and members (5 minutes, 7 points)

Use the **Groups** tab. Select the group's row before clicking a button.

| # | Who | Action | Result to point out |
|---|---|---|---|
| 1 | alice | **Create…** group `project`, then group `lab` | 2 groups, role `ADMIN`. **→ Create group (1 pt)** |
| 2 | bob | **Refresh List** | Sees both groups, role `NONE`. **→ List groups (1 pt)** |
| 3 | bob | Select `project`, click **Use Group** | Error `FORBIDDEN_NOT_MEMBER`: non-members cannot see the files |
| 4 | bob | Select `project`, **Join Request…**, type `Please let me join` | alice is notified immediately, without refreshing (bottom of the **Notifications** tab) |
| 5 | alice | Select `project`, **Pending Requests…**, OK | bob's request number 1, `PENDING` |
| 6 | alice | **Review Request…**, enter ID `1`, choose ACCEPT | bob gets the `ACCEPTED` notification. **→ Join request and approval (2 pts)** |
| 7 | alice | Select `project`, **Members** | alice `ADMIN`, bob `MEMBER`. **→ List members (1 pt)** |
| 8 | alice | Select `lab`, **Invite User…**, type `bob` | bob gets the invitation notification |
| 9 | bob | **My Invites**, then **Respond Invite…**, ID `1`, ACCEPT | alice is notified that bob accepted. **→ Invite and approval (2 pts)** |

### Part 3. Folders, upload, download, access control (4 minutes, 6 points)

alice and bob both select `project`, click **Use Group**, then open the **Files** tab.

| # | Who | Action | Result to point out |
|---|---|---|---|
| 1 | alice | **Mkdir…** `docs` | The folder appears (the "create" part of folder operations) |
| 2 | alice | **Mkdir…** `archive/2026`, tick **Create missing parents** | The parent folder is created too |
| 3 | alice | Double-click `docs`, **Upload…** `hello.txt`, click OK in the dialogs | `UPLOAD OK` with the SHA-256 hash |
| 4 | bob | Double-click `docs`, **Upload…** `bob-note.txt` | Ordinary members can upload too |
| 5 | alice | **Refresh (ls)** | 2 files with size, author and time. **→ List folder contents (2 pts)** |
| 6 | bob | **Refresh (ls)**, select `hello.txt`, **Download…**, save to `~/netprog-demo/downloads` | `DOWNLOAD VERIFIED OK`. **→ Upload/Download (2 pts)** |
| 7 | bob | Select `hello.txt`, **Delete…**, OK | Error `FORBIDDEN_NOT_ADMIN`, and the file is still there. **→ Access control (2 pts)** |

**Say at step 7:** "There are three access levels. Non-members cannot enter the group. Members can view, upload and download. Only the group admin can rename, move, copy and delete. The server is what checks these permissions."

### Part 4. Large files and streaming (3.5 minutes, 3 points)

| # | Who | Action | Result to point out |
|---|---|---|---|
| 1 | alice | **Parent (..)** back to `/`, **Upload…** `big.bin` (200 MiB) | The progress bar moves; on the server, the **Transfers** tab shows the bytes received |
| 2 | alice | Read the result in **Notifications** | `chunks=6400`. **→ Streaming (1 pt)** |
| 3 | bob | **Parent (..)**, **Refresh (ls)** | `big.bin` is listed |
| 4 | alice, bob | Both **Download…** `big.bin`, saving as `a.bin` and `b.bin` | Two progress bars run at the same time |
| 5 | alice, bob | Read the results | Both say `VERIFIED OK` with the same SHA-256. **→ Large files (2 pts)** |

**Say while waiting:** "The file is split into 32 KiB chunks, so we never load the whole file into memory. 200 MiB is 6,400 chunks. When the download finishes, the client recalculates the SHA-256 hash and compares it with the server's."

**If there is time (1 minute):** bob downloads `big.bin` again as `r.bin`, then clicks **Abort Download…** and OK partway through. Next, bob downloads it again with **the same name, `r.bin`**. The result shows `resumedFrom` greater than 0, which means the download continued instead of starting over.

### Part 5. File and folder operations (3 minutes, 5 points)

alice works in the **Files** tab. bob keeps the **Notifications** tab open to show the notifications arriving. Enter full paths, starting with `/`.

**Files**, starting inside `docs`:

| # | Button | Select | Enter | Result |
|---|---|---|---|---|
| 1 | **Rename…** | `hello.txt` | `hello-v1.txt` | Renamed |
| 2 | **Copy…** | `hello-v1.txt` | `/docs/hello-copy.txt` | There are 2 copies |
| 3 | **Move…** | `hello-v1.txt` | `/archive/hello-v1.txt` | No longer in `docs` |
| 4 | **Delete…** | `hello-copy.txt` | (nothing) | Deleted. **→ File operations (2 pts)** |

**Folders**, after clicking **Parent (..)** back to `/`:

| # | Button | Select | Enter | Result |
|---|---|---|---|---|
| 5 | **Rename…** | `docs` | `reports` | Renamed |
| 6 | **Copy…** | `reports` | `/reports-copy` | The contents are copied too |
| 7 | **Move…** | `reports` | `/archive/reports` | Double-click `archive` to show it, then **Parent (..)** |
| 8 | **Delete…** | `reports-copy` | Leave Recursive unticked | Error `DIR_NOT_EMPTY`: prevents accidental deletion |
| 9 | **Delete…** | `reports-copy` | Tick **Recursive** | Deleted. **→ Folder operations (3 pts)** |

### Part 6. Remove a member, leave a group, activity log (2 minutes, 3 points)

| # | Who | Action | Result to point out |
|---|---|---|---|
| 1 | alice | **Groups** tab, select `lab`, **Kick Member…**, User ID `2` | bob is notified; **Members** shows only alice. **→ Remove member (1 pt)** |
| 2 | bob | Select `project`, **Leave**, OK | alice is notified that bob left. **→ Leave group (1 pt)** |
| 3 | Server | **Audit Log** tab, enter `200`, **Apply** | Who did what, when, and the outcome, including bob's `DENIED` lines. **→ Activity log (1 pt)** |

**Closing:** "We have now shown all 18 features. We are happy to take your questions."

**Total: about 22 minutes without the resume part.** If you are past minute 15 and Part 4 is not finished, skip the resume part and the deliberate-error steps (Part 1 steps 4 and 6, Part 5 step 8).

---

## 3. Score checklist

| Requirement | Points | Part |
|---|---|---|
| Handle data streaming processing | 1 | 4 |
| Implement socket input/output mechanisms on the server | 2 | 1 |
| Account registration and management | 2 | 1 |
| Login and session management | 2 | 1 |
| Access control | 2 | 2 (step 3), 3 (step 7) |
| Create a sharing group | 1 | 2 |
| List group names | 1 | 2 |
| List group members | 1 | 2 |
| Request to join a group and approval | 2 | 2 |
| Invite members to join a group and approval | 2 | 2 |
| Leave a group | 1 | 6 |
| Remove members from a group | 1 | 6 |
| List folder contents | 2 | 3 |
| Upload/Download files | 2 | 3 |
| Handle large file sizes | 2 | 4 |
| File operations (rename, delete, copy, move) | 2 | 5 |
| Folder operations (create, rename, delete, copy, move) | 3 | 3 (create), 5 (the rest) |
| Log activity | 1 | 6 |
| **Total** | **30** | |

## 4. Troubleshooting

| Problem | What to do |
|---|---|
| A client cannot connect | Check the IP and Machine A's firewall; move both machines to the hotspot, then restart the server to get the new IP |
| Nothing seems to happen after a click | Look at the top of the **Notifications** tab; check that a row is selected in the table |
| `Local destination file already exists` | Save under a different name |
| `big.bin` is refused | The server was started without `--max-upload-bytes`; start it with `./demo/run-split.sh server` |
| The upload finishes too fast to see the progress bar | The server was started without `--chunk-delay-ms`; start it with `./demo/run-split.sh server` |
| A client loses its connection, or the Connect button is greyed out | Close the client, open it again and log in; the data on the server is still there |
| IDs are not `1` and `2` | Old data is still there: use the IDs shown in **Pending Requests…**, **My Invites** and **Members** |
| Large transfers are too slow | Change `--chunk-delay-ms 2` to `0` in `demo/run-split.sh`, restart the server (data is kept) and reopen the clients |
