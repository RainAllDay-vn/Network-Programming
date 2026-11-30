package com.fileshare.server.storage;

/**
 * A join request or an invitation. {@code userId} is the user who would become a member;
 * {@code createdBy} is who opened it (the applicant, or the inviting admin).
 */
public record Ticket(
        long id, long groupId, long userId, long createdBy, String message, Status status, long createdAt) {

    public enum Status {
        PENDING,
        ACCEPTED,
        REJECTED
    }

    Ticket withStatus(Status next) {
        return new Ticket(id, groupId, userId, createdBy, message, next, createdAt);
    }
}
