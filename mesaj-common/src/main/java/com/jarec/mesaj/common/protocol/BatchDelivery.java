package com.jarec.mesaj.common.protocol;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * Delivers a batch of queued messages to a recipient.
 */
public record BatchDelivery(
        List<String> messageIds,
        String recipientPermanentUuid,
        String senderPermanentUuid,
        List<DeliveryMessage> messages) implements ProtocolMessage {
    public BatchDelivery(List<String> messageIds, String recipientPermanentUuid, String senderPermanentUuid) {
        this(messageIds, recipientPermanentUuid, senderPermanentUuid, List.of());
    }

    public BatchDelivery {
        messageIds = List.copyOf(messageIds);
        messages = List.copyOf(messages);
        if (recipientPermanentUuid == null || recipientPermanentUuid.isBlank()) {
            throw new IllegalArgumentException("recipientPermanentUuid must not be blank");
        }
        if (senderPermanentUuid == null || senderPermanentUuid.isBlank()) {
            throw new IllegalArgumentException("senderPermanentUuid must not be blank");
        }
        if (!messages.isEmpty()
                && !messageIds.equals(messages.stream().map(DeliveryMessage::messageId).toList())) {
            throw new IllegalArgumentException("messageIds must match the delivered message payloads");
        }
    }

    @Override
    @JsonIgnore
    public String type() {
        return "BATCH_DELIVERY";
    }
}
