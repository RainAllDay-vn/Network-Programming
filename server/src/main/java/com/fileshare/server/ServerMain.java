package com.fileshare.server;

import com.fileshare.common.GuiFonts;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.gui.ServerGui;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.pipeline.RbacGuard;
import com.fileshare.server.storage.AuditLogger;
import com.fileshare.server.storage.DownloadStreamer;
import com.fileshare.server.storage.EventStore;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;
import com.fileshare.server.tui.ServerTui;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the File Sharing Server module.
 */
public final class ServerMain {

    public static final int DEFAULT_PORT = 9090;
    public static final String DEFAULT_STORAGE_DIR = "server/storage";
    public static final long DEFAULT_MAX_UPLOAD_BYTES = 104_857_600L;

    private ServerMain() {
    }

    /**
     * One connectable local address plus the network interface it was found on.
     * {@code virtualAdapter} marks host-only adapters (WSL/Hyper-V, VM, container, VPN)
     * that other machines on the LAN usually cannot reach.
     */
    public record AddressCandidate(InetAddress address, String interfaceName, boolean virtualAdapter) {
    }

    /** Lower-case markers of virtual adapters, matched against interface and display names. */
    private static final List<String> VIRTUAL_ADAPTER_MARKERS = List.of(
            "hyper-v", "vethernet", "wsl", "virtualbox", "vboxnet", "vmware", "vmnet",
            "docker", "veth", "virbr", "tap-windows", "openvpn", "wireguard");

    /** Physical adapters first, then site-local, then IPv4, then by address text. */
    static final Comparator<AddressCandidate> CANDIDATE_ORDER = Comparator
            .comparing(AddressCandidate::virtualAdapter)
            .thenComparing(c -> !isPreferred(c.address()))
            .thenComparing(c -> !(c.address() instanceof Inet4Address))
            .thenComparing(c -> c.address().getHostAddress());

    /**
     * Prints the effective listening endpoint and the IP addresses that clients on
     * other machines can use to connect. The server always binds the wildcard
     * address, so every non-loopback interface address is a valid connect target;
     * operators should pick the one reachable from the client's network.
     */
    static void printListenInfo(int actualPort) {
        System.out.printf("[SERVER] Listening on 0.0.0.0:%d%n", actualPort);
        List<AddressCandidate> candidates = usableLanAddresses();
        if (candidates.isEmpty()) {
            System.out.println(
                    "[SERVER] No non-loopback IP candidates found; clients on other machines may not be able to connect.");
        } else {
            List<String> rendered = new ArrayList<>(candidates.size());
            for (AddressCandidate c : candidates) {
                rendered.add(c.address().getHostAddress() + " (" + c.interfaceName() + ")");
            }
            System.out.println("[SERVER] Connect from another machine using one of: " + String.join(", ", rendered));
        }
    }

    /**
     * Returns the primary LAN endpoint string (e.g. {@code 192.168.1.42:9090}) for
     * display in the server TUI banner, falling back to {@code 0.0.0.0:<port>} when
     * no non-loopback candidate address is available.
     */
    public static String displayListenEndpoint(int actualPort) {
        List<AddressCandidate> candidates = usableLanAddresses();
        if (candidates.isEmpty()) {
            return "0.0.0.0:" + actualPort;
        }
        return candidates.get(0).address().getHostAddress() + ":" + actualPort;
    }

    /**
     * Collects non-loopback, up-and-running interface addresses that a remote client
     * could target, excluding link-local, any-local and multicast addresses.
     * Physical adapters sort before virtual ones, then site-local (RFC 1918 LAN) IPv4
     * addresses sort first; results are deterministic.
     */
    public static List<AddressCandidate> usableLanAddresses() {
        List<AddressCandidate> candidates = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                for (NetworkInterface nif : Collections.list(interfaces)) {
                    if (!nif.isUp() || nif.isLoopback()) {
                        continue;
                    }
                    boolean virtualAdapter = isVirtualAdapter(nif.getName(), nif.getDisplayName());
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (addr.isLoopbackAddress() || addr.isAnyLocalAddress()
                                || addr.isMulticastAddress() || addr.isLinkLocalAddress()) {
                            continue;
                        }
                        candidates.add(new AddressCandidate(addr, nif.getName(), virtualAdapter));
                    }
                }
            }
        } catch (SocketException ignored) {
            // Return whatever was collected before the failure.
        }
        candidates.sort(CANDIDATE_ORDER);
        return candidates;
    }

    static boolean isVirtualAdapter(String name, String displayName) {
        String text = (name + " " + displayName).toLowerCase(Locale.ROOT);
        return VIRTUAL_ADAPTER_MARKERS.stream().anyMatch(text::contains);
    }

    private static boolean isPreferred(InetAddress address) {
        return address.isSiteLocalAddress();
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        int port = parsePort(args);
        Path storageRoot = parseStorage(args).toAbsolutePath().normalize();
        long chunkDelayMs = parseChunkDelayMs(args);
        long uploadIdleTimeoutMs = parseUploadIdleTimeoutMs(args);
        long uploadWatchdogIntervalMs = parseUploadWatchdogIntervalMs(args);
        long maxUploadBytes = parseMaxUploadBytes(args);
        Boolean forceColor = parseColorFlag(args);

        UserStore userStore = new UserStore(storageRoot);
        GroupStore groupStore = new GroupStore(storageRoot, userStore);
        FileMetadataStore fileMetadataStore = new FileMetadataStore(storageRoot, groupStore);
        EventStore eventStore = new EventStore(storageRoot);
        PathLockManager lockManager = new PathLockManager();
        SessionRegistry registry = new SessionRegistry();
        UploadStagingManager uploadStagingManager = new UploadStagingManager(
                storageRoot,
                groupStore,
                fileMetadataStore,
                lockManager,
                maxUploadBytes,
                uploadIdleTimeoutMs,
                uploadWatchdogIntervalMs,
                chunkDelayMs,
                null);
        uploadStagingManager.setSessionEventEmitter((connId, event) ->
                registry.findByConnId(connId).ifPresent(session -> {
                    try {
                        session.sendEnvelope(event);
                    } catch (IOException ignored) {
                    }
                }));

        FileMetadataStore.ReconciliationReport report = fileMetadataStore.lastReconciliationReport();
        if (report.hasChanges() || uploadStagingManager.purgedStartupTempCount() > 0) {
            System.out.printf(
                    "[RECOVERY] Startup reconciliation: purgedStagingTmp=%d purgedDbTmp=%d prunedMeta=%d recoveredDisk=%d%n",
                    uploadStagingManager.purgedStartupTempCount(),
                    report.purgedDbTmpFiles(),
                    report.prunedMetadata(),
                    report.recoveredDiskEntries());
        }
        DownloadStreamer downloadStreamer = new DownloadStreamer(
                fileMetadataStore, lockManager, uploadStagingManager, chunkDelayMs);
        AuditLogger auditLogger = new AuditLogger(storageRoot);
        RequestRouter router = new RequestRouter(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                downloadStreamer,
                eventStore,
                registry,
                new RbacGuard(),
                auditLogger);
        TcpServer server = new TcpServer(port, registry, router);
        server.start();
        printListenInfo(server.actualPort());

        CountDownLatch stopLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            uploadStagingManager.close();
            stopLatch.countDown();
        }, "server-shutdown"));

        if (parseGuiFlag(args)) {
            if (java.awt.GraphicsEnvironment.isHeadless()) {
                printGuiFallbackNotice();
            } else {
                try {
                    runGuiOperatorConsole(server, storageRoot, lockManager, uploadStagingManager, stopLatch);
                    uploadStagingManager.close();
                    return;
                } catch (RuntimeException | Error e) {
                    if (!isDisplayUnavailable(e)) {
                        throw e;
                    }
                    printGuiFallbackNotice();
                }
            }
        }

        com.fileshare.server.tui.TuiStyle style = forceColor != null
                ? new com.fileshare.server.tui.TuiStyle(forceColor)
                : com.fileshare.server.tui.TuiStyle.detectDefault();
        ServerTui tui = new ServerTui(
                server,
                storageRoot,
                lockManager,
                uploadStagingManager,
                new java.io.BufferedReader(
                        new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8)),
                stopLatch,
                style);
        tui.run();
        uploadStagingManager.close();
    }

    /**
     * Returns {@code true} when the GUI startup failure was caused by an unusable display
     * (no X11 display, unreachable X server, or missing headful support), so the caller can
     * fall back to the terminal TUI instead of crashing. Any other failure returns {@code false}.
     */
    static boolean isDisplayUnavailable(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.awt.HeadlessException || t instanceof java.awt.AWTError) {
                return true;
            }
            if (t instanceof InternalError && t.getMessage() != null
                    && t.getMessage().contains("X11 window server")) {
                return true;
            }
        }
        return false;
    }

    private static void printGuiFallbackNotice() {
        System.out.println(
                "[SERVER] --gui requested but no display is available; falling back to terminal TUI.");
    }

    /**
     * Runs the Swing operator console until the operator quits (Quit button, window
     * close, shutdown signal), mirroring the blocking semantics of the TUI loop.
     */
    static void runGuiOperatorConsole(
            TcpServer server,
            Path storageRoot,
            PathLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            CountDownLatch stopLatch) throws InterruptedException {
        ServerGui[] holder = new ServerGui[1];
        try {
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                GuiFonts.apply();
                ServerGui gui = new ServerGui(
                        server,
                        storageRoot,
                        lockManager,
                        uploadStagingManager,
                        stopLatch,
                        ServerGui.DEFAULT_REFRESH_INTERVAL_MS);
                gui.show();
                gui.startAutoRefresh();
                holder[0] = gui;
            });
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new IllegalStateException("Failed to start the operator GUI: " + e.getCause(), e);
        }
        stopLatch.await();
    }

    static int parsePort(String[] args) {
        int port = DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            }
        }
        return port;
    }

    static Path parseStorage(String[] args) {
        String storage = DEFAULT_STORAGE_DIR;
        for (int i = 0; i < args.length; i++) {
            if ("--storage".equals(args[i]) && i + 1 < args.length) {
                storage = args[++i];
            }
        }
        return Path.of(storage);
    }

    /**
     * Per-chunk transfer pacing delay: {@code --chunk-delay-ms} (preferred) or the legacy
     * {@code --download-chunk-delay-ms} alias; the alias value is used when the new flag is absent.
     */
    static long parseChunkDelayMs(String[] args) {
        return parseLongArg(args, "--chunk-delay-ms", parseLongArg(args, "--download-chunk-delay-ms", 0L));
    }

    static long parseUploadIdleTimeoutMs(String[] args) {
        return parseLongArg(args, "--upload-idle-timeout-ms", UploadStagingManager.DEFAULT_IDLE_TIMEOUT_MS);
    }

    static long parseUploadWatchdogIntervalMs(String[] args) {
        return parseLongArg(
                args, "--upload-watchdog-interval-ms", UploadStagingManager.DEFAULT_WATCHDOG_INTERVAL_MS);
    }

    static long parseMaxUploadBytes(String[] args) {
        return parseLongArg(args, "--max-upload-bytes", DEFAULT_MAX_UPLOAD_BYTES);
    }

    static Boolean parseColorFlag(String[] args) {
        Boolean result = null;
        for (String arg : args) {
            if ("--no-color".equals(arg)) {
                result = Boolean.FALSE;
            } else if ("--color".equals(arg)) {
                result = Boolean.TRUE;
            }
        }
        return result;
    }

    /**
     * Returns {@code true} when the operator passed {@code --gui}, selecting the Swing
     * operator console instead of the interactive terminal TUI.
     */
    static boolean parseGuiFlag(String[] args) {
        for (String arg : args) {
            if ("--gui".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static long parseLongArg(String[] args, String flag, long defaultValue) {
        long value = defaultValue;
        for (int i = 0; i < args.length; i++) {
            if (flag.equals(args[i]) && i + 1 < args.length) {
                value = Math.max(0L, Long.parseLong(args[++i]));
            }
        }
        return value;
    }
}
