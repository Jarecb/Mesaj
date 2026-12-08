package com.jarec.mesaj.mama.message;

import com.jarec.mesaj.common.protocol.SendMessage;
import com.mongodb.MongoException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MongoMessageRepositoryTest {
    @Test
    @SuppressWarnings("DataFlowIssue")
    void validatesConstructionAndSaveArguments() {
        assertThatIllegalArgumentException().isThrownBy(() -> new MongoMessageRepository(null));
        assertThatIllegalArgumentException().isThrownBy(() -> new MongoMessageRepository(null, _ -> 1L));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new MongoMessageRepository(database(new FakeMongo()), null));
        MongoMessageRepository repository = new MongoMessageRepository(database(new FakeMongo()));
        String recipient = UUID.randomUUID().toString();
        SendMessage request = new SendMessage(recipient, "id", "text");
        UUID sender = UUID.randomUUID();
        assertThatIllegalArgumentException().isThrownBy(() -> repository.save(null, request));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.save(sender, null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void storesTheMessageAndPendingOutboxStateTogetherAndReusesMatchingDuplicate() {
        AtomicInteger inserts = new AtomicInteger();
        Document[] storedDocument = new Document[1];
        MongoCollection<Document> messages = (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(),
                new Class<?>[]{MongoCollection.class},
                (_, method, arguments) -> switch (method.getName()) {
                    case "createIndex" -> "outbox.status_1_conversationId_1_sequenceNumber_1";
                    case "find" -> findIterable(storedDocument);
                    case "insertOne" -> {
                        storedDocument[0] = (Document) arguments[0];
                        inserts.incrementAndGet();
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        MongoDatabase database = (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[]{MongoDatabase.class},
                (_, method, _) -> method.getName().equals("getCollection") ? messages
                        : throwUnsupported(method.getName()));
        MongoMessageRepository repository = new MongoMessageRepository(database, _ -> 12L);
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        SendMessage request = new SendMessage(recipient.toString(), "msg-1", "hello");

        StoredMessage accepted = repository.save(sender, request);
        StoredMessage duplicate = repository.save(sender, request);
        Document outbox = storedDocument[0].get("outbox", Document.class);

        assertThat(accepted).isEqualTo(duplicate).returns(12L, StoredMessage::sequenceNumber);
        assertThat(inserts).hasValue(1);
        assertThat(storedDocument[0])
                .containsEntry("_id", "msg-1")
                .containsEntry("messageId", "msg-1")
                .containsEntry("senderPermanentUuid", sender.toString())
                .containsEntry("recipientPermanentUuid", recipient.toString())
                .containsEntry("text", "hello")
                .containsEntry("sequenceNumber", 12L)
                .containsKey("createdAt");
        assertThat(storedDocument[0].get("createdAt")).isInstanceOf(Long.class);
        assertThat(outbox).containsEntry("status", "PENDING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsInvalidRecipientUuidBeforeAllocatingSequenceOrPersisting() {
        AtomicInteger allocatedSequences = new AtomicInteger();
        MongoCollection<Document> messages = (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(),
                new Class<?>[]{MongoCollection.class},
                (_, method, _) -> method.getName().equals("createIndex") ? "messages_index"
                        : throwUnsupported(method.getName()));
        MongoDatabase database = (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[]{MongoDatabase.class},
                (_, method, _) -> method.getName().equals("getCollection") ? messages
                        : throwUnsupported(method.getName()));
        MongoMessageRepository repository = new MongoMessageRepository(database, _ -> {
            allocatedSequences.incrementAndGet();
            return 1L;
        });

        assertThatIllegalArgumentException().isThrownBy(
                () -> repository.save(UUID.randomUUID(), new SendMessage("not-a-uuid", "msg-1", "hello")))
                .withMessageContaining("valid UUID");
        assertThat(allocatedSequences).hasValue(0);
    }

    @Test
    void resolvesDuplicateInsertRaceAndRethrowsWhenNoWinnerOrNonDuplicateFailure() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        SendMessage request = new SendMessage(recipient.toString(), "race", "hello");
        Document winner = storedDocument("race", sender, recipient, 3);
        FakeMongo race = new FakeMongo();
        race.document = winner;
        race.hideDocumentOnFirstFind = true;
        race.insertFailure = new MongoException(11000, "duplicate message id");
        MongoMessageRepository repository = new MongoMessageRepository(database(race), _ -> 4L);
        assertThat(repository.save(sender, request)).isEqualTo(fromDocument(winner));

        FakeMongo missingWinner = new FakeMongo();
        missingWinner.insertFailure = new MongoException(11000, "duplicate message id");
        MongoMessageRepository missingWinnerRepository = new MongoMessageRepository(database(missingWinner), _ -> 4L);
        assertThatThrownBy(() -> missingWinnerRepository.save(sender, request))
                .isSameAs(missingWinner.insertFailure);

        FakeMongo otherFailure = new FakeMongo();
        otherFailure.insertFailure = new MongoException(2, "database unavailable");
        MongoMessageRepository failedRepository = new MongoMessageRepository(database(otherFailure), _ -> 4L);
        assertThatThrownBy(() -> failedRepository.save(sender, request)).isSameAs(otherFailure.insertFailure);
    }

    @Test
    void rejectsDuplicateMessageIdWhenSenderRecipientOrTextDiffers() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        Document document = storedDocument("duplicate", sender, recipient, 1);
        FakeMongo fakeMongo = new FakeMongo();
        fakeMongo.document = document;
        MongoMessageRepository repository = new MongoMessageRepository(database(fakeMongo), _ -> 2L);

        UUID differentSender = UUID.randomUUID();
        UUID differentRecipient = UUID.randomUUID();
        SendMessage differentSenderRequest = new SendMessage(recipient.toString(), "duplicate", "hello");
        SendMessage differentRecipientRequest = new SendMessage(differentRecipient.toString(), "duplicate", "hello");
        SendMessage differentTextRequest = new SendMessage(recipient.toString(), "duplicate", "different");
        assertThatThrownBy(() -> repository.save(differentSender, differentSenderRequest))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.save(sender, differentRecipientRequest))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.save(sender, differentTextRequest))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsPendingOutboxAndMarksRecordsPublished() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        FakeMongo fakeMongo = new FakeMongo();
        fakeMongo.document = storedDocument("pending", sender, recipient, 5);
        MongoMessageRepository repository = new MongoMessageRepository(database(fakeMongo), _ -> 1L);

        assertThat(repository.pendingOutbox(10)).containsExactly(fromDocument(fakeMongo.document));
        assertThat(fakeMongo.updateDocument).isNull();
        assertThat(repository.pendingOutbox(10)).hasSize(1);
        fakeMongo.document = null;
        assertThat(repository.pendingOutbox(10)).isEmpty();
        fakeMongo.document = storedDocument("pending", sender, recipient, 5);
        repository.markPublished("pending");
        assertThat(fakeMongo.marked).isTrue();
        assertThat(fakeMongo.markedMessageId).isEqualTo("pending");
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsInvalidOutboxRequestsAndMissingPublishedMessage() {
        FakeMongo fakeMongo = new FakeMongo();
        MongoMessageRepository repository = new MongoMessageRepository(database(fakeMongo), _ -> 1L);

        assertThatIllegalArgumentException().isThrownBy(() -> repository.pendingOutbox(0));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.pendingOutbox(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.markPublished(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.markPublished(" "));
        assertThatIllegalStateException().isThrownBy(() -> repository.markPublished("missing"));
    }

    @SuppressWarnings("unchecked")
    private static FindIterable<Document> findIterable(Document[] storedDocument) {
        return (FindIterable<Document>) Proxy.newProxyInstance(
                FindIterable.class.getClassLoader(),
                new Class<?>[]{FindIterable.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "first" -> storedDocument[0];
                    case "sort", "limit" -> proxy;
                    case "into" -> copyDocument(storedDocument[0], (Collection<Document>) arguments[0]);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Collection<Document> copyDocument(Document document, Collection<Document> destination) {
        if (document != null) {
            destination.add(document);
        }
        return destination;
    }

    private static Object throwUnsupported(String methodName) {
        throw new UnsupportedOperationException(methodName);
    }

    private static Document storedDocument(
            String id, UUID sender, UUID recipient, long sequence) {
        return new Document("messageId", id)
                .append("senderPermanentUuid", sender.toString())
                .append("recipientPermanentUuid", recipient.toString())
                .append("text", "hello")
                .append("conversationId", ConversationId.between(sender, recipient).value())
                .append("sequenceNumber", sequence)
                .append("createdAt", 123L);
    }

    private static StoredMessage fromDocument(Document document) {
        return new StoredMessage(document.getString("messageId"),
                UUID.fromString(document.getString("senderPermanentUuid")),
                UUID.fromString(document.getString("recipientPermanentUuid")),
                document.getString("text"), new ConversationId(document.getString("conversationId")),
                document.getLong("sequenceNumber"), java.time.Instant.ofEpochMilli(document.getLong("createdAt")));
    }

    private static MongoDatabase database(FakeMongo fakeMongo) {
        return (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(), new Class<?>[]{MongoDatabase.class},
                (_, method, _) -> method.getName().equals("getCollection") ? fakeMongo.collection()
                        : throwUnsupported(method.getName()));
    }

    private static final class FakeMongo {
        private Document document;
        private MongoException insertFailure;
        private boolean hideDocumentOnFirstFind;
        private Object updateDocument;
        private boolean marked;
        private String markedMessageId;

        @SuppressWarnings("unchecked")
        private MongoCollection<Document> collection() {
            return (MongoCollection<Document>) Proxy.newProxyInstance(
                    MongoCollection.class.getClassLoader(), new Class<?>[]{MongoCollection.class},
                    (_, method, arguments) -> switch (method.getName()) {
                        case "createIndex" -> "messages_index";
                        case "find" -> findIterable(this);
                        case "insertOne" -> insert(arguments[0]);
                        case "updateOne" -> update(arguments[1]);
                        default -> throwUnsupported(method.getName());
                    });
        }

        private Object insert(Object inserted) {
            if (insertFailure != null) {
                throw insertFailure;
            }
            document = (Document) inserted;
            return null;
        }

        private UpdateResult update(Object update) {
            updateDocument = update;
            markedMessageId = document == null ? null : document.getString("messageId");
            marked = document != null;
            return UpdateResult.acknowledged(marked ? 1 : 0, marked ? 1L : 0L, null);
        }

        private Document first() {
            if (hideDocumentOnFirstFind) {
                hideDocumentOnFirstFind = false;
                return null;
            }
            return document;
        }
    }

    @SuppressWarnings("unchecked")
    private static FindIterable<Document> findIterable(FakeMongo fakeMongo) {
        return (FindIterable<Document>) Proxy.newProxyInstance(
                FindIterable.class.getClassLoader(), new Class<?>[]{FindIterable.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "first" -> fakeMongo.first();
                    case "sort", "limit" -> proxy;
                    case "into" -> copyDocument(fakeMongo.document, (Collection<Document>) arguments[0]);
                    default -> throwUnsupported(method.getName());
                });
    }

}
