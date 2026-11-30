package com.fileshare.client.tui;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits an input line on spaces; double quotes keep spaces inside one argument.
 */
final class CommandLine {

    private CommandLine() {
    }

    static String[] split(String line) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        boolean started = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                quoted = !quoted;
                started = true;
            } else if (!quoted && Character.isWhitespace(c)) {
                if (started) {
                    parts.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
            } else {
                current.append(c);
                started = true;
            }
        }
        if (quoted) {
            throw new IllegalArgumentException("Missing closing quote");
        }
        if (started) {
            parts.add(current.toString());
        }
        return parts.toArray(new String[0]);
    }
}
