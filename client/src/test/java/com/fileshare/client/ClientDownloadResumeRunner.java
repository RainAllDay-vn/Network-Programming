package com.fileshare.client;

import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.transfer.TransferManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/**
 * Verifies client-side {@link TransferManager#downloadFile} partial {@code .part} resume,
 * stale oversized {@code .part} recovery, and corrupted {@code .part} self-healing against a live server.
 */
public final class ClientDownloadResumeRunner {

    private ClientDownloadResumeRunner() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: ClientDownloadResumeRunner <host> <port>");
        }
        String host = args[0];
        int port = Integer.parseInt(args[1]);

        Path workDir = Files.createTempDirectory("client-resume-test-");
        try (ServerConnection conn = new ServerConnection()) {
            conn.connect(host, port);
            assertTrue(conn.sendRequest("AUTH_REGISTER", JsonCodec.newObject()
                    .put("username", "resumer").put("password", "pass1234").put("fullName", "Resume Tester")).isOk(),
                    "Register");
            assertTrue(conn.sendRequest("AUTH_LOGIN", JsonCodec.newObject()
                    .put("username", "resumer").put("password", "pass1234")).isOk(),
                    "Login");
            long groupId = conn.sendRequest("GROUP_CREATE", JsonCodec.newObject()
                    .put("groupName", "ResumeGrp").put("description", "Test")).payload().get("groupId").asLong();

            byte[] original = new byte[80_000];
            new Random(99L).nextBytes(original);
            Path sourceFile = workDir.resolve("source.bin");
            Files.write(sourceFile, original);

            TransferManager tm = new TransferManager();
            TransferManager.UploadResult up = tm.uploadFile(conn, groupId, sourceFile, "/source.bin", null);
            assertTrue(up.ok(), "Upload ok");

            // 1) Pre-seed valid 35,000-byte .part prefix -> resume from 35,000
            Path dest1 = workDir.resolve("dl1.bin");
            Path part1 = workDir.resolve("dl1.bin.part");
            Files.write(part1, Arrays.copyOf(original, 35_000));
            TransferManager.DownloadResult r1 = tm.downloadFile(conn, groupId, "/source.bin", dest1, true, null);
            assertTrue(r1.ok(), "Resume download ok");
            assertEquals(35_000L, r1.resumedFromOffset(), "Resumed from 35,000");
            assertTrue(Arrays.equals(original, Files.readAllBytes(dest1)), "Resumed file matches original");
            assertTrue(!Files.exists(part1), ".part cleaned after rename");

            // 2) Pre-seed stale oversized .part (100,000 bytes > 80,000) -> INVALID_OFFSET -> restart from 0
            Path dest2 = workDir.resolve("dl2.bin");
            Path part2 = workDir.resolve("dl2.bin.part");
            Files.write(part2, new byte[100_000]);
            TransferManager.DownloadResult r2 = tm.downloadFile(conn, groupId, "/source.bin", dest2, true, null);
            assertTrue(r2.ok(), "Stale oversized .part recovered");
            assertEquals(0L, r2.resumedFromOffset(), "Restarted from offset 0");
            assertTrue(Arrays.equals(original, Files.readAllBytes(dest2)), "Recovered file matches original");

            // 3) Pre-seed corrupted prefix .part (20,000 wrong bytes) -> HASH_MISMATCH -> restart from 0
            Path dest3 = workDir.resolve("dl3.bin");
            Path part3 = workDir.resolve("dl3.bin.part");
            byte[] corruptPrefix = new byte[20_000];
            Arrays.fill(corruptPrefix, (byte) 0x5A);
            Files.write(part3, corruptPrefix);
            TransferManager.DownloadResult r3 = tm.downloadFile(conn, groupId, "/source.bin", dest3, true, null);
            assertTrue(r3.ok(), "Corrupted .part self-healed");
            assertEquals(0L, r3.resumedFromOffset(), "Restarted from offset 0 after HASH_MISMATCH");
            assertTrue(Arrays.equals(original, Files.readAllBytes(dest3)), "Self-healed file matches original");

            System.out.println("=== ALL 3 CLIENT DOWNLOAD RESUME TESTS PASSED ===");
        } finally {
            try (var walk = Files.walk(workDir)) {
                for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " -> expected=" + expected + ", actual=" + actual);
        }
    }
}
