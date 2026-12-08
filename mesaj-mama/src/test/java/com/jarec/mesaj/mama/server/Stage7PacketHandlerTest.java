package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.protocol.AckBatch;
import com.jarec.mesaj.common.protocol.ReadReceiptUpdate;
import com.jarec.mesaj.mama.auth.AuthService;
import com.jarec.mesaj.mama.auth.User;
import com.jarec.mesaj.mama.auth.UserRepository;
import com.jarec.mesaj.mama.message.InMemoryMessageRepository;
import com.jarec.mesaj.mama.message.OfflineDeliveryCoordinator;
import com.jarec.mesaj.mama.message.ReadReceiptService;
import com.jarec.mesaj.mama.session.ClientSession;
import com.jarec.mesaj.mama.session.SessionRegistry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThat;

class Stage7PacketHandlerTest {
    @Test
    @SuppressWarnings("DataFlowIssue")
    void ackHandlerValidatesAuthenticationAndRecipientBeforeAcknowledging() throws Exception {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        OfflineDeliveryCoordinator coordinator = new OfflineDeliveryCoordinator(repository, sessions);
        AckBatchHandler handler = new AckBatchHandler(coordinator);
        UUID userUuid = UUID.randomUUID();
        ConnectionContext unauthenticated = new ConnectionContext(output());
        ConnectionContext authenticated = authenticatedContext(userUuid);
        String otherRecipient = UUID.randomUUID().toString();
        AckBatch matchingRecipientBatch = new AckBatch(userUuid.toString(), java.util.List.of());
        AckBatch invalidRecipientBatch = new AckBatch(otherRecipient, java.util.List.of());
        unauthenticated.send(null);

        assertThatIllegalArgumentException().isThrownBy(() -> new AckBatchHandler(null));
        assertThatIllegalStateException().isThrownBy(
                () -> handler.handle(matchingRecipientBatch, unauthenticated));
        assertThatIllegalArgumentException().isThrownBy(() -> handler.handle(invalidRecipientBatch, authenticated));
        assertThat(handler.handle(new AckBatch(userUuid.toString(), java.util.List.of()), authenticated)).isNull();
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void readReceiptHandlerValidatesAuthenticationAndUserThenDispatchesUpdate() throws Exception {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        ReadReceiptService service = new ReadReceiptService(repository, sessions);
        ReadReceiptHandler handler = new ReadReceiptHandler(service);
        UUID reader = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        repository.save(sender, new com.jarec.mesaj.common.protocol.SendMessage(
                reader.toString(), "m1", "payload"));
        ReadReceiptUpdate update = new ReadReceiptUpdate(reader.toString(), sender.toString(), "m1", true);
        ConnectionContext wrongUserContext = authenticatedContext(UUID.randomUUID());
        ConnectionContext unauthenticatedContext = new ConnectionContext(output());

        assertThatIllegalArgumentException().isThrownBy(() -> new ReadReceiptHandler(null));
        assertThatIllegalStateException().isThrownBy(() ->
                handler.handle(update, unauthenticatedContext));
        assertThatIllegalArgumentException().isThrownBy(() ->
                handler.handle(update, wrongUserContext));
        assertThat(handler.handle(update, authenticatedContext(reader))).isNull();
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void connectionHandlerValidatesEveryInjectedDependency() {
        AuthService auth = new AuthService(new UserRepository() {
            @Override
            public User findOrCreate(String username) {
                return new User(username, UUID.randomUUID());
            }

            @Override
            public Map<String, String> listUsers() {
                return Map.of();
            }
        });
        SessionRegistry sessions = new SessionRegistry();
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        OfflineDeliveryCoordinator coordinator = new OfflineDeliveryCoordinator(repository, sessions);
        ReadReceiptService receiptService = new ReadReceiptService(repository, sessions);

        assertThatIllegalArgumentException().isThrownBy(
                () -> new ClientConnectionHandler(null, sessions, repository, coordinator, receiptService));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ClientConnectionHandler(auth, null, repository, coordinator, receiptService));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ClientConnectionHandler(auth, sessions, null, coordinator, receiptService));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ClientConnectionHandler(auth, sessions, repository, null, receiptService));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ClientConnectionHandler(auth, sessions, repository, coordinator, null));
    }

    private static ConnectionContext authenticatedContext(UUID userUuid) {
        ConnectionContext context = new ConnectionContext(output());
        context.authenticate(new ClientSession(userUuid, UUID.randomUUID(), output()));
        return context;
    }

    private static DataOutputStream output() {
        return new DataOutputStream(new ByteArrayOutputStream());
    }
}
