package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.PacketEncoder;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.LoginSuccess;
import com.jarec.mesaj.common.protocol.GetUsers;
import com.jarec.mesaj.mama.auth.AuthService;
import com.jarec.mesaj.mama.auth.User;
import com.jarec.mesaj.mama.auth.UserRepository;
import com.jarec.mesaj.mama.message.InMemoryMessageRepository;
import com.jarec.mesaj.mama.session.SessionRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.Socket;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TlsSocketServerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    @SuppressWarnings({"DataFlowIssue", "resource"})
    void validatesConstructionAndListeningLifecycle() throws Exception {
        SSLContext serverContext = TlsContextFactory.fromPkcs12(createTestKeyStore(), "test-password".toCharArray());
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());
        SSLServerSocketFactory socketFactory = serverContext.getServerSocketFactory();

        assertThatThrownBy(() -> new TlsSocketServer(null, 0, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TlsSocketServer(socketFactory, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TlsSocketServer(socketFactory, -1, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TlsSocketServer(socketFactory, 65536, handler))
                .isInstanceOf(IllegalArgumentException.class);

        TlsSocketServer server = new TlsSocketServer(serverContext.getServerSocketFactory(), 0, handler);
        assertThat(server.localPort()).isZero();
        assertThat(server.awaitListening(0, TimeUnit.SECONDS)).isFalse();
        assertThatThrownBy(() -> server.awaitListening(-1, TimeUnit.SECONDS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> server.awaitListening(1, null))
                .isInstanceOf(IllegalArgumentException.class);
        server.close();
        server.close();
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsStartingAnAlreadyListeningServerAgain() throws Exception {
        SSLContext serverContext = TlsContextFactory.fromPkcs12(createTestKeyStore(), "test-password".toCharArray());
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());
        TlsSocketServer server = new TlsSocketServer(serverContext.getServerSocketFactory(), 0, handler);
        AtomicReference<IOException> serverFailure = new AtomicReference<>();
        Thread serverThread = Thread.ofVirtual().start(() -> {
            try {
                server.start();
            } catch (IOException exception) {
                serverFailure.set(exception);
            }
        });

        assertThat(server.awaitListening(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class);
        server.close();
        serverThread.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(serverThread.isAlive()).isFalse();
        assertThat(serverFailure.get()).isNull();
    }

    @Test
    @SuppressWarnings({"DataFlowIssue", "resource"})
    void coversRejectedDispatchForOpenAndClosedServers() throws Exception {
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());
        try (TestExecutor invalidExecutor = new TestExecutor(false, null)) {
            assertThatThrownBy(() -> new TlsSocketServer(null, 0, handler, invalidExecutor))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        SSLServerSocketFactory factory =
                new FakeSslServerSocketFactory(new FakeSslServerSocket(List.of(), false));
        assertThatThrownBy(() -> new TlsSocketServer(factory, 0, handler, null))
                .isInstanceOf(IllegalArgumentException.class);

        TestClientSocket rejectedClient = new TestClientSocket();
        FakeSslServerSocket openSocket = new FakeSslServerSocket(List.of(rejectedClient), false);
        TlsSocketServer openServer = new TlsSocketServer(new FakeSslServerSocketFactory(openSocket), 0,
                handler, new TestExecutor(true, null));
        assertThatThrownBy(openServer::start).isInstanceOf(RejectedExecutionException.class);
        assertThat(rejectedClient.closed).isTrue();

        TestClientSocket closingClient = new TestClientSocket();
        FakeSslServerSocket closingSocket = new FakeSslServerSocket(List.of(closingClient), false);
        AtomicReference<TlsSocketServer> serverReference = new AtomicReference<>();
        TestExecutor closeDuringDispatch = new TestExecutor(true, () -> {
            try {
                serverReference.get().close();
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        });
        TlsSocketServer closingServer = new TlsSocketServer(
                new FakeSslServerSocketFactory(closingSocket), 0, handler, closeDuringDispatch);
        serverReference.set(closingServer);

        closingServer.start();

        assertThat(closingClient.closed).isTrue();
    }

    @Test
    void aggregatesAcceptAndClientSocketCloseFailures() throws Exception {
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());
        TestClientSocket firstClient = new TestClientSocket();
        firstClient.closeFailure = new IOException("client one close failed");
        TestClientSocket secondClient = new TestClientSocket();
        secondClient.closeFailure = new IOException("client two close failed");
        FakeSslServerSocket listeningSocket =
                new FakeSslServerSocket(List.of(firstClient, secondClient), true);
        TlsSocketServer server = new TlsSocketServer(
                new FakeSslServerSocketFactory(listeningSocket), 0, handler, new TestExecutor(false, null));

        assertThatThrownBy(server::start)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("server close failed")
                .satisfies(exception -> assertThat(exception.getSuppressed()).hasSize(2));
        assertThat(firstClient.closed).isTrue();
        assertThat(secondClient.closed).isTrue();
    }

    @Test
    void reportsTheFirstClientSocketCloseFailureWhenItIsTheOnlyFailure() throws Exception {
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), new SessionRegistry(), new InMemoryMessageRepository());
        TestClientSocket client = new TestClientSocket();
        client.closeFailure = new IOException("client close failed");
        FakeSslServerSocket listeningSocket = new FakeSslServerSocket(List.of(client), false);
        TlsSocketServer server = new TlsSocketServer(
                new FakeSslServerSocketFactory(listeningSocket), 0, handler, new TestExecutor(false, null));

        assertThatThrownBy(server::start)
                .isInstanceOf(IOException.class)
                .hasMessage("client close failed");
        assertThat(client.closed).isTrue();
    }

    @Test
    void closesTlsConnectionsThatSendRequestsBeforeLogin() throws Exception {
        SSLContext serverContext = TlsContextFactory.fromPkcs12(createTestKeyStore(), "test-password".toCharArray());
        SSLContext clientContext = trustingTestCertificateContext();
        SessionRegistry registry = new SessionRegistry();
        ClientConnectionHandler handler = new ClientConnectionHandler(
                new AuthService(fixedUserRepository()), registry, new InMemoryMessageRepository());
        TlsSocketServer server = new TlsSocketServer(serverContext.getServerSocketFactory(), 0, handler);
        Thread serverThread = Thread.ofVirtual().start(() -> {
            try {
                server.start();
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        });
        int port = waitForPort(server);

        try (SSLSocket client = (SSLSocket) clientContext.getSocketFactory().createSocket("localhost", port)) {
            client.startHandshake();
            client.getOutputStream().write(PacketEncoder.encode(new GetUsers()));
            client.getOutputStream().flush();
            client.setSoTimeout(5000);
            assertThat(client.getInputStream().read()).isEqualTo(-1);
        } finally {
            server.close();
            serverThread.join(TimeUnit.SECONDS.toMillis(10));
        }

        assertThat(serverThread.isAlive()).isFalse();
        assertThat(registry.activeUserCount()).isZero();
    }

    @Test
    void authenticatesFiftyConcurrentTlsClientsAndRejectsPlaintext() throws Exception {
        Path keyStorePath = createTestKeyStore();
        char[] password = "test-password".toCharArray();
        SSLContext serverContext = TlsContextFactory.fromPkcs12(keyStorePath, password);
        SSLContext clientContext = trustingTestCertificateContext();
        Map<String, User> users = new ConcurrentHashMap<>();
        UserRepository repository = new UserRepository() {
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
        TlsSocketServer server = new TlsSocketServer(serverContext.getServerSocketFactory(), 0,
                new ClientConnectionHandler(new AuthService(repository), registry, new InMemoryMessageRepository()));
        AtomicReference<IOException> serverFailure = new AtomicReference<>();
        Thread serverThread = Thread.ofVirtual().start(() -> {
            try {
                server.start();
            } catch (IOException exception) {
                serverFailure.set(exception);
            }
        });
        int port = waitForPort(server);
        int clientCount = Integer.getInteger("mesaj.tls.testClients", 50);
        assertThat(clientCount).isPositive();
        List<SSLSocket> connectedClients = new ArrayList<>();

        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int firstClient = 0; firstClient < clientCount; firstClient += 100) {
                    int batchEnd = Math.min(firstClient + 100, clientCount);
                    List<java.util.concurrent.Future<SSLSocket>> results =
                            java.util.stream.IntStream.range(firstClient, batchEnd)
                                    .mapToObj(index -> clients.submit(
                                            () -> login(clientContext, port, "client-" + index)))
                                    .toList();
                    for (var result : results) {
                        connectedClients.add(result.get(60, TimeUnit.SECONDS));
                    }
                }
                assertThat(users).hasSize(clientCount);
                assertThat(registry.activeUserCount()).isEqualTo(clientCount);
                rejectPlaintextConnection(port);
            } finally {
                for (SSLSocket client : connectedClients) {
                    client.close();
                }
                server.close();
                serverThread.join(TimeUnit.SECONDS.toMillis(10));
            }
        }

        assertThat(serverThread.isAlive()).isFalse();
        assertThat(serverFailure.get()).isNull();
        assertThat(users).doesNotContainKey("plaintext");
        assertThat(registry.activeUserCount()).isZero();
    }

    private Path createTestKeyStore() throws Exception {
        Path keyStore = temporaryDirectory.resolve("test-keystore.p12");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "mama-test",
                "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
                "-keystore", keyStore.toString(), "-storepass", "test-password",
                "-keypass", "test-password", "-dname", "CN=localhost", "-validity", "1",
                "-noprompt").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        return keyStore;
    }

    private static void rejectPlaintextConnection(int port) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(PacketEncoder.encode(new Login("plaintext")));
            socket.getOutputStream().flush();
            try {
                assertThat(socket.getInputStream().read()).isIn(-1, 21);
            } catch (IOException expectedDisconnect) {
                assertThat(expectedDisconnect).isInstanceOf(IOException.class);
            }
        }
    }

    private static SSLContext trustingTestCertificateContext() throws Exception {
        TrustManager[] trustManagers = {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] certificates, String authenticationType) {
                // This test server does not request client certificates.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] certificates, String authenticationType) {
                // Trust only the ephemeral self-signed certificate created by this test.
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers, new SecureRandom());
        return context;
    }

    private static UserRepository fixedUserRepository() {
        Map<String, User> users = new ConcurrentHashMap<>();
        return new UserRepository() {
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
    }

    private static final class FakeSslServerSocketFactory extends SSLServerSocketFactory {
        private final SSLServerSocket serverSocket;

        private FakeSslServerSocketFactory(SSLServerSocket serverSocket) {
            this.serverSocket = serverSocket;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return new String[0];
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return new String[0];
        }

        @Override
        public java.net.ServerSocket createServerSocket(int port) {
            return serverSocket;
        }

        @Override
        public java.net.ServerSocket createServerSocket(int port, int backlog) {
            return serverSocket;
        }

        @Override
        public java.net.ServerSocket createServerSocket(int port, int backlog, InetAddress address) {
            return serverSocket;
        }
    }

    private static final class FakeSslServerSocket extends SSLServerSocket {
        private final List<Socket> clients;
        private final boolean failOnClose;

        private FakeSslServerSocket(List<Socket> clients, boolean failOnClose) throws IOException {
            this.clients = new ArrayList<>(clients);
            this.failOnClose = failOnClose;
        }

        @Override
        public Socket accept() throws IOException {
            if (clients.isEmpty()) {
                throw new SocketException("accept failed while server is open");
            }
            return clients.removeFirst();
        }

        @Override
        public void close() throws IOException {
            if (failOnClose) {
                throw new IOException("server close failed");
            }
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return new String[0];
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            // This fake server socket does not negotiate cipher suites.
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return new String[0];
        }

        @Override
        public String[] getSupportedProtocols() {
            return new String[0];
        }

        @Override
        public String[] getEnabledProtocols() {
            return new String[0];
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            // This fake server socket does not negotiate TLS protocols.
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            // Client authentication is not exercised by this fake server socket.
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
            // Client authentication is not exercised by this fake server socket.
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setUseClientMode(boolean mode) {
            // A server socket cannot switch to client mode.
        }

        @Override
        public boolean getUseClientMode() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            // Session creation is not exercised by this fake server socket.
        }

        @Override
        public boolean getEnableSessionCreation() {
            return false;
        }
    }

    private static final class TestExecutor extends AbstractExecutorService {
        private final boolean reject;
        private final Runnable beforeReject;
        private boolean shutdown;
        private boolean terminated;

        private TestExecutor(boolean reject, Runnable beforeReject) {
            this.reject = reject;
            this.beforeReject = beforeReject;
        }

        @Override
        public void shutdown() {
            shutdown = true;
            terminated = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            terminated = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return terminated;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return terminated;
        }

        @Override
        public void execute(Runnable command) {
            if (reject) {
                if (beforeReject != null) {
                    beforeReject.run();
                }
                throw new RejectedExecutionException("executor rejected client");
            }
        }
    }

    private static final class TestClientSocket extends Socket {
        private boolean closed;
        private IOException closeFailure;

        @Override
        public void close() throws IOException {
            closed = true;
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    private static int waitForPort(TlsSocketServer server) throws InterruptedException {
        assertThat(server.awaitListening(10, TimeUnit.SECONDS)).isTrue();
        assertThat(server.localPort()).isBetween(1, 65535);
        return server.localPort();
    }

    private static SSLSocket login(SSLContext clientContext, int port, String username) throws Exception {
        SSLSocket socket = (SSLSocket) clientContext.getSocketFactory().createSocket("localhost", port);
        try {
            socket.startHandshake();
            socket.getOutputStream().write(PacketEncoder.encode(new Login(username)));
            socket.getOutputStream().flush();
            LoginSuccess response = (LoginSuccess) PacketDecoder.decode(socket.getInputStream());
            assertThat(response.username()).isEqualTo(username);
            return socket;
        } catch (Exception exception) {
            try (socket) {
                throw exception;
            }
        }
    }
}
