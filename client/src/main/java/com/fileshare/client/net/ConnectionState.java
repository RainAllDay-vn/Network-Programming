package com.fileshare.client.net;

/**
 * Client connection lifecycle states matching Slide 12 of Slide_HUST.tex.
 */
public enum ConnectionState {
    DISCONNECTED,
    CONNECTED,
    AUTHENTICATED
}
