package com.fileshare.server.storage;

/** A sharing group, persisted in {@code groups.csv}. */
public record Group(long groupId, String name, String description, long createdAt) {
}
