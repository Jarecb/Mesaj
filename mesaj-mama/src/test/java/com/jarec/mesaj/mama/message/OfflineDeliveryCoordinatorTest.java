package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.protocol.BatchDelivery;
import com.jarec.mesaj.common.protocol.MessageDelivered;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.common.protocol.SendMessage;
import com.jarec.mesaj.mama.session.ClientSession;
import com.jarec.mesaj.mama.session.SessionRegistry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class OfflineDeliveryCoordinatorTest {
    @Test
    void sendsOrderedFullPayloadsAndConfirmsOnlyAfterEveryCohortSessionAcknowledges() throws Exception {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        OfflineDeliveryCoordinator coordinator = new OfflineDeliveryCoordinator(repository, sessions);
        UUID senderUuid = UUID.randomUUID();
        UUID recipientUuid = UUID.randomUUID();
        TestSession sender = session(senderUuid);
        TestSession firstDevice = session(recipientUuid);
        TestSession secondDevice = session(recipientUuid);
        sessions.register(sender.session());
        sessions.register(firstDevice.session());
        sessions.register(secondDevice.session());
        repository.save(senderUuid, new SendMessage(recipientUuid.toString(), "m1", "first"));
        repository.save(senderUuid, new SendMessage(recipientUuid.toString(), "m2", "second"));

        coordinator.deliverPendingMessages(recipientUuid);

        BatchDelivery firstBatch = (BatchDelivery) decode(firstDevice);
        BatchDelivery secondBatch = (BatchDelivery) decode(secondDevice);
        assertThat(firstBatch.messageIds()).containsExactly("m1", "m2");
        assertThat(firstBatch.messages()).extracting("sequenceNumber").containsExactly(1L, 2L);
        assertThat(firstBatch.messages()).extracting("text").containsExactly("first", "second");
        assertThat(secondBatch).isEqualTo(firstBatch);

        coordinator.acknowledge(recipientUuid, firstDevice.session().sessionUuid(), List.of("m1", "m2"));
        assertThat(sender.bytes().toByteArray()).isEmpty();
        coordinator.acknowledge(recipientUuid, secondDevice.session().sessionUuid(), List.of("m1"));
        assertThat(decode(sender)).isEqualTo(new MessageDelivered("m1", recipientUuid.toString(), 1));
        assertThat(repository.pendingForRecipient(recipientUuid)).containsExactly(repository.findById("m2"));

        coordinator.acknowledge(recipientUuid, secondDevice.session().sessionUuid(), List.of("m2"));
        assertThat(decode(sender)).isEqualTo(new MessageDelivered("m2", recipientUuid.toString(), 2));
        assertThat(repository.pendingForRecipient(recipientUuid)).isEmpty();
    }

    @Test
    void pendingMessagesRemainRetryableWhenADeviceDisconnectsAndConfirmationsSurviveOfflineSenders()
            throws Exception {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        OfflineDeliveryCoordinator coordinator = new OfflineDeliveryCoordinator(repository, sessions);
        UUID senderUuid = UUID.randomUUID();
        UUID recipientUuid = UUID.randomUUID();
        repository.save(senderUuid, new SendMessage(recipientUuid.toString(), "retry", "retry me"));
        TestSession oldDevice = session(recipientUuid);
        sessions.register(oldDevice.session());

        coordinator.deliverPendingMessages(recipientUuid);
        decode(oldDevice);
        coordinator.acknowledge(recipientUuid, oldDevice.session().sessionUuid(), List.of());
        sessions.unregister(recipientUuid, oldDevice.session().sessionUuid());
        coordinator.sessionDisconnected(recipientUuid, oldDevice.session().sessionUuid());

        TestSession replacement = session(recipientUuid);
        sessions.register(replacement.session());
        new OfflineDeliveryCoordinator(repository, sessions).deliverPendingMessages(recipientUuid);
        assertThat(((BatchDelivery) decode(replacement)).messageIds()).containsExactly("retry");
        coordinator.acknowledge(recipientUuid, oldDevice.session().sessionUuid(), List.of("retry"));
        assertThat(repository.pendingForRecipient(recipientUuid)).hasSize(1);

        coordinator.acknowledge(recipientUuid, replacement.session().sessionUuid(), List.of("retry"));
        assertThat(repository.pendingDeliveryConfirmations(senderUuid)).hasSize(1);
        TestSession sender = session(senderUuid);
        sessions.register(sender.session());
        coordinator.deliverPendingMessages(senderUuid);
        assertThat(decode(sender)).isEqualTo(new MessageDelivered("retry", recipientUuid.toString(), 1));
        assertThat(repository.pendingDeliveryConfirmations(senderUuid)).isEmpty();
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void validatesConstructionAndRequests() {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        assertThatIllegalArgumentException().isThrownBy(() -> new OfflineDeliveryCoordinator(null, sessions));
        assertThatIllegalArgumentException().isThrownBy(() -> new OfflineDeliveryCoordinator(repository, null));
        OfflineDeliveryCoordinator coordinator = new OfflineDeliveryCoordinator(repository, sessions);
        assertThatIllegalArgumentException().isThrownBy(() -> coordinator.deliverPendingMessages(null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                coordinator.acknowledge(null, UUID.randomUUID(), List.of()));
        assertThatIllegalArgumentException().isThrownBy(() ->
                coordinator.sessionDisconnected(null, UUID.randomUUID()));
        try {
            coordinator.deliverPendingMessages(UUID.randomUUID());
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static TestSession session(UUID permanentUuid) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        return new TestSession(new ClientSession(permanentUuid, UUID.randomUUID(),
                new DataOutputStream(bytes)), bytes);
    }

    private static ProtocolMessage decode(TestSession session) throws Exception {
        byte[] allBytes = session.bytes.toByteArray();
        ByteArrayInputStream input = new ByteArrayInputStream(allBytes, session.offset, allBytes.length - session.offset);
        ProtocolMessage message = PacketDecoder.decode(input);
        session.offset = allBytes.length - input.available();
        return message;
    }

    private static final class TestSession {
        private final ClientSession session;
        private final ByteArrayOutputStream bytes;
        private int offset;

        private TestSession(ClientSession session, ByteArrayOutputStream bytes) {
            this.session = session;
            this.bytes = bytes;
        }

        private ClientSession session() {
            return session;
        }

        private ByteArrayOutputStream bytes() {
            return bytes;
        }
    }
}
