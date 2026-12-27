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
import java.awt.event.MouseEvent;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real-Swing interaction tests for folder navigation routing: Go (cd), Parent (..)
 * and double-click must change the controller's working directory via
 * {@code changeDirectory} (like the TUI's {@code cd}), so that a relative
 * subsequent operation addresses the folder just entered. Run under Xvfb; skipped
 * on headless CI where the smoke cannot run.
 */
class ClientGuiNavigationTest {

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
    void goActionChangesWorkingDirectoryAndRelativeOpsAddressThatFolder() throws Exception {
        connectUseGroupAndConsumeRootListing();

        JTextFieldFix pathField = pathField();
        onEdt(() -> pathField.setText("docs"));
        onEdt(() -> button("Go (cd)").doClick());

        awaitTrue(() -> "/docs".equals(controller.clientState().currentDirPath()),
                "Go (cd) must change the controller working directory");
        StubFileServer.Recorded listing = server.awaitRequest("DIR_LIST");
        assertEquals("/docs", listing.payload().path("path").asText());

        assertEquals("/docs/notes.txt", controller.resolvePath("notes.txt", false),
                "a relative subsequent operation must address the folder just entered");
    }

    @Test
    void parentActionChangesWorkingDirectoryToParent() throws Exception {
        connectUseGroupAndConsumeRootListing();

        controller.changeDirectory("/docs").get(5, TimeUnit.SECONDS);
        server.awaitRequest("DIR_LIST"); // consume the cd's own listing
        onEdt(() -> button("Parent (..)").doClick());

        awaitTrue(() -> "/".equals(controller.clientState().currentDirPath()),
                "Parent (..) must change the directory like the TUI's 'cd ..'");
        StubFileServer.Recorded listing = server.awaitRequest("DIR_LIST");
        assertEquals("/", listing.payload().path("path").asText());
    }

    @Test
    void refreshActionListsDirectoryWithoutChangingWorkingDirectory() throws Exception {
        connectUseGroupAndConsumeRootListing();

        controller.changeDirectory("/docs").get(5, TimeUnit.SECONDS);
        server.awaitRequest("DIR_LIST"); // consume the cd's own listing
        long before = countDirLists();
        onEdt(() -> button("Refresh (ls)").doClick());

        awaitTrue(() -> countDirLists() > before, "Refresh (ls) must list the current dir");
        assertEquals("/docs", controller.clientState().currentDirPath(),
                "ls must not change the working directory");
    }

    @Test
    void doubleClickOnDirectoryEntryChangesIntoIt() throws Exception {
        server.onRequest("DIR_LIST", (req, out) -> {
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", req.payload().path("groupId").asLong());
            resp.put("path", req.payload().path("path").asText("/"));
            resp.putArray("entries").addObject()
                    .put("name", "sub")
                    .put("isDir", true)
                    .put("size", 0L)
                    .put("modifiedAt", 1L)
                    .put("author", "alice");
            out.send(Envelope.ok(req.reqId(), resp));
        });
        connectUseGroupAndConsumeRootListing();
        awaitTrue(() -> dirTable().getRowCount() == 1, "dir table to show the 'sub' entry");

        JTable table = dirTable();
        onEdt(() -> {
            table.setRowSelectionInterval(0, 0);
            var rect = table.getCellRect(0, 0, true);
            table.dispatchEvent(new MouseEvent(table, MouseEvent.MOUSE_CLICKED,
                    System.currentTimeMillis(), 0, rect.x + 2, rect.y + 2, 2, false));
        });

        awaitTrue(() -> "/sub".equals(controller.clientState().currentDirPath()),
                "double-click on a folder must change into it");
        StubFileServer.Recorded listing = server.awaitRequest("DIR_LIST");
        assertEquals("/sub", listing.payload().path("path").asText());
    }

    // ------------------------------------------------------------------

    private void connectUseGroupAndConsumeRootListing() throws Exception {
        // Full real flow: Connect -> Login -> Use Group, each through its button so
        // the GUI's action states match what a user sees.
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
        awaitTrue(() -> button("Use Group").isEnabled() && groupsTable.getRowCount() == 1,
                "login to populate the groups table and enable group actions");
        onEdt(() -> {
            groupsTable.setRowSelectionInterval(0, 0);
            button("Use Group").doClick();
        });
        awaitTrue(() -> Long.valueOf(1L).equals(controller.clientState().activeGroupId()),
                "Use Group to activate group #1");
        server.awaitRequest("DIR_LIST"); // consume useGroup's root listing
    }

    private long countDirLists() {
        return server.receivedCount("DIR_LIST");
    }

    private JTextFieldFix pathField() {
        JComponent c = byName(gui, "pathField");
        return new JTextFieldFix(c);
    }

    private JTable dirTable() {
        return (JTable) byName(gui, "dirTable");
    }

    private JButton button(String label) {
        JButton found = findButton(gui, label);
        if (found == null) {
            throw new AssertionError("No button labeled '" + label + "'");
        }
        return found;
    }

    private static void onEdt(Runnable r) throws Exception {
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

    /** Keeps setText off the javax.swing.JTextField import clash in assertions. */
    private static final class JTextFieldFix {
        private final javax.swing.JTextField field;

        JTextFieldFix(JComponent c) {
            this.field = (javax.swing.JTextField) c;
        }

        void setText(String text) {
            field.setText(text);
        }
    }
}
