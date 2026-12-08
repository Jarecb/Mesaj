package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.PacketEncoder;
import com.jarec.mesaj.common.protocol.GetUsers;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.LoginSuccess;
import com.jarec.mesaj.common.protocol.MessageReceived;
import com.jarec.mesaj.common.protocol.AckBatch;
import com.jarec.mesaj.common.protocol.SendMessage;
import com.jarec.mesaj.common.protocol.UserList;
import com.jarec.mesaj.mama.auth.AuthService;
import com.jarec.mesaj.mama.auth.User;
import com.jarec.mesaj.mama.auth.UserRepository;
import com.jarec.mesaj.mama.message.InMemoryMessageRepository;
import com.jarec.mesaj.mama.session.SessionRegistry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClientConnectionHandlerTest {
    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsMissingDependenciesAndSocket() {
        AuthService authService = new AuthService(fixedUserRepository());
        SessionRegistry registry = new SessionRegistry();
        InMemoryMessageRepository messages = new InMemoryMessageRepository();
        ClientConnectionHandler handler = new ClientConnectionHandler(authService, registry, messages);

        assertThatThrownBy(() -> new ClientConnectionHandler(null, registry, messages))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClientConnectionHandler(authService, null, messages))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClientConnectionHandler(authService, registry, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handle(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void handlesAlreadyClosedSocketWithoutCreatingASession() throws Exception {
        TestSocket socket = new TestSocket(new ByteArrayInputStream(new byte[0]), true);
        SessionRegistry registry = new SessionRegistry();
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), registry, new InMemoryMessageRepository());

        handler.handle(socket);

        assertThat(socket.closed).isTrue();
        assertThat(registry.activeUserCount()).isZero();
    }

    @Test
    void leavesContextUninitializedWhenSocketOutputCannotBeOpened() {
        try (var socket = new Socket() {
            @Override
            public OutputStream getOutputStream() throws java.io.IOException {
                throw new java.io.IOException("socket is closed");
            }
            @Override
            public void close() {
                // This fake socket owns no resources, so closing it intentionally has no effect.
            }
        }) {
            ClientConnectionHandler handler = new ClientConnectionHandler(
                    new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());

            assertThatThrownBy(() -> handler.handle(socket))
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("socket is closed");
        }
    }

    @Test
    void handlesLoginAndDirectoryPacketsAndCleansUpDisconnectedSession() throws Exception {
        UserRepository repository = new UserRepository() {
            private final Map<String, User> users = new ConcurrentHashMap<>();

            @Override
            public User findOrCreate(String username) {
                return users.computeIfAbsent(username, name -> new User(name, UUID.randomUUID()));
            }

            @Override
            public Map<String, String> listUsers() {
                return users.values().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                        User::username, user -> user.permanentUuid().toString()));
            }
        };
        SessionRegistry registry = new SessionRegistry();
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        requests.write(PacketEncoder.encode(new Login("alex")));
        requests.write(PacketEncoder.encode(new GetUsers()));
        TestSocket socket = new TestSocket(new ByteArrayInputStream(requests.toByteArray()));

        new ClientConnectionHandler(new AuthService(repository), registry, new InMemoryMessageRepository()).handle(socket);

        ByteArrayInputStream responses = new ByteArrayInputStream(socket.output.toByteArray());
        assertThat(PacketDecoder.decode(responses)).isInstanceOf(LoginSuccess.class);
        assertThat(((UserList) PacketDecoder.decode(responses)).users()).containsKey("alex");
        assertThat(registry.isOnline(UUID.fromString(((LoginSuccess) decodeLogin(socket.output.toByteArray()))
                .permanentUuid()))).isFalse();
        assertThat(socket.closed).isTrue();
    }

    @Test
    void requiresLoginBeforeReturningDirectory() throws Exception {
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        requests.write(PacketEncoder.encode(new GetUsers()));
        TestSocket socket = new TestSocket(new ByteArrayInputStream(requests.toByteArray()));
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());
        assertThatThrownBy(() -> handler.handle(socket))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("login is required");
        assertThat(socket.closed).isTrue();
    }

    @Test
    void acceptsMessagesOnlyAfterLoginAndReturnsThePersistedSequence() throws Exception {
        String recipient = UUID.randomUUID().toString();
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        requests.write(PacketEncoder.encode(new Login("alex")));
        requests.write(PacketEncoder.encode(new SendMessage(recipient, "message-1", "hello")));
        TestSocket socket = new TestSocket(new ByteArrayInputStream(requests.toByteArray()));

        new ClientConnectionHandler(new AuthService(fixedUserRepository()),
                new SessionRegistry(), new InMemoryMessageRepository()).handle(socket);

        ByteArrayInputStream responses = new ByteArrayInputStream(socket.output.toByteArray());
        LoginSuccess login = (LoginSuccess) PacketDecoder.decode(responses);
        assertThat((MessageReceived) PacketDecoder.decode(responses))
                .isEqualTo(new MessageReceived("message-1", login.permanentUuid(), 1));
    }

    @Test
    void closesAndUnregistersSessionWhenLoginIsRepeated() throws Exception {
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        requests.write(PacketEncoder.encode(new Login("alex")));
        requests.write(PacketEncoder.encode(new Login("alex")));
        SessionRegistry registry = new SessionRegistry();
        TestSocket socket = new TestSocket(new ByteArrayInputStream(requests.toByteArray()));
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), registry, new InMemoryMessageRepository());

        assertThatThrownBy(() -> handler.handle(socket))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already authenticated");
        assertThat(socket.closed).isTrue();
        assertThat(registry.activeUserCount()).isZero();
    }

    @Test
    void rejectsUnauthenticatedAckBatch() throws Exception {
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        requests.write(PacketEncoder.encode(new AckBatch(UUID.randomUUID().toString(), java.util.List.of("message"))));
        TestSocket socket = new TestSocket(new ByteArrayInputStream(requests.toByteArray()));
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());

        assertThatThrownBy(() -> handler.handle(socket))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("login is required");
        assertThat(socket.closed).isTrue();
    }

    private static Object decodeLogin(byte[] bytes) throws Exception {
        return PacketDecoder.decode(new ByteArrayInputStream(bytes));
    }

    private static UserRepository fixedUserRepository() {
        return new UserRepository() {
            @Override
            public User findOrCreate(String username) {
                return new User(username, UUID.fromString("123e4567-e89b-12d3-a456-426614174000"));
            }

            @Override
            public Map<String, String> listUsers() {
                return Map.of();
            }
        };
    }

    private static final class TestSocket extends Socket {
        private final InputStream input;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private boolean closed;

        private TestSocket(InputStream input) {
            this(input, false);
        }

        private TestSocket(InputStream input, boolean closed) {
            this.input = input;
            this.closed = closed;
        }

        @Override
        public InputStream getInputStream() {
            return input;
        }

        @Override
        public OutputStream getOutputStream() {
            return output;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public synchronized void close() {
            closed = true;
        }
    }
}
