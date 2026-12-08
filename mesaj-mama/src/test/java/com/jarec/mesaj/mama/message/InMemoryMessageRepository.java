package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.SendMessage;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class InMemoryMessageRepository implements MessageRepository {
    private final ConcurrentHashMap<String, StoredMessage> messages = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<UUID>> deliveryCohorts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<UUID>> acknowledgments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> delivered = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> confirmationSent = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> readStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ConversationId, AtomicLong> sequences = new ConcurrentHashMap<>();

    @Override
    public StoredMessage save(UUID senderPermanentUuid, SendMessage message) {
        UUID recipient = UUID.fromString(message.recipientPermanentUuid());
        ConversationId conversationId = ConversationId.between(senderPermanentUuid, recipient);
        StoredMessage existing = messages.get(message.messageId());
        if (existing != null) {
            return existing;
        }
        StoredMessage stored = new StoredMessage(message.messageId(), senderPermanentUuid, recipient, message.text(),
                conversationId, sequences.computeIfAbsent(conversationId, _ -> new AtomicLong()).incrementAndGet(),
                Instant.now());
        StoredMessage raced = messages.putIfAbsent(message.messageId(), stored);
        return raced == null ? stored : raced;
    }

    @Override
    public List<StoredMessage> pendingOutbox(int limit) {
        return new ArrayList<>(messages.values()).stream().limit(limit).toList();
    }

    @Override
    public void markPublished(String messageId) {
        messages.remove(messageId);
    }

    @Override
    public List<StoredMessage> pendingForRecipient(UUID recipientPermanentUuid) {
        if (recipientPermanentUuid == null) {
            throw new IllegalArgumentException("recipientPermanentUuid must not be null");
        }
        return messages.values().stream()
                .filter(message -> message.recipientPermanentUuid().equals(recipientPermanentUuid))
                .filter(message -> !Boolean.TRUE.equals(delivered.get(message.messageId())))
                .sorted(java.util.Comparator.comparingLong(StoredMessage::sequenceNumber))
                .toList();
    }

    @Override
    public StoredMessage findById(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId must not be blank");
        }
        return messages.get(messageId);
    }

    @Override
    public void prepareDelivery(UUID recipientPermanentUuid, Set<UUID> sessionUuids) {
        if (recipientPermanentUuid == null || sessionUuids == null || sessionUuids.isEmpty()) {
            throw new IllegalArgumentException("recipient and active delivery sessions are required");
        }
        messages.values().stream()
                .filter(message -> message.recipientPermanentUuid().equals(recipientPermanentUuid))
                .forEach(message -> {
                    deliveryCohorts.put(message.messageId(), Set.copyOf(sessionUuids));
                    acknowledgments.put(message.messageId(), ConcurrentHashMap.newKeySet());
                });
    }

    @Override
    public List<StoredMessage> acknowledgeDelivery(
            UUID recipientPermanentUuid, UUID sessionUuid, List<String> messageIds) {
        if (recipientPermanentUuid == null || sessionUuid == null || messageIds == null) {
            throw new IllegalArgumentException("delivery acknowledgment fields must not be null");
        }
        List<StoredMessage> newlyDelivered = new ArrayList<>();
        for (String id : messageIds) {
            StoredMessage message = messages.get(id);
            Set<UUID> cohort = deliveryCohorts.get(id);
            if (message == null || !message.recipientPermanentUuid().equals(recipientPermanentUuid)
                    || cohort == null || !cohort.contains(sessionUuid) || Boolean.TRUE.equals(delivered.get(id))) {
                continue;
            }
            Set<UUID> messageAcks = acknowledgments.get(id);
            messageAcks.add(sessionUuid);
            if (messageAcks.containsAll(cohort) && delivered.putIfAbsent(id, true) == null) {
                newlyDelivered.add(message);
            }
        }
        return List.copyOf(newlyDelivered);
    }

    @Override
    public void removeDeliverySession(UUID recipientPermanentUuid, UUID sessionUuid) {
        if (recipientPermanentUuid == null || sessionUuid == null) {
            throw new IllegalArgumentException("delivery session identifiers must not be null");
        }
        messages.values().stream()
                .filter(message -> message.recipientPermanentUuid().equals(recipientPermanentUuid))
                .filter(message -> {
                    Set<UUID> cohort = deliveryCohorts.get(message.messageId());
                    return cohort != null && cohort.contains(sessionUuid)
                            && !Boolean.TRUE.equals(delivered.get(message.messageId()));
                })
                .forEach(message -> {
                    deliveryCohorts.put(message.messageId(), Set.of());
                    acknowledgments.put(message.messageId(), ConcurrentHashMap.newKeySet());
                });
    }

    @Override
    public List<StoredMessage> pendingDeliveryConfirmations(UUID senderPermanentUuid) {
        if (senderPermanentUuid == null) {
            throw new IllegalArgumentException("senderPermanentUuid must not be null");
        }
        return messages.values().stream()
                .filter(message -> message.senderPermanentUuid().equals(senderPermanentUuid))
                .filter(message -> Boolean.TRUE.equals(delivered.get(message.messageId())))
                .filter(message -> !Boolean.TRUE.equals(confirmationSent.get(message.messageId())))
                .toList();
    }

    @Override
    public void markDeliveryConfirmationSent(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId must not be blank");
        }
        confirmationSent.put(messageId, true);
    }

    @Override
    public void updateReadState(
            String messageId, UUID readerPermanentUuid, UUID senderPermanentUuid, boolean read) {
        StoredMessage message = findById(messageId);
        if (message == null || !message.recipientPermanentUuid().equals(readerPermanentUuid)
                || !message.senderPermanentUuid().equals(senderPermanentUuid)) {
            throw new IllegalArgumentException("message does not belong to this reader and sender");
        }
        readStates.put(messageId, read);
    }

    boolean isRead(String messageId) {
        return Boolean.TRUE.equals(readStates.get(messageId));
    }
}
