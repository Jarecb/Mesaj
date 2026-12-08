package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.SendMessage;
import com.jarec.mesaj.mama.auth.AuthService;
import com.jarec.mesaj.mama.auth.MongoUserRepository;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MessagePipelineIntegrationTest {
    private static final int MESSAGE_COUNT = 20;

    @Test
    void persistsUsersAndOrderedMessagesThenPublishesToKafka() throws Exception {
        String mongoUri = System.getenv("MESAJ_TEST_MONGODB_URI");
        String bootstrapServers = System.getenv("MESAJ_TEST_KAFKA_BOOTSTRAP_SERVERS");
        String topic = System.getenv("MESAJ_TEST_KAFKA_TOPIC");
        assumeTrue(mongoUri != null && !mongoUri.isBlank()
                        && bootstrapServers != null && !bootstrapServers.isBlank()
                        && topic != null && !topic.isBlank(),
                "Set MESAJ_TEST_MONGODB_URI, MESAJ_TEST_KAFKA_BOOTSTRAP_SERVERS, and MESAJ_TEST_KAFKA_TOPIC"
                        + " to enable the live-service integration test");

        try (MongoClient mongoClient = MongoClients.create(mongoUri)) {
            MongoDatabase database = mongoClient.getDatabase("mesaj_it_" + UUID.randomUUID().toString().replace("-", ""));
            try {
                verifyUserLoginAndDirectory(database);
                StoredMessage publishedMessage = persistConcurrentMessages(database);
                publishAndVerifyKafkaRecord(database, bootstrapServers, topic, publishedMessage);
                assertOutboxPublished(database, publishedMessage);
                verifyDurableDeliveryAndReadReceipts(database);
            } finally {
                database.drop();
            }
        }
    }

    private static void verifyUserLoginAndDirectory(MongoDatabase database) {
        AuthService authService = new AuthService(new MongoUserRepository(database));
        String username = "integration-" + UUID.randomUUID();

        var firstLogin = authService.login(new Login(username));
        var secondLogin = authService.login(new Login(username));

        assertThat(secondLogin.permanentUuid()).isEqualTo(firstLogin.permanentUuid());
        assertThat(secondLogin.sessionUuid()).isNotEqualTo(firstLogin.sessionUuid());
        assertThat(authService.getUsers().users()).containsEntry(username, firstLogin.permanentUuid());
    }

    private static StoredMessage persistConcurrentMessages(MongoDatabase database) throws Exception {
        MessageRepository repository = new MongoMessageRepository(database);
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var accepted = IntStream.range(0, MESSAGE_COUNT)
                    .mapToObj(index -> executor.submit(() -> repository.save(sender, new SendMessage(
                            recipient.toString(), "integration-" + index, "message " + index))))
                    .toList();
            List<Long> sequenceNumbers = new ArrayList<>();
            StoredMessage messageToPublish = null;
            for (var result : accepted) {
                StoredMessage stored = result.get(30, TimeUnit.SECONDS);
                sequenceNumbers.add(stored.sequenceNumber());
                if (stored.messageId().equals("integration-0")) {
                    messageToPublish = stored;
                }
            }
            assertThat(sequenceNumbers).containsExactlyInAnyOrderElementsOf(
                    IntStream.rangeClosed(1, MESSAGE_COUNT).mapToObj(index -> (long) index).toList());
            assertThat(messageToPublish).isNotNull();
            StoredMessage duplicate = repository.save(sender,
                    new SendMessage(recipient.toString(), "integration-0", "message 0"));
            assertThat(duplicate).isEqualTo(messageToPublish);
            SendMessage conflictingMessage = new SendMessage(recipient.toString(), "integration-0",
                    "conflicting content");
            assertThatThrownBy(() -> repository.save(sender, conflictingMessage))
                    .isInstanceOf(IllegalArgumentException.class);
            return messageToPublish;
        }
    }

    private static void publishAndVerifyKafkaRecord(
            MongoDatabase database, String bootstrapServers, String topic, StoredMessage message) {
        try (OutboxWorker failedWorker = new OutboxWorker(
                new MongoMessageRepository(database), _ -> {
                    throw new IOException("simulated Kafka outage");
                })) {
            failedWorker.publishPendingMessages();
        }
        assertThat(new MongoMessageRepository(database).pendingOutbox(MESSAGE_COUNT))
                .hasSize(MESSAGE_COUNT);

        try (KafkaMessagePublisher publisher = new KafkaMessagePublisher(bootstrapServers, topic);
             OutboxWorker restartedWorker = new OutboxWorker(new MongoMessageRepository(database), publisher)) {
            restartedWorker.publishPendingMessages();
        }

        Properties properties = new Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "mesaj-it-" + UUID.randomUUID());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            boolean matchingRecordFound = false;
            while (!matchingRecordFound && System.nanoTime() < deadline) {
                for (var kafkaRecord : consumer.poll(Duration.ofMillis(250)).records(topic)) {
                    if (kafkaRecord.key().equals(message.recipientPermanentUuid().toString())
                            && kafkaRecord.value().contains("\"messageId\":\"" + message.messageId() + "\"")) {
                        matchingRecordFound = true;
                        break;
                    }
                }
            }
            assertThat(matchingRecordFound).isTrue();
        }
    }

    private static void assertOutboxPublished(MongoDatabase database, StoredMessage publishedMessage) {
        MongoMessageRepository repository = new MongoMessageRepository(database);
        assertThat(repository.pendingOutbox(MESSAGE_COUNT)).isEmpty();
        assertThat(publishedMessage.sequenceNumber()).isBetween(1L, (long) MESSAGE_COUNT);
    }

    private static void verifyDurableDeliveryAndReadReceipts(MongoDatabase database) {
        MongoMessageRepository repository = new MongoMessageRepository(database);
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID firstSession = UUID.randomUUID();
        UUID secondSession = UUID.randomUUID();
        UUID replacementSession = UUID.randomUUID();
        StoredMessage message = repository.save(sender,
                new SendMessage(recipient.toString(), "delivery-" + UUID.randomUUID(), "offline payload"));

        verifyDeliveryAcknowledgments(repository, sender, recipient, message, firstSession, secondSession);
        StoredMessage retry = repository.save(sender,
                new SendMessage(recipient.toString(), "retry-" + UUID.randomUUID(), "retry payload"));
        verifyDisconnectRetry(repository, recipient, retry, firstSession, secondSession, replacementSession);
        verifyReadState(repository, database, sender, recipient, message);
    }

    private static void verifyDeliveryAcknowledgments(
            MongoMessageRepository repository, UUID sender, UUID recipient, StoredMessage message,
            UUID firstSession, UUID secondSession) {
        assertThat(repository.pendingForRecipient(recipient)).containsExactly(message);
        repository.prepareDelivery(recipient, java.util.Set.of(firstSession, secondSession));
        assertThat(repository.acknowledgeDelivery(recipient, firstSession, List.of(message.messageId()))).isEmpty();
        assertThat(repository.acknowledgeDelivery(recipient, secondSession, List.of(message.messageId())))
                .containsExactly(message);
        assertThat(repository.pendingForRecipient(recipient)).isEmpty();
        assertThat(repository.pendingDeliveryConfirmations(sender)).containsExactly(message);
        repository.markDeliveryConfirmationSent(message.messageId());
        assertThat(repository.pendingDeliveryConfirmations(sender)).isEmpty();
    }

    private static void verifyDisconnectRetry(
            MongoMessageRepository repository, UUID recipient, StoredMessage retry,
            UUID firstSession, UUID secondSession, UUID replacementSession) {
        repository.prepareDelivery(recipient, java.util.Set.of(firstSession, secondSession));
        assertThat(repository.acknowledgeDelivery(recipient, firstSession, List.of(retry.messageId())))
                .isEmpty();
        repository.removeDeliverySession(recipient, secondSession);
        assertThat(repository.pendingForRecipient(recipient)).containsExactly(retry);
        repository.prepareDelivery(recipient, java.util.Set.of(replacementSession));
        assertThat(repository.acknowledgeDelivery(recipient, replacementSession, List.of(retry.messageId())))
                .containsExactly(retry);
    }

    private static void verifyReadState(
            MongoMessageRepository repository, MongoDatabase database, UUID sender, UUID recipient,
            StoredMessage message) {
        repository.updateReadState(message.messageId(), recipient, sender, true);
        Document readMessage = database.getCollection("messages")
                .find(com.mongodb.client.model.Filters.eq("_id", message.messageId())).first();
        assertThat(readMessage).containsEntry("readStatus", "READ").containsKey("readAt");
        repository.updateReadState(message.messageId(), recipient, sender, false);
        Document unreadMessage = database.getCollection("messages")
                .find(com.mongodb.client.model.Filters.eq("_id", message.messageId())).first();
        assertThat(unreadMessage).containsEntry("readStatus", "UNREAD").doesNotContainKey("readAt");
        String messageId = message.messageId();
        assertThatThrownBy(() -> repository.updateReadState(messageId, sender, recipient, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
