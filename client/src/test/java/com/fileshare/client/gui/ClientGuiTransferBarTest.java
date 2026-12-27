package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The download progress bar doubles as a busy indicator while logging in, but
 * login completion (success or failure) must return it to idle — a permanently
 * indeterminate bar wrongly signals an ongoing download.
 */
class ClientGuiTransferBarTest {

    private StubFileServer server;
    private ClientController controller;
    private ClientGui gui;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(!GraphicsEnvironment.isHeadless(),
                "requires a display; run the suite under Xvfb for UI smoke");
        server = new StubFileServer();
        server.start();
        server.onRequest("GROUP_LIST", (req, out) -> {
            ObjectNode resp = JsonCodec.newObject();
            resp.putArray("groups").addObject()
                    .put("groupId", 1L)
                    .put("groupName", "G")
                    .put("description", "")
                    .put("role", "ADMIN")
                    .put("adminUsername", "alice");
            out.send(Envelope.ok(req.reqId(), resp));
        });
        controller = new ClientController();
        gui = new ClientGui(controller, "127.0.0.1", server.port());
        SwingUtilities.invokeAndWait(() -> gui.setVisible(true));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (gui != null) {
            SwingUtilities.invokeAndWait(gui::dispose);
        }
        if (controller != null) {
            controller.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void successfulLoginReturnsDownloadBarToIdle() throws Exception {
        connectAndClickLogin();

        awaitTrue(() -> !downloadProgress().isIndeterminate()
                        && downloadProgress().getString().isEmpty(),
                "download bar to return to idle after successful login");
    }

    @Test
    void failedLoginAlsoReturnsDownloadBarToIdle() throws Exception {
        server.onRequest("AUTH_LOGIN", (req, out) -> out.send(Envelope.error(
                req.reqId(), "AUTH_FAILED", "Bad credentials")));

        connectAndClickLogin();

        awaitTrue(() -> !downloadProgress().isIndeterminate()
                        && downloadProgress().getString().isEmpty(),
                "download bar to return to idle after failed login");
    }

    @Test
    void progressGatePostsOnlyOnPercentChanges() {
        // A large transfer streams thousands of chunks; the gate must collapse
        // same-percent progress events so the EDT is not flooded.
        AtomicInteger lastPosted = new AtomicInteger(-1);

        assertTrue(gui.progressPercentChanged(lastPosted, 0, 1000), "first event must post (0%)");
        assertTrue(gui.progressPercentChanged(lastPosted, 500, 1000), "50% must post");
        assertFalse(gui.progressPercentChanged(lastPosted, 509, 1000),
                "still 50% — must be coalesced away");
        assertTrue(gui.progressPercentChanged(lastPosted, 1000, 1000), "100% must post");
        assertFalse(gui.progressPercentChanged(lastPosted, 1000, 1000),
                "repeated 100% must be coalesced away");
        assertEquals(100, lastPosted.get());
    }

    // ------------------------------------------------------------------

    private void connectAndClickLogin() throws Exception {
        onEdt(() -> button("Connect").doClick());
        awaitTrue(() -> button("Login").isEnabled(), "Connect to enable the Login action");
        onEdt(() -> {
            javax.swing.JTextField user = (javax.swing.JTextField) byName(gui, "usernameField");
            javax.swing.JPasswordField pass = (javax.swing.JPasswordField) byName(gui, "passwordField");
            user.setText("alice");
            pass.setText("secret");
        });
        onEdt(() -> button("Login").doClick());
    }

    private javax.swing.JProgressBar downloadProgress() {
        return (javax.swing.JProgressBar) byName(gui, "downloadProgress");
    }

    private void onEdt(Runnable r) throws Exception {
        SwingUtilities.invokeAndWait(r);
    }

    private void awaitTrue(java.util.function.BooleanSupplier condition, String what)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            SwingUtilities.invokeAndWait(() -> { });
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }

    private JButton button(String label) {
        JButton found = findButton(gui, label);
        if (found == null) {
            throw new AssertionError("No button labeled '" + label + "'");
        }
        return found;
    }

    private static JComponent byName(Container root, String name) {
        JComponent found = findByName(root, name);
        if (found == null) {
            throw new AssertionError("No component named '" + name + "'");
        }
        return found;
    }

    private static JComponent findByName(Container root, String name) {
        for (var c : root.getComponents()) {
            if (c instanceof JComponent jc && name.equals(jc.getName())) {
                return jc;
            }
            if (c instanceof Container child) {
                JComponent nested = findByName(child, name);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static JButton findButton(Container root, String label) {
        for (var c : root.getComponents()) {
            if (c instanceof JButton b && label.equals(b.getText())) {
                return b;
            }
            if (c instanceof Container child) {
                JButton nested = findButton(child, label);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }
}
