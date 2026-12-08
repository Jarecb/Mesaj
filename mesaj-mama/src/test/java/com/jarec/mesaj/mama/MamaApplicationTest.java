package com.jarec.mesaj.mama;

import com.jarec.mesaj.mama.server.MamaConfiguration;
import com.jarec.mesaj.mama.server.TlsSocketServer;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MamaApplicationTest {
    @Test
    void closesResourcesWhenServerStartupFailsAndRegistersShutdownHook() throws Exception {
        AtomicBoolean mongoClientClosed = new AtomicBoolean();
        AtomicReference<Thread> shutdownHook = new AtomicReference<>();
        MongoClient mongoClient = mongoClient(mongoClientClosed);
        Map<String, String> environment = environment();
        SSLContext sslContext = SSLContext.getDefault();
        SSLServerSocketFactory socketFactory = failingSocketFactory();

        try (mongoClient) {
            assertThatThrownBy(() -> MamaApplication.runApplication(environment,
                    (_, _) -> sslContext,
                    ignored -> mongoClient,
                    MamaApplication::createPublisher,
                    (_, _, handler) -> new TlsSocketServer(socketFactory, 0, handler),
                    shutdownHook::set))
                    .isInstanceOf(IOException.class);

            assertThat(mongoClientClosed).isTrue();
            assertThat(shutdownHook.get()).isNotNull().hasFieldOrPropertyWithValue("name", "mama-shutdown");
            Runnable hook = shutdownHook.get();
            hook.run();
        }
    }

    @Test
    void startsServerAndClosesItAfterShutdownRequest() throws Exception {
        AtomicBoolean mongoClientClosed = new AtomicBoolean();
        AtomicReference<TlsSocketServer> serverReference = new AtomicReference<>();
        AtomicReference<Thread> shutdownHook = new AtomicReference<>();
        MongoClient mongoClient = mongoClient(mongoClientClosed);
        SSLContext sslContext = SSLContext.getDefault();

        try (mongoClient) {
            MamaApplication.runApplication(environment(),
                    (_, _) -> sslContext,
                    ignored -> mongoClient,
                    MamaApplication::createPublisher,
                    (socketFactory, _, handler) -> {
                        TlsSocketServer server = new TlsSocketServer(socketFactory, 0, handler);
                        serverReference.set(server);
                        return server;
                    },
                    hook -> {
                        shutdownHook.set(hook);
                        Thread.ofVirtual().start(() -> {
                            try {
                                assertThat(serverReference.get().awaitListening(5, TimeUnit.SECONDS)).isTrue();
                                serverReference.get().close();
                            } catch (Exception exception) {
                                throw new IllegalStateException(exception);
                            }
                        });
                    });

            assertThat(mongoClientClosed).isTrue();
            assertThat(serverReference.get().awaitListening(0, TimeUnit.SECONDS)).isTrue();
            assertThat(shutdownHook.get()).isNotNull().hasFieldOrPropertyWithValue("name", "mama-shutdown");
            Runnable hook = shutdownHook.get();
            hook.run();
        }
    }

    @Test
    void wrapsShutdownFailures() {
        assertThatThrownBy(() -> MamaApplication.closeServer(
                () -> {
                    throw new IOException("close failed");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to stop Mama TLS server")
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void createsPublisherFromConfiguredBrokerAndTopic() {
        MamaConfiguration configuration = MamaConfiguration.fromEnvironment(environment());

        try (var publisher = MamaApplication.createPublisher(configuration)) {
            assertThat(publisher).isNotNull();
        }
    }

    @Test
    void processEntryPointReadsEnvironmentBeforeStartingServices() throws Exception {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String javaExecutable = java.nio.file.Path.of(System.getProperty("java.home"), "bin", executable).toString();
        String agentPath = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(argument -> argument.startsWith("-javaagent:")
                        && argument.contains("org.jacoco.agent"))
                .findFirst()
                .orElse(null);
        assumeTrue(agentPath != null, "The launcher probe needs JaCoCo instrumentation");
        ProcessBuilder processBuilder = new ProcessBuilder(
                javaExecutable, agentPath, "-cp", System.getProperty("java.class.path"),
                MamaApplicationLaunchProbe.class.getName());
        processBuilder.environment().remove("MAMA_PORT");
        processBuilder.environment().remove("MONGODB_URI");
        processBuilder.environment().remove("MAMA_TLS_KEYSTORE_PATH");
        processBuilder.environment().remove("MAMA_TLS_KEYSTORE_PASSWORD");
        Process process = processBuilder.start();

        boolean finished = process.waitFor(20, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        assertThat(finished).isTrue();
        assertThat(process.exitValue()).isZero();
    }

    private static Map<String, String> environment() {
        return Map.of(
                "MAMA_PORT", "9090",
                "MONGODB_URI", "mongodb://localhost/mesaj",
                "MAMA_TLS_KEYSTORE_PATH", "unused.p12",
                "MAMA_TLS_KEYSTORE_PASSWORD", "password");
    }

    @SuppressWarnings("unchecked")
    private static MongoClient mongoClient(AtomicBoolean closed) {
        MongoCollection<Document> collection = proxy(MongoCollection.class, (_, method, _) -> {
            if (method.getName().equals("createIndex")) {
                return "test-index";
            }
            if (method.getName().equals("find")) {
                return findIterable();
            }
            throw new UnsupportedOperationException(method.getName());
        });
        MongoDatabase database = proxy(MongoDatabase.class, (_, method, _) -> {
            if (method.getName().equals("getCollection")) {
                return collection;
            }
            throw new UnsupportedOperationException(method.getName());
        });
        return proxy(MongoClient.class, (_, method, _) -> switch (method.getName()) {
            case "getDatabase" -> database;
            case "close" -> {
                closed.set(true);
                yield null;
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private static FindIterable<Document> findIterable() {
        AtomicReference<FindIterable<Document>> reference = new AtomicReference<>();
        FindIterable<Document> iterable = proxy(FindIterable.class, (_, method, arguments) -> switch (
                method.getName()) {
            case "sort", "limit" -> reference.get();
            case "into" -> arguments[0];
            default -> throw new UnsupportedOperationException(method.getName());
        });
        reference.set(iterable);
        return iterable;
    }

    private static SSLServerSocketFactory failingSocketFactory() {
        return new SSLServerSocketFactory() {
            @Override
            public String[] getDefaultCipherSuites() {
                return new String[0];
            }

            @Override
            public String[] getSupportedCipherSuites() {
                return new String[0];
            }

            @Override
            public ServerSocket createServerSocket() throws IOException {
                throw new IOException("server start failed");
            }

            @Override
            public ServerSocket createServerSocket(int port) throws IOException {
                throw new IOException("server start failed");
            }

            @Override
            public ServerSocket createServerSocket(int port, int backlog) throws IOException {
                throw new IOException("server start failed");
            }

            @Override
            public ServerSocket createServerSocket(int port, int backlog, InetAddress address) throws IOException {
                throw new IOException("server start failed");
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(
            Class<T> type, java.lang.reflect.InvocationHandler invocationHandler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, invocationHandler);
    }
}
