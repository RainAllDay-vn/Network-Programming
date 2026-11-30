package com.fileshare.client.tui;

import com.fileshare.client.transfer.TransferManager;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Upload and download between the local disk and the selected group.
 */
final class TransferCommands {

    private static final String DEFAULT_DOWNLOAD_DIR = "client/downloads";

    private final Console console;
    private final ClientState state;
    private final TransferManager transfers;

    TransferCommands(Console console, ClientState state, TransferManager transfers) {
        this.console = console;
        this.state = state;
        this.transfers = transfers;
    }

    void register(ClientTui tui) {
        tui.section("Transfers (in the selected group)");
        tui.add("upload [localFile] [newPath]", "Upload a file (default: current folder)", this::upload);
        tui.add("download [file] [localDir]",
                "Download or resume (default: " + DEFAULT_DOWNLOAD_DIR + ")", this::download);
    }

    private void upload(String[] args) throws IOException {
        long group = selected();
        Path source = local(console.argument(args, 1, "Local file"));
        if (source.getFileName() == null) {
            throw new IllegalArgumentException("Not a local file: " + source);
        }
        String target = args.length > 2 ? args[2] : source.getFileName().toString();
        transfers.upload(group, source, RemotePath.resolve(state.directory(), target));
    }

    private void download(String[] args) throws IOException {
        long group = selected();
        String file = RemotePath.resolve(state.directory(), console.argument(args, 1, "File"));
        transfers.download(group, file, local(args.length > 2 ? args[2] : DEFAULT_DOWNLOAD_DIR));
    }

    private long selected() {
        if (state.groupId() == 0) {
            throw new IllegalArgumentException("No group selected. Run 'use <groupId>' first.");
        }
        return state.groupId();
    }

    private static Path local(String typed) {
        return typed.startsWith("~/")
                ? Path.of(System.getProperty("user.home"), typed.substring(2))
                : Path.of(typed);
    }
}
