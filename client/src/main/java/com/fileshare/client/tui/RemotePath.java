package com.fileshare.client.tui;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns what the user typed into an absolute path in the group. Absolute input is sent unchanged
 * (the server validates it); relative input is resolved against the current folder.
 */
final class RemotePath {

    private RemotePath() {
    }

    static String resolve(String current, String typed) {
        if (typed.startsWith("/")) {
            return typed;
        }
        List<String> names = new ArrayList<>();
        for (String name : (current + "/" + typed).split("/")) {
            if (name.equals("..")) {
                if (!names.isEmpty()) {
                    names.remove(names.size() - 1);
                }
            } else if (!name.isEmpty() && !name.equals(".")) {
                names.add(name);
            }
        }
        return "/" + String.join("/", names);
    }

    static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }
}
