package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TUI parity for list-filter options the GUI previously never exposed:
 * {@code myrequests [status]} / {@code myinvites [status]} need a reachable
 * status control, and {@code sync [afterId] [limit]} needs reachable afterId /
 * limit inputs. The wire payloads must match what the TUI sends.
 */
class ClientGuiControlsTest {

    private StubFileServer server;
    private ClientController controller;
    private ClientGui gui;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(!GraphicsEnvironment.isHeadless(),
                "requires a display; run the suite under Xvfb for UI smoke");
        server = new StubFileServer();
        server.start();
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
    @SuppressWarnings("unchecked")
    void myRequestsActionSendsSelectedStatusFromTheCombo() throws Exception {
        connectOnly();

        JComboBox<String> statusBox = (JComboBox<String>) byName(gui, "requestStatusBox");
        onEdt(() -> statusBox.setSelectedItem("PENDING"));
        onEdt(() -> button("My Requests").doClick());

        var recorded = server.awaitRequest("GROUP_JOIN_MINE");
        assertEquals("PENDING", recorded.payload().path("status").asText(),
                "My Requests must carry the status selected in the combo (TUI 'myrequests PENDING')");

        onEdt(() -> statusBox.setSelectedItem("(all)"));
        onEdt(() -> button("My Requests").doClick());
        recorded = server.awaitRequest("GROUP_JOIN_MINE");
        assertFalse(recorded.payload().has("status"),
                "(all) must omit the status filter exactly like the TUI default");
    }

    @Test
    @SuppressWarnings("unchecked")
    void myInvitesActionSendsSelectedStatusFromTheCombo() throws Exception {
        connectOnly();

        JComboBox<String> statusBox = (JComboBox<String>) byName(gui, "requestStatusBox");
        onEdt(() -> statusBox.setSelectedItem("ACCEPTED"));
        onEdt(() -> button("My Invites").doClick());

        var recorded = server.awaitRequest("GROUP_INVITE_MINE");
        assertEquals("ACCEPTED", recorded.payload().path("status").asText(),
                "My Invites must carry the status selected in the combo (TUI 'myinvites ACCEPTED')");
    }

    @Test
    void syncRunSendsAfterIdAndLimitLikeTheTui() throws Exception {
        connectOnly();

        onEdt(() -> gui.runSync(5L, 50));

        var recorded = server.awaitRequest("EVENT_SYNC");
        assertEquals(5L, recorded.payload().path("afterEventId").asLong(),
                "sync must forward the entered afterId (TUI 'sync 5 50')");
        assertEquals(50, recorded.payload().path("limit").asInt(),
                "sync must forward the entered limit (TUI 'sync 5 50')");
    }

    // ------------------------------------------------------------------

    private void connectOnly() throws Exception {
        onEdt(() -> button("Connect").doClick());
        awaitTrue(() -> button("Login").isEnabled(), "Connect to enable the Login action");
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
