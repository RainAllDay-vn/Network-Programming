# Build, run and demo

Requirements: Java 21 and Maven.

```bash
mvn -q clean package dependency:copy-dependencies
```

## Start

Run each command from the repository root, in its own terminal.

```bash
# server (default port 9090, data in server/storage)
java -cp "server/target/server-1.0.0-SNAPSHOT.jar:server/target/dependency/*" com.fileshare.server.ServerMain | tee server.log

# client (one terminal per user)
java -cp "client/target/client-1.0.0-SNAPSHOT.jar:client/target/dependency/*" com.fileshare.client.ClientMain | tee client.log
```

Options: server `--port N --storage DIR`; client `--host H --port N`. On Windows use `;` instead of `:` in `-cp`.

Both programs print every message before sending it and as soon as it is received: the untouched JSON
and the whole frame in hex. File transfers print every chunk, so use small files when the output
should stay readable. `| tee` keeps a copy; with it the interactive prompt works as usual.

Server console commands: `sessions`, `log` (activity log), `quit`.
The activity log is `server/storage/logs/activity.log`.

## Demo script

Client A (admin):

```
connect
register alice pass1234 "Alice Nguyen"
login alice pass1234
group-create "Net Team" IT4062E
```

Client B (member):

```
connect
register bob pass1234 "Bob Tran"
login bob pass1234
groups
join 1 "please add me"
```

| Step | Client A | Client B |
| --- | --- | --- |
| Approve (A gets `JOIN_REQUESTED`) | `requests`, `accept 1` | `use 1`, `members` |
| Leave and invite | `invite bob` | `leave` first, then `invites`, `invite-accept 1`, `use 1` |
| Folders | `ls` | `mkdir reports`, `cd reports`, `ls` |
| Transfer | `ls reports` | `upload /path/to/file`, `download file` |
| Permissions | `rename file new-name` | `rm new-name` is refused with `FORBIDDEN_NOT_ADMIN` |
| Copy and move | `mv new-name /moved` | `cp /moved /copy` |
| Remove a member | `kick 2` | `ls` is refused with `FORBIDDEN_NOT_MEMBER` |

Type `help` in the client for all commands. Names are relative to the current folder; paths starting
with `/` start at the group root. Quote arguments that contain spaces.

## Resumed download

1. Upload a file of some tens of megabytes.
2. Start `download <file>` and press Ctrl+C (or stop the server) while it is running.
3. Start the client again, `connect`, `login`, `use <groupId>`, and run the same `download` command.
4. The client prints `Resuming at byte N` and sends `FILE_DOWNLOAD_INIT` with `offset` and `fileId`.

Downloads are saved to `client/downloads` unless a folder is given.

## Lock conflict

While one client downloads a large file, a rename, delete, move, copy, upload commit or member
removal in the same group returns `LOCK_CONFLICT`. An upload retries its commit automatically.

## Tests

```bash
mvn -q clean package dependency:copy-dependencies
for t in server/src/test/java/com/fileshare/server/*Runner.java; do
  java -cp "server/target/test-classes:server/target/classes:server/target/dependency/*" \
    "com.fileshare.server.$(basename "$t" .java)"
done
```

## Not included

Connections are plain TCP without TLS, so credentials are visible on the network (and in the wire
log). Interrupted uploads start over; only downloads resume.
