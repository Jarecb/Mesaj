package com.jarec.mesaj.copil;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.PacketEncoder;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.LoginSuccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.net.ssl.KeyManagerFactory;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CopilApplicationTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void tlsLoginUpdatesProfileAndKeepsUserLockUntilClientCloses() throws Exception {
        char[] password = "test-password".toCharArray();
        Path keyStore = createTestKeyStore(password);
        SSLContext serverContext = serverContext(keyStore, password);
        SSLServerSocket serverSocket = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0);
        SSLContext clientContext = trustingTestCertificateContext();
        String username = "alex";
        String permanentUuid = UUID.randomUUID().toString();
        String sessionUuid = UUID.randomUUID().toString();
        Future<Login> receivedLogin;

        try (serverSocket; var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            receivedLogin = executor.submit(() -> {
                try (SSLSocket socket = (SSLSocket) serverSocket.accept()) {
                    Login login = (Login) PacketDecoder.decode(socket.getInputStream());
                    socket.getOutputStream().write(PacketEncoder.encode(
                            new LoginSuccess(username, permanentUuid, sessionUuid)));
                    socket.getOutputStream().flush();
                    return login;
                }
            });

            TestConsole console = new TestConsole(true, "");
            try (var _ = overrideUserHome(temporaryDirectory.toString())) {
                CopilApplication.execute(new String[]{username}, console,
                        Map.of("COPIL_MAMA_HOST", "localhost",
                                "COPIL_MAMA_PORT", Integer.toString(serverSocket.getLocalPort())),
                        clientContext);

                assertThat(receivedLogin.get(10, TimeUnit.SECONDS)).isEqualTo(new Login(username));
                assertThat(new com.jarec.mesaj.copil.local.ProfileRepository(temporaryDirectory.resolve(".mesaj"))
                        .findByUsername(username)).contains(new com.jarec.mesaj.copil.local.Profile(
                        username, UUID.fromString(permanentUuid), UUID.fromString(sessionUuid)));
                assertThat(console.output).contains("Logged in as alex. Press Enter to quit.", "Disconnecting.");
                var lock = com.jarec.mesaj.copil.local.UserInstanceLock
                        .tryAcquire(temporaryDirectory.resolve(".mesaj/locks"), username);
                assertThat(lock).isPresent();
                lock.orElseThrow().close();
            }
        }
    }

    @Test
    void rejectsInvalidMamaConnectionSettings() throws Exception {
        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", temporaryDirectory.toString());
        try {
            SSLContext context = SSLContext.getDefault();
            assertThatIllegalArgumentException().isThrownBy(() ->
                    CopilApplication.run("alex", null, 9090, context, () -> null, _ -> { }));
            assertThatIllegalArgumentException().isThrownBy(() ->
                    CopilApplication.run("alex", " ", 9090, context, () -> null, _ -> { }));
            assertThatIllegalArgumentException().isThrownBy(() ->
                    CopilApplication.run("alex", "localhost", 0, context, () -> null, _ -> { }));
            assertThatIllegalArgumentException().isThrownBy(() ->
                    CopilApplication.run("alex", "localhost", 65536, context, () -> null, _ -> { }));
            assertThatIllegalArgumentException().isThrownBy(() ->
                    CopilApplication.run("alex", "localhost", 9090, null, () -> null, _ -> { }));
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void rejectsMismatchedLoginResponseAndReleasesUsernameLock() throws Exception {
        char[] password = "test-password".toCharArray();
        Path keyStore = createTestKeyStore(password);
        SSLServerSocket serverSocket = (SSLServerSocket) serverContext(keyStore, password)
                .getServerSocketFactory().createServerSocket(0);
        SSLContext clientContext = trustingTestCertificateContext();
        String username = "alex";

        try (serverSocket; var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> response = executor.submit(() -> {
                try (SSLSocket socket = (SSLSocket) serverSocket.accept()) {
                    PacketDecoder.decode(socket.getInputStream());
                    socket.getOutputStream().write(PacketEncoder.encode(
                            new LoginSuccess("different-user", UUID.randomUUID().toString(),
                                    UUID.randomUUID().toString())));
                    socket.getOutputStream().flush();
                }
                return null;
            });

            String originalUserHome = System.getProperty("user.home");
            System.setProperty("user.home", temporaryDirectory.toString());
            try {
                assertThatThrownBy(() -> CopilApplication.run(username, "localhost", serverSocket.getLocalPort(),
                        clientContext, () -> null, _ -> { }))
                        .isInstanceOf(java.io.IOException.class)
                        .hasMessageContaining("invalid login response");
                response.get(10, TimeUnit.SECONDS);
                assertThat(new com.jarec.mesaj.copil.local.ProfileRepository(
                        temporaryDirectory.resolve(".mesaj")).findByUsername(username)).isEmpty();
                var lock = com.jarec.mesaj.copil.local.UserInstanceLock
                        .tryAcquire(temporaryDirectory.resolve(".mesaj/locks"), username);
                assertThat(lock).isPresent();
                lock.orElseThrow().close();
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        }
    }

    @Test
    void closesCleanlyWhenConsoleIsAlreadyAtEndOfInput() throws Exception {
        char[] password = "test-password".toCharArray();
        Path keyStore = createTestKeyStore(password);
        SSLServerSocket serverSocket = (SSLServerSocket) serverContext(keyStore, password)
                .getServerSocketFactory().createServerSocket(0);
        SSLContext clientContext = trustingTestCertificateContext();

        try (serverSocket; var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> response = executor.submit(() -> {
                try (SSLSocket socket = (SSLSocket) serverSocket.accept()) {
                    PacketDecoder.decode(socket.getInputStream());
                    socket.getOutputStream().write(PacketEncoder.encode(new LoginSuccess(
                            "alex", UUID.randomUUID().toString(), UUID.randomUUID().toString())));
                    socket.getOutputStream().flush();
                }
                return null;
            });

            String originalUserHome = System.getProperty("user.home");
            System.setProperty("user.home", temporaryDirectory.toString());
            try {
                TestConsole console = new TestConsole(true, null);
                CopilApplication.execute(new String[]{"alex"}, console,
                        Map.of("COPIL_MAMA_HOST", "localhost",
                                "COPIL_MAMA_PORT", Integer.toString(serverSocket.getLocalPort())),
                        clientContext);
                response.get(10, TimeUnit.SECONDS);
                assertThat(console.output).contains("Logged in as alex. Press Enter to quit.");
                assertThat(console.output).doesNotContain("Disconnecting.");
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        }
    }

    @Test
    void closesTlsSocketAndReleasesLockWhenHandshakeFails() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> closeConnection = executor.submit(() -> {
                try (Socket socket = serverSocket.accept()) {
                    return socket.isConnected();
                }
            });
            String originalUserHome = System.getProperty("user.home");
            System.setProperty("user.home", temporaryDirectory.toString());
            try {
                assertThatThrownBy(() -> CopilApplication.run("alex", "localhost", serverSocket.getLocalPort(),
                        SSLContext.getDefault(), () -> null, _ -> { }))
                        .isInstanceOf(java.io.IOException.class);
                assertThat(closeConnection.get(10, TimeUnit.SECONDS)).isTrue();
                var lock = com.jarec.mesaj.copil.local.UserInstanceLock
                        .tryAcquire(temporaryDirectory.resolve(".mesaj/locks"), "alex");
                assertThat(lock).isPresent();
                lock.orElseThrow().close();
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        }
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void exercisesConsoleEntryPointAndUsernamePrompt() throws Exception {
        assertThatIllegalStateException()
                .isThrownBy(() -> CopilApplication.main(new String[0]));
        assertThatIllegalStateException().isThrownBy(() -> CopilApplication.execute(
                new String[0], null, Map.of(), SSLContext.getDefault()));
        assertThatIllegalStateException().isThrownBy(() -> CopilApplication.execute(
                new String[0], new TestConsole(false, null), Map.of(), SSLContext.getDefault()));

        CopilApplication.ConsoleIO systemConsole = CopilApplication.systemConsole();
        assertThat(systemConsole.isAvailable()).isFalse();
        assertThatThrownBy(() -> systemConsole.readLine("Username: "))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> systemConsole.writeLine("message"))
                .isInstanceOf(NullPointerException.class);

        TestConsole console = new TestConsole(true, null);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> CopilApplication.execute(new String[0], console, Map.of(), SSLContext.getDefault()));
        assertThat(console.prompts).containsExactly("Username: ");
        assertThatIllegalArgumentException().isThrownBy(() -> CopilApplication.execute(
                new String[0], new TestConsole(true, " "), Map.of(), SSLContext.getDefault()));

        TestConsole namedConsole = new TestConsole(true, "alex");
        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", temporaryDirectory.toString());
        try {
            assertThatIllegalArgumentException().isThrownBy(() -> CopilApplication.execute(
                    new String[]{"alex"}, namedConsole, Map.of("COPIL_MAMA_HOST", " "),
                    SSLContext.getDefault()));
            assertThat(namedConsole.output).contains(
                    "No saved profile found; Mama will register this username if it is new.");

            var profileRepository = new com.jarec.mesaj.copil.local.ProfileRepository(
                    temporaryDirectory.resolve(".mesaj"));
            profileRepository.save(new com.jarec.mesaj.copil.local.Profile(
                    "maria", UUID.randomUUID(), UUID.randomUUID()));
            TestConsole savedProfileConsole = new TestConsole(true, "maria");
            assertThatIllegalArgumentException().isThrownBy(() -> CopilApplication.execute(
                    new String[]{"maria"}, savedProfileConsole, Map.of("COPIL_MAMA_HOST", " "),
                    SSLContext.getDefault()));
            assertThat(savedProfileConsole.output).contains("Found saved profile for maria.");

            TestConsole promptedConsole = new TestConsole(true, "peter");
            assertThatIllegalArgumentException().isThrownBy(() -> CopilApplication.execute(
                    new String[0], promptedConsole, Map.of("COPIL_MAMA_HOST", " "),
                    SSLContext.getDefault()));
            assertThat(promptedConsole.output).contains(
                    "No saved profile found; Mama will register this username if it is new.");
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private static SSLContext serverContext(Path keyStorePath, char[] password) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keyStorePath)) {
            keyStore.load(input, password);
        }
        KeyManagerFactory keyManagerFactory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagerFactory.getKeyManagers(), null, new SecureRandom());
        return context;
    }

    private Path createTestKeyStore(char[] password) throws Exception {
        Path keyStore = temporaryDirectory.resolve("test-keystore.p12");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "copil-test",
                "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
                "-keystore", keyStore.toString(), "-storepass", new String(password),
                "-keypass", new String(password), "-dname", "CN=localhost", "-validity", "1",
                "-noprompt").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        return keyStore;
    }

    private static SSLContext trustingTestCertificateContext() throws Exception {
        TrustManager[] trustManagers = {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] certificates, String authenticationType) {
                // This test-only trust manager intentionally accepts the server certificate.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] certificates, String authenticationType) {
                // This test-only trust manager intentionally accepts the server certificate.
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

    private static AutoCloseable overrideUserHome(String value) {
        String originalValue = System.getProperty("user.home");
        System.setProperty("user.home", value);
        return () -> {
            if (originalValue == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", originalValue);
            }
        };
    }

    private static final class TestConsole implements CopilApplication.ConsoleIO {
        private final boolean available;
        private final String username;
        private final List<String> prompts = new ArrayList<>();
        private final List<String> output = new ArrayList<>();

        private TestConsole(boolean available, String username) {
            this.available = available;
            this.username = username;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public String readLine(String prompt) {
            prompts.add(prompt);
            return username;
        }

        @Override
        public void writeLine(String line) {
            output.add(line);
        }
    }
}
