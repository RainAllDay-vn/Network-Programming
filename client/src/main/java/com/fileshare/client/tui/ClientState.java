package com.fileshare.client.tui;

/**
 * Local client-side session state tracked for TUI display and command context.
 */
public final class ClientState {

    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;

    public synchronized void setUser(long userId, String username, String fullName) {
        this.userId = userId;
        this.username = username;
        this.fullName = fullName;
    }

    public synchronized void clear() {
        this.userId = null;
        this.username = null;
        this.fullName = null;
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
