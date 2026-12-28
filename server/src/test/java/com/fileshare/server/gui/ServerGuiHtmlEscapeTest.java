package com.fileshare.server.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Headless unit coverage for the HTML escaping used by the Status view so arbitrary
 * dynamic values (storage paths, endpoints) cannot inject markup into the HTML label.
 */
class ServerGuiHtmlEscapeTest {

    @Test
    void escapeHtmlEscapesMarkupMetacharacters() {
        assertEquals("&lt;b&gt;", ServerGui.escapeHtml("<b>"));
        assertEquals("a&amp;b", ServerGui.escapeHtml("a&b"));
        assertEquals("&quot;x&quot;", ServerGui.escapeHtml("\"x\""));
    }

    @Test
    void escapeHtmlEscapesStoragePathLikeInputEndToEnd() {
        String storage = "/tmp/store<b>&\"x";
        assertEquals("/tmp/store&lt;b&gt;&amp;&quot;x", ServerGui.escapeHtml(storage));
    }

    @Test
    void escapeHtmlLeavesPlainPathsUntouched() {
        assertEquals("server/storage", ServerGui.escapeHtml("server/storage"));
        assertEquals("", ServerGui.escapeHtml(""));
    }
}
