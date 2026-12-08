package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.SendMessage;
import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.mongodb.client.model.Filters.all;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Updates.addToSet;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Updates.unset;

public final class MongoMessageRepository implements MessageRepository {
    private static final int DUPLICATE_KEY_ERROR = 11000;
    private static final String OUTBOX_STATUS_FIELD = "outbox.status";
    private static final String CONVERSATION_ID_FIELD = "conversationId";
    private static final String SEQUENCE_NUMBER_FIELD = "sequenceNumber";
    private static final String RECIPIENT_PERMANENT_UUID_FIELD = "recipientPermanentUuid";
    private static final String SENDER_PERMANENT_UUID_FIELD = "senderPermanentUuid";
    private static final String DELIVERY_FIELD = "delivery";
    private static final String DELIVERY_STATUS_FIELD = "delivery.status";
    private static final String DELIVERY_COHORT_FIELD = "delivery.cohort";
    private static final String DELIVERY_ACKNOWLEDGED_FIELD = "delivery.acknowledged";
    private static final String DELIVERY_CONFIRMATION_STATUS_FIELD = "delivery.confirmationStatus";
    private static final String PENDING_STATUS = "PENDING";
    private static final String DELIVERED_STATUS = "DELIVERED";
    private final MongoCollection<Document> messages;
    private final SequenceGenerator sequenceGenerator;

    public MongoMessageRepository(MongoDatabase database) {
        this(database, new MongoSequenceGenerator(database));
    }

    public MongoMessageRepository(MongoDatabase database, SequenceGenerator sequenceGenerator) {
        if (database == null || sequenceGenerator == null) {
            throw new IllegalArgumentException("database and sequenceGenerator must not be null");
        }
        messages = database.getCollection("messages");
        messages.createIndex(new Document(OUTBOX_STATUS_FIELD, 1)
                .append(CONVERSATION_ID_FIELD, 1).append(SEQUENCE_NUMBER_FIELD, 1));
        messages.createIndex(new Document(RECIPIENT_PERMANENT_UUID_FIELD, 1)
                .append(DELIVERY_STATUS_FIELD, 1)
                .append(CONVERSATION_ID_FIELD, 1)
                .append(SEQUENCE_NUMBER_FIELD, 1));
        this.sequenceGenerator = sequenceGenerator;
    }

    @Override
    public StoredMessage save(UUID senderPermanentUuid, SendMessage message) {
        if (senderPermanentUuid == null || message == null) {
            throw new IllegalArgumentException("senderPermanentUuid and message must not be null");
        }
        UUID recipientPermanentUuid = parseRecipient(message.recipientPermanentUuid());
        StoredMessage existing = findByIdRecord(message.messageId());
        if (existing != null) {
            return verifyDuplicate(existing, senderPermanentUuid, recipientPermanentUuid, message.text());
        }

        ConversationId conversationId = ConversationId.between(senderPermanentUuid, recipientPermanentUuid);
        StoredMessage stored = new StoredMessage(message.messageId(), senderPermanentUuid, recipientPermanentUuid,
                message.text(), conversationId, sequenceGenerator.next(conversationId),
                Instant.now().truncatedTo(ChronoUnit.MILLIS));
        try {
            messages.insertOne(toDocument(stored));
            return stored;
        } catch (MongoException exception) {
            if (exception.getCode() != DUPLICATE_KEY_ERROR) {
                throw exception;
            }
            StoredMessage raced = findByIdRecord(message.messageId());
            if (raced == null) {
                throw exception;
            }
            return verifyDuplicate(raced, senderPermanentUuid, recipientPermanentUuid, message.text());
        }
    }

    @Override
    public List<StoredMessage> pendingOutbox(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        return messages.find(eq(OUTBOX_STATUS_FIELD, PENDING_STATUS))
                .sort(ascending(CONVERSATION_ID_FIELD, SEQUENCE_NUMBER_FIELD))
                .limit(limit)
                .into(new ArrayList<>())
                .stream()
                .map(MongoMessageRepository::fromDocument)
                .toList();
    }

    @Override
    public void markPublished(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId must not be blank");
        }
        var result = messages.updateOne(eq("_id", messageId),
                combine(set(OUTBOX_STATUS_FIELD, "PUBLISHED"),
                        set("outbox.publishedAt", Instant.now().toEpochMilli())));
        if (result.getMatchedCount() == 0) {
            throw new IllegalStateException("cannot mark missing message as published: " + messageId);
        }
    }

    @Override
    public List<StoredMessage> pendingForRecipient(UUID recipientPermanentUuid) {
        if (recipientPermanentUuid == null) {
            throw new IllegalArgumentException("recipientPermanentUuid must not be null");
        }
        return messages.find(and(eq(RECIPIENT_PERMANENT_UUID_FIELD, recipientPermanentUuid.toString()),
                        pendingDeliveryFilter()))
                .sort(ascending(CONVERSATION_ID_FIELD, SEQUENCE_NUMBER_FIELD))
                .into(new ArrayList<>())
                .stream()
                .map(MongoMessageRepository::fromDocument)
                .toList();
    }

    @Override
    public StoredMessage findById(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId must not be blank");
        }
        return findByIdRecord(messageId);
    }

    @Override
    public void prepareDelivery(UUID recipientPermanentUuid, Set<UUID> sessionUuids) {
        if (recipientPermanentUuid == null || sessionUuids == null || sessionUuids.isEmpty()) {
            throw new IllegalArgumentException("recipient and active delivery sessions are required");
        }
        List<String> cohort = sessionUuids.stream().map(UUID::toString).sorted().toList();
        messages.updateMany(and(eq(RECIPIENT_PERMANENT_UUID_FIELD, recipientPermanentUuid.toString()),
                        pendingDeliveryFilter()),
                combine(set(DELIVERY_STATUS_FIELD, PENDING_STATUS),
                        set(DELIVERY_COHORT_FIELD, cohort), set(DELIVERY_ACKNOWLEDGED_FIELD, List.of())));
    }

    @Override
    public List<StoredMessage> acknowledgeDelivery(
            UUID recipientPermanentUuid, UUID sessionUuid, List<String> messageIds) {
        if (recipientPermanentUuid == null || sessionUuid == null || messageIds == null) {
            throw new IllegalArgumentException("delivery acknowledgment fields must not be null");
        }
        List<StoredMessage> delivered = new ArrayList<>();
        for (String messageId : messageIds.stream().distinct().toList()) {
            acknowledgeMessage(recipientPermanentUuid, sessionUuid, messageId, delivered);
        }
        return List.copyOf(delivered);
    }

    private void acknowledgeMessage(
            UUID recipientUuid, UUID sessionUuid, String messageId, List<StoredMessage> delivered) {
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        var ackFilter = and(eq("_id", messageId),
                eq(RECIPIENT_PERMANENT_UUID_FIELD, recipientUuid.toString()),
                eq(DELIVERY_STATUS_FIELD, PENDING_STATUS),
                in(DELIVERY_COHORT_FIELD, sessionUuid.toString()));
        if (messages.updateOne(ackFilter, addToSet(DELIVERY_ACKNOWLEDGED_FIELD, sessionUuid.toString()))
                .getMatchedCount() == 0) {
            return;
        }
        Document document = messages.find(eq("_id", messageId)).first();
        if (document == null) {
            return;
        }
        Document delivery = document.get(DELIVERY_FIELD, Document.class);
        List<String> cohort = delivery.getList("cohort", String.class);
        List<String> acknowledgments = delivery.getList("acknowledged", String.class);
        if (cohort == null || cohort.isEmpty() || acknowledgments == null
                || !new HashSet<>(acknowledgments).containsAll(cohort)) {
            return;
        }
        var completeFilter = and(eq("_id", messageId), eq(DELIVERY_STATUS_FIELD, PENDING_STATUS),
                all(DELIVERY_ACKNOWLEDGED_FIELD, cohort));
        if (messages.updateOne(completeFilter,
                combine(set(DELIVERY_STATUS_FIELD, DELIVERED_STATUS),
                        set("delivery.deliveredAt", Instant.now().toEpochMilli())))
                .getMatchedCount() == 1) {
            delivered.add(fromDocument(document));
        }
    }

    @Override
    public void removeDeliverySession(UUID recipientPermanentUuid, UUID sessionUuid) {
        if (recipientPermanentUuid == null || sessionUuid == null) {
            throw new IllegalArgumentException("delivery session identifiers must not be null");
        }
        messages.updateMany(and(eq(RECIPIENT_PERMANENT_UUID_FIELD, recipientPermanentUuid.toString()),
                        eq(DELIVERY_STATUS_FIELD, PENDING_STATUS),
                        in(DELIVERY_COHORT_FIELD, sessionUuid.toString())),
                        combine(set(DELIVERY_COHORT_FIELD, List.of()),
                                set(DELIVERY_ACKNOWLEDGED_FIELD, List.of())));
    }

    @Override
    public List<StoredMessage> pendingDeliveryConfirmations(UUID senderPermanentUuid) {
        if (senderPermanentUuid == null) {
            throw new IllegalArgumentException("senderPermanentUuid must not be null");
        }
        return messages.find(and(eq(SENDER_PERMANENT_UUID_FIELD, senderPermanentUuid.toString()),
                        eq(DELIVERY_STATUS_FIELD, DELIVERED_STATUS),
                        eq(DELIVERY_CONFIRMATION_STATUS_FIELD, PENDING_STATUS)))
                .sort(ascending(CONVERSATION_ID_FIELD, SEQUENCE_NUMBER_FIELD))
                .into(new ArrayList<>())
                .stream()
                .map(MongoMessageRepository::fromDocument)
                .toList();
    }

    @Override
    public void markDeliveryConfirmationSent(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId must not be blank");
        }
        var result = messages.updateOne(and(eq("_id", messageId),
                        eq(DELIVERY_STATUS_FIELD, DELIVERED_STATUS),
                        eq(DELIVERY_CONFIRMATION_STATUS_FIELD, PENDING_STATUS)),
                combine(set(DELIVERY_CONFIRMATION_STATUS_FIELD, "SENT"),
                        set("delivery.confirmationSentAt", Instant.now().toEpochMilli())));
        if (result.getMatchedCount() == 0) {
            Document document = messages.find(eq("_id", messageId)).first();
            if (document == null
                    || !"SENT".equals(document.get(DELIVERY_FIELD, Document.class)
                            .getString("confirmationStatus"))) {
                throw new IllegalStateException("cannot mark missing delivery confirmation as sent: " + messageId);
            }
        }
    }

    @Override
    public void updateReadState(
            String messageId, UUID readerPermanentUuid, UUID senderPermanentUuid, boolean read) {
        if (messageId == null || messageId.isBlank()
                || readerPermanentUuid == null || senderPermanentUuid == null) {
            throw new IllegalArgumentException("read receipt identifiers must be valid");
        }
        var updates = read
                ? combine(set("readStatus", "READ"), set("readAt", Instant.now().toEpochMilli()))
                : combine(set("readStatus", "UNREAD"), unset("readAt"));
        var result = messages.updateOne(and(eq("_id", messageId),
                        eq(RECIPIENT_PERMANENT_UUID_FIELD, readerPermanentUuid.toString()),
                        eq(SENDER_PERMANENT_UUID_FIELD, senderPermanentUuid.toString())),
                updates);
        if (result.getMatchedCount() == 0) {
            throw new IllegalArgumentException("message does not belong to this reader and sender");
        }
    }

    private StoredMessage findByIdRecord(String messageId) {
        Document document = messages.find(eq("_id", messageId)).first();
        return document == null ? null : fromDocument(document);
    }

    private static UUID parseRecipient(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("recipientPermanentUuid must be a valid UUID", exception);
        }
    }

    private static StoredMessage verifyDuplicate(
            StoredMessage existing, UUID senderUuid, UUID recipientUuid, String text) {
        if (!existing.senderPermanentUuid().equals(senderUuid)
                || !existing.recipientPermanentUuid().equals(recipientUuid)
                || !existing.text().equals(text)) {
            throw new IllegalArgumentException("messageId has already been used with different message content");
        }
        return existing;
    }

    private static Document toDocument(StoredMessage message) {
        return new Document("_id", message.messageId())
                .append("messageId", message.messageId())
                .append(SENDER_PERMANENT_UUID_FIELD, message.senderPermanentUuid().toString())
                .append(RECIPIENT_PERMANENT_UUID_FIELD, message.recipientPermanentUuid().toString())
                .append("text", message.text())
                .append(CONVERSATION_ID_FIELD, message.conversationId().value())
                .append(SEQUENCE_NUMBER_FIELD, message.sequenceNumber())
                .append("createdAt", message.createdAt().toEpochMilli())
                .append("outbox", new Document("status", PENDING_STATUS))
                .append(DELIVERY_FIELD, new Document("status", PENDING_STATUS)
                        .append("cohort", List.of())
                        .append("acknowledged", List.of())
                        .append("confirmationStatus", PENDING_STATUS));
    }

    private static org.bson.conversions.Bson pendingDeliveryFilter() {
        return or(eq(DELIVERY_STATUS_FIELD, PENDING_STATUS), exists(DELIVERY_STATUS_FIELD, false));
    }

    private static StoredMessage fromDocument(Document document) {
        return new StoredMessage(
                document.getString("messageId"),
                UUID.fromString(document.getString(SENDER_PERMANENT_UUID_FIELD)),
                UUID.fromString(document.getString(RECIPIENT_PERMANENT_UUID_FIELD)),
                document.getString("text"),
                new ConversationId(document.getString(CONVERSATION_ID_FIELD)),
                document.getLong(SEQUENCE_NUMBER_FIELD),
                Instant.ofEpochMilli(document.getLong("createdAt")));
    }
}
