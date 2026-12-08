package com.fileshare.client.tui;

/**
 * Terminal ANSI styling, TTY detection, and screen/line control helpers for {@link ClientTui}.
 *
 * <p>ANSI escape codes are emitted only when enabled (interactive TTY with color support),
 * leaving piped output and automated test runs as clean plain text.
 */
public final class TuiStyle {

    public static final String RESET = "\u001B[0m";
    public static final String BOLD = "\u001B[1m";
    public static final String DIM = "\u001B[2m";

    public static final String RED = "\u001B[31m";
    public static final String GREEN = "\u001B[32m";
    public static final String YELLOW = "\u001B[33m";
    public static final String BLUE = "\u001B[34m";
    public static final String MAGENTA = "\u001B[35m";
    public static final String CYAN = "\u001B[36m";

    public static final String BRIGHT_RED = "\u001B[91m";
    public static final String BRIGHT_GREEN = "\u001B[92m";
    public static final String BRIGHT_YELLOW = "\u001B[93m";
    public static final String BRIGHT_BLUE = "\u001B[94m";
    public static final String BRIGHT_MAGENTA = "\u001B[95m";
    public static final String BRIGHT_CYAN = "\u001B[96m";
    public static final String BRIGHT_WHITE = "\u001B[97m";

    public static final String CLEAR_SCREEN = "\u001B[H\u001B[2J";
    public static final String CLEAR_LINE = "\r\u001B[2K";

    private final boolean enabled;

    public TuiStyle(boolean enabled) {
        this.enabled = enabled;
    }

    public static TuiStyle detectDefault() {
        return new TuiStyle(isInteractiveTerminal());
    }

    public static boolean isInteractiveTerminal() {
        if (System.console() == null) {
            return false;
        }
        String noColor = System.getenv("NO_COLOR");
        if (noColor != null && !noColor.isEmpty()) {
            return false;
        }
        String term = System.getenv("TERM");
        return term == null || !"dumb".equalsIgnoreCase(term.trim());
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String style(String text, String... codes) {
        if (!enabled || text == null || text.isEmpty() || codes.length == 0) {
            return text == null ? "" : text;
        }
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (String code : codes) {
            if (code != null) {
                sb.append(code);
            }
        }
        sb.append(text).append(RESET);
        return sb.toString();
    }

    public String ok(String text) {
        return style(text, BOLD, BRIGHT_GREEN);
    }

    public String error(String text) {
        return style(text, BOLD, BRIGHT_RED);
    }

    public String warn(String text) {
        return style(text, BOLD, BRIGHT_YELLOW);
    }

    public String info(String text) {
        return style(text, BOLD, BRIGHT_CYAN);
    }

    public String accent(String text) {
        return style(text, BOLD, BRIGHT_MAGENTA);
    }

    public String dir(String text) {
        return style(text, BOLD, BRIGHT_BLUE);
    }

    public String cmd(String text) {
        return style(text, BRIGHT_CYAN);
    }

    public String dim(String text) {
        return style(text, DIM);
    }

    public String bold(String text) {
        return style(text, BOLD);
    }

    public String header(String text) {
        return style(text, BOLD, BRIGHT_WHITE);
    }

    public static String padCell(String plain, int width, String styled) {
        int len = plain == null ? 0 : plain.length();
        String base = styled == null ? "" : styled;
        if (len >= width) {
            return base;
        }
        return base + " ".repeat(width - len);
    }

    public String formatRole(String role) {
        if ("ADMIN".equalsIgnoreCase(role)) {
            return warn(role);
        }
        if ("MEMBER".equalsIgnoreCase(role)) {
            return style(role, BRIGHT_GREEN);
        }
        return role == null ? "" : role;
    }

    public String formatStatus(String status) {
        if ("ACCEPTED".equalsIgnoreCase(status) || "AUTHENTICATED".equalsIgnoreCase(status)) {
            return ok(status);
        }
        if ("REJECTED".equalsIgnoreCase(status) || "DISCONNECTED".equalsIgnoreCase(status)) {
            return error(status);
        }
        if ("PENDING".equalsIgnoreCase(status)) {
            return warn(status);
        }
        if ("CANCELLED".equalsIgnoreCase(status)) {
            return dim(status);
        }
        if ("CONNECTED".equalsIgnoreCase(status) || "HANDSHAKED".equalsIgnoreCase(status)) {
            return info(status);
        }
        return status == null ? "" : status;
    }

    public static String formatBytes(long bytes) {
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
        return String.format(java.util.Locale.ROOT, val >= 100 ? "%.0f %s" : "%.1f %s", val, units[idx]);
    }
}
