package com.fileshare.server.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Atomic CSV-backed repository for groups, memberships, and join requests
 * ({@code groups.csv}, {@code memberships.csv}, {@code join_requests.csv}).
 */
public final class GroupStore {

    private static final List<String> GROUPS_HEADER = List.of(
            "groupId", "groupName", "description", "adminUserId", "createdAt");
    private static final List<String> MEMBERSHIPS_HEADER = List.of(
            "groupId", "userId", "role", "joinedAt");
    private static final List<String> JOIN_REQUESTS_HEADER = List.of(
            "joinRequestId", "groupId", "userId", "message", "status", "createdAt", "reviewedAt", "reviewedByUserId");
    private static final List<String> INVITES_HEADER = List.of(
            "inviteId", "groupId", "inviteeUserId", "message", "status", "createdAt", "respondedAt", "respondedByUserId");

    private static final int MIN_GROUP_NAME_LEN = 3;
    private static final int MAX_GROUP_NAME_LEN = 64;
    private static final int MAX_TEXT_LEN = 256;

    private final Path groupsCsvPath;
    private final Path membershipsCsvPath;
    private final Path joinRequestsCsvPath;
    private final Path invitesCsvPath;
    private final Path groupsRootDir;
    private final UserStore userStore;

    private final Object lock = new Object();
    private final Map<Long, GroupRecord> groupsById = new HashMap<>();
    private final Map<String, GroupRecord> groupsByNormalizedName = new HashMap<>();
    private final Map<Long, Map<Long, MembershipRecord>> membershipsByGroup = new HashMap<>();
    private final Map<Long, JoinRequestRecord> joinRequestsById = new HashMap<>();
    private final Map<Long, InviteRecord> invitesById = new HashMap<>();

    private long nextGroupId = 1L;
    private long nextJoinRequestId = 1L;
    private long nextInviteId = 1L;

    public GroupStore(Path storageRoot, UserStore userStore) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        this.userStore = Objects.requireNonNull(userStore, "userStore");

        Path dbDir = storageRoot.resolve("db");
        Files.createDirectories(dbDir);
        this.groupsRootDir = storageRoot.resolve("groups");
        Files.createDirectories(groupsRootDir);

        this.groupsCsvPath = dbDir.resolve("groups.csv");
        this.membershipsCsvPath = dbDir.resolve("memberships.csv");
        this.joinRequestsCsvPath = dbDir.resolve("join_requests.csv");
        this.invitesCsvPath = dbDir.resolve("invites.csv");

        loadAllFromDisk();
        if (!Files.exists(invitesCsvPath)) {
            persistInvitesLocked();
        }
    }

    public GroupRecord createGroup(long creatorUserId, String rawGroupName, String rawDescription)
            throws GroupStoreException {
        String groupName = validateGroupName(rawGroupName);
        String description = validateDescription(rawDescription);

        String normalized = normalizeName(groupName);
        long now = System.currentTimeMillis();

        synchronized (lock) {
            if (groupsByNormalizedName.containsKey(normalized)) {
                throw new GroupStoreException("ALREADY_EXISTS", "Group name already exists: " + groupName);
            }

            long groupId = nextGroupId++;
            GroupRecord group = new GroupRecord(groupId, groupName, description, creatorUserId, now);
            MembershipRecord adminMembership = new MembershipRecord(groupId, creatorUserId, GroupRole.ADMIN, now);

            Path groupDir = groupDirectory(groupId);
            try {
                Files.createDirectories(groupDir);
            } catch (IOException e) {
                nextGroupId--;
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to create group directory: " + e.getMessage());
            }

            groupsById.put(groupId, group);
            groupsByNormalizedName.put(normalized, group);
            Map<Long, MembershipRecord> groupMembers = new LinkedHashMap<>();
            groupMembers.put(creatorUserId, adminMembership);
            membershipsByGroup.put(groupId, groupMembers);

            try {
                persistGroupsLocked();
                persistMembershipsLocked();
            } catch (IOException e) {
                groupsById.remove(groupId);
                groupsByNormalizedName.remove(normalized);
                membershipsByGroup.remove(groupId);
                nextGroupId--;
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist group: " + e.getMessage());
            }
            return group;
        }
    }

    public GroupRecord updateGroup(long adminUserId, long groupId, String newGroupName, String newDescription)
            throws GroupStoreException {
        synchronized (lock) {
            GroupRecord existing = requireGroupLocked(groupId);
            requireAdminLocked(groupId, adminUserId, "Only Group Admin can update group metadata.");

            String resolvedName = newGroupName == null ? existing.groupName() : validateGroupName(newGroupName);
            String resolvedDescription = newDescription == null ? existing.description() : validateDescription(newDescription);

            String oldNormalized = normalizeName(existing.groupName());
            String newNormalized = normalizeName(resolvedName);
            GroupRecord conflict = groupsByNormalizedName.get(newNormalized);
            if (conflict != null && conflict.groupId() != groupId) {
                throw new GroupStoreException("ALREADY_EXISTS", "Group name already exists: " + resolvedName);
            }

            GroupRecord updated = new GroupRecord(
                    groupId,
                    resolvedName,
                    resolvedDescription,
                    existing.adminUserId(),
                    existing.createdAt());

            groupsById.put(groupId, updated);
            if (!oldNormalized.equals(newNormalized)) {
                groupsByNormalizedName.remove(oldNormalized);
            }
            groupsByNormalizedName.put(newNormalized, updated);

            try {
                persistGroupsLocked();
            } catch (IOException e) {
                groupsById.put(groupId, existing);
                if (!oldNormalized.equals(newNormalized)) {
                    groupsByNormalizedName.remove(newNormalized);
                }
                groupsByNormalizedName.put(oldNormalized, existing);
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist group update: " + e.getMessage());
            }
            return updated;
        }
    }

    public DeleteGroupResult deleteGroup(long groupId, long adminUserId) throws GroupStoreException {
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            requireAdminLocked(groupId, adminUserId, "Only Group Admin can delete the group.");

            List<Long> affectedMemberUserIds = sortedMemberUserIdsLocked(groupId);
            String normalizedName = normalizeName(group.groupName());

            GroupRecord removedGroup = groupsById.remove(groupId);
            groupsByNormalizedName.remove(normalizedName);
            Map<Long, MembershipRecord> removedMemberships = membershipsByGroup.remove(groupId);

            Map<Long, JoinRequestRecord> removedRequests = new LinkedHashMap<>();
            for (Map.Entry<Long, JoinRequestRecord> entry : new ArrayList<>(joinRequestsById.entrySet())) {
                if (entry.getValue().groupId() == groupId) {
                    removedRequests.put(entry.getKey(), entry.getValue());
                    joinRequestsById.remove(entry.getKey());
                }
            }

            Map<Long, InviteRecord> removedInvites = new LinkedHashMap<>();
            for (Map.Entry<Long, InviteRecord> entry : new ArrayList<>(invitesById.entrySet())) {
                if (entry.getValue().groupId() == groupId) {
                    removedInvites.put(entry.getKey(), entry.getValue());
                    invitesById.remove(entry.getKey());
                }
            }

            boolean groupsPersisted = false;
            boolean membershipsPersisted = false;
            try {
                persistGroupsLocked();
                groupsPersisted = true;
                persistMembershipsLocked();
                membershipsPersisted = true;
                persistJoinRequestsLocked();
                persistInvitesLocked();
            } catch (IOException e) {
                groupsById.put(groupId, removedGroup);
                groupsByNormalizedName.put(normalizedName, removedGroup);
                if (removedMemberships != null) {
                    membershipsByGroup.put(groupId, removedMemberships);
                }
                joinRequestsById.putAll(removedRequests);
                invitesById.putAll(removedInvites);
                restorePersistedCsvsBestEffort(groupsPersisted, membershipsPersisted);
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist group deletion: " + e.getMessage());
            }

            try {
                deleteDirectoryRecursively(groupDirectory(groupId));
            } catch (IOException e) {
                throw new GroupStoreException(
                        "INTERNAL_ERROR",
                        "Removed group metadata but failed to delete group directory: " + e.getMessage());
            }
            return new DeleteGroupResult(groupId, group.groupName(), affectedMemberUserIds);
        }
    }

    public List<GroupSummary> listGroups(long userId, String rawFilter) throws GroupStoreException {
        String filter = (rawFilter == null || rawFilter.isBlank()) ? "ALL" : rawFilter.trim().toUpperCase(Locale.ROOT);
        if (!"ALL".equals(filter) && !"MY_GROUPS".equals(filter)) {
            throw new GroupStoreException("BAD_REQUEST", "filter must be 'ALL' or 'MY_GROUPS'.");
        }

        synchronized (lock) {
            List<GroupRecord> ordered = new ArrayList<>(groupsById.values());
            ordered.sort(Comparator.comparingLong(GroupRecord::groupId));

            List<GroupSummary> result = new ArrayList<>();
            for (GroupRecord g : ordered) {
                MembershipRecord membership = getMembershipLocked(g.groupId(), userId);
                if ("MY_GROUPS".equals(filter) && membership == null) {
                    continue;
                }
                String role = membership != null ? membership.role().name() : "NONE";
                String adminName = userStore.findById(g.adminUserId())
                        .map(UserRecord::username)
                        .orElse("unknown");
                result.add(new GroupSummary(g.groupId(), g.groupName(), g.description(), role, adminName, g.adminUserId()));
            }
            return result;
        }
    }

    public CreateJoinRequestResult createJoinRequest(long userId, long groupId, String rawMessage)
            throws GroupStoreException {
        String message = rawMessage == null ? "" : rawMessage.trim();
        if (message.length() > MAX_TEXT_LEN) {
            throw new GroupStoreException("BAD_REQUEST", "message must not exceed " + MAX_TEXT_LEN + " characters.");
        }
        UserRecord applicant = userStore.findById(userId)
                .orElseThrow(() -> new GroupStoreException("UNAUTHENTICATED", "User account not found."));

        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            if (getMembershipLocked(groupId, userId) != null) {
                throw new GroupStoreException("ALREADY_MEMBER", "You are already a member of group " + groupId + ".");
            }
            for (JoinRequestRecord existing : joinRequestsById.values()) {
                if (existing.groupId() == groupId
                        && existing.userId() == userId
                        && existing.status() == JoinRequestStatus.PENDING) {
                    throw new GroupStoreException(
                            "JOIN_REQUEST_EXISTS",
                            "A pending join request already exists (joinRequestId=" + existing.joinRequestId() + ").");
                }
            }

            long reqId = nextJoinRequestId++;
            JoinRequestRecord req = new JoinRequestRecord(
                    reqId,
                    groupId,
                    userId,
                    message,
                    JoinRequestStatus.PENDING,
                    System.currentTimeMillis(),
                    null,
                    null);
            joinRequestsById.put(reqId, req);
            try {
                persistJoinRequestsLocked();
            } catch (IOException e) {
                joinRequestsById.remove(reqId);
                nextJoinRequestId--;
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist join request: " + e.getMessage());
            }
            return new CreateJoinRequestResult(req, group, applicant);
        }
    }

    public ReviewResult reviewJoinRequest(long adminUserId, long joinRequestId, String rawDecision)
            throws GroupStoreException {
        synchronized (lock) {
            JoinRequestRecord existing = joinRequestsById.get(joinRequestId);
            if (existing == null) {
                throw new GroupStoreException("NOT_FOUND", "Join request not found: " + joinRequestId);
            }
            GroupRecord group = requireGroupLocked(existing.groupId());
            requireAdminLocked(group.groupId(), adminUserId, "Only Group Admin can review join requests.");

            String decision = rawDecision == null ? "" : rawDecision.trim().toUpperCase(Locale.ROOT);
            if (!"ACCEPT".equals(decision) && !"REJECT".equals(decision)) {
                throw new GroupStoreException("BAD_REQUEST", "decision must be 'ACCEPT' or 'REJECT'.");
            }
            if (existing.status() != JoinRequestStatus.PENDING) {
                throw new GroupStoreException(
                        "JOIN_REQUEST_ALREADY_REVIEWED",
                        "Join request " + joinRequestId + " already reviewed (" + existing.status() + ").");
            }

            long now = System.currentTimeMillis();
            JoinRequestStatus nextStatus = "ACCEPT".equals(decision)
                    ? JoinRequestStatus.ACCEPTED
                    : JoinRequestStatus.REJECTED;
            JoinRequestRecord updated = new JoinRequestRecord(
                    existing.joinRequestId(),
                    existing.groupId(),
                    existing.userId(),
                    existing.message(),
                    nextStatus,
                    existing.createdAt(),
                    now,
                    adminUserId);

            MembershipRecord addedMembership = null;
            Map<Long, MembershipRecord> groupMembers =
                    membershipsByGroup.computeIfAbsent(group.groupId(), id -> new LinkedHashMap<>());
            boolean addedNewMember = false;

            joinRequestsById.put(joinRequestId, updated);
            if (nextStatus == JoinRequestStatus.ACCEPTED && !groupMembers.containsKey(existing.userId())) {
                addedMembership = new MembershipRecord(group.groupId(), existing.userId(), GroupRole.MEMBER, now);
                groupMembers.put(existing.userId(), addedMembership);
                addedNewMember = true;
            }

            try {
                persistJoinRequestsLocked();
                if (addedNewMember) {
                    persistMembershipsLocked();
                }
            } catch (IOException e) {
                joinRequestsById.put(joinRequestId, existing);
                if (addedNewMember && addedMembership != null) {
                    groupMembers.remove(existing.userId(), addedMembership);
                }
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist join review: " + e.getMessage());
            }
            return new ReviewResult(updated, group);
        }
    }

    public List<JoinRequestSummary> listPendingJoinRequests(long adminUserId, long groupId)
            throws GroupStoreException {
        return listJoinRequests(adminUserId, groupId, "PENDING");
    }

    public List<JoinRequestSummary> listJoinRequests(long adminUserId, long groupId, String rawStatusFilter)
            throws GroupStoreException {
        String filter = normalizeStatusFilter(rawStatusFilter, "PENDING");
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            requireAdminLocked(groupId, adminUserId, "Only Group Admin can view join requests.");

            List<JoinRequestRecord> matches = new ArrayList<>();
            for (JoinRequestRecord r : joinRequestsById.values()) {
                if (r.groupId() == groupId && matchesStatusFilter(r.status(), filter)) {
                    matches.add(r);
                }
            }
            matches.sort(Comparator.comparingLong(JoinRequestRecord::joinRequestId));

            List<JoinRequestSummary> result = new ArrayList<>(matches.size());
            for (JoinRequestRecord r : matches) {
                result.add(toJoinRequestSummary(r, group.groupName()));
            }
            return result;
        }
    }

    public List<JoinRequestSummary> listMyJoinRequests(long userId, String rawStatusFilter)
            throws GroupStoreException {
        String filter = normalizeStatusFilter(rawStatusFilter, "ALL");
        synchronized (lock) {
            List<JoinRequestRecord> matches = new ArrayList<>();
            for (JoinRequestRecord r : joinRequestsById.values()) {
                if (r.userId() == userId && matchesStatusFilter(r.status(), filter)) {
                    matches.add(r);
                }
            }
            matches.sort(Comparator.comparingLong(JoinRequestRecord::joinRequestId));

            List<JoinRequestSummary> result = new ArrayList<>(matches.size());
            for (JoinRequestRecord r : matches) {
                GroupRecord group = groupsById.get(r.groupId());
                String groupName = group != null ? group.groupName() : "unknown";
                result.add(toJoinRequestSummary(r, groupName));
            }
            return result;
        }
    }

    public CancelJoinRequestResult cancelJoinRequest(long userId, long joinRequestId)
            throws GroupStoreException {
        synchronized (lock) {
            JoinRequestRecord existing = joinRequestsById.get(joinRequestId);
            if (existing == null) {
                throw new GroupStoreException("NOT_FOUND", "Join request not found: " + joinRequestId);
            }
            if (existing.userId() != userId) {
                throw new GroupStoreException("FORBIDDEN_NOT_OWNER", "You can only cancel your own join request.");
            }
            if (existing.status() != JoinRequestStatus.PENDING) {
                throw new GroupStoreException(
                        "JOIN_REQUEST_ALREADY_REVIEWED",
                        "Join request " + joinRequestId + " already reviewed (" + existing.status() + ").");
            }

            GroupRecord group = requireGroupLocked(existing.groupId());
            UserRecord applicant = userStore.findById(userId)
                    .orElseThrow(() -> new GroupStoreException("NOT_FOUND", "User account not found: " + userId));

            JoinRequestRecord updated = new JoinRequestRecord(
                    existing.joinRequestId(),
                    existing.groupId(),
                    existing.userId(),
                    existing.message(),
                    JoinRequestStatus.CANCELLED,
                    existing.createdAt(),
                    System.currentTimeMillis(),
                    null);

            joinRequestsById.put(joinRequestId, updated);
            try {
                persistJoinRequestsLocked();
            } catch (IOException e) {
                joinRequestsById.put(joinRequestId, existing);
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist join cancellation: " + e.getMessage());
            }
            return new CancelJoinRequestResult(updated, group, applicant);
        }
    }

    public CreateInviteResult createInvite(long groupId, long actorUserId, String username, String message)
            throws GroupStoreException {
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            requireAdminLocked(groupId, actorUserId, "Only Group Admin can invite members.");

            String trimmedMessage = message == null ? "" : message.trim();
            if (trimmedMessage.length() > MAX_TEXT_LEN) {
                throw new GroupStoreException("BAD_REQUEST", "message must not exceed " + MAX_TEXT_LEN + " characters.");
            }
            UserRecord invitee = userStore.findByUsername(username == null ? "" : username.trim())
                    .orElseThrow(() -> new GroupStoreException(
                            "NOT_FOUND", "User not found: " + username));
            if (getMembershipLocked(groupId, invitee.userId()) != null) {
                throw new GroupStoreException(
                        "ALREADY_MEMBER",
                        "User " + invitee.username() + " is already a member of group " + groupId + ".");
            }
            for (InviteRecord existing : invitesById.values()) {
                if (existing.groupId() == groupId
                        && existing.inviteeUserId() == invitee.userId()
                        && existing.status() == InviteStatus.PENDING) {
                    throw new GroupStoreException(
                            "INVITE_EXISTS",
                            "A pending invite already exists (inviteId=" + existing.inviteId() + ").");
                }
            }

            long inviteId = nextInviteId++;
            InviteRecord invite = new InviteRecord(
                    inviteId,
                    groupId,
                    invitee.userId(),
                    trimmedMessage,
                    InviteStatus.PENDING,
                    System.currentTimeMillis(),
                    null,
                    null);
            invitesById.put(inviteId, invite);
            try {
                persistInvitesLocked();
            } catch (IOException e) {
                invitesById.remove(inviteId);
                nextInviteId--;
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist invite: " + e.getMessage());
            }
            return new CreateInviteResult(invite, group, invitee);
        }
    }

    public List<InviteSummary> listMyInvites(long userId, String rawStatusFilter) throws GroupStoreException {
        String filter = normalizeStatusFilter(rawStatusFilter, "ALL");
        synchronized (lock) {
            List<InviteRecord> matches = new ArrayList<>();
            for (InviteRecord invite : invitesById.values()) {
                if (invite.inviteeUserId() == userId && matchesInviteStatusFilter(invite.status(), filter)) {
                    matches.add(invite);
                }
            }
            matches.sort(Comparator.comparingLong(InviteRecord::inviteId));

            List<InviteSummary> result = new ArrayList<>(matches.size());
            for (InviteRecord invite : matches) {
                GroupRecord group = groupsById.get(invite.groupId());
                String groupName = group != null ? group.groupName() : "unknown";
                result.add(toInviteSummary(invite, groupName));
            }
            return result;
        }
    }

    public List<InviteSummary> listInvites(long groupId, long actorUserId, String rawStatusFilter)
            throws GroupStoreException {
        String filter = normalizeStatusFilter(rawStatusFilter, "PENDING");
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            requireAdminLocked(groupId, actorUserId, "Only Group Admin can view invites.");

            List<InviteRecord> matches = new ArrayList<>();
            for (InviteRecord invite : invitesById.values()) {
                if (invite.groupId() == groupId && matchesInviteStatusFilter(invite.status(), filter)) {
                    matches.add(invite);
                }
            }
            matches.sort(Comparator.comparingLong(InviteRecord::inviteId));

            List<InviteSummary> result = new ArrayList<>(matches.size());
            for (InviteRecord invite : matches) {
                result.add(toInviteSummary(invite, group.groupName()));
            }
            return result;
        }
    }

    public RespondInviteResult respondToInvite(long inviteId, long actorUserId, String rawDecision)
            throws GroupStoreException {
        synchronized (lock) {
            InviteRecord existing = invitesById.get(inviteId);
            if (existing == null) {
                throw new GroupStoreException("NOT_FOUND", "Invite not found: " + inviteId);
            }
            if (existing.inviteeUserId() != actorUserId) {
                throw new GroupStoreException(
                        "FORBIDDEN_NOT_INVITEE", "You can only respond to your own invites.");
            }
            String decision = rawDecision == null ? "" : rawDecision.trim().toUpperCase(Locale.ROOT);
            if (!"ACCEPT".equals(decision) && !"REJECT".equals(decision)) {
                throw new GroupStoreException("BAD_REQUEST", "decision must be 'ACCEPT' or 'REJECT'.");
            }
            if (existing.status() != InviteStatus.PENDING) {
                throw new GroupStoreException(
                        "INVITE_ALREADY_RESPONDED",
                        "Invite " + inviteId + " already responded (" + existing.status() + ").");
            }

            GroupRecord group = requireGroupLocked(existing.groupId());
            UserRecord invitee = userStore.findById(actorUserId)
                    .orElseThrow(() -> new GroupStoreException("NOT_FOUND", "User account not found: " + actorUserId));

            long now = System.currentTimeMillis();
            InviteStatus nextStatus = "ACCEPT".equals(decision) ? InviteStatus.ACCEPTED : InviteStatus.REJECTED;
            InviteRecord updated = new InviteRecord(
                    existing.inviteId(),
                    existing.groupId(),
                    existing.inviteeUserId(),
                    existing.message(),
                    nextStatus,
                    existing.createdAt(),
                    now,
                    actorUserId);

            boolean addedNewMember = false;
            invitesById.put(inviteId, updated);
            if (nextStatus == InviteStatus.ACCEPTED
                    && getMembershipLocked(group.groupId(), invitee.userId()) == null) {
                Map<Long, MembershipRecord> groupMembers =
                        membershipsByGroup.computeIfAbsent(group.groupId(), id -> new LinkedHashMap<>());
                groupMembers.put(
                        invitee.userId(),
                        new MembershipRecord(group.groupId(), invitee.userId(), GroupRole.MEMBER, now));
                addedNewMember = true;
            }

            try {
                persistInvitesLocked();
                if (addedNewMember) {
                    persistMembershipsLocked();
                }
            } catch (IOException e) {
                invitesById.put(inviteId, existing);
                if (addedNewMember) {
                    Map<Long, MembershipRecord> groupMembers = membershipsByGroup.get(group.groupId());
                    if (groupMembers != null) {
                        groupMembers.remove(invitee.userId());
                    }
                }
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist invite response: " + e.getMessage());
            }
            return new RespondInviteResult(updated, group, invitee);
        }
    }

    public CancelInviteResult cancelInvite(long inviteId, long actorUserId) throws GroupStoreException {
        synchronized (lock) {
            InviteRecord existing = invitesById.get(inviteId);
            if (existing == null) {
                throw new GroupStoreException("NOT_FOUND", "Invite not found: " + inviteId);
            }
            GroupRecord group = requireGroupLocked(existing.groupId());
            requireAdminLocked(existing.groupId(), actorUserId, "Only Group Admin can cancel invites.");
            if (existing.status() != InviteStatus.PENDING) {
                throw new GroupStoreException(
                        "INVITE_ALREADY_RESPONDED",
                        "Invite " + inviteId + " already responded (" + existing.status() + ").");
            }

            UserRecord invitee = userStore.findById(existing.inviteeUserId())
                    .orElseThrow(() -> new GroupStoreException(
                            "NOT_FOUND", "User account not found: " + existing.inviteeUserId()));

            InviteRecord updated = new InviteRecord(
                    existing.inviteId(),
                    existing.groupId(),
                    existing.inviteeUserId(),
                    existing.message(),
                    InviteStatus.CANCELLED,
                    existing.createdAt(),
                    System.currentTimeMillis(),
                    null);

            invitesById.put(inviteId, updated);
            try {
                persistInvitesLocked();
            } catch (IOException e) {
                invitesById.put(inviteId, existing);
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist invite cancellation: " + e.getMessage());
            }
            return new CancelInviteResult(updated, group, invitee);
        }
    }

    public KickMemberResult kickMember(long adminUserId, long groupId, long targetUserId)
            throws GroupStoreException {
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            requireAdminLocked(groupId, adminUserId, "Only Group Admin can kick members.");

            if (targetUserId == group.adminUserId()) {
                throw new GroupStoreException("CANNOT_KICK_ADMIN", "Cannot kick the Group Admin.");
            }

            Map<Long, MembershipRecord> groupMembers = membershipsByGroup.get(groupId);
            MembershipRecord targetMembership = groupMembers == null ? null : groupMembers.get(targetUserId);
            if (targetMembership == null) {
                throw new GroupStoreException("NOT_FOUND", "User " + targetUserId + " is not a member of group " + groupId + ".");
            }
            if (targetMembership.role() == GroupRole.ADMIN) {
                throw new GroupStoreException("CANNOT_KICK_ADMIN", "Cannot kick the Group Admin.");
            }

            groupMembers.remove(targetUserId);
            List<InviteRecord> previousInvites =
                    cancelPendingInvitesForMemberLocked(groupId, targetUserId, System.currentTimeMillis());
            try {
                persistMembershipsLocked();
                persistInvitesLocked();
            } catch (IOException e) {
                groupMembers.put(targetUserId, targetMembership);
                restoreInvitesLocked(previousInvites);
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist member kick: " + e.getMessage());
            }

            String kickedUsername = resolveUsername(targetUserId);
            return new KickMemberResult(group, targetUserId, kickedUsername, sortedMemberUserIdsLocked(groupId));
        }
    }

    public TransferAdminResult transferAdmin(long adminUserId, long groupId, long targetUserId)
            throws GroupStoreException {
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            requireAdminLocked(groupId, adminUserId, "Only Group Admin can transfer admin ownership.");

            if (targetUserId == adminUserId) {
                throw new GroupStoreException("BAD_REQUEST", "Target user is already the Group Admin.");
            }

            Map<Long, MembershipRecord> groupMembers = membershipsByGroup.get(groupId);
            MembershipRecord adminMembership = groupMembers == null ? null : groupMembers.get(adminUserId);
            MembershipRecord targetMembership = groupMembers == null ? null : groupMembers.get(targetUserId);
            if (targetMembership == null) {
                throw new GroupStoreException("NOT_FOUND", "User " + targetUserId + " is not a member of group " + groupId + ".");
            }

            GroupRecord updatedGroup = new GroupRecord(
                    group.groupId(),
                    group.groupName(),
                    group.description(),
                    targetUserId,
                    group.createdAt());
            MembershipRecord demotedAdmin = new MembershipRecord(
                    groupId,
                    adminUserId,
                    GroupRole.MEMBER,
                    adminMembership.joinedAt());
            MembershipRecord promotedTarget = new MembershipRecord(
                    groupId,
                    targetUserId,
                    GroupRole.ADMIN,
                    targetMembership.joinedAt());

            String normalizedName = normalizeName(group.groupName());
            groupsById.put(groupId, updatedGroup);
            groupsByNormalizedName.put(normalizedName, updatedGroup);
            groupMembers.put(adminUserId, demotedAdmin);
            groupMembers.put(targetUserId, promotedTarget);

            boolean groupsPersisted = false;
            try {
                persistGroupsLocked();
                groupsPersisted = true;
                persistMembershipsLocked();
            } catch (IOException e) {
                groupsById.put(groupId, group);
                groupsByNormalizedName.put(normalizedName, group);
                groupMembers.put(adminUserId, adminMembership);
                groupMembers.put(targetUserId, targetMembership);
                if (groupsPersisted) {
                    try {
                        persistGroupsLocked();
                    } catch (IOException ignored) {
                    }
                }
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist admin transfer: " + e.getMessage());
            }

            return new TransferAdminResult(
                    updatedGroup,
                    adminUserId,
                    targetUserId,
                    resolveUsername(adminUserId),
                    resolveUsername(targetUserId),
                    sortedMemberUserIdsLocked(groupId));
        }
    }

    public List<MemberSummary> listMembers(long requesterUserId, long groupId) throws GroupStoreException {
        synchronized (lock) {
            requireGroupLocked(groupId);
            if (getMembershipLocked(groupId, requesterUserId) == null) {
                throw new GroupStoreException("FORBIDDEN_NOT_MEMBER", "Only group members can view the member roster.");
            }

            Map<Long, MembershipRecord> groupMembers = membershipsByGroup.getOrDefault(groupId, Map.of());
            List<MembershipRecord> ordered = new ArrayList<>(groupMembers.values());
            ordered.sort(Comparator
                    .comparing((MembershipRecord m) -> m.role() == GroupRole.ADMIN ? 0 : 1)
                    .thenComparingLong(MembershipRecord::userId));

            List<MemberSummary> result = new ArrayList<>(ordered.size());
            for (MembershipRecord m : ordered) {
                Optional<UserRecord> userOpt = userStore.findById(m.userId());
                String username = userOpt.map(UserRecord::username).orElse("unknown");
                String fullName = userOpt.map(UserRecord::fullName).orElse("");
                result.add(new MemberSummary(m.userId(), username, fullName, m.role(), m.joinedAt()));
            }
            return result;
        }
    }

    public void leaveGroup(long userId, long groupId) throws GroupStoreException {
        synchronized (lock) {
            requireGroupLocked(groupId);
            MembershipRecord membership = getMembershipLocked(groupId, userId);
            if (membership == null) {
                throw new GroupStoreException("FORBIDDEN_NOT_MEMBER", "You are not a member of group " + groupId + ".");
            }
            if (membership.role() == GroupRole.ADMIN) {
                throw new GroupStoreException("ADMIN_CANNOT_LEAVE", "Group Admin cannot leave their own group.");
            }

            Map<Long, MembershipRecord> groupMembers = membershipsByGroup.get(groupId);
            MembershipRecord removed = groupMembers.remove(userId);
            List<InviteRecord> previousInvites =
                    cancelPendingInvitesForMemberLocked(groupId, userId, System.currentTimeMillis());
            try {
                persistMembershipsLocked();
                persistInvitesLocked();
            } catch (IOException e) {
                groupMembers.put(userId, removed);
                restoreInvitesLocked(previousInvites);
                throw new GroupStoreException("INTERNAL_ERROR", "Failed to persist group leave: " + e.getMessage());
            }
        }
    }

    public Optional<GroupRecord> findGroup(long groupId) {
        synchronized (lock) {
            return Optional.ofNullable(groupsById.get(groupId));
        }
    }

    public Optional<GroupRole> getRole(long groupId, long userId) {
        synchronized (lock) {
            MembershipRecord m = getMembershipLocked(groupId, userId);
            return m == null ? Optional.empty() : Optional.of(m.role());
        }
    }

    public List<Long> listMemberUserIds(long groupId) {
        synchronized (lock) {
            Map<Long, MembershipRecord> map = membershipsByGroup.get(groupId);
            if (map == null || map.isEmpty()) {
                return List.of();
            }
            return List.copyOf(map.keySet());
        }
    }

    public Path groupDirectory(long groupId) {
        return groupsRootDir.resolve(Long.toString(groupId));
    }

    private GroupRecord requireGroupLocked(long groupId) throws GroupStoreException {
        GroupRecord g = groupsById.get(groupId);
        if (g == null) {
            throw new GroupStoreException("NOT_FOUND", "Group not found: " + groupId);
        }
        return g;
    }

    private void requireAdminLocked(long groupId, long userId, String message) throws GroupStoreException {
        MembershipRecord caller = getMembershipLocked(groupId, userId);
        if (caller == null || caller.role() != GroupRole.ADMIN) {
            throw new GroupStoreException("FORBIDDEN_NOT_ADMIN", message);
        }
    }

    private MembershipRecord getMembershipLocked(long groupId, long userId) {
        Map<Long, MembershipRecord> map = membershipsByGroup.get(groupId);
        return map == null ? null : map.get(userId);
    }

    /**
     * Cancels every PENDING invite for {@code (groupId, userId)} in memory and returns the
     * previous records so a failed persist can be rolled back via {@link #restoreInvitesLocked}.
     */
    private List<InviteRecord> cancelPendingInvitesForMemberLocked(long groupId, long userId, long now) {
        List<InviteRecord> previous = new ArrayList<>();
        for (InviteRecord invite : invitesById.values()) {
            if (invite.groupId() == groupId
                    && invite.inviteeUserId() == userId
                    && invite.status() == InviteStatus.PENDING) {
                previous.add(invite);
                invitesById.put(invite.inviteId(), new InviteRecord(
                        invite.inviteId(),
                        invite.groupId(),
                        invite.inviteeUserId(),
                        invite.message(),
                        InviteStatus.CANCELLED,
                        invite.createdAt(),
                        now,
                        null));
            }
        }
        return previous;
    }

    private void restoreInvitesLocked(List<InviteRecord> previous) {
        for (InviteRecord invite : previous) {
            invitesById.put(invite.inviteId(), invite);
        }
    }

    private List<Long> sortedMemberUserIdsLocked(long groupId) {
        Map<Long, MembershipRecord> map = membershipsByGroup.get(groupId);
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(map.keySet());
        ids.sort(Long::compare);
        return List.copyOf(ids);
    }

    private String resolveUsername(long userId) {
        return userStore.findById(userId).map(UserRecord::username).orElse("unknown");
    }

    private JoinRequestSummary toJoinRequestSummary(JoinRequestRecord r, String groupName) {
        Optional<UserRecord> userOpt = userStore.findById(r.userId());
        String username = userOpt.map(UserRecord::username).orElse("unknown");
        String fullName = userOpt.map(UserRecord::fullName).orElse("");
        return new JoinRequestSummary(
                r.joinRequestId(),
                r.groupId(),
                groupName,
                r.userId(),
                username,
                fullName,
                r.message(),
                r.status(),
                r.createdAt(),
                r.reviewedAt());
    }

    private static String validateGroupName(String rawGroupName) throws GroupStoreException {
        String groupName = rawGroupName == null ? "" : rawGroupName.trim();
        if (groupName.length() < MIN_GROUP_NAME_LEN || groupName.length() > MAX_GROUP_NAME_LEN) {
            throw new GroupStoreException(
                    "BAD_REQUEST",
                    "groupName must be " + MIN_GROUP_NAME_LEN + "-" + MAX_GROUP_NAME_LEN + " characters.");
        }
        return groupName;
    }

    private static String validateDescription(String rawDescription) throws GroupStoreException {
        String description = rawDescription == null ? "" : rawDescription.trim();
        if (description.length() > MAX_TEXT_LEN) {
            throw new GroupStoreException(
                    "BAD_REQUEST",
                    "description must not exceed " + MAX_TEXT_LEN + " characters.");
        }
        return description;
    }

    private static String normalizeStatusFilter(String rawFilter, String defaultFilter) throws GroupStoreException {
        String filter = (rawFilter == null || rawFilter.isBlank())
                ? defaultFilter
                : rawFilter.trim().toUpperCase(Locale.ROOT);
        if ("ALL".equals(filter)) {
            return filter;
        }
        try {
            JoinRequestStatus.valueOf(filter);
            return filter;
        } catch (IllegalArgumentException e) {
            throw new GroupStoreException(
                    "BAD_REQUEST",
                    "status must be ALL, PENDING, ACCEPTED, REJECTED, or CANCELLED.");
        }
    }

    private static boolean matchesStatusFilter(JoinRequestStatus status, String filter) {
        return "ALL".equals(filter) || status.name().equals(filter);
    }

    private static boolean matchesInviteStatusFilter(InviteStatus status, String filter) {
        return "ALL".equals(filter) || status.name().equals(filter);
    }

    private InviteSummary toInviteSummary(InviteRecord invite, String groupName) {
        Optional<UserRecord> userOpt = userStore.findById(invite.inviteeUserId());
        String username = userOpt.map(UserRecord::username).orElse("unknown");
        String fullName = userOpt.map(UserRecord::fullName).orElse("");
        return new InviteSummary(
                invite.inviteId(),
                invite.groupId(),
                groupName,
                invite.inviteeUserId(),
                username,
                fullName,
                invite.message(),
                invite.status(),
                invite.createdAt(),
                invite.respondedAt());
    }

    private void restorePersistedCsvsBestEffort(boolean restoreGroups, boolean restoreMemberships) {
        if (restoreGroups) {
            try {
                persistGroupsLocked();
            } catch (IOException ignored) {
            }
        }
        if (restoreMemberships) {
            try {
                persistMembershipsLocked();
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteDirectoryRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private void loadAllFromDisk() throws IOException {
        synchronized (lock) {
            loadGroupsLocked();
            loadMembershipsLocked();
            loadJoinRequestsLocked();
            loadInvitesLocked();
        }
    }

    private void loadGroupsLocked() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(groupsCsvPath);
        if (rows.isEmpty()) {
            return;
        }
        int start = GROUPS_HEADER.equals(rows.get(0)) ? 1 : 0;
        long maxId = 0L;
        for (int i = start; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.size() != GROUPS_HEADER.size()) {
                throw new IOException("Corrupted groups.csv row " + (i + 1));
            }
            long groupId = Long.parseLong(row.get(0));
            String name = row.get(1);
            String desc = row.get(2);
            long adminUserId = Long.parseLong(row.get(3));
            long createdAt = Long.parseLong(row.get(4));

            GroupRecord g = new GroupRecord(groupId, name, desc, adminUserId, createdAt);
            groupsById.put(groupId, g);
            groupsByNormalizedName.put(normalizeName(name), g);
            Files.createDirectories(groupDirectory(groupId));
            if (groupId > maxId) {
                maxId = groupId;
            }
        }
        nextGroupId = maxId + 1L;
    }

    private void loadMembershipsLocked() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(membershipsCsvPath);
        if (rows.isEmpty()) {
            return;
        }
        int start = MEMBERSHIPS_HEADER.equals(rows.get(0)) ? 1 : 0;
        for (int i = start; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.size() != MEMBERSHIPS_HEADER.size()) {
                throw new IOException("Corrupted memberships.csv row " + (i + 1));
            }
            long groupId = Long.parseLong(row.get(0));
            long userId = Long.parseLong(row.get(1));
            GroupRole role = GroupRole.valueOf(row.get(2));
            long joinedAt = Long.parseLong(row.get(3));

            membershipsByGroup
                    .computeIfAbsent(groupId, id -> new LinkedHashMap<>())
                    .put(userId, new MembershipRecord(groupId, userId, role, joinedAt));
        }
    }

    private void loadJoinRequestsLocked() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(joinRequestsCsvPath);
        if (rows.isEmpty()) {
            return;
        }
        int start = JOIN_REQUESTS_HEADER.equals(rows.get(0)) ? 1 : 0;
        long maxId = 0L;
        for (int i = start; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.size() != JOIN_REQUESTS_HEADER.size()) {
                throw new IOException("Corrupted join_requests.csv row " + (i + 1));
            }
            long reqId = Long.parseLong(row.get(0));
            long groupId = Long.parseLong(row.get(1));
            long userId = Long.parseLong(row.get(2));
            String message = row.get(3);
            JoinRequestStatus status = JoinRequestStatus.valueOf(row.get(4));
            long createdAt = Long.parseLong(row.get(5));
            Long reviewedAt = row.get(6).isEmpty() ? null : Long.parseLong(row.get(6));
            Long reviewedBy = row.get(7).isEmpty() ? null : Long.parseLong(row.get(7));

            joinRequestsById.put(
                    reqId,
                    new JoinRequestRecord(reqId, groupId, userId, message, status, createdAt, reviewedAt, reviewedBy));
            if (reqId > maxId) {
                maxId = reqId;
            }
        }
        nextJoinRequestId = maxId + 1L;
    }

    private void loadInvitesLocked() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(invitesCsvPath);
        if (rows.isEmpty()) {
            return;
        }
        int start = INVITES_HEADER.equals(rows.get(0)) ? 1 : 0;
        long maxId = 0L;
        for (int i = start; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.size() != INVITES_HEADER.size()) {
                throw new IOException("Corrupted invites.csv row " + (i + 1));
            }
            long inviteId = Long.parseLong(row.get(0));
            long groupId = Long.parseLong(row.get(1));
            long inviteeUserId = Long.parseLong(row.get(2));
            String message = row.get(3);
            InviteStatus status = InviteStatus.valueOf(row.get(4));
            long createdAt = Long.parseLong(row.get(5));
            Long respondedAt = row.get(6).isEmpty() ? null : Long.parseLong(row.get(6));
            Long respondedBy = row.get(7).isEmpty() ? null : Long.parseLong(row.get(7));

            invitesById.put(
                    inviteId,
                    new InviteRecord(inviteId, groupId, inviteeUserId, message, status, createdAt, respondedAt, respondedBy));
            if (inviteId > maxId) {
                maxId = inviteId;
            }
        }
        nextInviteId = maxId + 1L;
    }

    private void persistGroupsLocked() throws IOException {
        List<GroupRecord> ordered = new ArrayList<>(groupsById.values());
        ordered.sort(Comparator.comparingLong(GroupRecord::groupId));
        List<List<String>> rows = new ArrayList<>(ordered.size());
        for (GroupRecord g : ordered) {
            rows.add(List.of(
                    Long.toString(g.groupId()),
                    g.groupName(),
                    g.description(),
                    Long.toString(g.adminUserId()),
                    Long.toString(g.createdAt())));
        }
        CsvCodec.writeTableAtomically(groupsCsvPath, GROUPS_HEADER, rows);
    }

    private void persistMembershipsLocked() throws IOException {
        List<MembershipRecord> all = new ArrayList<>();
        for (Map<Long, MembershipRecord> groupMap : membershipsByGroup.values()) {
            all.addAll(groupMap.values());
        }
        all.sort(Comparator.comparingLong(MembershipRecord::groupId).thenComparingLong(MembershipRecord::userId));
        List<List<String>> rows = new ArrayList<>(all.size());
        for (MembershipRecord m : all) {
            rows.add(List.of(
                    Long.toString(m.groupId()),
                    Long.toString(m.userId()),
                    m.role().name(),
                    Long.toString(m.joinedAt())));
        }
        CsvCodec.writeTableAtomically(membershipsCsvPath, MEMBERSHIPS_HEADER, rows);
    }

    private void persistJoinRequestsLocked() throws IOException {
        List<JoinRequestRecord> ordered = new ArrayList<>(joinRequestsById.values());
        ordered.sort(Comparator.comparingLong(JoinRequestRecord::joinRequestId));
        List<List<String>> rows = new ArrayList<>(ordered.size());
        for (JoinRequestRecord r : ordered) {
            rows.add(List.of(
                    Long.toString(r.joinRequestId()),
                    Long.toString(r.groupId()),
                    Long.toString(r.userId()),
                    r.message(),
                    r.status().name(),
                    Long.toString(r.createdAt()),
                    r.reviewedAt() == null ? "" : Long.toString(r.reviewedAt()),
                    r.reviewedByUserId() == null ? "" : Long.toString(r.reviewedByUserId())));
        }
        CsvCodec.writeTableAtomically(joinRequestsCsvPath, JOIN_REQUESTS_HEADER, rows);
    }

    private void persistInvitesLocked() throws IOException {
        List<InviteRecord> ordered = new ArrayList<>(invitesById.values());
        ordered.sort(Comparator.comparingLong(InviteRecord::inviteId));
        List<List<String>> rows = new ArrayList<>(ordered.size());
        for (InviteRecord invite : ordered) {
            rows.add(List.of(
                    Long.toString(invite.inviteId()),
                    Long.toString(invite.groupId()),
                    Long.toString(invite.inviteeUserId()),
                    invite.message(),
                    invite.status().name(),
                    Long.toString(invite.createdAt()),
                    invite.respondedAt() == null ? "" : Long.toString(invite.respondedAt()),
                    invite.respondedByUserId() == null ? "" : Long.toString(invite.respondedByUserId())));
        }
        CsvCodec.writeTableAtomically(invitesCsvPath, INVITES_HEADER, rows);
    }

    private static String normalizeName(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    public record GroupSummary(
            long groupId,
            String name,
            String description,
            String role,
            String adminUsername,
            long adminUserId) {
    }

    public record MemberSummary(
            long userId,
            String username,
            String fullName,
            GroupRole role,
            long joinedAt) {
    }

    public record JoinRequestSummary(
            long joinRequestId,
            long groupId,
            String groupName,
            long userId,
            String username,
            String fullName,
            String message,
            JoinRequestStatus status,
            long createdAt,
            Long reviewedAt) {
    }

    public record CreateJoinRequestResult(
            JoinRequestRecord request,
            GroupRecord group,
            UserRecord applicant) {
    }

    public record ReviewResult(
            JoinRequestRecord request,
            GroupRecord group) {
    }

    public record DeleteGroupResult(
            long groupId,
            String groupName,
            List<Long> affectedMemberUserIds) {
    }

    public record CancelJoinRequestResult(
            JoinRequestRecord request,
            GroupRecord group,
            UserRecord applicant) {
    }

    public record InviteSummary(
            long inviteId,
            long groupId,
            String groupName,
            long inviteeUserId,
            String username,
            String fullName,
            String message,
            InviteStatus status,
            long createdAt,
            Long respondedAt) {
    }

    public record CreateInviteResult(
            InviteRecord invite,
            GroupRecord group,
            UserRecord invitee) {
    }

    public record RespondInviteResult(
            InviteRecord invite,
            GroupRecord group,
            UserRecord invitee) {
    }

    public record CancelInviteResult(
            InviteRecord invite,
            GroupRecord group,
            UserRecord invitee) {
    }

    public record KickMemberResult(
            GroupRecord group,
            long kickedUserId,
            String kickedUsername,
            List<Long> remainingMemberUserIds) {
    }

    public record TransferAdminResult(
            GroupRecord group,
            long previousAdminUserId,
            long newAdminUserId,
            String previousAdminUsername,
            String newAdminUsername,
            List<Long> memberUserIds) {
    }

    public static final class GroupStoreException extends Exception {
        private final String errorCode;

        public GroupStoreException(String errorCode, String message) {
            super(message);
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        }

        public String errorCode() {
            return errorCode;
        }
    }
}
