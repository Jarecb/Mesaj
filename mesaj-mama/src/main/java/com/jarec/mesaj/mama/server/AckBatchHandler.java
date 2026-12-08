package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.protocol.AckBatch;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.mama.message.OfflineDeliveryCoordinator;

import java.io.IOException;

final class AckBatchHandler implements PacketHandler {
    private final OfflineDeliveryCoordinator coordinator;

    AckBatchHandler(OfflineDeliveryCoordinator coordinator) {
        if (coordinator == null) {
            throw new IllegalArgumentException("coordinator must not be null");
        }
        this.coordinator = coordinator;
    }

    @Override
    public ProtocolMessage handle(ProtocolMessage message, ConnectionContext context) throws IOException {
        if (!context.isAuthenticated()) {
            throw new IllegalStateException("login is required before acknowledging messages");
        }
        AckBatch ack = (AckBatch) message;
        java.util.UUID recipient = context.session().permanentUuid();
        if (!recipient.toString().equals(ack.recipientPermanentUuid())) {
            throw new IllegalArgumentException("ACK recipient does not match authenticated user");
        }
        coordinator.acknowledge(recipient, context.session().sessionUuid(), ack.messageIds());
        return null;
    }
}
