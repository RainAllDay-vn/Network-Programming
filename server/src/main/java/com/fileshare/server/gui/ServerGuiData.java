package com.fileshare.server.gui;

import com.fileshare.server.ServerMain;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.storage.AuditLogger;
import com.fileshare.server.storage.UploadStagingManager;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Headless snapshot layer behind the Swing operator console.
 *
 * <p>Each accessor mirrors one {@code ServerTui} operator table with the exact same
 * derivation rules (user labels, actor labels, endpoint, counts, audit limit parsing)
 * so the GUI and the TUI show the same operator-visible data. The one addition is that
 * the transfers table also lists running downloads, which the TUI does not.
 */
public class ServerGuiData {

    /** One row of the active-sessions table. */
    public record SessionRow(
            String connId,
            String remoteAddress,
            ConnectionState state,
            String userLabel,
            ZonedDateTime connectedAt) {
    }

    /** One row of the active path-locks table. */
    public record LockRow(long groupId, String path, int activeReaders, boolean writeLocked) {
    }

    public enum TransferDirection { UPLOAD, DOWNLOAD }

    /** One row of the active-transfers table; bytes are received (upload) or sent (download). */
    public record TransferRow(
            TransferDirection direction,
            UUID transferId,
            String connId,
            String username,
            long groupId,
            String relativePath,
            long transferredBytes,
            long fileSize,
            long idleMs) {

        public int percent() {
            return fileSize <= 0 ? 100 : (int) (transferredBytes * 100 / fileSize);
        }
    }

    /** Aggregated server summary, mirroring the TUI {@code status} output. */
    public record StatusSummary(String endpoint, String storage, int sessions, int locks, int uploads) {
    }

    /** One row of the audit-log table with the derived actor label. */
    public record AuditRow(
            long timestamp,
            String actorLabel,
            String action,
            String target,
            long groupId,
            String outcome,
            String errorCode,
            String detail) {
    }

    /** Parsed audit limit: {@code value} when valid, {@code error} message otherwise. */
    public record AuditLimit(Integer value, String error) {
    }

    /** One consistent snapshot of every operator table, fetched off the EDT. */
    public record Snapshot(
            List<SessionRow> sessions,
            List<LockRow> locks,
            List<TransferRow> transfers,
            List<AuditRow> audit,
            StatusSummary status) {
    }

    private static final int DEFAULT_AUDIT_LIMIT = 20;

    private final TcpServer server;
    private final Path storageRoot;
    private final PathLockManager pathLockManager;
    private final UploadStagingManager uploadStagingManager;

    public ServerGuiData(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager) {
        this.server = Objects.requireNonNull(server, "server");
        this.storageRoot = Objects.requireNonNull(storageRoot, "storageRoot");
        this.pathLockManager = pathLockManager;
        this.uploadStagingManager = uploadStagingManager;
    }

    public List<SessionRow> sessionRows() {
        List<SessionRow> rows = new ArrayList<>();
        for (ClientSession s : server.registry().snapshot()) {
            rows.add(new SessionRow(
                    s.connId(),
                    s.remoteAddress(),
                    s.state(),
                    formatSessionUser(s),
                    ZonedDateTime.ofInstant(s.connectedAt(), ZoneId.systemDefault())));
        }
        return rows;
    }

    public List<LockRow> lockRows() {
        List<LockRow> rows = new ArrayList<>();
        if (pathLockManager != null) {
            for (PathLockManager.PathLockStatus st : pathLockManager.snapshot()) {
                rows.add(new LockRow(st.groupId(), st.path(), st.activeReaders(), st.writeLocked()));
            }
        }
        return rows;
    }

    public List<TransferRow> transferRows() {
        List<TransferRow> rows = new ArrayList<>();
        if (uploadStagingManager != null) {
            for (UploadStagingManager.ActiveUploadSummary u : uploadStagingManager.activeUploads()) {
                rows.add(new TransferRow(
                        TransferDirection.UPLOAD,
                        u.transferId(),
                        u.connId(),
                        u.username(),
                        u.groupId(),
                        u.relativePath(),
                        u.receivedBytes(),
                        u.declaredFileSize(),
                        u.idleMs()));
            }
        }
        long now = System.currentTimeMillis();
        for (ClientSession s : server.registry().snapshot()) {
            ClientSession.DownloadProgress d = s.downloadProgress();
            if (d != null) {
                rows.add(new TransferRow(
                        TransferDirection.DOWNLOAD,
                        d.transferId(),
                        s.connId(),
                        s.username(),
                        d.groupId(),
                        d.relativePath(),
                        d.sentBytes(),
                        d.fileSize(),
                        Math.max(0L, now - d.lastActivityMillis())));
            }
        }
        return rows;
    }

    public StatusSummary statusSummary() {
        int sessions = server.registry().snapshot().size();
        int locks = pathLockManager == null ? 0 : pathLockManager.snapshot().size();
        int uploads = uploadStagingManager == null ? 0 : uploadStagingManager.activeUploads().size();
        return new StatusSummary(
                ServerMain.displayListenEndpoint(server.actualPort()),
                storageRoot.toString(),
                sessions,
                locks,
                uploads);
    }

    public List<AuditRow> auditRows(int limit) {
        List<AuditRow> rows = new ArrayList<>();
        for (AuditLogger.AuditEntry e : AuditLogger.readLast(storageRoot, limit)) {
            rows.add(new AuditRow(
                    e.timestamp(),
                    formatAuditActor(e),
                    e.action(),
                    e.target(),
                    e.groupId(),
                    e.outcome(),
                    e.errorCode(),
                    e.detail()));
        }
        return rows;
    }

    /**
     * Fetches every operator table in one pass. Call off the EDT; the audit file read
     * and registry snapshots must never run on the Swing thread.
     */
    public Snapshot fetchAll(int auditLimit) {
        return new Snapshot(
                sessionRows(),
                lockRows(),
                transferRows(),
                auditRows(auditLimit),
                statusSummary());
    }

    /**
     * Parses the audit limit field exactly like the TUI {@code logs (audit) [n]} command:
     * blank defaults to 20, non-numeric and non-positive inputs yield a usage error message.
     */
    public static AuditLimit parseAuditLimit(String input) {
        if (input == null || input.isBlank()) {
            return new AuditLimit(DEFAULT_AUDIT_LIMIT, null);
        }
        try {
            int limit = Integer.parseInt(input.trim());
            if (limit <= 0) {
                return new AuditLimit(null, "Count must be a positive integer. Usage: logs (audit) [n]");
            }
            return new AuditLimit(limit, null);
        } catch (NumberFormatException e) {
            return new AuditLimit(null, "Invalid count '" + input.trim() + "'. Usage: logs (audit) [n]");
        }
    }

    private static String formatSessionUser(ClientSession s) {
        return s.isAuthenticated()
                ? s.username() + " (id=" + s.userId() + ")"
                : "guest";
    }

    private static String formatAuditActor(AuditLogger.AuditEntry e) {
        return e.actorUsername().isBlank()
                ? "#" + e.actorUserId()
                : e.actorUsername() + " (#" + e.actorUserId() + ")";
    }
}
