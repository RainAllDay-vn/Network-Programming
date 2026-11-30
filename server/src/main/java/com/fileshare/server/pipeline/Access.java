package com.fileshare.server.pipeline;

import com.fileshare.server.storage.Group;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.Role;

/** Group-scoped permission checks, evaluated on every command. */
final class Access {

    private final GroupStore groups;

    Access(GroupStore groups) {
        this.groups = groups;
    }

    Group group(long groupId) throws ApiException {
        return groups.find(groupId)
                .orElseThrow(() -> new ApiException("GROUP_NOT_FOUND", "Group does not exist."));
    }

    Group member(long groupId, long userId) throws ApiException {
        Group group = group(groupId);
        if (groups.role(groupId, userId).isEmpty()) {
            throw new ApiException("FORBIDDEN_NOT_MEMBER", "You are not a member of this group.");
        }
        return group;
    }

    Group admin(long groupId, long userId) throws ApiException {
        Group group = group(groupId);
        if (groups.role(groupId, userId).orElse(null) != Role.ADMIN) {
            throw new ApiException("FORBIDDEN_NOT_ADMIN", "Only Group Admin can perform this action.");
        }
        return group;
    }
}
