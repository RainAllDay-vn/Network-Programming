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
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * View routing for membership-loss events: when the user is kicked or their
 * active group is deleted, the Files tab must drop the stale directory rows —
 * the cache is gone, so keeping them shows files the user can no longer touch.
 */
class ClientGuiEventViewTest {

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
    void selfKickClearsTheFilesTab() throws Exception {
        connectLoginAndUseGroupWithDirectoryContent();

        server.onRequest("HEARTBEAT_PING", (req, out) -> {
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject().put("timestamp", 1L)));
            out.send(Envelope.event(101L, "GROUP_MEMBER_REMOVED", JsonCodec.newObject()
                    .put("groupId", 1L)
                    .put("userId", 10L)
                    .put("username", "alice")
                    .put("groupName", "G")
                    .put("byUser", "bob")));
        });
        controller.ping().get(5, TimeUnit.SECONDS);

        awaitTrue(() -> dirTable().getRowCount() == 0,
                "Files tab to drop rows after being kicked from the active group");
        onEdt(() -> assertEquals("/", pathFieldValue(),
                "path field must reset to the root after losing the workspace"));
    }

    @Test
    void activeGroupDeletionClearsTheFilesTab() throws Exception {
        connectLoginAndUseGroupWithDirectoryContent();

        server.onRequest("HEARTBEAT_PING", (req, out) -> {
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject().put("timestamp", 1L)));
            out.send(Envelope.event(102L, "GROUP_DELETED", JsonCodec.newObject()
                    .put("groupId", 1L)
                    .put("groupName", "G")
                    .put("byUser", "bob")));
        });
        controller.ping().get(5, TimeUnit.SECONDS);

        awaitTrue(() -> dirTable().getRowCount() == 0,
                "Files tab to drop rows after the active group is deleted");
    }

    // ------------------------------------------------------------------

    private void connectLoginAndUseGroupWithDirectoryContent() throws Exception {
        server.onRequest("DIR_LIST", (req, out) -> {
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", req.payload().path("groupId").asLong());
            resp.put("path", req.payload().path("path").asText("/"));
            resp.putArray("entries").addObject()
                    .put("name", "report.pdf")
                    .put("isDir", false)
                    .put("size", 123L)
                    .put("modifiedAt", 1L)
                    .put("author", "alice");
            out.send(Envelope.ok(req.reqId(), resp));
        });
        onEdt(() -> button("Connect").doClick());
        awaitTrue(() -> button("Login").isEnabled(), "Connect to enable the Login action");
        onEdt(() -> {
            javax.swing.JTextField user = (javax.swing.JTextField) byName(gui, "usernameField");
            javax.swing.JPasswordField pass = (javax.swing.JPasswordField) byName(gui, "passwordField");
            user.setText("alice");
            pass.setText("secret");
        });
        onEdt(() -> button("Login").doClick());
        JTable groupsTable = (JTable) byName(gui, "groupsTable");
        awaitTrue(() -> groupsTable.getRowCount() == 1, "groups table to show group #1");
        onEdt(() -> {
            groupsTable.setRowSelectionInterval(0, 0);
            button("Use Group").doClick();
        });
        awaitTrue(() -> Long.valueOf(1L).equals(controller.clientState().activeGroupId()),
                "Use Group to activate group #1");
        awaitTrue(() -> dirTable().getRowCount() == 1, "Files tab to show the seeded file");
    }

    private JTable dirTable() {
        return (JTable) byName(gui, "dirTable");
    }

    private String pathFieldValue() {
        return ((javax.swing.JTextField) byName(gui, "pathField")).getText();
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
