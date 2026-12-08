package com.fileshare.client.tui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Local client-side session, event watermark/deduplication, notification history,
 * and cached workspace state tracked for TUI display.
 */
public final class ClientState {

    private static final int MAX_NOTIFICATIONS = 50;
    private static final int MAX_SEEN_EVENT_IDS = 2_048;

    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;
    private volatile Long activeGroupId;
    private volatile String currentDirPath = "/";
    private volatile long maxUploadBytes = -1L;

    private Long lastAuthenticatedUserId;
    private long lastEventId = 0L;
    private long syncWatermark = 0L;
    private final Map<Long, Long> lastEventIdByUser = new HashMap<>();
    private final LinkedHashSet<Long> seenEventIds = new LinkedHashSet<>();

    private List<CachedGroup> cachedGroups = List.of();
    private final Map<Long, Map<String, List<CachedDirEntry>>> cachedDirectories = new HashMap<>();
    private final List<NotificationEntry> recentNotifications = new ArrayList<>();

    public synchronized void setUser(long userId, String username, String fullName) {
        if (!Objects.equals(this.lastAuthenticatedUserId, userId)) {
            if (this.lastAuthenticatedUserId != null) {
                lastEventIdByUser.put(this.lastAuthenticatedUserId, this.lastEventId);
            }
            this.lastEventId = lastEventIdByUser.getOrDefault(userId, 0L);
            this.syncWatermark = this.lastEventId;
            this.seenEventIds.clear();
            this.lastAuthenticatedUserId = userId;
        }
        this.userId = userId;
        this.username = username;
        this.fullName = fullName;
        clearWorkspace();
    }

    public synchronized void setMaxUploadBytes(long maxUploadBytes) {
        this.maxUploadBytes = maxUploadBytes;
    }

    public long maxUploadBytes() {
        return maxUploadBytes;
    }

    public synchronized void setActiveGroup(long groupId) {
        this.activeGroupId = groupId;
        this.currentDirPath = "/";
    }

    public synchronized void setCurrentDirPath(String dirPath) {
        this.currentDirPath = (dirPath == null || dirPath.isBlank()) ? "/" : dirPath;
    }

    public synchronized void updateCachedGroups(List<CachedGroup> groups) {
        this.cachedGroups = groups == null ? List.of() : List.copyOf(groups);
    }

    public synchronized List<CachedGroup> cachedGroups() {
        return cachedGroups;
    }

    public synchronized void invalidateGroupCache() {
        this.cachedGroups = List.of();
    }

    public synchronized void updateCachedDirectory(
            long groupId, String dirPath, List<CachedDirEntry> entries) {
        String key = (dirPath == null || dirPath.isBlank()) ? "/" : dirPath;
        cachedDirectories
                .computeIfAbsent(groupId, id -> new HashMap<>())
                .put(key, entries == null ? List.of() : List.copyOf(entries));
    }

    public synchronized List<CachedDirEntry> cachedDirectory(long groupId, String dirPath) {
        String key = (dirPath == null || dirPath.isBlank()) ? "/" : dirPath;
        List<CachedDirEntry> found = cachedDirectories.getOrDefault(groupId, Map.of()).get(key);
        return found == null ? null : List.copyOf(found);
    }

    public synchronized void invalidateDirectoryCache(long groupId) {
        cachedDirectories.remove(groupId);
    }

    public synchronized void applyEntryMove(long groupId, String oldPath, String newPath) {
        cachedDirectories.remove(groupId);
        if (!Objects.equals(activeGroupId, groupId)
                || oldPath == null || oldPath.isBlank()
                || newPath == null || newPath.isBlank()) {
            return;
        }
        String cur = this.currentDirPath;
        if (cur.equals(oldPath)) {
            this.currentDirPath = newPath;
        } else if (cur.startsWith(oldPath + "/")) {
            this.currentDirPath = newPath + cur.substring(oldPath.length());
        }
    }

    public synchronized void applyEntryDelete(long groupId, String deletedPath) {
        cachedDirectories.remove(groupId);
        if (!Objects.equals(activeGroupId, groupId)
                || deletedPath == null || deletedPath.isBlank()) {
            return;
        }
        String cur = this.currentDirPath;
        if (cur.equals(deletedPath) || cur.startsWith(deletedPath + "/")) {
            this.currentDirPath = "/";
        }
    }

    public synchronized void applyGroupDelete(long groupId) {
        cachedDirectories.remove(groupId);
        invalidateGroupCache();
        if (Objects.equals(activeGroupId, groupId)) {
            clearWorkspace();
        }
    }

    /**
     * Legacy helper delegating to {@link #applyEntryMove(long, String, String)}.
     */
    public synchronized void applyDirRename(long groupId, String oldDirPath, String newDirPath) {
        applyEntryMove(groupId, oldDirPath, newDirPath);
    }

    /**
     * Legacy helper delegating to {@link #applyEntryDelete(long, String)}.
     */
    public synchronized void applyDirDelete(long groupId, String deletedDirPath) {
        applyEntryDelete(groupId, deletedDirPath);
    }

    /**
     * Tracks persisted {@code eventId}s for deduplication across live push and {@code EVENT_SYNC}.
     *
     * @return {@code true} if the event should be processed; {@code false} if duplicate or invalid.
     */
    public synchronized boolean markEventSeen(Long eventId) {
        if (eventId == null) {
            return true;
        }
        if (eventId <= 0L) {
            return false;
        }
        if (eventId <= syncWatermark || seenEventIds.contains(eventId)) {
            return false;
        }
        seenEventIds.add(eventId);
        while (seenEventIds.size() > MAX_SEEN_EVENT_IDS) {
            Long eldest = seenEventIds.iterator().next();
            seenEventIds.remove(eldest);
            if (eldest > syncWatermark) {
                syncWatermark = eldest;
            }
        }
        if (eventId > lastEventId) {
            lastEventId = eventId;
        }
        return true;
    }

    public synchronized void advanceSyncWatermark(long latestEventId) {
        if (latestEventId > syncWatermark) {
            syncWatermark = latestEventId;
        }
        if (latestEventId > lastEventId) {
            lastEventId = latestEventId;
        }
    }

    public synchronized long lastEventId() {
        return lastEventId;
    }

    public synchronized void recordNotification(String eventName, String message) {
        if (recentNotifications.size() >= MAX_NOTIFICATIONS) {
            recentNotifications.remove(0);
        }
        recentNotifications.add(new NotificationEntry(System.currentTimeMillis(), eventName, message));
    }

    public synchronized List<NotificationEntry> recentNotifications() {
        return List.copyOf(recentNotifications);
    }

    public synchronized void resetSyncWatermarks() {
        this.lastAuthenticatedUserId = null;
        this.lastEventId = 0L;
        this.syncWatermark = 0L;
        this.lastEventIdByUser.clear();
        this.seenEventIds.clear();
    }

    public synchronized void clearWorkspace() {
        this.activeGroupId = null;
        this.currentDirPath = "/";
        this.cachedDirectories.clear();
    }

    public synchronized void clear() {
        if (this.userId != null) {
            lastEventIdByUser.put(this.userId, this.lastEventId);
        }
        this.userId = null;
        this.username = null;
        this.fullName = null;
        this.maxUploadBytes = -1L;
        this.cachedGroups = List.of();
        clearWorkspace();
    }

    public Long userId() {
        return userId;
    }

    public String username() {
        return username;
    }

    public String fullName() {
        return fullName;
    }

    public Long activeGroupId() {
        return activeGroupId;
    }

    public String currentDirPath() {
        return currentDirPath;
    }

    public boolean isAuthenticated() {
        return userId != null && username != null;
    }

    public record CachedGroup(long groupId, String name, String description, String role, String adminName) {
    }

    public record CachedDirEntry(String name, boolean isDir, long size, long modifiedAt, String author) {
    }

    public record NotificationEntry(long timestampMs, String eventName, String message) {
    }
}
