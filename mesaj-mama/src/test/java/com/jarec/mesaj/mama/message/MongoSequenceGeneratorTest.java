package com.jarec.mesaj.mama.message;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.MongoException;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MongoSequenceGeneratorTest {
    @Test
    @SuppressWarnings("DataFlowIssue")
    void validatesDatabaseAndConversation() {
        assertThatIllegalArgumentException().isThrownBy(() -> new MongoSequenceGenerator(null));
        MongoSequenceGenerator generator = new MongoSequenceGenerator(database(sequenceCollection(() -> null)));
        assertThatIllegalArgumentException().isThrownBy(() -> generator.next(null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void assignsUniqueMonotonicNumbersForConcurrentMessages() throws Exception {
        AtomicLong sequence = new AtomicLong();
        MongoCollection<Document> collection = (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(),
                new Class<?>[]{MongoCollection.class},
                (_, method, _) -> switch (method.getName()) {
                    case "createIndex" -> "conversationId_1";
                    case "findOneAndUpdate" -> new Document("sequenceNumber", sequence.incrementAndGet());
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        MongoDatabase database = (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[]{MongoDatabase.class},
                (_, method, _) -> method.getName().equals("getCollection") ? collection
                        : throwUnsupported(method.getName()));
        MongoSequenceGenerator generator = new MongoSequenceGenerator(database);
        ConversationId conversation = ConversationId.between(UUID.randomUUID(), UUID.randomUUID());

        try (var executor = Executors.newFixedThreadPool(20)) {
            List<Long> results = executor.invokeAll(
                            java.util.stream.IntStream.range(0, 20)
                                    .<java.util.concurrent.Callable<Long>>mapToObj(
                                            _ -> () -> generator.next(conversation))
                                    .toList())
                    .stream()
                    .map(future -> {
                        try {
                            return future.get();
                        } catch (Exception exception) {
                            throw new IllegalStateException(exception);
                        }
                    })
                    .toList();

            assertThat(results).containsExactlyInAnyOrder(
                    1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L,
                    11L, 12L, 13L, 14L, 15L, 16L, 17L, 18L, 19L, 20L);
        }
    }

    @Test
    void recoversFromDuplicateUpsertRace() {
        AtomicInteger calls = new AtomicInteger();
        MongoCollection<Document> collection = sequenceCollection(() -> {
            if (calls.getAndIncrement() == 0) {
                throw new MongoException(11000, "duplicate conversation");
            }
            return new Document("sequenceNumber", 8L);
        });
        MongoSequenceGenerator generator = new MongoSequenceGenerator(database(collection));

        assertThat(generator.next(new ConversationId("conversation"))).isEqualTo(8L);
        assertThat(calls).hasValue(2);
    }

    @Test
    void rethrowsNonDuplicateAndUnrecoverableDuplicateErrors() {
        MongoException nonDuplicate = new MongoException(2, "database unavailable");
        MongoSequenceGenerator failed = new MongoSequenceGenerator(database(sequenceCollection(() -> {
            throw nonDuplicate;
        })));
        ConversationId conversation = new ConversationId("conversation");
        assertThatThrownBy(() -> failed.next(conversation)).isSameAs(nonDuplicate);

        MongoException duplicate = new MongoException(11000, "duplicate conversation");
        AtomicInteger calls = new AtomicInteger();
        MongoSequenceGenerator missingSequence = new MongoSequenceGenerator(database(sequenceCollection(() -> {
            if (calls.getAndIncrement() == 0) {
                throw duplicate;
            }
            return null;
        })));
        assertThatThrownBy(() -> missingSequence.next(conversation)).isSameAs(duplicate);
    }

    @Test
    void rejectsMissingOrInvalidSequenceValues() {
        MongoSequenceGenerator missingDocument = new MongoSequenceGenerator(database(sequenceCollection(() -> null)));
        MongoSequenceGenerator missingValue = new MongoSequenceGenerator(
                database(sequenceCollection(Document::new)));
        MongoSequenceGenerator nonNumeric = new MongoSequenceGenerator(
                database(sequenceCollection(() -> new Document("sequenceNumber", "one"))));
        MongoSequenceGenerator nonPositive = new MongoSequenceGenerator(
                database(sequenceCollection(() -> new Document("sequenceNumber", 0L))));
        ConversationId conversation = new ConversationId("conversation");

        assertThatIllegalStateException().isThrownBy(() -> missingDocument.next(conversation));
        assertThatIllegalStateException().isThrownBy(() -> missingValue.next(conversation));
        assertThatIllegalStateException().isThrownBy(() -> nonNumeric.next(conversation));
        assertThatIllegalStateException().isThrownBy(() -> nonPositive.next(conversation));
    }

    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> sequenceCollection(java.util.function.Supplier<Document> result) {
        return (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(), new Class<?>[]{MongoCollection.class},
                (_, method, _) -> switch (method.getName()) {
                    case "createIndex" -> "conversationId_1";
                    case "findOneAndUpdate" -> result.get();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static MongoDatabase database(MongoCollection<Document> collection) {
        return (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(), new Class<?>[]{MongoDatabase.class},
                (_, method, _) -> method.getName().equals("getCollection") ? collection
                        : throwUnsupported(method.getName()));
    }

    private static Object throwUnsupported(String methodName) {
        throw new UnsupportedOperationException(methodName);
    }
}
