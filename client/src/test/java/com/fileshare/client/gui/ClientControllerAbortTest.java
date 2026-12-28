package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.transfer.TransferManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The GUI "Abort Download" action must cancel a legitimately in-flight transfer
 * promptly: the abort request must not queue behind the single controller thread
 * that the blocked download occupies, and the local download loop must wake up
 * with TRANSFER_ABORTED as soon as the server acknowledges the abort.
 */
class ClientControllerAbortTest extends ControllerTestBase {

    private static final UUID STALLED_TRANSFER = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @TempDir
    Path tempDir;

    @Test
    void abortCancelsInFlightDownloadPromptlyInsteadOfQueuingBehindIt() throws Exception {
        connectAndLogin();
        controller.useGroup(1L).get(5, TimeUnit.SECONDS);

        // Download that never receives chunks: the controller thread blocks in pollChunk.
        server.onRequest("FILE_DOWNLOAD_INIT", (req, out) -> {
            assertEquals(0L, req.payload().path("offset").asLong());
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("transferId", STALLED_TRANSFER.toString())
                    .put("fileSize", 10_000_000L)
                    .put("sha256", "0".repeat(64))
                    .put("offset", 0L)));
        });
        AtomicReference<String> abortedWhileStalled = new AtomicReference<>(null);
        server.onRequest("FILE_DOWNLOAD_ABORT", (req, out) -> {
            abortedWhileStalled.set(req.payload().path("transferId").asText());
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("transferId", req.payload().path("transferId").asText())
                    .put("aborted", true)));
        });

        Path dest = tempDir.resolve("stalled.bin");
        CompletableFuture<TransferManager.DownloadResult> download =
                controller.downloadFile("/stalled.bin", dest, null);

        waitUntil(() -> controller.lastDownloadTransferId() != null,
                "download transfer to start");

        long abortStart = System.nanoTime();
        Envelope ack = controller.abortDownload(STALLED_TRANSFER).get(2, TimeUnit.SECONDS);
        long abortMillis = (System.nanoTime() - abortStart) / 1_000_000L;

        assertTrue(ack.isOk(), "server must acknowledge the abort");
        assertTrue(abortMillis < 2_000,
                "abort must not wait for the blocked download; took " + abortMillis + "ms");
        assertEquals(STALLED_TRANSFER.toString(), abortedWhileStalled.get(),
                "abort must reach the server while the transfer is still in flight");

        TransferManager.DownloadResult result = download.get(2, TimeUnit.SECONDS);
        assertFalse(result.ok());
        assertEquals("TRANSFER_ABORTED", result.errorCode());
        assertFalse(java.nio.file.Files.exists(dest), "aborted download must not leave the destination");
    }

    @Test
    void abortCancelsLocallyEvenIfServerResponseIsSlow() throws Exception {
        connectAndLogin();
        controller.useGroup(1L).get(5, TimeUnit.SECONDS);

        server.onRequest("FILE_DOWNLOAD_INIT", (req, out) -> {
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("transferId", STALLED_TRANSFER.toString())
                    .put("fileSize", 10_000_000L)
                    .put("sha256", "0".repeat(64))
                    .put("offset", 0L)));
        });
        server.onRequest("FILE_DOWNLOAD_ABORT", (req, out) -> {
            try {
                Thread.sleep(3_000); // server response slower than the cancel patience
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject().put("aborted", true)));
        });

        Path dest = tempDir.resolve("stalled2.bin");
        CompletableFuture<TransferManager.DownloadResult> download =
                controller.downloadFile("/stalled2.bin", dest, null);
        waitUntil(() -> controller.lastDownloadTransferId() != null,
                "download transfer to start");

        controller.abortDownload(STALLED_TRANSFER); // don't wait for the slow ack

        TransferManager.DownloadResult result = download.get(2, TimeUnit.SECONDS);
        assertFalse(result.ok(), "in-flight download must be cancelled locally without the ack");
        assertEquals("TRANSFER_ABORTED", result.errorCode());
    }

    private void waitUntil(java.util.function.BooleanSupplier condition, String what)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }
}
