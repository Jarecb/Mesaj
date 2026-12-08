package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.ReadReceiptUpdate;
import com.jarec.mesaj.mama.session.SessionRegistry;

import java.io.IOException;
import java.util.UUID;

public final class ReadReceiptService {
    private final MessageRepository repository;
    private final SessionRegistry sessions;

    public ReadReceiptService(MessageRepository repository, SessionRegistry sessions) {
        if (repository == null || sessions == null) {
            throw new IllegalArgumentException("repository and sessions are required");
        }
        this.repository = repository;
        this.sessions = sessions;
    }

    public void update(ReadReceiptUpdate update, UUID excludingSessionUuid) throws IOException {
        if (update == null || excludingSessionUuid == null) {
            throw new IllegalArgumentException("read receipt update and session identifier are required");
        }
        UUID userUuid = UUID.fromString(update.userPermanentUuid());
        UUID partnerUuid = UUID.fromString(update.conversationPartnerUuid());
        StoredMessage message = repository.findById(update.messageId());
        if (message == null || !message.recipientPermanentUuid().equals(userUuid)
                || !message.senderPermanentUuid().equals(partnerUuid)) {
            throw new IllegalArgumentException("message does not belong to this reader and conversation partner");
        }
        repository.updateReadState(update.messageId(), userUuid, partnerUuid, update.read());
        broadcast(update, excludingSessionUuid, userUuid, partnerUuid);
    }

    private void broadcast(ReadReceiptUpdate update, UUID excludingSessionUuid, UUID userUuid, UUID partnerUuid)
            throws IOException {
        IOException failure = null;
        try {
            sessions.broadcastToSessions(userUuid, update, excludingSessionUuid);
        } catch (IOException exception) {
            failure = exception;
        }
        try {
            sessions.broadcastToUser(partnerUuid, update);
        } catch (IOException exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
