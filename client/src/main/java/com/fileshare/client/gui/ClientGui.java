package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.tui.ClientState;
import com.fileshare.client.transfer.TransferManager;
import com.fileshare.common.GuiFonts;

import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dialog;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Swing front-end for the File Sharing Client (Protocol v2). Mirrors every
 * function of the console TUI (commands 1-40 plus status/help/clear/quit) on
 * top of the shared, headless-tested {@link ClientController}.
 *
 * <p>All network and file I/O happens on the controller's background executor;
 * every UI mutation is marshalled onto the EDT. Mandatory TX/RX wire traces
 * keep streaming to the terminal console via WireLogger.
 */
public final class ClientGui extends JFrame {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final ClientController controller;

    // connection & auth
    private final JTextField hostField = new JTextField(14);
    private final JSpinner portSpinner = new JSpinner(new javax.swing.SpinnerNumberModel(9090, 1, 65535, 1));
    private final JTextField usernameField = new JTextField(10);
    private final JPasswordField passwordField = new JPasswordField(10);
    private final JTextField fullNameField = new JTextField(12);

    // notifications
    private final javax.swing.DefaultListModel<String> notificationModel = new javax.swing.DefaultListModel<>();
    private final JLabel lastEventIdLabel = new JLabel("lastEventId=0");

    // groups
    private final DefaultTableModel groupsModel = nonEditableModel(
            new Object[]{"ID", "NAME", "ROLE", "ADMIN", "DESCRIPTION"});
    private final JTable groupsTable = new JTable(groupsModel);
    private final javax.swing.JComboBox<String> groupFilterBox =
            new javax.swing.JComboBox<>(new String[]{"ALL", "MY_GROUPS"});
    /** Status filter for My Requests / My Invites, mirroring TUI '[status]' args. */
    private javax.swing.JComboBox<String> requestStatusBox;

    // files
    private final DefaultTableModel dirModel = nonEditableModel(
            new Object[]{"TYPE", "SIZE", "AUTHOR", "MODIFIED", "NAME"});
    private final JTable dirTable = new JTable(dirModel);
    private final JTextField pathField = new JTextField("/", 18);
    private final JProgressBar uploadProgress = new JProgressBar(0, 100);
    private final JProgressBar downloadProgress = new JProgressBar(0, 100);
    private final JLabel transferLabel = new JLabel("No active transfers");
    // Backpressure: chunk streams fire one progress callback per chunk; only
    // percent changes are worth an EDT repaint.
    private final java.util.concurrent.atomic.AtomicInteger lastUploadPercent =
            new java.util.concurrent.atomic.AtomicInteger(-1);
    private final java.util.concurrent.atomic.AtomicInteger lastDownloadPercent =
            new java.util.concurrent.atomic.AtomicInteger(-1);

    // status bar
    private final JLabel statusLabel = new JLabel(" ");

    private Action connectAction;
    private Action disconnectAction;
    private Action pingAction;
    private Action registerAction;
    private Action loginAction;
    private Action logoutAction;
    private Action passwdAction;
    private Action refreshGroupsAction;
    private Action useGroupAction;
    private Action refreshDirAction;
    private Action parentDirAction;
    private Action gotoDirAction;
    private Action uploadAction;
    private Action downloadAction;

    public ClientGui(ClientController controller, String defaultHost, int defaultPort) {
        super("File Sharing Client (GUI) | Protocol: v2 LTV over pure TCP");
        this.controller = controller;
        hostField.setText(defaultHost);
        portSpinner.setValue(defaultPort);

        // Stable component names for UI automation and assistive tooling.
        hostField.setName("hostField");
        portSpinner.setName("portSpinner");
        usernameField.setName("usernameField");
        passwordField.setName("passwordField");
        fullNameField.setName("fullNameField");
        pathField.setName("pathField");
        dirTable.setName("dirTable");
        groupsTable.setName("groupsTable");
        uploadProgress.setName("uploadProgress");
        downloadProgress.setName("downloadProgress");

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        setJMenuBar(buildMenuBar());
        add(buildTopPanel(), BorderLayout.NORTH);
        add(buildTabs(), BorderLayout.CENTER);
        add(buildStatusBar(), BorderLayout.SOUTH);

        controller.setUiListener(new ClientController.UiListener() {
            @Override
            public void onNotification(String eventName, String message) {
                runOnEdt(() -> {
                    notificationModel.addElement(message);
                    trimNotifications();
                    updateStatusLine();
                });
            }

            @Override
            public void onDisconnected(String reason) {
                runOnEdt(() -> {
                    notificationModel.addElement("[CLIENT] Disconnected from server (" + reason + ")");
                    trimNotifications();
                    clearTables();
                    updateStatusLine();
                });
            }

            @Override
            public void onCachesChanged() {
                runOnEdt(() -> {
                    refreshGroupsTableFromCache();
                    refreshDirTableFromCache();
                    updateStatusLine();
                });
            }
        });

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                controller.close();
            }
        });

        updateActionStates();
        updateStatusLine();
        pack();
        setSize(new Dimension(Math.max(getWidth(), 980), Math.max(getHeight(), 640)));
        setLocationRelativeTo(null);
    }

    // ------------------------------------------------------------------
    // UI construction
    // ------------------------------------------------------------------

    private JMenuBar buildMenuBar() {
        JMenuBar menuBar = new JMenuBar();
        JMenu fileMenu = new JMenu("File");
        JMenuItem quitItem = new JMenuItem("Quit");
        quitItem.addActionListener(e -> quit());
        fileMenu.add(quitItem);
        JMenu helpMenu = new JMenu("Help");
        JMenuItem referenceItem = new JMenuItem("Command Reference");
        referenceItem.addActionListener(e -> showCommandReference());
        helpMenu.add(referenceItem);
        menuBar.add(fileMenu);
        menuBar.add(helpMenu);
        return menuBar;
    }

    private JComponent buildTopPanel() {
        JPanel top = new JPanel(new GridBagLayout());
        top.setBorder(BorderFactory.createTitledBorder("Connection & Authentication"));

        connectAction = action("Connect", () -> onConnect());
        disconnectAction = action("Disconnect", () -> controller.disconnect()
                .handle(finishIgnoring("disconnect")));
        pingAction = action("Ping", () -> controller.ping()
                .thenAcceptAsync(env -> report(env, "HEARTBEAT_PING"), EDT)
                .exceptionally(fail("Ping failed")));
        registerAction = action("Register", () -> onRegister());
        loginAction = action("Login", () -> onLogin());
        logoutAction = action("Logout", () -> controller.logout()
                .thenAcceptAsync(env -> {
                    report(env, "AUTH_LOGOUT");
                    clearTables();
                    updateActionStates();
                }, EDT)
                .exceptionally(fail("Logout failed")));
        passwdAction = action("Change Password", () -> onChangePassword());

        int r = 0;
        addRow(top, r++, java.util.List.of(
                new JLabel("Host"), hostField,
                new JLabel("Port"), portSpinner,
                button(connectAction), button(disconnectAction), button(pingAction)));
        addRow(top, r++, java.util.List.of(
                new JLabel("User"), usernameField,
                new JLabel("Password"), passwordField,
                new JLabel("Full name"), fullNameField,
                button(registerAction), button(loginAction), button(logoutAction),
                button(passwdAction)));
        return top;
    }

    private JComponent buildTabs() {
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Groups", buildGroupsTab());
        tabs.addTab("Files", buildFilesTab());
        tabs.addTab("Notifications", buildNotificationsTab());
        return tabs;
    }

    private JComponent buildGroupsTab() {
        groupsTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        groupsTable.setAutoCreateRowSorter(true);
        GuiFonts.fitRowHeight(groupsTable);
        JScrollPane tableScroll = new JScrollPane(groupsTable);
        tableScroll.setPreferredSize(new Dimension(760, 300));

        refreshGroupsAction = action("Refresh List", () -> refreshGroups());
        useGroupAction = action("Use Group", () -> onUseSelectedGroup());

        JPanel east = new JPanel(new java.awt.GridLayout(0, 2, 4, 4));
        east.add(button(action("Create…", () -> onCreateGroup())));
        east.add(button(action("Update…", () -> onUpdateGroup())));
        east.add(button(action("Delete", () -> onDeleteGroup())));
        east.add(button(action("Join Request…", () -> onJoinRequest())));
        east.add(button(action("My Requests", () -> onMyJoinRequests(selectedRequestStatus()))));
        east.add(button(action("Cancel Request…", () -> onCancelJoinRequest())));
        east.add(button(action("Pending Requests…", () -> onPendingRequests())));
        east.add(button(action("Review Request…", () -> onReviewJoinRequest())));
        east.add(button(action("Members", () -> onGroupMembers())));
        east.add(button(action("Leave", () -> onLeaveGroup())));
        east.add(button(action("Kick Member…", () -> onKickMember())));
        east.add(button(action("Transfer Admin…", () -> onTransferAdmin())));
        east.add(button(action("Invite User…", () -> onInviteUser())));
        east.add(button(action("My Invites", () -> onMyInvites(selectedRequestStatus()))));
        east.add(button(action("Respond Invite…", () -> onRespondInvite())));
        east.add(button(action("Cancel Invite…", () -> onCancelInvite())));
        east.add(button(action("Group Invites…", () -> onGroupInvites())));

        JPanel south = new JPanel(new FlowLayout(FlowLayout.LEFT));
        south.add(new JLabel("Filter:"));
        south.add(groupFilterBox);
        south.add(new JLabel("My status:"));
        requestStatusBox = new javax.swing.JComboBox<>(
                new String[]{"(all)", "PENDING", "ACCEPTED", "REJECTED", "CANCELLED"});
        requestStatusBox.setName("requestStatusBox");
        south.add(requestStatusBox);
        south.add(button(refreshGroupsAction));
        south.add(button(useGroupAction));

        JPanel panel = new JPanel(new BorderLayout());
        panel.add(tableScroll, BorderLayout.CENTER);
        panel.add(south, BorderLayout.SOUTH);
        panel.add(east, BorderLayout.EAST);
        return panel;
    }

    private JComponent buildFilesTab() {
        dirTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        dirTable.setAutoCreateRowSorter(true);
        GuiFonts.fitRowHeight(dirTable);
        JScrollPane tableScroll = new JScrollPane(dirTable);
        tableScroll.setPreferredSize(new Dimension(700, 320));

        refreshDirAction = action("Refresh (ls)", () -> refreshDirectory(null));
        parentDirAction = action("Parent (..)", () -> navigateDirectory(".."));
        gotoDirAction = action("Go (cd)", () -> {
            String target = pathField.getText().trim();
            if (!target.isEmpty()) {
                navigateDirectory(target);
            }
        });

        dirTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2) {
                    return;
                }
                ClientState.CachedDirEntry entry = selectedDirEntry();
                if (entry != null && entry.isDir()) {
                    navigateDirectory(entry.name());
                }
            }
        });

        JPanel north = new JPanel(new FlowLayout(FlowLayout.LEFT));
        north.add(new JLabel("Path:"));
        north.add(pathField);
        north.add(button(gotoDirAction));
        north.add(button(parentDirAction));
        north.add(button(refreshDirAction));

        JPanel actions = new JPanel(new java.awt.GridLayout(0, 3, 4, 4));
        actions.add(button(action("Mkdir…", () -> onCreateDirectory())));
        actions.add(button(action("Info", () -> onEntryInfo())));
        actions.add(button(action("Rename…", () -> onRenameEntry())));
        actions.add(button(action("Move…", () -> onMoveEntry())));
        actions.add(button(action("Copy…", () -> onCopyEntry())));
        actions.add(button(action("Delete…", () -> onDeleteEntry())));
        actions.add(button(action("Search…", () -> onSearch())));
        uploadAction = action("Upload…", () -> onUpload());
        downloadAction = action("Download…", () -> onDownload());
        actions.add(button(uploadAction));
        actions.add(button(downloadAction));
        actions.add(button(action("Abort Download…", () -> onAbortDownload())));

        uploadProgress.setStringPainted(true);
        downloadProgress.setStringPainted(true);
        JPanel transfers = new JPanel(new GridBagLayout());
        transfers.setBorder(BorderFactory.createTitledBorder("Transfers"));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(2, 4, 2, 4);
        gc.gridy = 0;
        gc.gridx = 0;
        gc.anchor = GridBagConstraints.LINE_START;
        transfers.add(new JLabel("Upload:"), gc);
        gc.gridx = 1;
        gc.weightx = 1;
        gc.fill = GridBagConstraints.HORIZONTAL;
        transfers.add(uploadProgress, gc);
        gc.gridy = 1;
        gc.gridx = 0;
        gc.weightx = 0;
        gc.fill = GridBagConstraints.NONE;
        transfers.add(new JLabel("Download:"), gc);
        gc.gridx = 1;
        gc.weightx = 1;
        gc.fill = GridBagConstraints.HORIZONTAL;
        transfers.add(downloadProgress, gc);
        gc.gridy = 2;
        gc.gridx = 0;
        gc.gridwidth = 2;
        transfers.add(transferLabel, gc);

        JPanel south = new JPanel(new BorderLayout());
        south.add(transfers, BorderLayout.SOUTH);

        JPanel panel = new JPanel(new BorderLayout());
        panel.add(north, BorderLayout.NORTH);
        panel.add(tableScroll, BorderLayout.CENTER);
        panel.add(actions, BorderLayout.EAST);
        panel.add(south, BorderLayout.SOUTH);
        return panel;
    }

    private JComponent buildNotificationsTab() {
        JList<String> list = new JList<>(notificationModel);
        JScrollPane scroll = new JScrollPane(list);
        scroll.setPreferredSize(new Dimension(760, 340));

        JPanel south = new JPanel(new FlowLayout(FlowLayout.LEFT));
        south.add(button(action("Sync Now", () -> onSyncDialog())));
        south.add(button(action("Clear", () -> notificationModel.clear())));
        south.add(lastEventIdLabel);

        JPanel panel = new JPanel(new BorderLayout());
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(south, BorderLayout.SOUTH);
        return panel;
    }

    private JComponent buildStatusBar() {
        JPanel status = new JPanel(new FlowLayout(FlowLayout.LEFT));
        status.setBorder(BorderFactory.createLoweredBevelBorder());
        status.add(statusLabel);
        return status;
    }

    // ------------------------------------------------------------------
    // Connection & auth handlers
    // ------------------------------------------------------------------

    private void onConnect() {
        String host = hostField.getText().trim();
        int port = (Integer) portSpinner.getValue();
        controller.connect(host, port)
                .thenAcceptAsync(info -> {
                    notificationModel.add(0, "[CLIENT] Connected to " + info.host() + ":" + info.port()
                            + " (v2 negotiated, maxUploadBytes=" + info.maxUploadBytes() + ")");
                    trimNotifications();
                    updateActionStates();
                    updateStatusLine();
                }, EDT)
                .exceptionally(fail("Connect failed"));
    }

    private void onRegister() {
        String username = usernameField.getText().trim();
        char[] password = passwordField.getPassword();
        String fullName = fullNameField.getText().trim();
        controller.register(username, password, fullName)
                .thenAcceptAsync(env -> report(env, "AUTH_REGISTER"), EDT)
                .exceptionally(fail("Register failed"));
    }

    private void onLogin() {
        String username = usernameField.getText().trim();
        char[] password = passwordField.getPassword();
        setWait(downloadProgress, "Logging in…");
        controller.login(username, password)
                .whenCompleteAsync((info, error) -> resetTransferBar(downloadProgress), EDT)
                .thenAcceptAsync(info -> {
                    notificationModel.add(0, "[CLIENT] Logged in as " + info.username()
                            + " (id=" + info.userId() + "), synced " + info.syncedEvents()
                            + " missed event(s)");
                    trimNotifications();
                    updateActionStates();
                    updateStatusLine();
                    refreshGroups();
                }, EDT)
                .exceptionally(fail("Login failed"));
    }

    private void onChangePassword() {
        JPasswordField oldField = new JPasswordField();
        JPasswordField newField = new JPasswordField();
        Object[] form = {"Current password:", oldField, "New password (min 4 chars):", newField};
        int choice = JOptionPane.showConfirmDialog(this, form, "Change Password",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }
        char[] oldPw = oldField.getPassword();
        char[] newPw = newField.getPassword();
        controller.changePassword(oldPw, newPw)
                .thenAcceptAsync(env -> report(env, "AUTH_CHANGE_PASSWORD"), EDT)
                .exceptionally(fail("Change password failed"));
    }

    // ------------------------------------------------------------------
    // Groups handlers
    // ------------------------------------------------------------------

    private void refreshGroups() {
        String filter = (String) groupFilterBox.getSelectedItem();
        controller.listGroups(filter)
                .thenAcceptAsync(groups -> {
                    refreshGroupsTableFromCache();
                    if (groups.isEmpty()) {
                        notificationModel.add(0, "[CLIENT] Groups (" + filter + "): none");
                    } else {
                        notificationModel.add(0, "[CLIENT] Groups (" + filter + "): "
                                + groups.size() + " listed");
                    }
                    trimNotifications();
                }, EDT)
                .exceptionally(fail("Group list failed"));
    }

    private void onCreateGroup() {
        JTextField nameField = new JTextField();
        JTextField descField = new JTextField();
        Object[] form = {"Group name (3-64 chars):", nameField, "Description (optional):", descField};
        if (!confirmForm(form, "Create Group")) {
            return;
        }
        controller.createGroup(nameField.getText().trim(), descField.getText().trim())
                .thenAcceptAsync(env -> {
                    report(env, "GROUP_CREATE");
                    if (env.isOk()) {
                        refreshGroups();
                    }
                }, EDT)
                .exceptionally(fail("Group create failed"));
    }

    private void onUpdateGroup() {
        Long gid = selectedGroupId();
        if (gid == null) {
            return;
        }
        JTextField nameField = new JTextField();
        JTextField descField = new JTextField();
        Object[] form = {"Group ID:", prefilled(Long.toString(gid), false),
                "New group name (blank to keep):", nameField,
                "New description (blank to keep):", descField};
        if (!confirmForm(form, "Update Group #" + gid)) {
            return;
        }
        String name = nameField.getText().trim();
        String desc = descField.getText().trim();
        controller.updateGroup(gid, name.isEmpty() ? null : name, desc.isEmpty() ? null : desc)
                .thenAcceptAsync(env -> {
                    report(env, "GROUP_UPDATE");
                    if (env.isOk()) {
                        refreshGroups();
                    }
                }, EDT)
                .exceptionally(fail("Group update failed"));
    }

    private void onDeleteGroup() {
        Long gid = selectedGroupId();
        if (gid == null) {
            return;
        }
        if (JOptionPane.showConfirmDialog(this, "Delete group #" + gid + "?",
                "Confirm Delete", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }
        controller.deleteGroup(gid)
                .thenAcceptAsync(env -> {
                    report(env, "GROUP_DELETE");
                    if (env.isOk()) {
                        refreshGroups();
                        refreshGroupsTableFromCache();
                    }
                }, EDT)
                .exceptionally(fail("Group delete failed"));
    }

    private void onJoinRequest() {
        Long gid = selectedGroupId();
        if (gid == null) {
            return;
        }
        JTextField msgField = new JTextField();
        Object[] form = {"Group ID:", prefilled(Long.toString(gid), false),
                "Join message (optional):", msgField};
        if (!confirmForm(form, "Join Group #" + gid)) {
            return;
        }
        controller.requestJoin(gid, msgField.getText())
                .thenAcceptAsync(env -> report(env, "GROUP_JOIN_REQ"), EDT)
                .exceptionally(fail("Join request failed"));
    }

    private void onMyJoinRequests(String status) {
        controller.myJoinRequests(status)
                .thenAcceptAsync(env -> showTable(env, "GROUP_JOIN_MINE", "My Join Requests",
                        new String[]{"REQ_ID", "GROUP_ID", "GROUP_NAME", "STATUS", "MESSAGE"},
                        "requests", r -> new Object[]{
                                r.path("joinRequestId").asLong(),
                                r.path("groupId").asLong(),
                                r.path("groupName").asText(),
                                r.path("status").asText(),
                                r.path("message").asText()}), EDT)
                .exceptionally(fail("Join request list failed"));
    }

    private void onCancelJoinRequest() {
        String raw = JOptionPane.showInputDialog(this, "Join request ID to cancel:");
        Long id = parsePositiveId(raw);
        if (id == null) {
            return;
        }
        controller.cancelJoinRequest(id)
                .thenAcceptAsync(env -> report(env, "GROUP_JOIN_CANCEL"), EDT)
                .exceptionally(fail("Cancel join request failed"));
    }

    private void onPendingRequests() {
        Long gid = selectedGroupId();
        JTextField gidField = new JTextField(gid == null ? "" : Long.toString(gid));
        JTextField statusField = new JTextField();
        Object[] form = {"Group ID:", gidField, "Status filter (blank = all):", statusField};
        if (!confirmForm(form, "Pending Join Requests")) {
            return;
        }
        Long parsed = parsePositiveId(gidField.getText());
        if (parsed == null) {
            return;
        }
        String status = statusField.getText().trim();
        controller.pendingJoinRequests(parsed, status.isEmpty() ? null : status)
                .thenAcceptAsync(env -> showTable(env, "GROUP_JOIN_LIST",
                        "Join Requests for Group #" + parsed,
                        new String[]{"REQ_ID", "USER_ID", "USERNAME", "FULL_NAME", "STATUS", "MESSAGE"},
                        "requests", r -> new Object[]{
                                r.path("joinRequestId").asLong(),
                                r.path("userId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
                                r.path("status").asText(),
                                r.path("message").asText()}), EDT)
                .exceptionally(fail("Pending join request list failed"));
    }

    private void onReviewJoinRequest() {
        String raw = JOptionPane.showInputDialog(this, "Join request ID:");
        Long id = parsePositiveId(raw);
        if (id == null) {
            return;
        }
        String decision = chooseDecision("Review Join Request #" + id);
        if (decision == null) {
            return;
        }
        controller.reviewJoinRequest(id, decision)
                .thenAcceptAsync(env -> report(env, "GROUP_JOIN_REVIEW"), EDT)
                .exceptionally(fail("Join request review failed"));
    }

    private void onGroupMembers() {
        Long gid = selectedGroupId();
        if (gid == null) {
            return;
        }
        controller.groupMembers(gid)
                .thenAcceptAsync(env -> showTable(env, "GROUP_MEMBERS",
                        "Group #" + gid + " Members",
                        new String[]{"USER_ID", "USERNAME", "FULL_NAME", "ROLE"},
                        "members", r -> new Object[]{
                                r.path("userId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
                                r.path("role").asText()}), EDT)
                .exceptionally(fail("Member list failed"));
    }

    private void onLeaveGroup() {
        Long gid = selectedGroupId();
        if (gid == null) {
            return;
        }
        if (JOptionPane.showConfirmDialog(this, "Leave group #" + gid + "?",
                "Confirm Leave", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }
        controller.leaveGroup(gid)
                .thenAcceptAsync(env -> {
                    report(env, "GROUP_LEAVE");
                    if (env.isOk()) {
                        refreshGroupsTableFromCache();
                        refreshDirTableFromCache();
                        updateActionStates();
                        updateStatusLine();
                    }
                }, EDT)
                .exceptionally(fail("Leave group failed"));
    }

    private void onKickMember() {
        Long gid = selectedGroupId();
        JTextField gidField = new JTextField(gid == null ? "" : Long.toString(gid));
        JTextField uidField = new JTextField();
        Object[] form = {"Group ID:", gidField, "Target User ID to kick:", uidField};
        if (!confirmForm(form, "Kick Member")) {
            return;
        }
        Long parsedGid = parsePositiveId(gidField.getText());
        Long uid = parsePositiveId(uidField.getText());
        if (parsedGid == null || uid == null) {
            return;
        }
        controller.kickMember(parsedGid, uid)
                .thenAcceptAsync(env -> report(env, "GROUP_KICK"), EDT)
                .exceptionally(fail("Kick failed"));
    }

    private void onTransferAdmin() {
        Long gid = selectedGroupId();
        JTextField gidField = new JTextField(gid == null ? "" : Long.toString(gid));
        JTextField uidField = new JTextField();
        Object[] form = {"Group ID:", gidField, "Target Member User ID:", uidField};
        if (!confirmForm(form, "Transfer Admin")) {
            return;
        }
        Long parsedGid = parsePositiveId(gidField.getText());
        Long uid = parsePositiveId(uidField.getText());
        if (parsedGid == null || uid == null) {
            return;
        }
        controller.transferAdmin(parsedGid, uid)
                .thenAcceptAsync(env -> {
                    report(env, "GROUP_TRANSFER_ADMIN");
                    if (env.isOk()) {
                        refreshGroups();
                    }
                }, EDT)
                .exceptionally(fail("Transfer admin failed"));
    }

    private void onUseSelectedGroup() {
        Long gid = selectedGroupId();
        if (gid == null) {
            return;
        }
        controller.useGroup(gid)
                .thenAcceptAsync(listing -> {
                    updateDirTable(listing);
                    updateActionStates();
                    updateStatusLine();
                    notificationModel.add(0, "[CLIENT] Now using group #" + listing.groupId());
                    trimNotifications();
                }, EDT)
                .exceptionally(fail("Use group failed"));
    }

    // ------------------------------------------------------------------
    // Invites handlers
    // ------------------------------------------------------------------

    private void onInviteUser() {
        Long gid = selectedGroupId();
        JTextField gidField = new JTextField(gid == null ? "" : Long.toString(gid));
        JTextField userField = new JTextField();
        JTextField msgField = new JTextField();
        Object[] form = {"Group ID:", gidField, "Username to invite:", userField,
                "Invite message (optional):", msgField};
        if (!confirmForm(form, "Invite User")) {
            return;
        }
        Long parsedGid = parsePositiveId(gidField.getText());
        String username = userField.getText().trim();
        if (parsedGid == null || username.isEmpty()) {
            return;
        }
        controller.inviteUser(parsedGid, username, msgField.getText())
                .thenAcceptAsync(env -> report(env, "GROUP_INVITE"), EDT)
                .exceptionally(fail("Invite failed"));
    }

    private void onMyInvites(String status) {
        controller.myInvites(status)
                .thenAcceptAsync(env -> showTable(env, "GROUP_INVITE_MINE", "My Invites",
                        new String[]{"INVITE_ID", "GROUP_ID", "GROUP_NAME", "MESSAGE", "STATUS",
                                "CREATED", "RESPONDED"},
                        "invites", r -> new Object[]{
                                r.path("inviteId").asLong(),
                                r.path("groupId").asLong(),
                                r.path("groupName").asText(),
                                r.path("message").asText(),
                                r.path("status").asText(),
                                formatTimestamp(r.path("createdAt").asLong(0L)),
                                formatTimestampOrNull(r.path("respondedAt"))}), EDT)
                .exceptionally(fail("Invite list failed"));
    }

    private void onRespondInvite() {
        String raw = JOptionPane.showInputDialog(this, "Invite ID:");
        Long id = parsePositiveId(raw);
        if (id == null) {
            return;
        }
        String decision = chooseDecision("Respond to Invite #" + id);
        if (decision == null) {
            return;
        }
        controller.respondInvite(id, decision)
                .thenAcceptAsync(env -> report(env, "GROUP_INVITE_RESPOND"), EDT)
                .exceptionally(fail("Invite respond failed"));
    }

    private void onCancelInvite() {
        String raw = JOptionPane.showInputDialog(this, "Invite ID to cancel:");
        Long id = parsePositiveId(raw);
        if (id == null) {
            return;
        }
        controller.cancelInvite(id)
                .thenAcceptAsync(env -> report(env, "GROUP_INVITE_CANCEL"), EDT)
                .exceptionally(fail("Invite cancel failed"));
    }

    private void onGroupInvites() {
        Long gid = selectedGroupId();
        JTextField gidField = new JTextField(gid == null ? "" : Long.toString(gid));
        JTextField statusField = new JTextField();
        Object[] form = {"Group ID:", gidField, "Status filter (blank = all):", statusField};
        if (!confirmForm(form, "Group Invites")) {
            return;
        }
        Long parsedGid = parsePositiveId(gidField.getText());
        if (parsedGid == null) {
            return;
        }
        String status = statusField.getText().trim();
        controller.groupInvites(parsedGid, status.isEmpty() ? null : status)
                .thenAcceptAsync(env -> showTable(env, "GROUP_INVITE_LIST",
                        "Invites for Group #" + parsedGid,
                        new String[]{"INVITE_ID", "USER_ID", "USERNAME", "FULL_NAME", "MESSAGE",
                                "STATUS", "CREATED", "RESPONDED"},
                        "invites", r -> new Object[]{
                                r.path("inviteId").asLong(),
                                r.path("inviteeUserId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
                                r.path("message").asText(),
                                r.path("status").asText(),
                                formatTimestamp(r.path("createdAt").asLong(0L)),
                                formatTimestampOrNull(r.path("respondedAt"))}), EDT)
                .exceptionally(fail("Group invite list failed"));
    }

    // ------------------------------------------------------------------
    // Files handlers
    // ------------------------------------------------------------------

    private void refreshDirectory(String rawTarget) {
        controller.listDirectory(rawTarget)
                .thenAcceptAsync(this::updateDirTable, EDT)
                .exceptionally(fail("Directory listing failed"));
    }

    /**
     * Changes the working directory (TUI {@code cd} semantics): the controller's
     * {@code currentDirPath} moves to the entered folder so relative uploads,
     * downloads and selections afterwards address that folder.
     */
    private void navigateDirectory(String rawTarget) {
        controller.changeDirectory(rawTarget)
                .thenAcceptAsync(this::updateDirTable, EDT)
                .exceptionally(fail("Directory change failed"));
    }

    private void updateDirTable(ClientController.DirListing listing) {
        dirModel.setRowCount(0);
        pathField.setText(listing.path());
        for (ClientState.CachedDirEntry e : listing.entries()) {
            dirModel.addRow(new Object[]{
                    e.isDir() ? "[DIR]" : "[FILE]",
                    e.isDir() ? "-" : TuiFormat.bytes(e.size()),
                    e.author(),
                    TIME_FMT.format(Instant.ofEpochMilli(e.modifiedAt())),
                    e.name()});
        }
        updateStatusLine();
    }

    private void onCreateDirectory() {
        JTextField pathField2 = new JTextField();
        JCheckBox parentsBox = new JCheckBox("Create missing parents");
        Object[] form = {"New folder path (relative or /absolute):", pathField2, parentsBox};
        if (!confirmForm(form, "Create Folder")) {
            return;
        }
        String raw = pathField2.getText().trim();
        if (raw.isEmpty()) {
            return;
        }
        controller.createDirectory(raw, parentsBox.isSelected())
                .thenAcceptAsync(env -> {
                    report(env, "DIR_CREATE");
                    if (env.isOk()) {
                        refreshDirectory(null);
                    }
                }, EDT)
                .exceptionally(fail("Create folder failed"));
    }

    private void onEntryInfo() {
        String raw = selectedEntryPath();
        JTextField pathInput = new JTextField(raw == null ? "" : raw);
        Object[] form = {"Entry path:", pathInput};
        if (!confirmForm(form, "Entry Info")) {
            return;
        }
        String value = pathInput.getText().trim();
        if (value.isEmpty()) {
            return;
        }
        controller.entryInfo(value)
                .thenAcceptAsync(env -> {
                    if (!env.isOk() || env.payload() == null) {
                        report(env, "ENTRY_INFO");
                        return;
                    }
                    JsonNode p = env.payload();
                    boolean isDir = p.path("isDir").asBoolean();
                    long size = p.path("size").asLong();
                    String sizeText = isDir ? size + " bytes" : TuiFormat.bytes(size) + " (" + size + " bytes)";
                    JTextArea area = new JTextArea(String.format(
                            "Type     : %s%nSize     : %s%nSHA-256  : %s%nAuthor   : %s%nModified : %s",
                            isDir ? "DIR" : "FILE",
                            sizeText,
                            p.path("sha256").asText(""),
                            p.path("author").asText(),
                            TIME_FMT.format(Instant.ofEpochMilli(p.path("modifiedAt").asLong()))));
                    area.setEditable(false);
                    area.setBackground(null);
                    JOptionPane.showMessageDialog(this, new JScrollPane(area),
                            "Entry Info: " + p.path("path").asText(), JOptionPane.INFORMATION_MESSAGE);
                }, EDT)
                .exceptionally(fail("Entry info failed"));
    }

    private void onRenameEntry() {
        String selected = selectedEntryPath();
        JTextField pathInput = new JTextField(selected == null ? "" : selected);
        JTextField nameInput = new JTextField();
        Object[] form = {"Entry path:", pathInput, "New entry name:", nameInput};
        if (!confirmForm(form, "Rename Entry")) {
            return;
        }
        String raw = pathInput.getText().trim();
        String newName = nameInput.getText().trim();
        if (raw.isEmpty() || newName.isEmpty()) {
            return;
        }
        controller.renameEntry(raw, newName)
                .thenAcceptAsync(env -> {
                    report(env, "ENTRY_RENAME");
                    if (env.isOk()) {
                        refreshDirectory(null);
                    }
                }, EDT)
                .exceptionally(fail("Rename failed"));
    }

    private void onMoveEntry() {
        String selected = selectedEntryPath();
        JTextField pathInput = new JTextField(selected == null ? "" : selected);
        JTextField destInput = new JTextField();
        Object[] form = {"Source entry path:", pathInput, "Destination full path:", destInput};
        if (!confirmForm(form, "Move Entry")) {
            return;
        }
        String raw = pathInput.getText().trim();
        String dest = destInput.getText().trim();
        if (raw.isEmpty() || dest.isEmpty()) {
            return;
        }
        controller.moveEntry(raw, dest)
                .thenAcceptAsync(env -> {
                    report(env, "ENTRY_MOVE");
                    if (env.isOk()) {
                        refreshDirectory(null);
                    }
                }, EDT)
                .exceptionally(fail("Move failed"));
    }

    private void onCopyEntry() {
        String selected = selectedEntryPath();
        JTextField pathInput = new JTextField(selected == null ? "" : selected);
        JTextField destInput = new JTextField();
        Object[] form = {"Source entry path:", pathInput, "Destination full path:", destInput};
        if (!confirmForm(form, "Copy Entry")) {
            return;
        }
        String raw = pathInput.getText().trim();
        String dest = destInput.getText().trim();
        if (raw.isEmpty() || dest.isEmpty()) {
            return;
        }
        controller.copyEntry(raw, dest)
                .thenAcceptAsync(env -> {
                    report(env, "ENTRY_COPY");
                    if (env.isOk()) {
                        refreshDirectory(null);
                    }
                }, EDT)
                .exceptionally(fail("Copy failed"));
    }

    private void onDeleteEntry() {
        String selected = selectedEntryPath();
        JTextField pathInput = new JTextField(selected == null ? "" : selected);
        JCheckBox recursiveBox = new JCheckBox("Recursive (for non-empty folders)");
        Object[] form = {"Entry path to delete:", pathInput, recursiveBox};
        if (!confirmForm(form, "Delete Entry")) {
            return;
        }
        String raw = pathInput.getText().trim();
        if (raw.isEmpty()) {
            return;
        }
        controller.deleteEntry(raw, recursiveBox.isSelected())
                .thenAcceptAsync(env -> {
                    report(env, "ENTRY_DELETE");
                    if (env.isOk()) {
                        refreshDirectory(null);
                    }
                }, EDT)
                .exceptionally(fail("Delete failed"));
    }

    private void onSearch() {
        JTextField queryField = new JTextField();
        JTextField gidField = new JTextField();
        JTextField typeField = new JTextField();
        JTextField authorField = new JTextField();
        Object[] form = {
                "Search query (blank to omit):", queryField,
                "Group ID (blank for all my groups):", gidField,
                "Type [ALL|FILE|DIR, default ALL]:", typeField,
                "Author username (blank to omit):", authorField};
        if (!confirmForm(form, "Search")) {
            return;
        }
        Long gid = gidField.getText().isBlank() ? null : parsePositiveId(gidField.getText());
        if (!gidField.getText().isBlank() && gid == null) {
            return;
        }
        controller.search(
                        blankToNull(queryField.getText()),
                        gid,
                        blankToNull(typeField.getText()),
                        blankToNull(authorField.getText()))
                .thenAcceptAsync(env -> showTable(env, "FILE_SEARCH", "Search Matches",
                        new String[]{"GID", "GROUP", "TYPE", "SIZE", "AUTHOR", "PATH"},
                        "matches", r -> new Object[]{
                                r.path("groupId").asLong(),
                                r.path("groupName").asText(),
                                r.path("isDir").asBoolean() ? "[DIR]" : "[FILE]",
                                r.path("isDir").asBoolean() ? "-" : TuiFormat.bytes(r.path("size").asLong()),
                                r.path("author").asText(),
                                r.path("path").asText()}), EDT)
                .exceptionally(fail("Search failed"));
    }

    private void onUpload() {
        Long activeGroup = controller.clientState().activeGroupId();
        if (activeGroup == null) {
            warn("No active group selected. Use a group first.");
            return;
        }
        JFileChooser chooser = new JFileChooser();
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path local = chooser.getSelectedFile().toPath();
        String defaultRemote = local.getFileName().toString();
        String remote = (String) JOptionPane.showInputDialog(this,
                "Remote path in group #" + activeGroup + " (Enter = current dir + filename):",
                "Upload " + local.getFileName(), JOptionPane.PLAIN_MESSAGE, null, null, defaultRemote);
        if (remote == null) {
            return;
        }
        JCheckBox overwriteBox = new JCheckBox("Overwrite existing file (if Admin)");
        if (JOptionPane.showConfirmDialog(this, overwriteBox, "Overwrite?",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
            return;
        }
        setWait(uploadProgress, "Uploading " + local.getFileName() + "…");
        lastUploadPercent.set(-1);
        controller.uploadFile(local, remote.trim(), overwriteBox.isSelected(), (sent, total) -> {
            if (!progressPercentChanged(lastUploadPercent, sent, total)) {
                return;
            }
            runOnEdt(() -> setProgress(uploadProgress, sent, total,
                    "Uploading " + local.getFileName()));
        })
                .thenAcceptAsync(res -> {
                    if (res.ok()) {
                        notificationModel.add(0, String.format(
                                "[CLIENT] UPLOAD OK (%.2f ms) path=%s size=%s chunks=%d overwritten=%s sha256=%s",
                                res.elapsedMs(), res.remotePath(), TuiFormat.bytes(res.size()),
                                res.chunksSent(), res.overwritten(), res.sha256()));
                        trimNotifications();
                        refreshDirectory(null);
                    } else {
                        notificationModel.add(0, String.format(
                                "[CLIENT] UPLOAD ERROR (%.2f ms) code=%s message=%s",
                                res.elapsedMs(), res.errorCode(), res.errorMessage()));
                        trimNotifications();
                    }
                    resetTransferBar(uploadProgress);
                }, EDT)
                .exceptionally(fail("Upload failed"));
    }

    private void onDownload() {
        Long activeGroup = controller.clientState().activeGroupId();
        if (activeGroup == null) {
            warn("No active group selected. Use a group first.");
            return;
        }
        String selected = selectedEntryPath();
        String remote = (String) JOptionPane.showInputDialog(this,
                "Remote file path in group #" + activeGroup + ":",
                "Download", JOptionPane.PLAIN_MESSAGE, null, null,
                selected != null && !selected.endsWith("/") ? selected : "");
        if (remote == null || remote.isBlank()) {
            return;
        }
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Save download as…");
        String suggestedName = downloadFileNameSuggestion(
                controller.resolvePath(remote.trim(), false));
        if (suggestedName != null) {
            chooser.setSelectedFile(new java.io.File(suggestedName));
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path dest = chooser.getSelectedFile().toPath();
        setWait(downloadProgress, "Downloading " + remote.trim() + "…");
        lastDownloadPercent.set(-1);
        controller.downloadFile(remote.trim(), dest, (received, total) -> {
            if (!progressPercentChanged(lastDownloadPercent, received, total)) {
                return;
            }
            runOnEdt(() -> setProgress(downloadProgress, received, total,
                    "Downloading " + remote.trim()));
        })
                .thenAcceptAsync(res -> {
                    if (res.ok()) {
                        notificationModel.add(0, String.format(
                                "[CLIENT] DOWNLOAD VERIFIED OK (%.2f ms) saved=%s size=%s resumedFrom=%d chunks=%d sha256=%s",
                                res.elapsedMs(), res.localFile(), TuiFormat.bytes(res.size()),
                                res.resumedFromOffset(), res.chunksReceived(), res.sha256()));
                        trimNotifications();
                    } else {
                        notificationModel.add(0, String.format(
                                "[CLIENT] DOWNLOAD ERROR (%.2f ms) code=%s message=%s",
                                res.elapsedMs(), res.errorCode(), res.errorMessage()));
                        trimNotifications();
                    }
                    resetTransferBar(downloadProgress);
                }, EDT)
                .exceptionally(fail("Download failed"));
    }

    private void onAbortDownload() {
        UUID last = controller.lastDownloadTransferId();
        String defaultValue = last != null ? last.toString() : "";
        String raw = (String) JOptionPane.showInputDialog(this,
                "Transfer UUID to abort (blank field = latest download):",
                "Abort Download", JOptionPane.PLAIN_MESSAGE, null, null, defaultValue);
        if (raw == null || raw.isBlank()) {
            return;
        }
        final UUID transferId;
        try {
            transferId = UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            warn("Invalid transferId UUID: " + raw);
            return;
        }
        controller.abortDownload(transferId)
                .thenAcceptAsync(env -> report(env, "FILE_DOWNLOAD_ABORT"), EDT)
                .exceptionally(fail("Download abort failed"));
    }

    private void onSyncDialog() {
        long lastEventId = controller.clientState().lastEventId();
        JTextField afterField = new JTextField(Long.toString(lastEventId), 8);
        JTextField limitField = new JTextField("100", 6);
        Object[] form = {
                "After event ID (>= 0):", afterField,
                "Limit (1-500):", limitField};
        if (!confirmForm(form, "Sync Events")) {
            return;
        }
        long afterId;
        int limit;
        try {
            afterId = Long.parseLong(afterField.getText().trim());
        } catch (NumberFormatException e) {
            warn("Invalid afterEventId: " + afterField.getText().trim());
            return;
        }
        if (afterId < 0) {
            warn("afterEventId must be >= 0.");
            return;
        }
        try {
            limit = Integer.parseInt(limitField.getText().trim());
        } catch (NumberFormatException e) {
            warn("Invalid limit: " + limitField.getText().trim());
            return;
        }
        if (limit < 1 || limit > 500) {
            warn("limit must be between 1 and 500.");
            return;
        }
        runSync(afterId, limit);
    }

    /**
     * Runs EVENT_SYNC with explicit TUI {@code sync [afterId] [limit]} parameters.
     */
    void runSync(long afterId, int limit) {
        controller.syncFrom(afterId, limit)
                .thenAcceptAsync(applied -> {
                    notificationModel.add(0, "[CLIENT] EVENT_SYNC complete (synced=" + applied
                            + ", lastEventId=" + controller.clientState().lastEventId() + ")");
                    trimNotifications();
                    updateStatusLine();
                }, EDT)
                .exceptionally(fail("Event sync failed"));
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static final java.util.concurrent.Executor EDT = SwingUtilities::invokeLater;

    private void quit() {
        controller.close();
        dispose();
    }

    private static void runOnEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) {
            r.run();
        } else {
            SwingUtilities.invokeLater(r);
        }
    }

    private static DefaultTableModel nonEditableModel(Object[] columns) {
        return new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
    }

    private JButton button(Action a) {
        JButton b = new JButton(a);
        b.setMargin(new Insets(2, 6, 2, 6));
        return b;
    }

    private Action action(String name, Runnable handler) {
        return new AbstractAction(name) {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                handler.run();
            }
        };
    }

    private void addRow(JPanel panel, int row, List<JComponent> cells) {
        GridBagConstraints gc = new GridBagConstraints();
        gc.gridx = 0;
        gc.gridy = row;
        gc.insets = new Insets(2, 4, 2, 4);
        gc.anchor = GridBagConstraints.LINE_START;
        for (JComponent cell : cells) {
            panel.add(cell, gc);
            gc.gridx++;
        }
    }

    private void report(Envelope env, String cmd) {
        if (env.isOk()) {
            notificationModel.add(0, "[CLIENT] " + cmd + " OK payload=" + env.payload());
        } else {
            notificationModel.add(0, "[CLIENT] " + cmd + " ERROR code=" + env.error().code()
                    + " message=" + env.error().message());
        }
        trimNotifications();
        updateStatusLine();
    }

    private <T> java.util.function.Function<Throwable, T> fail(String prefix) {
        return t -> {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            runOnEdt(() -> {
                notificationModel.add(0, "[CLIENT ERROR] " + prefix + ": " + cause.getMessage());
                trimNotifications();
            });
            return null;
        };
    }

    private java.util.function.BiFunction<Object, Throwable, Void> finishIgnoring(String op) {
        return (v, t) -> {
            runOnEdt(() -> {
            if (t != null) {
                notificationModel.add(0, "[CLIENT ERROR] " + op + " failed: " + t.getMessage());
            } else {
                notificationModel.add(0, "[CLIENT] Disconnected.");
            }
            trimNotifications();
            clearTables();
            updateActionStates();
            updateStatusLine();
            });
            return null;
        };
    }

    private void trimNotifications() {
        while (notificationModel.size() > 200) {
            notificationModel.removeElementAt(notificationModel.size() - 1);
        }
    }

    private void clearTables() {
        groupsModel.setRowCount(0);
        dirModel.setRowCount(0);
    }

    private void refreshGroupsTableFromCache() {
        List<ClientState.CachedGroup> groups = controller.clientState().cachedGroups();
        groupsModel.setRowCount(0);
        for (ClientState.CachedGroup g : groups) {
            groupsModel.addRow(new Object[]{g.groupId(), g.name(), g.role(), g.adminName(), g.description()});
        }
    }

    private void refreshDirTableFromCache() {
        ClientState state = controller.clientState();
        Long gid = state.activeGroupId();
        if (gid == null) {
            dirModel.setRowCount(0);
            pathField.setText("/");
            return;
        }
        List<ClientState.CachedDirEntry> cached = state.cachedDirectory(gid, state.currentDirPath());
        if (cached == null) {
            return;
        }
        dirModel.setRowCount(0);
        pathField.setText(state.currentDirPath());
        for (ClientState.CachedDirEntry e : cached) {
            dirModel.addRow(new Object[]{
                    e.isDir() ? "[DIR]" : "[FILE]",
                    e.isDir() ? "-" : TuiFormat.bytes(e.size()),
                    e.author(),
                    TIME_FMT.format(Instant.ofEpochMilli(e.modifiedAt())),
                    e.name()});
        }
    }

    private void updateActionStates() {
        boolean connected = controller.connection().isConnected();
        boolean authenticated = connected && controller.clientState().isAuthenticated();
        boolean activeGroup = authenticated && controller.clientState().activeGroupId() != null;

        connectAction.setEnabled(!connected);
        disconnectAction.setEnabled(connected);
        pingAction.setEnabled(connected);
        registerAction.setEnabled(connected);
        loginAction.setEnabled(connected);
        logoutAction.setEnabled(authenticated);
        passwdAction.setEnabled(authenticated);
        refreshGroupsAction.setEnabled(authenticated);
        useGroupAction.setEnabled(authenticated);
        refreshDirAction.setEnabled(activeGroup);
        parentDirAction.setEnabled(activeGroup);
        gotoDirAction.setEnabled(activeGroup);
        uploadAction.setEnabled(activeGroup);
        downloadAction.setEnabled(activeGroup);
    }

    private void updateStatusLine() {
        ClientState state = controller.clientState();
        StringBuilder sb = new StringBuilder("[State: ");
        var connState = controller.connection().state();
        sb.append(connState);
        if (connState != com.fileshare.client.net.ConnectionState.DISCONNECTED) {
            sb.append(' ').append(controller.connection().host())
                    .append(':').append(controller.connection().port());
            if (state.isAuthenticated()) {
                sb.append(" | user=").append(state.username())
                        .append(" (id=").append(state.userId()).append(')');
            } else {
                sb.append(" | guest");
            }
            if (state.activeGroupId() != null) {
                sb.append(" | group=#").append(state.activeGroupId())
                        .append(" dir=").append(state.currentDirPath());
            }
        }
        sb.append(" ]");
        lastEventIdLabel.setText("lastEventId=" + state.lastEventId()
                + " | Cached Groups=" + state.cachedGroups().size());
        statusLabel.setText(sb.toString());
    }

    private void setWait(JProgressBar bar, String text) {
        bar.setIndeterminate(true);
        bar.setString(text);
    }

    private void resetTransferBar(JProgressBar bar) {
        bar.setIndeterminate(false);
        bar.setValue(0);
        bar.setString("");
    }

    /**
     * Coalesces progress callbacks so the EDT is repainted only when the shown
     * percentage actually changes; the completion handler resets the bar
     * unconditionally regardless of this gate.
     */
    boolean progressPercentChanged(java.util.concurrent.atomic.AtomicInteger lastPostedPercent,
                                   long transferred, long total) {
        int percent = total <= 0 ? 100 : (int) Math.min(100L, transferred * 100L / total);
        return lastPostedPercent.getAndSet(percent) != percent;
    }

    private void setProgress(JProgressBar bar, long transferred, long total, String label) {
        bar.setIndeterminate(false);
        int pct = total <= 0 ? 100 : (int) Math.min(100L, transferred * 100L / total);
        bar.setValue(pct);
        bar.setString(label + " " + pct + "% (" + TuiFormat.bytes(transferred)
                + " / " + TuiFormat.bytes(total) + ")");
    }

    private Long selectedGroupId() {
        int row = groupsTable.getSelectedRow();
        if (row < 0) {
            warn("Select a group in the table first (or type an ID in the dialog).");
            return null;
        }
        return ((Number) groupsModel.getValueAt(groupsTable.convertRowIndexToModel(row), 0)).longValue();
    }

    private String selectedEntryPath() {
        int row = dirTable.getSelectedRow();
        if (row < 0) {
            return null;
        }
        String name = String.valueOf(dirModel.getValueAt(dirTable.convertRowIndexToModel(row), 4));
        boolean isDir = "[DIR]".equals(dirModel.getValueAt(dirTable.convertRowIndexToModel(row), 0));
        String base = name.startsWith("/") ? name : controller.clientState().currentDirPath();
        return (base.endsWith("/") ? base : base + "/") + name;
    }

    private ClientState.CachedDirEntry selectedDirEntry() {
        int row = dirTable.getSelectedRow();
        if (row < 0) {
            return null;
        }
        int modelRow = dirTable.convertRowIndexToModel(row);
        String name = String.valueOf(dirModel.getValueAt(modelRow, 4));
        boolean isDir = "[DIR]".equals(dirModel.getValueAt(modelRow, 0));
        return new ClientState.CachedDirEntry(name, isDir, 0L, 0L, "");
    }

    /**
     * Suggests a local save-file name from a resolved remote path, or {@code null}
     * when the target has no filename component (root, trailing slash, blank) —
     * callers must skip the chooser prefill instead of crashing.
     */
    static String downloadFileNameSuggestion(String resolvedRemotePath) {
        if (resolvedRemotePath == null || resolvedRemotePath.isBlank()) {
            return null;
        }
        Path fileName = Path.of(resolvedRemotePath).getFileName();
        return fileName == null ? null : fileName.toString();
    }

    private static Long parsePositiveId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long id = Long.parseLong(raw.trim());
            if (id <= 0) {
                JOptionPane.showMessageDialog(null, "ID must be positive.",
                        "Invalid ID", JOptionPane.ERROR_MESSAGE);
                return null;
            }
            return id;
        } catch (NumberFormatException e) {
            JOptionPane.showMessageDialog(null, "Invalid numeric ID: " + raw,
                    "Invalid ID", JOptionPane.ERROR_MESSAGE);
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * {@code null} for "(all)" or blank, so the request omits the status filter
     * exactly like the TUI when no argument is given; otherwise the raw status
     * (the controller upper-cases it before sending).
     */
    private String selectedRequestStatus() {
        Object selected = requestStatusBox != null ? requestStatusBox.getSelectedItem() : null;
        if (selected == null) {
            return null;
        }
        String value = selected.toString().trim();
        return (value.isEmpty() || "(all)".equalsIgnoreCase(value)) ? null : value;
    }

    private static String formatTimestamp(long epochMillis) {
        return TIME_FMT.format(Instant.ofEpochMilli(epochMillis));
    }

    private static String formatTimestampOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "-";
        }
        return formatTimestamp(node.asLong());
    }

    private String chooseDecision(String title) {
        Object[] options = {"ACCEPT", "REJECT"};
        int choice = JOptionPane.showOptionDialog(this, "Decision:", title,
                JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, options[0]);
        if (choice < 0) {
            return null;
        }
        return (String) options[choice];
    }

    private boolean confirmForm(Object[] form, String title) {
        return JOptionPane.showConfirmDialog(this, form, title,
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION;
    }

    private static JTextField prefilled(String value, boolean editable) {
        JTextField field = new JTextField(value, 10);
        field.setEditable(editable);
        return field;
    }

    private void warn(String message) {
        JOptionPane.showMessageDialog(this, message, "Client", JOptionPane.WARNING_MESSAGE);
    }

    /**
     * Renders a table-backed command response into a modal table dialog, mirroring
     * the TUI's table output for the same command.
     */
    private void showTable(
            Envelope env, String cmd, String title, String[] columns,
            String arrayField, java.util.function.Function<JsonNode, Object[]> rowMapper) {
        if (!env.isOk() || env.payload() == null) {
            report(env, cmd);
            return;
        }
        JsonNode items = env.payload().path(arrayField);
        DefaultTableModel model = nonEditableModel(columns);
        int count = 0;
        if (items.isArray()) {
            for (JsonNode item : items) {
                model.addRow(rowMapper.apply(item));
                count++;
            }
        }
        notificationModel.add(0, "[CLIENT] " + cmd + " OK (" + count + " rows)");
        trimNotifications();
        JTable table = new JTable(model);
        table.setAutoCreateRowSorter(true);
        GuiFonts.fitRowHeight(table);
        JScrollPane scroll = new JScrollPane(table);
        scroll.setPreferredSize(GuiFonts.scaled(new Dimension(720, 320)));
        JDialog dialog = new JDialog(this, title + " (" + count + ")", Dialog.ModalityType.MODELESS);
        dialog.setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        dialog.add(scroll, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton close = new JButton("Close");
        close.addActionListener(e -> dialog.dispose());
        buttons.add(close);
        dialog.add(buttons, BorderLayout.SOUTH);
        dialog.pack();
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    private void showCommandReference() {
        JTextArea area = new JTextArea("""
                File Sharing Client — GUI command reference (TUI parity)

                [Connection & Auth]
                  Connect (host, port)     = TUI '1 connect [host] [port]'
                  Register / Login         = TUI '2 register' / '3 login'
                  Logout / Change Password = TUI '4 logout' / '5 passwd'
                  Ping                     = TUI '6 ping'
                  Disconnect               = TUI '7 disconnect'

                [Groups & Membership]
                  Refresh List (filter)    = TUI '8 groups [ALL|MY_GROUPS]'
                  Create… / Update…        = TUI '9 gcreate' / '10 gupdate'
                  Delete                   = TUI '11 gdelete'
                  Join Request…            = TUI '12 gjoin'
                  My Requests              = TUI '13 myrequests [status]'
                  Cancel Request…          = TUI '14 jcancel <reqId>'
                  Pending Requests…        = TUI '15 gpending [gid] [status]'
                  Review Request…          = TUI '16 greview <reqId> [ACCEPT|REJECT]'
                  Members                  = TUI '17 gmembers [gid]'
                  Leave                    = TUI '18 gleave [gid]'
                  Kick Member…             = TUI '19 kick <gid> <uid>'
                  Transfer Admin…          = TUI '20 transferadmin <gid> <uid>'
                  Use Group                = TUI '21 use <groupId>'
                  Invite User…             = TUI '36 ginvite <gid> <user> [msg]'
                  My Invites               = TUI '37 myinvites [status]'
                  Respond Invite…          = TUI '38 irespond <inviteId> [ACCEPT|REJECT]'
                  Cancel Invite…           = TUI '39 icancel <inviteId>'
                  Group Invites…           = TUI '40 ginvites [gid] [status]'

                [Files & Transfers]
                  Refresh (ls)             = TUI '22 ls [path]'
                  Go (cd) / Parent (..)    = TUI '23 cd <path|..|/>'
                  Mkdir…                   = TUI '24 mkdir <path> [--parents]'
                  Info                     = TUI '25 info <path>'
                  Search…                  = TUI '26 search [q] [gid] [type] [author]'
                  Upload…                  = TUI '27 upload <local> [remote] [--overwrite]'
                  Download…                = TUI '28 download <remote> [local]'
                  Abort Download…          = TUI '29 dabort <transferId>'
                  Rename… / Move…          = TUI '30 rename' / '31 mv'
                  Copy… / Delete…          = TUI '35 cp' / '32 del [recursive]'

                [Sync & View]
                  Sync Now                 = TUI '33 sync [afterId] [limit]'
                  Notifications tab        = TUI '34 events'
                  Clear                    = TUI 'clear'
                  Status bar               = TUI 'pwd' / 'status'
                  Command Reference        = TUI 'help'
                  File > Quit              = TUI '0 quit'
                """);
        area.setEditable(false);
        area.setRows(30);
        area.setColumns(64);
        JOptionPane.showMessageDialog(this, new JScrollPane(area),
                "Command Reference", JOptionPane.INFORMATION_MESSAGE);
    }

    /** Local byte formatting helper (mirrors TuiStyle.formatBytes for the GUI). */
    private static final class TuiFormat {
        static String bytes(long bytes) {
            if (bytes < 0) {
                return "-";
            }
            if (bytes < 1024) {
                return bytes + " B";
            }
            double val = bytes;
            String[] units = {"B", "KB", "MB", "GB", "TB"};
            int idx = 0;
            while (val >= 1024.0 && idx < units.length - 1) {
                val /= 1024.0;
                idx++;
            }
            return String.format(java.util.Locale.ROOT,
                    val >= 100 ? "%.0f %s" : "%.1f %s", val, units[idx]);
        }
    }
}
