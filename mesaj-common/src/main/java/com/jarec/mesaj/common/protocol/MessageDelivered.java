package com.jarec.mesaj.common.protocol;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Confirms that all active recipient sessions in a delivery cohort acknowledged a message.
 */
public record MessageDelivered(String messageId, String recipientPermanentUuid, long sequenceNumber)
        implements ProtocolMessage {
    public MessageDelivered {
        if (messageId == null || messageId.isBlank()
                || recipientPermanentUuid == null || recipientPermanentUuid.isBlank()
                || sequenceNumber < 1) {
            throw new IllegalArgumentException("delivery confirmation fields are invalid");
        }
    }

    @Override
    @JsonIgnore
    public String type() {
        return "MESSAGE_DELIVERED";
    }
}
