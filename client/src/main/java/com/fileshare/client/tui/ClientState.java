package com.fileshare.client.tui;

/**
 * Local client-side session and workspace state tracked for TUI display and command context.
 */
public final class ClientState {

    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;
    private volatile Long activeGroupId;
    private volatile String currentDirPath = "/";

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

    public synchronized void clearWorkspace() {
        this.activeGroupId = null;
        this.currentDirPath = "/";
    }

    public synchronized void clear() {
        this.userId = null;
        this.username = null;
        this.fullName = null;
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
}
