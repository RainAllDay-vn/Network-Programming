package com.fileshare.server.storage;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * A validated absolute path inside a group folder. Because every segment is checked, a
 * {@code GroupPath} can never leave the group root.
 */
public record GroupPath(List<String> names) {

    private static final int MAX_NAME_BYTES = 255;
    private static final int MAX_PATH_BYTES = 768;

    public GroupPath {
        names = List.copyOf(names);
    }

    /** Parses {@code /a/b}; empty when the text is not an acceptable path. */
    public static Optional<GroupPath> parse(String text) {
        if (text == null || !text.startsWith("/") || tooLong(text)) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        if (text.length() > 1) {
            for (String part : text.substring(1).split("/", -1)) {
                if (!validName(part)) {
                    return Optional.empty();
                }
                names.add(normalize(part));
            }
        }
        return Optional.of(new GroupPath(names));
    }

    public static boolean validName(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.chars().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) {
            return false;
        }
        return normalize(name).getBytes(StandardCharsets.UTF_8).length <= MAX_NAME_BYTES;
    }

    /** Names are stored in Unicode NFC so equal-looking names are equal. */
    public static String normalize(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC);
    }

    /** Two names that fold equally cannot share a folder (some file systems ignore case). */
    public static String fold(String name) {
        return normalize(name).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    public static boolean tooLong(String path) {
        return path.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES;
    }

    public boolean isRoot() {
        return names.isEmpty();
    }

    public String name() {
        return names.get(names.size() - 1);
    }

    public GroupPath parent() {
        return new GroupPath(names.subList(0, names.size() - 1));
    }

    public GroupPath child(String name) {
        List<String> next = new ArrayList<>(names);
        next.add(normalize(name));
        return new GroupPath(next);
    }

    /** True when this path is {@code other} or lies underneath it. */
    public boolean isWithin(GroupPath other) {
        if (names.size() < other.names.size()) {
            return false;
        }
        for (int i = 0; i < other.names.size(); i++) {
            if (!fold(names.get(i)).equals(fold(other.names.get(i)))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "/" + String.join("/", names);
    }
}
