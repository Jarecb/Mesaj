package com.jarec.mesaj.mama.message;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KafkaMessagePublisherTest {
    @Test
    @SuppressWarnings({"DataFlowIssue", "resource"})
    void validatesSettingsAndDependencies() {
        assertThatIllegalArgumentException().isThrownBy(() -> new KafkaMessagePublisher(null, "topic"));
        assertThatIllegalArgumentException().isThrownBy(() -> new KafkaMessagePublisher(" ", "topic"));
        assertThatIllegalArgumentException().isThrownBy(() -> new KafkaMessagePublisher("localhost:9092", null));
        assertThatIllegalArgumentException().isThrownBy(() -> new KafkaMessagePublisher("localhost:9092", " "));
        ObjectMapper mapper = new ObjectMapper();
        assertThatIllegalArgumentException().isThrownBy(
                () -> new KafkaMessagePublisher(null, "topic", mapper));
        try (Producer<String, String> missingTopicProducer = producer(
                CompletableFuture.completedFuture(null), new AtomicReference<>(), new AtomicBoolean());
             Producer<String, String> blankTopicProducer = producer(
                CompletableFuture.completedFuture(null), new AtomicReference<>(), new AtomicBoolean());
             Producer<String, String> missingMapperProducer = producer(
                     CompletableFuture.completedFuture(null), new AtomicReference<>(), new AtomicBoolean())) {
            assertThatIllegalArgumentException().isThrownBy(
                    () -> new KafkaMessagePublisher(missingTopicProducer, null, mapper));
            assertThatIllegalArgumentException().isThrownBy(
                    () -> new KafkaMessagePublisher(blankTopicProducer, " ", mapper));
            assertThatIllegalArgumentException().isThrownBy(
                    () -> new KafkaMessagePublisher(missingMapperProducer, "topic", null));
        }

        try (KafkaMessagePublisher publisher = new KafkaMessagePublisher("localhost:9092", "topic")) {
            assertThat(publisher).isNotNull();
        }
    }

    @Test
    void publishesJsonUsingRecipientUuidAsKafkaKeyAndClosesProducer() throws Exception {
        AtomicReference<ProducerRecord<String, String>> sent = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean();
        StoredMessage message = message();
        try (KafkaMessagePublisher publisher = new KafkaMessagePublisher(
                producer(CompletableFuture.completedFuture(null), sent, closed), "messages", new ObjectMapper())) {
            publishForTest(publisher, message);
            assertThat(sent.get().topic()).isEqualTo("messages");
            assertThat(sent.get().key()).isEqualTo(message.recipientPermanentUuid().toString());
            assertThat(sent.get().value())
                    .contains("\"messageId\":\"message-1\"")
                    .contains("\"senderPermanentUuid\":\"" + message.senderPermanentUuid() + "\"")
                    .contains("\"recipientPermanentUuid\":\"" + message.recipientPermanentUuid() + "\"")
                    .contains("\"sequenceNumber\":9");
        }
        assertThat(closed).isTrue();
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsNullMessageAndWrapsSerializationOrBrokerErrors() {
        AtomicReference<ProducerRecord<String, String>> sent = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean();
        StoredMessage message = message();
        ObjectMapper brokenMapper = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws JsonProcessingException {
                throw new JsonProcessingException("serialization failed") {
                };
            }
        };
        try (KafkaMessagePublisher publisher = new KafkaMessagePublisher(
                producer(CompletableFuture.completedFuture(null), sent, closed), "messages", new ObjectMapper());
             KafkaMessagePublisher serializationFailure = new KafkaMessagePublisher(
                     producer(CompletableFuture.completedFuture(null), sent, closed), "messages", brokenMapper);
             KafkaMessagePublisher brokerFailure = new KafkaMessagePublisher(
                     producer(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")),
                             sent, closed), "messages", new ObjectMapper())) {
            assertThatIllegalArgumentException().isThrownBy(() -> publishForTest(publisher, null));

            assertThatThrownBy(() -> publishForTest(serializationFailure, message))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("failed to serialize message");
            assertThatThrownBy(() -> publishForTest(brokerFailure, message))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("failed to publish message")
                    .hasCauseInstanceOf(IllegalStateException.class);
        }

    }

    @Test
    void restoresInterruptStatusWhenBrokerSendIsInterrupted() {
        AtomicReference<ProducerRecord<String, String>> sent = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean();
        Future<RecordMetadata> interrupted = new Future<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }

            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public boolean isDone() {
                return false;
            }

            @Override
            public RecordMetadata get() throws InterruptedException {
                throw new InterruptedException("interrupted");
            }

            @Override
            public RecordMetadata get(long timeout, java.util.concurrent.TimeUnit unit) {
                throw new UnsupportedOperationException();
            }
        };
        StoredMessage message = message();

        try (KafkaMessagePublisher publisher = new KafkaMessagePublisher(
                producer(interrupted, sent, closed), "messages", new ObjectMapper())) {
            assertThatThrownBy(() -> publishForTest(publisher, message))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("interrupted while publishing message");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            assertThat(Thread.interrupted()).isTrue();
        }
    }

    @SuppressWarnings("unchecked")
    private static Producer<String, String> producer(
            Future<RecordMetadata> result,
            AtomicReference<ProducerRecord<String, String>> sent,
            AtomicBoolean closed) {
        return (Producer<String, String>) Proxy.newProxyInstance(
                Producer.class.getClassLoader(), new Class<?>[]{Producer.class},
                (_, method, arguments) -> switch (method.getName()) {
                    case "send" -> {
                        sent.set((ProducerRecord<String, String>) arguments[0]);
                        yield result;
                    }
                    case "close" -> {
                        closed.set(true);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static StoredMessage message() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        return new StoredMessage("message-1", sender, recipient, "hello",
                ConversationId.between(sender, recipient), 9, Instant.parse("2026-01-01T00:00:00Z"));
    }

    private static void publishForTest(KafkaMessagePublisher publisher, StoredMessage message) throws IOException {
        publisher.publish(message);
    }
}
