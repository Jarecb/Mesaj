package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.SendMessage;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface MessageRepository {
    StoredMessage save(UUID senderPermanentUuid, SendMessage message);

    List<StoredMessage> pendingOutbox(int limit);

    void markPublished(String messageId);

    List<StoredMessage> pendingForRecipient(UUID recipientPermanentUuid);

    StoredMessage findById(String messageId);

    void prepareDelivery(UUID recipientPermanentUuid, Set<UUID> sessionUuids);

    List<StoredMessage> acknowledgeDelivery(UUID recipientPermanentUuid, UUID sessionUuid, List<String> messageIds);

    void removeDeliverySession(UUID recipientPermanentUuid, UUID sessionUuid);

    List<StoredMessage> pendingDeliveryConfirmations(UUID senderPermanentUuid);

    void markDeliveryConfirmationSent(String messageId);

    void updateReadState(String messageId, UUID readerPermanentUuid, UUID senderPermanentUuid, boolean read);
}
