package com.fileshare.client.tui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientStateTest {

    @Test
    void authenticationAndClearResetSessionAndWorkspaceState() {
        ClientState state = new ClientState();
        assertFalse(state.isAuthenticated());
        assertNull(state.userId());
        assertNull(state.username());
        assertNull(state.fullName());
        assertNull(state.activeGroupId());
        assertEquals("/", state.currentDirPath());
        assertEquals(0L, state.lastEventId());
        assertTrue(state.cachedGroups().isEmpty());

        state.setUser(42L, "alice", "Alice Example");
        assertTrue(state.isAuthenticated());
        assertEquals(42L, state.userId());
        assertEquals("alice", state.username());
        assertEquals("Alice Example", state.fullName());

        state.setActiveGroup(7L);
        state.setCurrentDirPath("/docs/reports");
        state.updateCachedGroups(List.of(new ClientState.CachedGroup(7L, "Team", "Desc", "ADMIN", "alice")));
        state.updateCachedDirectory(7L, "/docs",
                List.of(new ClientState.CachedDirEntry("reports", true, 0L, 100L, "alice")));
        assertTrue(state.markEventSeen(12L));
        assertEquals(12L, state.lastEventId());

        // Switching user clears active workspace, cached directories, and isolates lastEventId.
        state.setUser(99L, "bob", "Bob Example");
        assertTrue(state.isAuthenticated());
        assertNull(state.activeGroupId());
        assertEquals("/", state.currentDirPath());
        assertEquals(0L, state.lastEventId());
        assertNull(state.cachedDirectory(7L, "/docs"));

        // Re-logging in as alice restores alice's lastEventId.
        state.setUser(42L, "alice", "Alice Example");
        assertEquals(12L, state.lastEventId());

        state.setActiveGroup(8L);
        state.setCurrentDirPath("/notes");
        state.clear();
        assertFalse(state.isAuthenticated());
        assertNull(state.userId());
        assertNull(state.username());
        assertNull(state.fullName());
        assertNull(state.activeGroupId());
        assertEquals("/", state.currentDirPath());
        assertTrue(state.cachedGroups().isEmpty());
        // lastEventId preserved for reconnect as same user.
        assertEquals(12L, state.lastEventId());
    }

    @Test
    void setActiveGroupAndPathNormalizationAndDirectoryCaching() {
        ClientState state = new ClientState();
        state.setCurrentDirPath("/sub/folder");
        assertEquals("/sub/folder", state.currentDirPath());

        state.setCurrentDirPath(null);
        assertEquals("/", state.currentDirPath());

        state.setCurrentDirPath("   ");
        assertEquals("/", state.currentDirPath());

        state.setCurrentDirPath("/projects/2026");
        state.setActiveGroup(12L);
        assertEquals(12L, state.activeGroupId());
        assertEquals("/", state.currentDirPath());

        List<ClientState.CachedDirEntry> rootEntries = List.of(
                new ClientState.CachedDirEntry("readme.md", false, 120L, 1000L, "alice"));
        state.updateCachedDirectory(12L, "   ", rootEntries);
        List<ClientState.CachedDirEntry> fetchedRoot = state.cachedDirectory(12L, null);
        assertNotNull(fetchedRoot);
        assertEquals(1, fetchedRoot.size());
        assertEquals("readme.md", fetchedRoot.get(0).name());
        assertThrows(UnsupportedOperationException.class, () -> fetchedRoot.add(
                new ClientState.CachedDirEntry("x", false, 1L, 1L, "a")));

        state.updateCachedDirectory(99L, "/", List.of(
                new ClientState.CachedDirEntry("other.txt", false, 5L, 10L, "bob")));
        state.invalidateDirectoryCache(12L);
        assertNull(state.cachedDirectory(12L, "/"));
        assertNotNull(state.cachedDirectory(99L, "/"));

        state.updateCachedGroups(null);
        assertTrue(state.cachedGroups().isEmpty());
        state.updateCachedGroups(List.of(new ClientState.CachedGroup(1L, "G1", "", "MEMBER", "admin")));
        assertEquals(1, state.cachedGroups().size());
        state.invalidateGroupCache();
        assertTrue(state.cachedGroups().isEmpty());
    }

    @Test
    void applyEntryMoveUpdatesExactAndDescendantPathsAndInvalidatesGroupCache() {
        ClientState state = new ClientState();
        state.setActiveGroup(5L);
        state.updateCachedDirectory(5L, "/docs", List.of());
        state.updateCachedDirectory(6L, "/docs", List.of());

        // Exact match updates currentDirPath and clears group 5 cache.
        state.setCurrentDirPath("/docs");
        state.applyEntryMove(5L, "/docs", "/archive");
        assertEquals("/archive", state.currentDirPath());
        assertNull(state.cachedDirectory(5L, "/docs"));
        assertNotNull(state.cachedDirectory(6L, "/docs"));

        // Descendant path preserves relative suffix.
        state.setCurrentDirPath("/archive/q1/raw");
        state.applyEntryMove(5L, "/archive", "/vault");
        assertEquals("/vault/q1/raw", state.currentDirPath());

        // Sibling prefix collision (/vault2 vs /vault) is not altered.
        state.setCurrentDirPath("/vault2/sub");
        state.applyEntryMove(5L, "/vault", "/moved");
        assertEquals("/vault2/sub", state.currentDirPath());

        // Move in another group leaves currentDirPath untouched.
        state.setCurrentDirPath("/vault2/sub");
        state.applyEntryMove(6L, "/vault2", "/other");
        assertEquals("/vault2/sub", state.currentDirPath());
        assertNull(state.cachedDirectory(6L, "/docs"));
    }

    @Test
    void applyEntryDeleteAndGroupDeleteResetPathsAndEvictCaches() {
        ClientState state = new ClientState();
        state.setActiveGroup(5L);
        state.updateCachedDirectory(5L, "/tmp", List.of());
        state.updateCachedDirectory(6L, "/tmp", List.of());

        state.setCurrentDirPath("/tmp");
        state.applyEntryDelete(5L, "/tmp");
        assertEquals("/", state.currentDirPath());
        assertNull(state.cachedDirectory(5L, "/tmp"));
        assertNotNull(state.cachedDirectory(6L, "/tmp"));

        state.setCurrentDirPath("/tmp/nested/deep");
        state.applyEntryDelete(5L, "/tmp");
        assertEquals("/", state.currentDirPath());

        // Sibling prefix collision is not reset.
        state.setCurrentDirPath("/tmp2");
        state.applyEntryDelete(5L, "/tmp");
        assertEquals("/tmp2", state.currentDirPath());

        // Delete in inactive group clears only that group's cache.
        state.applyEntryDelete(6L, "/tmp2");
        assertEquals("/tmp2", state.currentDirPath());
        assertNull(state.cachedDirectory(6L, "/tmp"));

        state.updateCachedGroups(List.of(new ClientState.CachedGroup(5L, "G5", "", "ADMIN", "alice")));
        state.setCurrentDirPath("/sub");
        state.applyGroupDelete(5L);
        assertNull(state.activeGroupId());
        assertEquals("/", state.currentDirPath());
        assertTrue(state.cachedGroups().isEmpty());
    }

    @Test
    void markEventSeenDeduplicatesPersistedEventsAndAllowsEphemeralEvents() {
        ClientState state = new ClientState();
        assertEquals(0L, state.lastEventId());

        // Ephemeral events (null eventId) are never deduplicated.
        assertTrue(state.markEventSeen(null));
        assertTrue(state.markEventSeen(null));
        assertEquals(0L, state.lastEventId());

        // Invalid <= 0 eventIds are rejected.
        assertFalse(state.markEventSeen(0L));
        assertFalse(state.markEventSeen(-5L));

        assertTrue(state.markEventSeen(10L));
        assertEquals(10L, state.lastEventId());
        assertFalse(state.markEventSeen(10L));

        // Out-of-order earlier event (e.g. from EVENT_SYNC while live event 10 arrived) is accepted once.
        assertTrue(state.markEventSeen(8L));
        assertFalse(state.markEventSeen(8L));
        assertEquals(10L, state.lastEventId());

        // Advancing sync watermark prevents replay of <= watermark.
        state.advanceSyncWatermark(15L);
        assertEquals(15L, state.lastEventId());
        assertFalse(state.markEventSeen(14L));
        assertFalse(state.markEventSeen(15L));
        assertTrue(state.markEventSeen(16L));
        assertEquals(16L, state.lastEventId());
    }

    @Test
    void recordNotificationCapsRingBufferAtFiftyEntries() {
        ClientState state = new ClientState();
        for (int i = 0; i < 55; i++) {
            state.recordNotification("EVENT_" + i, "msg-" + i);
        }

        List<ClientState.NotificationEntry> notes = state.recentNotifications();
        assertEquals(50, notes.size());
        assertEquals("EVENT_5", notes.get(0).eventName());
        assertEquals("msg-5", notes.get(0).message());
        assertEquals("EVENT_54", notes.get(49).eventName());
        assertEquals("msg-54", notes.get(49).message());
        assertTrue(notes.get(0).timestampMs() > 0L);
        assertThrows(UnsupportedOperationException.class, () -> notes.clear());
    }

    @Test
    void resetSyncWatermarksClearsPerUserAndDeduplicationState() {
        ClientState state = new ClientState();
        state.setUser(42L, "alice", "Alice Example");
        assertTrue(state.markEventSeen(12L));
        state.setUser(99L, "bob", "Bob Example");
        assertTrue(state.markEventSeen(25L));
        assertEquals(25L, state.lastEventId());

        state.resetSyncWatermarks();
        assertEquals(0L, state.lastEventId());

        // Re-authenticating as alice or bob starts at 0 and accepts earlier event IDs again.
        state.setUser(42L, "alice", "Alice Example");
        assertEquals(0L, state.lastEventId());
        assertTrue(state.markEventSeen(5L));
        assertEquals(5L, state.lastEventId());

        state.setUser(99L, "bob", "Bob Example");
        assertEquals(0L, state.lastEventId());
        assertTrue(state.markEventSeen(10L));
        assertEquals(10L, state.lastEventId());
    }
}
