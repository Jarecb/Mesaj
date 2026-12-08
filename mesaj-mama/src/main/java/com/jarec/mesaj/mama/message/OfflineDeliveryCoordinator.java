package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.BatchDelivery;
import com.jarec.mesaj.common.protocol.DeliveryMessage;
import com.jarec.mesaj.common.protocol.MessageDelivered;
import com.jarec.mesaj.mama.session.ClientSession;
import com.jarec.mesaj.mama.session.SessionRegistry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

public final class OfflineDeliveryCoordinator {
    private final MessageRepository repository;
    private final SessionRegistry sessions;

    public OfflineDeliveryCoordinator(MessageRepository repository, SessionRegistry sessions) {
        if (repository == null || sessions == null) {
            throw new IllegalArgumentException("repository and sessions are required");
        }
        this.repository = repository;
        this.sessions = sessions;
    }

    public synchronized void deliverPendingMessages(UUID userUuid) throws IOException {
        if (userUuid == null) {
            throw new IllegalArgumentException("userUuid must not be null");
        }
        List<ClientSession> activeSessions = sessions.getActiveSessions(userUuid);
        deliverPendingMessagesToSessions(userUuid, activeSessions);
        deliverPendingConfirmations(userUuid, activeSessions);
    }

    private void deliverPendingMessagesToSessions(UUID recipientUuid, List<ClientSession> activeSessions)
            throws IOException {
        if (activeSessions.isEmpty()) {
            return;
        }
        List<StoredMessage> pending = repository.pendingForRecipient(recipientUuid);
        if (pending.isEmpty()) {
            return;
        }
        repository.prepareDelivery(recipientUuid, activeSessions.stream()
                .map(ClientSession::sessionUuid).collect(Collectors.toSet()));
        Map<String, List<StoredMessage>> bySender = new LinkedHashMap<>();
        for (StoredMessage message : pending) {
            bySender.computeIfAbsent(message.senderPermanentUuid().toString(), _ -> new ArrayList<>()).add(message);
        }
        for (Map.Entry<String, List<StoredMessage>> entry : bySender.entrySet()) {
            List<StoredMessage> orderedMessages = entry.getValue().stream()
                    .sorted(Comparator.comparingLong(StoredMessage::sequenceNumber))
                    .toList();
            List<DeliveryMessage> payloads = orderedMessages.stream()
                    .map(OfflineDeliveryCoordinator::toDeliveryMessage)
                    .toList();
            List<String> messageIds = orderedMessages.stream()
                    .map(StoredMessage::messageId)
                    .toList();
            BatchDelivery batch = new BatchDelivery(
                    messageIds, recipientUuid.toString(), entry.getKey(), payloads);
            for (ClientSession session : activeSessions) {
                session.send(batch);
            }
        }
    }

    public synchronized void acknowledge(
            UUID recipientUuid, UUID sessionUuid, List<String> messageIds) throws IOException {
        List<StoredMessage> newlyDelivered = repository.acknowledgeDelivery(
                recipientUuid, sessionUuid, messageIds);
        for (StoredMessage message : newlyDelivered) {
            deliverConfirmation(message, sessions.getActiveSessions(message.senderPermanentUuid()));
        }
    }

    private void deliverPendingConfirmations(UUID senderUuid, List<ClientSession> senderSessions)
            throws IOException {
        if (senderSessions.isEmpty()) {
            return;
        }
        for (StoredMessage message : repository.pendingDeliveryConfirmations(senderUuid)) {
            deliverConfirmation(message, senderSessions);
        }
    }

    private void deliverConfirmation(StoredMessage message, List<ClientSession> senderSessions)
            throws IOException {
        if (senderSessions.isEmpty()) {
            return;
        }
        MessageDelivered confirmation = new MessageDelivered(message.messageId(),
                message.recipientPermanentUuid().toString(), message.sequenceNumber());
        for (ClientSession sender : senderSessions) {
            sender.send(confirmation);
        }
        repository.markDeliveryConfirmationSent(message.messageId());
    }

    public synchronized void sessionDisconnected(UUID recipientUuid, UUID sessionUuid) {
        repository.removeDeliverySession(recipientUuid, sessionUuid);
    }

    private static DeliveryMessage toDeliveryMessage(StoredMessage message) {
        return new DeliveryMessage(message.messageId(), message.senderPermanentUuid().toString(),
                message.text(), message.conversationId().value(), message.sequenceNumber(),
                message.createdAt().toEpochMilli());
    }
}
