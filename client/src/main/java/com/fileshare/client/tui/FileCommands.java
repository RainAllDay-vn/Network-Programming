package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;

/**
 * Browsing and changing the folders and files of the selected group.
 */
final class FileCommands {

    private final Console console;
    private final ClientState state;

    FileCommands(Console console, ClientState state) {
        this.console = console;
        this.state = state;
    }

    void register(ClientTui tui) {
        tui.section("Folders and files (in the selected group)");
        tui.add("ls [folder]", "List folder content", this::list);
        tui.add("cd [folder]", "Change folder", this::changeFolder);
        tui.add("mkdir [path]", "Create a folder", this::makeFolder);
        tui.add("info [file]", "Show file information", this::info);
        tui.add("rename [file] [newName]", "Admin: rename a file", args -> rename(args, "FILE_RENAME", "filePath"));
        tui.add("renamedir [folder] [newName]", "Admin: rename a folder", args -> rename(args, "DIR_RENAME", "path"));
        tui.add("rm [file]", "Admin: delete a file", this::removeFile);
        tui.add("rmdir [folder] [-r]", "Admin: delete a folder (-r with content)", this::removeFolder);
        tui.add("cp [file] [newPath]", "Copy a file", args -> transfer(args, "FILE_COPY"));
        tui.add("cpdir [folder] [newPath]", "Copy a folder", args -> transfer(args, "DIR_COPY"));
        tui.add("mv [file] [newPath]", "Admin: move a file", args -> transfer(args, "FILE_MOVE"));
        tui.add("mvdir [folder] [newPath]", "Admin: move a folder", args -> transfer(args, "DIR_MOVE"));
    }

    private void list(String[] args) throws IOException {
        ObjectNode payload = inGroup().put("dirPath", args.length > 1 ? path(args, 1, "Folder") : state.directory());
        console.call("DIR_LIST", payload).ifPresent(r -> {
            console.print(String.format("  %-6s %-6s %-12s %-16s %-12s %s",
                    "ID", "TYPE", "SIZE", "MODIFIED", "AUTHOR", "NAME"));
            for (JsonNode e : r.payload().path("entries")) {
                boolean folder = e.path("isDir").asBoolean();
                console.print(String.format("  %-6d %-6s %-12s %-16s %-12s %s", e.path("fileId").asLong(),
                        folder ? "DIR" : "FILE", folder ? "-" : Format.size(e.path("size").asLong()),
                        Format.time(e.path("modified").asLong()), e.path("author").asText(),
                        e.path("name").asText()));
            }
            console.print("  total: " + r.payload().path("total").asInt());
        });
    }

    private void changeFolder(String[] args) throws IOException {
        ObjectNode payload = inGroup();
        String target = path(args, 1, "Folder");
        console.call("DIR_LIST", payload.put("dirPath", target).put("limit", 1))
                .ifPresent(r -> state.changeDirectory(target));
    }

    private void makeFolder(String[] args) throws IOException {
        ObjectNode payload = inGroup();
        String target = path(args, 1, "New folder");
        console.call("DIR_CREATE", payload
                .put("parentPath", RemotePath.parent(target)).put("dirName", RemotePath.name(target)));
    }

    private void info(String[] args) throws IOException {
        ObjectNode payload = inGroup().put("filePath", path(args, 1, "File"));
        console.call("FILE_INFO", payload).ifPresent(r -> {
            JsonNode p = r.payload();
            console.print("  id=" + p.path("fileId").asLong() + "  name=" + p.path("name").asText()
                    + "  size=" + Format.size(p.path("size").asLong()) + " (" + p.path("size").asLong() + " bytes)"
                    + "  author=" + p.path("author").asText()
                    + "  modified=" + Format.time(p.path("modified").asLong()));
        });
    }

    private void rename(String[] args, String cmd, String field) throws IOException {
        ObjectNode payload = inGroup().put(field, path(args, 1, "Path"));
        console.call(cmd, payload.put("newName", console.argument(args, 2, "New name")));
    }

    private void removeFile(String[] args) throws IOException {
        ObjectNode payload = inGroup().put("filePath", path(args, 1, "File"));
        console.call("FILE_DELETE", payload, Console.LONG_TIMEOUT);
    }

    private void removeFolder(String[] args) throws IOException {
        ObjectNode payload = inGroup().put("path", path(args, 1, "Folder"));
        boolean recursive = args.length > 2 && args[2].equals("-r");
        console.call("DIR_DELETE", payload.put("recursive", recursive), Console.LONG_TIMEOUT);
    }

    private void transfer(String[] args, String cmd) throws IOException {
        ObjectNode payload = inGroup().put("sourcePath", path(args, 1, "Source"));
        console.call(cmd, payload.put("destPath", path(args, 2, "New path")), Console.LONG_TIMEOUT);
    }

    private ObjectNode inGroup() {
        if (state.groupId() == 0) {
            throw new IllegalArgumentException("No group selected. Run 'use <groupId>' first.");
        }
        return Console.payload().put("groupId", state.groupId());
    }

    private String path(String[] args, int index, String label) throws IOException {
        return RemotePath.resolve(state.directory(), console.argument(args, index, label));
    }
}
