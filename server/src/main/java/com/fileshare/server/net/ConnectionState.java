package com.fileshare.server.net;

/**
 * Client connection lifecycle states for protocol v2.
 */
public enum ConnectionState {
    DISCONNECTED,
    CONNECTED,
    NEGOTIATED,
    AUTHENTICATED
}
