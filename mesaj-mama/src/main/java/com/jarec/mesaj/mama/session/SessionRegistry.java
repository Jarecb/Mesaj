package com.jarec.mesaj.mama.session;

import com.jarec.mesaj.common.protocol.ProtocolMessage;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class SessionRegistry {
    private final ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, ClientSession>> sessions =
            new ConcurrentHashMap<>();

    public void register(ClientSession session) {
        if (session == null) {
            throw new IllegalArgumentException("session must not be null");
        }
        sessions.compute(session.permanentUuid(), (_, userSessions) -> {
            ConcurrentHashMap<UUID, ClientSession> activeSessions =
                    userSessions == null ? new ConcurrentHashMap<>() : userSessions;
            activeSessions.put(session.sessionUuid(), session);
            return activeSessions;
        });
    }

    public void unregister(UUID permanentUuid, UUID sessionUuid) {
        if (permanentUuid == null || sessionUuid == null) {
            throw new IllegalArgumentException("session identifiers must not be null");
        }
        sessions.computeIfPresent(permanentUuid, (_, userSessions) -> {
            userSessions.remove(sessionUuid);
            return userSessions.isEmpty() ? null : userSessions;
        });
    }

    public List<ClientSession> getActiveSessions(UUID permanentUuid) {
        if (permanentUuid == null) {
            throw new IllegalArgumentException("permanentUuid must not be null");
        }
        ConcurrentHashMap<UUID, ClientSession> userSessions = sessions.get(permanentUuid);
        return userSessions == null ? List.of() : List.copyOf(userSessions.values());
    }

    public boolean isOnline(UUID permanentUuid) {
        return !getActiveSessions(permanentUuid).isEmpty();
    }

    public void broadcastToUser(UUID permanentUuid, ProtocolMessage message) throws IOException {
        broadcastToSessions(permanentUuid, message, null);
    }

    public void broadcastToSessions(UUID permanentUuid, ProtocolMessage message, UUID excludedSessionUuid)
            throws IOException {
        if (permanentUuid == null || message == null) {
            throw new IllegalArgumentException("permanentUuid and message must not be null");
        }
        IOException failure = null;
        for (ClientSession session : getActiveSessions(permanentUuid)) {
            if (session.sessionUuid().equals(excludedSessionUuid)) {
                continue;
            }
            failure = mergeFailures(failure, send(session, message));
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static IOException send(ClientSession session, ProtocolMessage message) {
        try {
            session.send(message);
            return null;
        } catch (IOException exception) {
            return exception;
        }
    }

    private static IOException mergeFailures(IOException failure, IOException nextFailure) {
        if (nextFailure == null) {
            return failure;
        }
        if (failure == null) {
            return nextFailure;
        }
        failure.addSuppressed(nextFailure);
        return failure;
    }

    public int activeUserCount() {
        return sessions.size();
    }
}
