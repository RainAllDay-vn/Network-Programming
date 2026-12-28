package com.fileshare.server.gui;

import com.fileshare.common.GuiFonts;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.tui.TuiStyle;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Swing operator console for the File Sharing Server, mirroring every
 * {@code ServerTui} operator command: sessions, locks, transfers, audit logs,
 * status, console (wire log), help and quit.
 *
 * <p>All snapshots are fetched on background workers (never the event dispatch
 * thread) and applied to the UI on the EDT. The console tab mirrors the terminal
 * wire log through {@link ServerGuiConsole}, which delegates to the original sink
 * and redacts credential values.
 */
public final class ServerGui {

    public static final int DEFAULT_REFRESH_INTERVAL_MS = 1_000;
    public static final int CONSOLE_MAX_LINES = 2_000;

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final String PROTOCOL_TEXT = "Protocol: v2 LTV Framing over TCP";
    private static final String HELP_TEXT = String.join("\n",
            "Operator Commands (TUI)  ->  GUI equivalent",
            "",
            "  sessions (s)           ->  Sessions tab",
            "  locks (l)              ->  Locks tab",
            "  transfers (t)          ->  Transfers tab",
            "  logs (audit) [n]       ->  Audit Log tab (limit field + Apply)",
            "  status (stats)         ->  Status tab and status bar",
            "  clear (cls)            ->  Clear button in the Console tab",
            "  help (h, ?)            ->  Help tab (this page)",
            "  quit (q, exit)         ->  Quit button or closing the window",
            "",
            "All tabs refresh automatically every "
                    + DEFAULT_REFRESH_INTERVAL_MS / 1_000 + "s; Refresh forces an update now.");

    private final TcpServer server;
    private final Path storageRoot;
    private final UploadStagingManager uploadStagingManager;
    private final CountDownLatch stopLatch;
    private final ServerGuiData data;
    private final ServerGuiConsole console;
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    private final Timer refreshTimer;
    private final java.util.concurrent.atomic.AtomicInteger refreshGeneration =
            new java.util.concurrent.atomic.AtomicInteger();

    private JFrame frame;
    private JLabel bannerEndpointLabel;
    private JLabel bannerStorageLabel;
    private JLabel statusTextLabel;
    private JLabel messageLabel;
    private JTextField auditLimitField;
    private JTextArea consoleArea;
    private DefaultTableModel sessionsModel;
    private DefaultTableModel locksModel;
    private DefaultTableModel transfersModel;
    private DefaultTableModel auditModel;
    private JTabbedPane tabs;
    private volatile boolean quitRequested;

    public ServerGui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            CountDownLatch stopLatch,
            int refreshIntervalMs) {
        this(server, storageRoot, pathLockManager, uploadStagingManager, stopLatch, refreshIntervalMs,
                new ServerGuiData(server, storageRoot, pathLockManager, uploadStagingManager));
    }

    ServerGui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            CountDownLatch stopLatch,
            int refreshIntervalMs,
            ServerGuiData data) {
        if (!SwingUtilities.isEventDispatchThread()) {
            throw new IllegalStateException("ServerGui must be constructed on the EDT");
        }
        this.server = Objects.requireNonNull(server, "server");
        this.storageRoot = Objects.requireNonNull(storageRoot, "storageRoot");
        this.uploadStagingManager = uploadStagingManager;
        this.stopLatch = Objects.requireNonNull(stopLatch, "stopLatch");
        this.data = Objects.requireNonNull(data, "data");
        this.console = new ServerGuiConsole(CONSOLE_MAX_LINES);
        this.refreshTimer = new Timer(refreshIntervalMs, e -> {
            refreshAsync();
            drainConsole();
        });
        buildUi();
    }

    private void buildUi() {
        ServerGuiData.StatusSummary initial = data.statusSummary();
        frame = new JFrame("File Sharing Server (GUI)");
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                requestQuit();
            }
        });
        frame.setLayout(new BorderLayout(8, 8));
        ((JPanel) frame.getContentPane()).setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));

        bannerEndpointLabel = new JLabel(
                "File Sharing Server (GUI) | Listening on " + initial.endpoint());
        bannerStorageLabel = new JLabel("Storage: " + initial.storage() + " | " + PROTOCOL_TEXT);
        JPanel banner = new JPanel(new GridBagLayout());
        java.awt.GridBagConstraints c = new java.awt.GridBagConstraints();
        c.gridx = 0;
        c.gridy = 0;
        c.anchor = java.awt.GridBagConstraints.WEST;
        banner.add(bannerEndpointLabel, c);
        c.gridy = 1;
        banner.add(bannerStorageLabel, c);

        JPanel buttonBar = new JPanel();
        JButton refresh = new JButton("Refresh");
        refresh.addActionListener(e -> refreshAsync());
        JButton clear = new JButton("Clear");
        clear.addActionListener(e -> clearConsole());
        JButton help = new JButton("Help");
        help.addActionListener(e -> tabs.setSelectedIndex(tabs.indexOfTab("Help")));
        JButton quit = new JButton("Quit");
        quit.addActionListener(e -> requestQuit());
        buttonBar.add(refresh);
        buttonBar.add(clear);
        buttonBar.add(help);
        buttonBar.add(quit);

        JPanel north = new JPanel(new BorderLayout());
        north.add(banner, BorderLayout.CENTER);
        north.add(buttonBar, BorderLayout.EAST);
        frame.add(north, BorderLayout.NORTH);

        tabs = new JTabbedPane();
        tabs.addTab("Sessions", new JScrollPane(table(sessionsModel = model(
                "CONN_ID", "REMOTE_ADDR", "STATE", "USER", "CONNECTED"))));
        tabs.addTab("Locks", new JScrollPane(table(locksModel = model(
                "GROUP_ID", "PATH", "READERS", "WRITE_LOCKED"))));
        tabs.addTab("Transfers", new JScrollPane(table(transfersModel = model(
                "DIRECTION", "PROGRESS", "USER", "PATH", "GROUP", "CONN_ID", "TRANSFER_ID", "IDLE_MS"))));
        auditModel = model("TIME", "ACTOR", "ACTION", "TARGET", "GROUP", "OUTCOME", "CODE", "DETAIL");
        JPanel auditPanel = new JPanel(new BorderLayout(4, 4));
        JPanel auditControls = new JPanel();
        auditControls.add(new JLabel("Last"));
        auditLimitField = new JTextField("20", 5);
        auditControls.add(auditLimitField);
        auditControls.add(new JLabel("entries"));
        JButton apply = new JButton("Apply");
        apply.addActionListener(e -> refreshAsync());
        auditControls.add(apply);
        auditPanel.add(auditControls, BorderLayout.NORTH);
        auditPanel.add(new JScrollPane(table(auditModel)), BorderLayout.CENTER);
        tabs.addTab("Audit Log", auditPanel);
        statusTextLabel = new JLabel();
        tabs.addTab("Status", statusTextLabel);
        consoleArea = new JTextArea();
        consoleArea.setEditable(false);
        consoleArea.setFont(GuiFonts.scaled(new Font(Font.MONOSPACED, Font.PLAIN, 12)));
        tabs.addTab("Console", new JScrollPane(consoleArea));
        JTextArea helpArea = new JTextArea(HELP_TEXT);
        helpArea.setEditable(false);
        tabs.addTab("Help", new JScrollPane(helpArea));
        frame.add(tabs, BorderLayout.CENTER);

        JPanel statusBar = new JPanel(new BorderLayout());
        messageLabel = new JLabel(" ");
        statusBar.add(messageLabel, BorderLayout.CENTER);
        frame.add(statusBar, BorderLayout.SOUTH);

        frame.setPreferredSize(GuiFonts.scaled(new Dimension(980, 640)));
        frame.pack();
    }

    private static DefaultTableModel model(String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
    }

    private static JTable table(DefaultTableModel model) {
        JTable t = new JTable(model);
        t.setAutoCreateRowSorter(true);
        GuiFonts.fitRowHeight(t);
        return t;
    }

    public void show() {
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
    }

    /**
     * Fetches one consistent snapshot off the EDT and applies it on the EDT. The audit
     * limit field is parsed and validated on the EDT and the parsed limit is captured for
     * the background fetch, so later field edits cannot corrupt an in-flight refresh. A
     * TUI-parity validation error is surfaced in the status bar and no fetch is started.
     *
     * <p>When several refreshes overlap (manual click plus the auto-refresh timer), only
     * the most recently initiated one may apply its snapshot; results of superseded
     * fetches are discarded so a stale snapshot never overwrites newer data.
     */
    public void refreshAsync() {
        ServerGuiData.AuditLimit limit = ServerGuiData.parseAuditLimit(auditLimitField.getText());
        if (limit.error() != null) {
            messageLabel.setText(limit.error());
            return;
        }
        final int auditLimit = limit.value();
        final int generation = refreshGeneration.incrementAndGet();
        new SwingWorker<ServerGuiData.Snapshot, Void>() {
            @Override
            protected ServerGuiData.Snapshot doInBackground() {
                return fetchSnapshot(auditLimit);
            }

            @Override
            protected void done() {
                if (generation != refreshGeneration.get()) {
                    return;
                }
                try {
                    applySnapshot(get());
                } catch (Exception e) {
                    messageLabel.setText("Refresh failed: " + e.getMessage());
                }
            }
        }.execute();
    }

    ServerGuiData.Snapshot fetchSnapshot(int auditLimit) {
        return data.fetchAll(auditLimit);
    }

    void applySnapshot(ServerGuiData.Snapshot snapshot) {
        fillModel(sessionsModel, snapshot.sessions(), row -> new Object[]{
                row.connId(), row.remoteAddress(), row.state(), row.userLabel(),
                TS_FMT.format(row.connectedAt())});
        fillModel(locksModel, snapshot.locks(), row -> new Object[]{
                row.groupId(), row.path(), row.activeReaders(), row.writeLocked()});
        fillModel(transfersModel, snapshot.transfers(), row -> new Object[]{
                row.direction(),
                row.percent() + "% (" + TuiStyle.formatBytes(row.transferredBytes()) + "/"
                        + TuiStyle.formatBytes(row.fileSize()) + ")",
                row.username(), row.relativePath(), row.groupId(), row.connId(),
                shortId(row.transferId()), row.idleMs()});
        fillModel(auditModel, snapshot.audit(), row -> new Object[]{
                TS_FMT.format(ZonedDateTime.ofInstant(
                        java.time.Instant.ofEpochMilli(row.timestamp()), ZoneId.systemDefault())),
                row.actorLabel(), row.action(), row.target(), row.groupId(),
                row.outcome(), row.errorCode(), row.detail()});

        ServerGuiData.StatusSummary s = snapshot.status();
        bannerEndpointLabel.setText("File Sharing Server (GUI) | Listening on " + s.endpoint());
        bannerStorageLabel.setText("Storage: " + s.storage() + " | " + PROTOCOL_TEXT);
        statusTextLabel.setText(String.format(
                "<html><br>Port       : %s<br>Storage    : %s<br>Counts     : sessions=%d, locks=%d, uploads=%d</html>",
                escapeHtml(s.endpoint()), escapeHtml(s.storage()), s.sessions(), s.locks(), s.uploads()));
        messageLabel.setText(" ");
    }

    /**
     * Escapes HTML metacharacters so arbitrary dynamic values (e.g. the operator-supplied
     * storage path) cannot inject markup into the HTML-rendered Status label.
     */
    static String escapeHtml(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '&' -> sb.append("&amp;");
                case '"' -> sb.append("&quot;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String shortId(java.util.UUID id) {
        String text = id.toString();
        return text.substring(0, text.indexOf('-'));
    }

    private static <T> void fillModel(
            DefaultTableModel model, List<T> rows, java.util.function.Function<T, Object[]> mapper) {
        model.setRowCount(0);
        for (T row : rows) {
            model.addRow(mapper.apply(row));
        }
    }

    /**
     * Moves newly mirrored wire lines from the console buffer into the console tab.
     * Called on the EDT by the refresh timer and the Clear-adjacent flow.
     */
    public void drainConsole() {
        List<String> lines = console.drain();
        if (lines.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append(System.lineSeparator());
        }
        consoleArea.append(sb.toString());
        trimConsole();
        consoleArea.setCaretPosition(consoleArea.getDocument().getLength());
    }

    private void trimConsole() {
        try {
            int lines = consoleArea.getLineCount();
            int overflow = lines - CONSOLE_MAX_LINES;
            if (overflow > 0) {
                int end = consoleArea.getLineEndOffset(overflow - 1);
                consoleArea.getDocument().remove(0, end);
            }
        } catch (Exception ignored) {
        }
    }

    public void clearConsole() {
        consoleArea.setText("");
        console.drain();
    }

    public void startAutoRefresh() {
        if (!SwingUtilities.isEventDispatchThread()) {
            throw new IllegalStateException("ServerGui.startAutoRefresh must be called on the EDT");
        }
        refreshAsync();
        drainConsole();
        refreshTimer.start();
    }

    /**
     * Quits exactly like the TUI {@code quit} command: disconnect all clients and
     * stop the server, close the upload staging manager, restore the terminal wire
     * sink and dispose the window. Idempotent.
     */
    public void requestQuit() {
        if (quitRequested) {
            return;
        }
        quitRequested = true;
        refreshTimer.stop();
        console.close();
        Thread shutdown = new Thread(() -> {
            try {
                server.close();
                if (uploadStagingManager != null) {
                    uploadStagingManager.close();
                }
            } finally {
                stopLatch.countDown();
                shutdownLatch.countDown();
            }
        }, "server-gui-shutdown");
        shutdown.start();
        frame.dispose();
    }

    public boolean awaitShutdown(long timeoutMs) throws InterruptedException {
        return shutdownLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    JFrame frame() {
        return frame;
    }

    JLabel bannerEndpointLabel() {
        return bannerEndpointLabel;
    }

    JLabel bannerStorageLabel() {
        return bannerStorageLabel;
    }

    JLabel statusText() {
        return statusTextLabel;
    }

    JLabel messageLabel() {
        return messageLabel;
    }

    JTextField auditLimitField() {
        return auditLimitField;
    }

    JTable sessionsTable() {
        return (JTable) ((JScrollPane) tabs.getComponentAt(0)).getViewport().getView();
    }

    JTable locksTable() {
        return (JTable) ((JScrollPane) tabs.getComponentAt(1)).getViewport().getView();
    }

    JTable transfersTable() {
        return (JTable) ((JScrollPane) tabs.getComponentAt(2)).getViewport().getView();
    }

    JTable auditTable() {
        return (JTable) ((JScrollPane) ((JPanel) tabs.getComponentAt(3)).getComponent(1))
                .getViewport().getView();
    }

    String consoleText() {
        return consoleArea.getText();
    }

    List<String> tabTitles() {
        List<String> titles = new java.util.ArrayList<>();
        for (int i = 0; i < tabs.getTabCount(); i++) {
            titles.add(tabs.getTitleAt(i));
        }
        return titles;
    }

    CountDownLatch stopLatch() {
        return stopLatch;
    }
}
