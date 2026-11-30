package com.fileshare.client.tui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Local client-side session, notification history, and cached workspace state tracked for TUI display.
 */
public final class ClientState {

    private static final int MAX_NOTIFICATIONS = 50;

    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;
    private volatile Long activeGroupId;
    private volatile String currentDirPath = "/";

    private List<CachedGroup> cachedGroups = List.of();
    private final Map<Long, Map<String, List<CachedDirEntry>>> cachedDirectories = new HashMap<>();
    private final List<NotificationEntry> recentNotifications = new ArrayList<>();

    public synchronized void setUser(long userId, String username, String fullName) {
        this.userId = userId;
        this.username = username;
        this.fullName = fullName;
        clearWorkspace();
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

    public synchronized void applyDirRename(long groupId, String oldDirPath, String newDirPath) {
        cachedDirectories.remove(groupId);
        if (!Objects.equals(activeGroupId, groupId)
                || oldDirPath == null || oldDirPath.isBlank()
                || newDirPath == null || newDirPath.isBlank()) {
            return;
        }
        String cur = this.currentDirPath;
        if (cur.equals(oldDirPath)) {
            this.currentDirPath = newDirPath;
        } else if (cur.startsWith(oldDirPath + "/")) {
            this.currentDirPath = newDirPath + cur.substring(oldDirPath.length());
        }
    }

    public synchronized void applyDirDelete(long groupId, String deletedDirPath) {
        cachedDirectories.remove(groupId);
        if (!Objects.equals(activeGroupId, groupId)
                || deletedDirPath == null || deletedDirPath.isBlank()) {
            return;
        }
        String cur = this.currentDirPath;
        if (cur.equals(deletedDirPath) || cur.startsWith(deletedDirPath + "/")) {
            this.currentDirPath = "/";
        }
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

    public synchronized void clearWorkspace() {
        this.activeGroupId = null;
        this.currentDirPath = "/";
        this.cachedDirectories.clear();
    }

    public synchronized void clear() {
        this.userId = null;
        this.username = null;
        this.fullName = null;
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

    public record CachedDirEntry(String name, boolean isDir, long size, long modified, String author) {
    }

    public record NotificationEntry(long timestampMs, String eventName, String message) {
    }
}
