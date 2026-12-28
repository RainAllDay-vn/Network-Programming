package com.fileshare.client.gui;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * After {@link ClientController#close()}, operations started by surviving UI
 * callbacks (window listeners, late EDT actions) must observe a failed future —
 * not a synchronous {@link RejectedExecutionException} that would escape an
 * EDT action handler uncaught and never surface in the notifications panel.
 */
class ClientControllerShutdownTest extends ControllerTestBase {

    @Test
    void operationsAfterCloseFailTheFutureInsteadOfThrowingSynchronously() {
        controller.close();

        var pingFuture = controller.ping();
        var thrown = assertThrows(ExecutionException.class,
                () -> pingFuture.get(5, TimeUnit.SECONDS));
        assertInstanceOf(RejectedExecutionException.class, thrown.getCause());
    }

    @Test
    void abortAfterCloseFailsTheFutureInsteadOfThrowingSynchronously() {
        controller.close();

        var abortFuture = controller.abortDownload(
                java.util.UUID.fromString("55555555-5555-5555-5555-555555555555"));
        var thrown = assertThrows(ExecutionException.class,
                () -> abortFuture.get(5, TimeUnit.SECONDS));
        assertInstanceOf(RejectedExecutionException.class, thrown.getCause());
    }
}
