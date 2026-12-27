package com.fileshare.client.gui;

/**
 * Client-side remote path resolution, mirroring the TUI's
 * ClientTui.resolveClientPath so both front-ends build identical wire paths.
 */
final class GuiPaths {

    private GuiPaths() {
    }

    /**
     * @param currentDir     the client's current remote directory (e.g. {@code /a/b})
     * @param input          raw user input (relative, absolute, {@code .}, {@code ..})
     * @param collapseDotDot when {@code false}, inputs containing {@code ..} or
     *                       {@code \} are returned verbatim (server-side validation)
     * @return the resolved absolute remote path
     */
    static String resolve(String currentDir, String input, boolean collapseDotDot) {
        if (input == null || input.isBlank()) {
            return currentDir;
        }
        if (!collapseDotDot && (input.contains("..") || input.contains("\\"))) {
            return input;
        }
        java.util.List<String> segments = new java.util.ArrayList<>();
        if (!input.startsWith("/")) {
            for (String s : currentDir.split("/")) {
                if (!s.isEmpty()) {
                    segments.add(s);
                }
            }
        }
        for (String seg : input.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
            } else {
                segments.add(seg);
            }
        }
        return segments.isEmpty() ? "/" : "/" + String.join("/", segments);
    }
}
