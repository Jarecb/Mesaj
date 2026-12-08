package com.jarec.mesaj.common.protocol;

/**
 * Message payload and server ordering metadata included in an offline delivery batch.
 */
public record DeliveryMessage(
        String messageId,
        String senderPermanentUuid,
        String text,
        String conversationId,
        long sequenceNumber,
        long createdAtEpochMillis) {
    public DeliveryMessage {
        if (messageId == null || messageId.isBlank()
                || senderPermanentUuid == null || senderPermanentUuid.isBlank()
                || text == null || text.isBlank()
                || conversationId == null || conversationId.isBlank()
                || sequenceNumber < 1 || createdAtEpochMillis < 0) {
            throw new IllegalArgumentException("delivery message fields are invalid");
        }
    }
}
