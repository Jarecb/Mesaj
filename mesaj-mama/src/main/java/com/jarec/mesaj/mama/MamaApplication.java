package com.jarec.mesaj.mama;

import com.jarec.mesaj.mama.auth.AuthService;
import com.jarec.mesaj.mama.auth.MongoUserRepository;
import com.jarec.mesaj.mama.message.KafkaMessagePublisher;
import com.jarec.mesaj.mama.message.MongoMessageRepository;
import com.jarec.mesaj.mama.message.OutboxWorker;
import com.jarec.mesaj.mama.message.OfflineDeliveryCoordinator;
import com.jarec.mesaj.mama.message.ReadReceiptService;
import com.jarec.mesaj.mama.server.ClientConnectionHandler;
import com.jarec.mesaj.mama.server.MamaConfiguration;
import com.jarec.mesaj.mama.server.TlsContextFactory;
import com.jarec.mesaj.mama.server.TlsSocketServer;
import com.jarec.mesaj.mama.session.SessionRegistry;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

public final class MamaApplication {
    private MamaApplication() {
    }

    static void main() throws IOException, GeneralSecurityException {
        runApplication(System.getenv(), TlsContextFactory::fromPkcs12, MongoClients::create,
                MamaApplication::createPublisher, TlsSocketServer::new, Runtime.getRuntime()::addShutdownHook); }

    static KafkaMessagePublisher createPublisher(MamaConfiguration configuration) {
        return new KafkaMessagePublisher(
                configuration.kafkaBootstrapServers(), configuration.kafkaMessagesTopic());
    }

    static void runApplication(
            Map<String, String> environment,
            TlsContextProvider tlsContextProvider,
            Function<String, MongoClient> mongoClientFactory,
            Function<MamaConfiguration, KafkaMessagePublisher> publisherFactory,
            ServerFactory serverFactory,
            Consumer<Thread> shutdownHookRegistrar) throws IOException, GeneralSecurityException {
        MamaConfiguration configuration = MamaConfiguration.fromEnvironment(environment);
        SSLContext sslContext = tlsContextProvider.create(
                configuration.tlsKeyStore(), configuration.tlsKeyStorePassword());
        try (MongoClient mongoClient = mongoClientFactory.apply(configuration.mongoUri());
             KafkaMessagePublisher publisher = publisherFactory.apply(configuration)) {
            MongoDatabase database = mongoClient.getDatabase("mesaj");
            AuthService authService = new AuthService(new MongoUserRepository(database));
            SessionRegistry sessionRegistry = new SessionRegistry();
            MongoMessageRepository messageRepository = new MongoMessageRepository(database);
            OfflineDeliveryCoordinator offlineDelivery =
                    new OfflineDeliveryCoordinator(messageRepository, sessionRegistry);
            ReadReceiptService readReceiptService =
                    new ReadReceiptService(messageRepository, sessionRegistry);
            ClientConnectionHandler connectionHandler = new ClientConnectionHandler(
                    authService, sessionRegistry, messageRepository, offlineDelivery, readReceiptService);
            try (OutboxWorker outboxWorker = new OutboxWorker(messageRepository, publisher);
                 TlsSocketServer server = serverFactory.create(
                         sslContext.getServerSocketFactory(), configuration.port(), connectionHandler)) {
                shutdownHookRegistrar.accept(shutdownHook(server));
                outboxWorker.start();
                server.start();
            }
        }
    }

    static Thread shutdownHook(TlsSocketServer server) {
        return new Thread(() -> closeServer(server::close), "mama-shutdown");
    }

    static void closeServer(ServerCloseOperation server) {
        try {
            server.close();
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to stop Mama TLS server", exception);
        }
    }

    @FunctionalInterface
    interface TlsContextProvider {
        SSLContext create(Path keyStorePath, char[] password) throws IOException, GeneralSecurityException;
    }

    @FunctionalInterface
    interface ServerFactory {
        TlsSocketServer create(
                SSLServerSocketFactory socketFactory, int port, ClientConnectionHandler connectionHandler);
    }

    @FunctionalInterface
    interface ServerCloseOperation {
        void close() throws IOException;
    }
}
