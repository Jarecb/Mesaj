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
import java.io.BufferedReader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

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

            StringWriter output = new StringWriter();
            try (var _ = overrideUserHome(temporaryDirectory.toString())) {
                CopilApplication.run(username, "localhost", serverSocket.getLocalPort(), clientContext,
                        new BufferedReader(new StringReader(System.lineSeparator()))::readLine,
                        line -> output.append(line).append(System.lineSeparator()));

                assertThat(receivedLogin.get(10, TimeUnit.SECONDS)).isEqualTo(new Login(username));
                assertThat(new com.jarec.mesaj.copil.local.ProfileRepository(temporaryDirectory.resolve(".mesaj"))
                        .findByUsername(username)).contains(new com.jarec.mesaj.copil.local.Profile(
                        username, UUID.fromString(permanentUuid), UUID.fromString(sessionUuid)));
                assertThat(output.toString()).contains("Logged in as alex");
                var lock = com.jarec.mesaj.copil.local.UserInstanceLock
                        .tryAcquire(temporaryDirectory.resolve(".mesaj/locks"), username);
                assertThat(lock).isPresent();
                lock.orElseThrow().close();
            }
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
}
