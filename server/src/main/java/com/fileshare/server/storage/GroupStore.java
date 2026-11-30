package com.fileshare.server.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Groups, memberships, join requests and invitations, held in memory and persisted as CSV.
 *
 * <p>Callers that need a check and a change to be atomic synchronize on this store.
 * A failed write reloads the tables from disk and surfaces as {@link UncheckedIOException}.
 */
public final class GroupStore {

    private static final List<String> GROUP_HEADER = List.of("groupId", "name", "description", "createdAt");
    private static final List<String> MEMBER_HEADER = List.of("groupId", "userId", "role", "joinedAt");
    private static final List<String> TICKET_HEADER =
            List.of("id", "groupId", "userId", "createdBy", "message", "status", "createdAt");

    /** The two kinds of pending membership. */
    public enum Kind {
        JOIN_REQUEST("join_requests"),
        INVITE("invites");

        private final String table;

        Kind(String table) {
            this.table = table;
        }
    }

    private final Path db;
    private final Sequences ids;
    private final Map<Long, Group> groups = new TreeMap<>();
    private final List<Membership> members = new ArrayList<>();
    private final Map<Long, Ticket> requests = new TreeMap<>();
    private final Map<Long, Ticket> invites = new TreeMap<>();

    public GroupStore(Path storageRoot, Sequences ids) throws IOException {
        this.db = storageRoot.resolve("db");
        this.ids = ids;
        load();
    }

    public synchronized Optional<Group> find(long groupId) {
        return Optional.ofNullable(groups.get(groupId));
    }

    public synchronized boolean nameTaken(String name) {
        String wanted = name.toLowerCase(Locale.ROOT);
        return groups.values().stream().anyMatch(g -> g.name().toLowerCase(Locale.ROOT).equals(wanted));
    }

    public synchronized List<Group> all() {
        return new ArrayList<>(groups.values());
    }

    public synchronized Group create(String name, String description, long adminId) {
        long id = nextId("group");
        Group group = new Group(id, name, description, System.currentTimeMillis());
        groups.put(id, group);
        members.add(new Membership(id, adminId, Role.ADMIN, group.createdAt()));
        saveGroups();
        saveMembers();
        return group;
    }

    public synchronized Optional<Role> role(long groupId, long userId) {
        return members.stream()
                .filter(m -> m.groupId() == groupId && m.userId() == userId)
                .map(Membership::role)
                .findFirst();
    }

    /** Members of one group, the admin first and then by join time. */
    public synchronized List<Membership> members(long groupId) {
        return members.stream()
                .filter(m -> m.groupId() == groupId)
                .sorted(Comparator.comparing(Membership::role).thenComparingLong(Membership::joinedAt))
                .toList();
    }

    public synchronized long adminOf(long groupId) {
        return members.stream()
                .filter(m -> m.groupId() == groupId && m.role() == Role.ADMIN)
                .mapToLong(Membership::userId)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Group " + groupId + " has no admin"));
    }

    public synchronized void removeMember(long groupId, long userId) {
        members.removeIf(m -> m.groupId() == groupId && m.userId() == userId);
        saveMembers();
    }

    public synchronized Optional<Ticket> ticket(Kind kind, long id) {
        return Optional.ofNullable(table(kind).get(id));
    }

    public synchronized List<Ticket> pending(Kind kind) {
        return table(kind).values().stream().filter(t -> t.status() == Ticket.Status.PENDING).toList();
    }

    public synchronized boolean hasPending(Kind kind, long groupId, long userId) {
        return pending(kind).stream().anyMatch(t -> t.groupId() == groupId && t.userId() == userId);
    }

    public synchronized Ticket open(Kind kind, long groupId, long userId, long createdBy, String message) {
        long id = nextId(kind.table);
        Ticket ticket = new Ticket(
                id, groupId, userId, createdBy, message, Ticket.Status.PENDING, System.currentTimeMillis());
        table(kind).put(id, ticket);
        save(kind);
        return ticket;
    }

    /**
     * Records the decision. Accepting adds the member and also closes every other pending request
     * or invitation for the same user and group.
     */
    public synchronized void resolve(Kind kind, Ticket ticket, boolean accept) {
        if (!accept) {
            table(kind).put(ticket.id(), ticket.withStatus(Ticket.Status.REJECTED));
            save(kind);
            return;
        }
        members.add(new Membership(ticket.groupId(), ticket.userId(), Role.MEMBER, System.currentTimeMillis()));
        saveMembers();
        for (Kind each : Kind.values()) {
            for (Ticket other : pending(each)) {
                if (other.groupId() == ticket.groupId() && other.userId() == ticket.userId()) {
                    table(each).put(other.id(), other.withStatus(Ticket.Status.ACCEPTED));
                }
            }
            save(each);
        }
    }

    private Map<Long, Ticket> table(Kind kind) {
        return kind == Kind.INVITE ? invites : requests;
    }

    private long nextId(String name) {
        try {
            return ids.next(name);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void load() throws IOException {
        groups.clear();
        members.clear();
        for (List<String> r : Tables.read(db.resolve("groups.csv"), GROUP_HEADER)) {
            Group g = new Group(Long.parseLong(r.get(0)), r.get(1), r.get(2), Long.parseLong(r.get(3)));
            groups.put(g.groupId(), g);
        }
        for (List<String> r : Tables.read(db.resolve("memberships.csv"), MEMBER_HEADER)) {
            members.add(new Membership(Long.parseLong(r.get(0)), Long.parseLong(r.get(1)),
                    Role.valueOf(r.get(2)), Long.parseLong(r.get(3))));
        }
        for (Kind kind : Kind.values()) {
            table(kind).clear();
            for (List<String> r : Tables.read(db.resolve(kind.table + ".csv"), TICKET_HEADER)) {
                Ticket t = new Ticket(Long.parseLong(r.get(0)), Long.parseLong(r.get(1)),
                        Long.parseLong(r.get(2)), Long.parseLong(r.get(3)), r.get(4),
                        Ticket.Status.valueOf(r.get(5)), Long.parseLong(r.get(6)));
                table(kind).put(t.id(), t);
            }
        }
    }

    private void saveGroups() {
        write("groups", GROUP_HEADER, groups.values().stream()
                .map(g -> List.of(Long.toString(g.groupId()), g.name(), g.description(),
                        Long.toString(g.createdAt())))
                .toList());
    }

    private void saveMembers() {
        write("memberships", MEMBER_HEADER, members.stream()
                .map(m -> List.of(Long.toString(m.groupId()), Long.toString(m.userId()), m.role().name(),
                        Long.toString(m.joinedAt())))
                .toList());
    }

    private void save(Kind kind) {
        write(kind.table, TICKET_HEADER, table(kind).values().stream()
                .map(t -> List.of(Long.toString(t.id()), Long.toString(t.groupId()), Long.toString(t.userId()),
                        Long.toString(t.createdBy()), t.message(), t.status().name(),
                        Long.toString(t.createdAt())))
                .toList());
    }

    private void write(String name, List<String> header, List<List<String>> rows) {
        try {
            CsvCodec.writeTableAtomically(db.resolve(name + ".csv"), header, rows);
        } catch (IOException e) {
            try {
                load();
            } catch (IOException reload) {
                e.addSuppressed(reload);
            }
            throw new UncheckedIOException(e);
        }
    }
}
