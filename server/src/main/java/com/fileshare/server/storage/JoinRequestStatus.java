package com.fileshare.server.storage;

/**
 * Lifecycle status of a group join request.
 */
public enum JoinRequestStatus {
    PENDING,
    ACCEPTED,
    REJECTED,
    CANCELLED
}
