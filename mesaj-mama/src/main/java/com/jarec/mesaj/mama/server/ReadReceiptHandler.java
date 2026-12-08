package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.common.protocol.ReadReceiptUpdate;
import com.jarec.mesaj.mama.message.ReadReceiptService;

import java.io.IOException;

final class ReadReceiptHandler implements PacketHandler {
    private final ReadReceiptService service;

    ReadReceiptHandler(ReadReceiptService service) {
        if (service == null) {
            throw new IllegalArgumentException("service must not be null");
        }
        this.service = service;
    }

    @Override
    public ProtocolMessage handle(ProtocolMessage message, ConnectionContext context) throws IOException {
        if (!context.isAuthenticated()) {
            throw new IllegalStateException("login is required before sending read receipts");
        }
        ReadReceiptUpdate update = (ReadReceiptUpdate) message;
        if (!context.session().permanentUuid().toString().equals(update.userPermanentUuid())) {
            throw new IllegalArgumentException("read receipt user does not match authenticated user");
        }
        service.update(update, context.session().sessionUuid());
        return null;
    }
}
