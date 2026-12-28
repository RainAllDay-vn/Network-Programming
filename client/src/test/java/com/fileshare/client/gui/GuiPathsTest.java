package com.fileshare.client.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The GUI must resolve user-typed paths exactly like the TUI's
 * ClientTui.resolveClientPath: relative paths join the current dir, "." is
 * dropped, ".." pops (unless passthrough mode), backslashes and ".." pass
 * through untouched when dot-collapsing is off.
 */
class GuiPathsTest {

    @Test
    void resolvesRelativeAbsoluteDotAndDotDotLikeTui() {
        assertEquals("/docs", GuiPaths.resolve("/", "docs", true));
        assertEquals("/reports/2024", GuiPaths.resolve("/reports", "2024", true));
        assertEquals("/", GuiPaths.resolve("/reports", "..", true));
        assertEquals("/", GuiPaths.resolve("/reports/2024", "../..", true));
        assertEquals("/a/b", GuiPaths.resolve("/", "/a/./b", true));
        assertEquals("/a/b/d", GuiPaths.resolve("/a/b", "c/../d", true),
                "each '..' pops only the nearest pending segment");
        assertEquals("/", GuiPaths.resolve("/", "a/../..", true),
                "popping an empty stack must stay at root");
        assertEquals("/", GuiPaths.resolve("/", "/", true));
    }

    @Test
    void keepsDotDotAndBackslashVerbatimWhenCollapsingDisabled() {
        assertEquals("..", GuiPaths.resolve("/", "..", false));
        assertEquals("with\\slash", GuiPaths.resolve("/", "with\\slash", false));
        assertEquals("/a/../b", GuiPaths.resolve("/", "/a/../b", false));
    }

    @Test
    void blankInputResolvesToCurrentDirectory() {
        assertEquals("/current", GuiPaths.resolve("/current", null, true));
        assertEquals("/current", GuiPaths.resolve("/current", "", true));
        assertEquals("/current", GuiPaths.resolve("/current", "   ", true));
    }
}
