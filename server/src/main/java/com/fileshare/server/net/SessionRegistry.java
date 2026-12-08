package com.fileshare.server.net;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe registry of active {@link ClientSession} connections.
 */
public final class SessionRegistry {

    private final AtomicLong idGenerator = new AtomicLong(0);
    private final ConcurrentHashMap<String, ClientSession> sessions = new ConcurrentHashMap<>();

    public String nextConnectionId() {
        return "conn#" + idGenerator.incrementAndGet();
    }

    public void register(ClientSession session) {
        sessions.put(session.connId(), session);
    }

    public void unregister(ClientSession session) {
        sessions.remove(session.connId(), session);
    }

    public int count() {
        return sessions.size();
    }

    public List<ClientSession> snapshot() {
        List<ClientSession> list = new ArrayList<>(sessions.values());
        list.sort(Comparator.comparing(ClientSession::connectedAt));
        return list;
    }

    public Optional<ClientSession> findByConnId(String connId) {
        return connId == null ? Optional.empty() : Optional.ofNullable(sessions.get(connId));
    }

    public List<ClientSession> findByUserId(long userId) {
        List<ClientSession> matches = new ArrayList<>();
        for (ClientSession session : sessions.values()) {
            Long boundId = session.userId();
            if (session.isAuthenticated() && boundId != null && boundId == userId) {
                matches.add(session);
            }
        }
        matches.sort(Comparator.comparing(ClientSession::connectedAt));
        return matches;
    }

    public void closeAll() {
        for (ClientSession session : snapshot()) {
            session.close();
        }
    }
}
