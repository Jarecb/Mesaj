package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.ReadReceiptUpdate;
import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.mama.session.SessionRegistry;
import com.jarec.mesaj.mama.session.ClientSession;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@SuppressWarnings({"DataFlowIssue", "ConstantValue"})
class ReadReceiptServiceTest {
    @Test
    void persistsAndBroadcastsReadReceipts() throws Exception {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        ReadReceiptService service = new ReadReceiptService(repository, sessions);
        UUID user = UUID.randomUUID();
        UUID partner = UUID.randomUUID();
        var stored = repository.save(partner,
                new com.jarec.mesaj.common.protocol.SendMessage(user.toString(), "message-1", "hello"));
        TestSession reader = session(user);
        TestSession otherDevice = session(user);
        TestSession sender = session(partner);
        sessions.register(reader.session());
        sessions.register(otherDevice.session());
        sessions.register(sender.session());
        ReadReceiptUpdate update = new ReadReceiptUpdate(user.toString(), partner.toString(), "message-1", true);

        service.update(update, reader.session().sessionUuid());

        org.assertj.core.api.Assertions.assertThat(repository.isRead(stored.messageId())).isTrue();
        org.assertj.core.api.Assertions.assertThat(PacketDecoder.decode(
                new ByteArrayInputStream(bytes(otherDevice)))).isEqualTo(update);
        org.assertj.core.api.Assertions.assertThat(PacketDecoder.decode(
                new ByteArrayInputStream(bytes(sender)))).isEqualTo(update);
    }

    @Test
    void validatesConstructionAndDoesNotPersistUnreadUpdates() {
        SessionRegistry sessions = new SessionRegistry();
        InMemoryMessageRepository repository = new InMemoryMessageRepository();

        assertThatIllegalArgumentException().isThrownBy(() -> new ReadReceiptService(null, sessions));
        assertThatIllegalArgumentException().isThrownBy(() -> new ReadReceiptService(repository, null));
        ReadReceiptService service = new ReadReceiptService(repository, sessions);
        UUID sessionUuid = UUID.randomUUID();
        ReadReceiptUpdate nullUpdate = null;
        ReadReceiptUpdate unreadUpdate = new ReadReceiptUpdate(
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "message-1", false);
        assertThatIllegalArgumentException().isThrownBy(
                () -> service.update(nullUpdate, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(
                () -> service.update(unreadUpdate, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(
                () -> service.update(unreadUpdate, null));
    }

    @Test
    void rejectsForgedConversationAndSupportsUnreadTransitions() throws Exception {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        UUID readerUuid = UUID.randomUUID();
        UUID senderUuid = UUID.randomUUID();
        UUID otherUuid = UUID.randomUUID();
        repository.save(senderUuid,
                new com.jarec.mesaj.common.protocol.SendMessage(readerUuid.toString(), "message-1", "hello"));
        ReadReceiptService service = new ReadReceiptService(repository, sessions);

        UUID sessionUuid = UUID.randomUUID();
        ReadReceiptUpdate wrongPartner = new ReadReceiptUpdate(
                readerUuid.toString(), otherUuid.toString(), "message-1", true);
        ReadReceiptUpdate wrongReader = new ReadReceiptUpdate(
                otherUuid.toString(), senderUuid.toString(), "message-1", true);
        ReadReceiptUpdate missingMessage = new ReadReceiptUpdate(
                readerUuid.toString(), senderUuid.toString(), "missing", true);
        assertThatIllegalArgumentException().isThrownBy(() -> service.update(wrongPartner, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(() -> service.update(wrongReader, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(() -> service.update(missingMessage, sessionUuid));
        service.update(new ReadReceiptUpdate(readerUuid.toString(), senderUuid.toString(), "message-1", true),
                UUID.randomUUID());
        service.update(new ReadReceiptUpdate(readerUuid.toString(), senderUuid.toString(), "message-1", false),
                UUID.randomUUID());
        org.assertj.core.api.Assertions.assertThat(repository.isRead("message-1")).isFalse();
    }

    @Test
    void attemptsSenderBroadcastEvenWhenAnotherReaderSessionFails() {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        UUID reader = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        repository.save(sender, new com.jarec.mesaj.common.protocol.SendMessage(
                reader.toString(), "message-1", "hello"));
        sessions.register(new ClientSession(reader, UUID.randomUUID(), new DataOutputStream(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException("client disconnected");
            }
        })));
        ByteArrayOutputStream senderOutput = new ByteArrayOutputStream();
        sessions.register(new ClientSession(sender, UUID.randomUUID(), new DataOutputStream(senderOutput)));
        ReadReceiptService service = new ReadReceiptService(repository, sessions);
        ReadReceiptUpdate update = new ReadReceiptUpdate(reader.toString(), sender.toString(), "message-1", true);
        UUID excludingSession = UUID.randomUUID();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.update(
                update, excludingSession))
                .isInstanceOf(IOException.class);
        org.assertj.core.api.Assertions.assertThat(repository.isRead("message-1")).isTrue();
        org.assertj.core.api.Assertions.assertThat(senderOutput.size()).isGreaterThan(0);
    }

    @Test
    void preservesBothBroadcastFailures() {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        UUID reader = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        repository.save(sender, new com.jarec.mesaj.common.protocol.SendMessage(
                reader.toString(), "message-1", "hello"));
        sessions.register(new ClientSession(reader, UUID.randomUUID(), failingOutput()));
        sessions.register(new ClientSession(sender, UUID.randomUUID(), failingOutput()));
        ReadReceiptService service = new ReadReceiptService(repository, sessions);
        ReadReceiptUpdate update = new ReadReceiptUpdate(reader.toString(), sender.toString(), "message-1", true);
        UUID excludingSession = UUID.randomUUID();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.update(
                update, excludingSession))
                .isInstanceOf(IOException.class)
                .satisfies(exception -> org.assertj.core.api.Assertions.assertThat(exception.getSuppressed()).hasSize(1));
    }

    @Test
    void reportsSenderBroadcastFailureAfterReaderSessionsWereNotified() {
        InMemoryMessageRepository repository = new InMemoryMessageRepository();
        SessionRegistry sessions = new SessionRegistry();
        UUID reader = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        repository.save(sender, new com.jarec.mesaj.common.protocol.SendMessage(
                reader.toString(), "message-1", "hello"));
        ByteArrayOutputStream readerOutput = new ByteArrayOutputStream();
        sessions.register(new ClientSession(reader, UUID.randomUUID(), new DataOutputStream(readerOutput)));
        sessions.register(new ClientSession(sender, UUID.randomUUID(), failingOutput()));
        ReadReceiptService service = new ReadReceiptService(repository, sessions);
        ReadReceiptUpdate update = new ReadReceiptUpdate(reader.toString(), sender.toString(), "message-1", true);
        UUID excludingSession = UUID.randomUUID();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.update(
                update, excludingSession))
                .isInstanceOf(IOException.class)
                .satisfies(exception -> org.assertj.core.api.Assertions.assertThat(exception.getSuppressed()).isEmpty());
        org.assertj.core.api.Assertions.assertThat(readerOutput.size()).isGreaterThan(0);
    }

    private static DataOutputStream failingOutput() {
        return new DataOutputStream(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException("client disconnected");
            }
        });
    }

    private static TestSession session(UUID permanentUuid) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        return new TestSession(new ClientSession(permanentUuid, UUID.randomUUID(),
                new DataOutputStream(bytes)), bytes);
    }

    private static byte[] bytes(TestSession session) {
        return session.bytes().toByteArray();
    }

    private record TestSession(ClientSession session, ByteArrayOutputStream bytes) {
    }
}
