package com.fileshare.server.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditLoggerTest {

    @TempDir
    Path tempDir;

    @Test
    void createsHeaderOnInit() throws IOException {
        new AuditLogger(tempDir);
        Path auditCsv = tempDir.resolve("db").resolve("audit.csv");
        assertTrue(Files.exists(auditCsv), "audit.csv must be created on init");
        assertEquals(
                "timestamp,actorUserId,actorUsername,action,target,groupId,outcome,errorCode,detail",
                Files.readString(auditCsv, StandardCharsets.UTF_8).stripTrailing());
    }

    @Test
    void initIsIdempotentWhenFileAlreadyExists() throws IOException {
        AuditLogger first = new AuditLogger(tempDir);
        first.record(1L, "alice", "AUTH_LOGIN", "alice", 0L, "OK", "", "");
        new AuditLogger(tempDir);
        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, 10);
        assertEquals(1, entries.size(), "Re-init must not add a second header row");
        assertEquals("AUTH_LOGIN", entries.get(0).action());
    }

    @Test
    void appendAndReadLastRoundTripInChronologicalOrder() {
        AuditLogger logger = new AuditLogger(tempDir);
        logger.record(1L, "alice", "GROUP_CREATE", "Alpha", 7L, "OK", "", "created group");
        logger.record(2L, "bob", "FILE_DOWNLOAD_INIT", "/docs/report.txt", 7L, "DENIED", "FORBIDDEN_NOT_MEMBER", "not a member");

        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, 10);
        assertEquals(2, entries.size());
        AuditLogger.AuditEntry first = entries.get(0);
        AuditLogger.AuditEntry second = entries.get(1);

        assertEquals(1L, first.actorUserId());
        assertEquals("alice", first.actorUsername());
        assertEquals("GROUP_CREATE", first.action());
        assertEquals("Alpha", first.target());
        assertEquals(7L, first.groupId());
        assertEquals("OK", first.outcome());
        assertEquals("", first.errorCode());
        assertEquals("created group", first.detail());
        assertTrue(first.timestamp() > 0L, "timestamp must be recorded");

        assertEquals(2L, second.actorUserId());
        assertEquals("bob", second.actorUsername());
        assertEquals("FILE_DOWNLOAD_INIT", second.action());
        assertEquals("/docs/report.txt", second.target());
        assertEquals(7L, second.groupId());
        assertEquals("DENIED", second.outcome());
        assertEquals("FORBIDDEN_NOT_MEMBER", second.errorCode());
        assertEquals("not a member", second.detail());
    }

    @Test
    void limitSmallerThanRowCountReturnsLastN() {
        AuditLogger logger = new AuditLogger(tempDir);
        for (int i = 1; i <= 5; i++) {
            logger.record(i, "user" + i, "ACTION_" + i, "t" + i, 0L, "OK", "", "");
        }
        List<AuditLogger.AuditEntry> last2 = AuditLogger.readLast(tempDir, 2);
        assertEquals(2, last2.size());
        assertEquals("ACTION_4", last2.get(0).action());
        assertEquals("ACTION_5", last2.get(1).action());
    }

    @Test
    void limitGreaterOrEqualRowCountReturnsAllInChronologicalOrder() {
        AuditLogger logger = new AuditLogger(tempDir);
        logger.record(1L, "a", "ONE", "t1", 0L, "OK", "", "");
        logger.record(2L, "b", "TWO", "t2", 0L, "OK", "", "");
        List<AuditLogger.AuditEntry> all = AuditLogger.readLast(tempDir, 100);
        assertEquals(2, all.size());
        assertEquals("ONE", all.get(0).action());
        assertEquals("TWO", all.get(1).action());
    }

    @Test
    void limitZeroOrNegativeReturnsEmptyList() {
        AuditLogger logger = new AuditLogger(tempDir);
        logger.record(1L, "a", "ONE", "t1", 0L, "OK", "", "");
        assertTrue(AuditLogger.readLast(tempDir, 0).isEmpty());
        assertTrue(AuditLogger.readLast(tempDir, -3).isEmpty());
    }

    @Test
    void missingFileReturnsEmptyList() {
        assertTrue(AuditLogger.readLast(tempDir.resolve("nope"), 10).isEmpty());
    }

    @Test
    void csvEscapingRoundTripsCommasQuotesAndNewlines() {
        AuditLogger logger = new AuditLogger(tempDir);
        String detail = "line1,line2 \"quoted\" \nline3";
        String target = "path/with,comma\"s.txt";
        logger.record(9L, "eve,\"x\"", "WEIRD_ACTION", target, 3L, "ERROR", "BAD_STUFF", detail);

        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, 5);
        assertEquals(1, entries.size(), "Escaped fields must stay on one logical row");
        AuditLogger.AuditEntry e = entries.get(0);
        assertEquals("eve,\"x\"", e.actorUsername());
        assertEquals(target, e.target());
        assertEquals(detail, e.detail());
        assertEquals(3L, e.groupId());
        assertEquals("ERROR", e.outcome());
        assertEquals("BAD_STUFF", e.errorCode());
    }

    @Test
    void nullStringsAreNormalizedToEmpty() {
        AuditLogger logger = new AuditLogger(tempDir);
        logger.record(1L, null, null, null, 0L, null, null, null);
        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, 5);
        assertEquals(1, entries.size());
        AuditLogger.AuditEntry e = entries.get(0);
        assertEquals("", e.actorUsername());
        assertEquals("", e.action());
        assertEquals("", e.target());
        assertEquals("", e.outcome());
        assertEquals("", e.errorCode());
        assertEquals("", e.detail());
    }

    @Test
    void concurrentRecordFromManyThreadsKeepsAllRows() throws Exception {
        AuditLogger logger = new AuditLogger(tempDir);
        int threads = 8;
        int rowsPerThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < rowsPerThread; i++) {
                        logger.record(tid, "user" + tid, "CONCURRENT", "row-" + tid + "-" + i, 0L, "OK", "", "");
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "all writer threads must finish");
        pool.shutdownNow();

        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, threads * rowsPerThread);
        assertEquals(threads * rowsPerThread, entries.size(), "No rows may be lost under concurrency");
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            long count = entries.stream().filter(e -> e.actorUsername().equals("user" + tid)).count();
            assertEquals(rowsPerThread, count, "Thread " + tid + " rows all intact");
        }
    }

    @Test
    void malformedCsvRowIsSkippedGracefully() throws IOException {
        AuditLogger logger = new AuditLogger(tempDir);
        logger.record(1L, "alice", "GOOD_ACTION", "t1", 0L, "OK", "", "");
        // Append a malformed row: far too few fields, then a row with non-numeric numbers.
        Path auditCsv = tempDir.resolve("db").resolve("audit.csv");
        Files.writeString(auditCsv, "garbage-row\nnot,a,number,row\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        logger.record(2L, "bob", "AFTER_BAD", "t2", 0L, "OK", "", "");

        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, 10);
        assertEquals(2, entries.size(), "Malformed rows must be skipped, valid ones kept");
        assertEquals("GOOD_ACTION", entries.get(0).action());
        assertEquals("AFTER_BAD", entries.get(1).action());
    }

    @Test
    void disabledInstanceIsANoOp() {
        AuditLogger.DISABLED.record(1L, "alice", "AUTH_LOGIN", "alice", 0L, "OK", "", "");
        assertTrue(AuditLogger.readLast(tempDir, 10).isEmpty(), "DISABLED must never write anything");
    }

    @Test
    void timestampsAdvanceBetweenRecords() {
        AuditLogger logger = new AuditLogger(tempDir);
        logger.record(1L, "a", "ONE", "t1", 0L, "OK", "", "");
        logger.record(1L, "a", "TWO", "t2", 0L, "OK", "", "");
        List<AuditLogger.AuditEntry> entries = AuditLogger.readLast(tempDir, 10);
        assertEquals(2, entries.size());
        assertNotEquals(0L, entries.get(0).timestamp());
        assertTrue(entries.get(1).timestamp() >= entries.get(0).timestamp());
    }
}
