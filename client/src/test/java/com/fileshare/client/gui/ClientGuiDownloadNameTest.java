package com.fileshare.client.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The download dialog prefills the save-file chooser from the remote path. A
 * remote target without a filename (root "/", a trailing slash like "/docs/")
 * must degrade to "no suggestion" — never the NPE the old inline
 * {@code Path.of(remote).getFileName().toString()} threw.
 */
class ClientGuiDownloadNameTest {

    @Test
    void suggestsFileNameForOrdinaryRemotePath() {
        assertEquals("a.txt", ClientGui.downloadFileNameSuggestion("/docs/a.txt"));
        assertEquals("a.txt", ClientGui.downloadFileNameSuggestion("a.txt"));
        assertEquals("a.txt", ClientGui.downloadFileNameSuggestion("/a.txt"));
    }

    @Test
    void returnsNoSuggestionForFilenameLessTargetsInsteadOfNpe() {
        assertNull(ClientGui.downloadFileNameSuggestion("/"),
                "root path has no filename; must not NPE");
        assertEquals("docs", ClientGui.downloadFileNameSuggestion("/docs/"),
                "trailing slash still yields the last segment, without crashing");
        assertNull(ClientGui.downloadFileNameSuggestion(""));
        assertNull(ClientGui.downloadFileNameSuggestion(null));
    }
}
