package com.fileshare.client.tui;

/**
 * Local client-side session state tracked for TUI display and command context.
 */
public final class ClientState {

    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;
    private volatile long groupId;
    private volatile String directory = "/";

    /** Selects the group that folder and file commands act on. */
    public synchronized void enterGroup(long id) {
        this.groupId = id;
        this.directory = "/";
    }

    /** The selected group id, or 0 when none is selected. */
    public long groupId() {
        return groupId;
    }

    public String directory() {
        return directory;
    }

    public void changeDirectory(String path) {
        this.directory = path;
    }

    public synchronized void setUser(long userId, String username, String fullName) {
        this.userId = userId;
        this.username = username;
        this.fullName = fullName;
    }

    public synchronized void clear() {
        this.userId = null;
        this.username = null;
        this.fullName = null;
        this.groupId = 0;
        this.directory = "/";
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

    public boolean isAuthenticated() {
        return userId != null && username != null;
    }
}
