package com.fileshare.client.net;

/**
 * Client connection lifecycle states for protocol v2.
 */
public enum ConnectionState {
    DISCONNECTED,
    CONNECTED,
    NEGOTIATED,
    AUTHENTICATED
}
