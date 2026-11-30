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

    private static final int MIN_GROUP_NAME_LEN = 3;
    private static final int MAX_GROUP_NAME_LEN = 64;
    private static final int MAX_TEXT_LEN = 256;

    private final Path groupsCsvPath;
    private final Path membershipsCsvPath;
    private final Path joinRequestsCsvPath;
    private final Path groupsRootDir;
    private final UserStore userStore;

    private final Object lock = new Object();
    private final Map<Long, GroupRecord> groupsById = new HashMap<>();
    private final Map<String, GroupRecord> groupsByNormalizedName = new HashMap<>();
    private final Map<Long, Map<Long, MembershipRecord>> membershipsByGroup = new HashMap<>();
    private final Map<Long, JoinRequestRecord> joinRequestsById = new HashMap<>();

    private long nextGroupId = 1L;
    private long nextJoinRequestId = 1L;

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

        loadAllFromDisk();
    }

    public GroupRecord createGroup(long creatorUserId, String rawGroupName, String rawDescription)
            throws GroupStoreException {
        String groupName = rawGroupName == null ? "" : rawGroupName.trim();
        String description = rawDescription == null ? "" : rawDescription.trim();

        if (groupName.length() < MIN_GROUP_NAME_LEN || groupName.length() > MAX_GROUP_NAME_LEN) {
            throw new GroupStoreException(
                    "BAD_REQUEST",
                    "groupName must be " + MIN_GROUP_NAME_LEN + "-" + MAX_GROUP_NAME_LEN + " characters.");
        }
        if (description.length() > MAX_TEXT_LEN) {
            throw new GroupStoreException(
                    "BAD_REQUEST",
                    "description must not exceed " + MAX_TEXT_LEN + " characters.");
        }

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
                            "ALREADY_EXISTS",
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
        String decision = rawDecision == null ? "" : rawDecision.trim().toUpperCase(Locale.ROOT);
        if (!"ACCEPT".equals(decision) && !"REJECT".equals(decision)) {
            throw new GroupStoreException("BAD_REQUEST", "decision must be 'ACCEPT' or 'REJECT'.");
        }

        synchronized (lock) {
            JoinRequestRecord existing = joinRequestsById.get(joinRequestId);
            if (existing == null) {
                throw new GroupStoreException("NOT_FOUND", "Join request not found: " + joinRequestId);
            }
            GroupRecord group = requireGroupLocked(existing.groupId());
            MembershipRecord callerMembership = getMembershipLocked(group.groupId(), adminUserId);
            if (callerMembership == null || callerMembership.role() != GroupRole.ADMIN) {
                throw new GroupStoreException("FORBIDDEN_NOT_ADMIN", "Only Group Admin can review join requests.");
            }
            if (existing.status() != JoinRequestStatus.PENDING) {
                throw new GroupStoreException(
                        "BAD_REQUEST",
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
        synchronized (lock) {
            GroupRecord group = requireGroupLocked(groupId);
            MembershipRecord caller = getMembershipLocked(groupId, adminUserId);
            if (caller == null || caller.role() != GroupRole.ADMIN) {
                throw new GroupStoreException("FORBIDDEN_NOT_ADMIN", "Only Group Admin can view pending join requests.");
            }

            List<JoinRequestRecord> pending = new ArrayList<>();
            for (JoinRequestRecord r : joinRequestsById.values()) {
                if (r.groupId() == groupId && r.status() == JoinRequestStatus.PENDING) {
                    pending.add(r);
                }
            }
            pending.sort(Comparator.comparingLong(JoinRequestRecord::joinRequestId));

            List<JoinRequestSummary> result = new ArrayList<>(pending.size());
            for (JoinRequestRecord r : pending) {
                Optional<UserRecord> userOpt = userStore.findById(r.userId());
                String username = userOpt.map(UserRecord::username).orElse("unknown");
                String fullName = userOpt.map(UserRecord::fullName).orElse("");
                result.add(new JoinRequestSummary(
                        r.joinRequestId(),
                        group.groupId(),
                        group.groupName(),
                        r.userId(),
                        username,
                        fullName,
                        r.message(),
                        r.status(),
                        r.createdAt()));
            }
            return result;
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
            try {
                persistMembershipsLocked();
            } catch (IOException e) {
                groupMembers.put(userId, removed);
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

    private MembershipRecord getMembershipLocked(long groupId, long userId) {
        Map<Long, MembershipRecord> map = membershipsByGroup.get(groupId);
        return map == null ? null : map.get(userId);
    }

    private void loadAllFromDisk() throws IOException {
        synchronized (lock) {
            loadGroupsLocked();
            loadMembershipsLocked();
            loadJoinRequestsLocked();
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

    private static String normalizeName(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    public record GroupSummary(
            long groupId,
            String name,
            String description,
            String role,
            String adminName,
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
            long createdAt) {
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
