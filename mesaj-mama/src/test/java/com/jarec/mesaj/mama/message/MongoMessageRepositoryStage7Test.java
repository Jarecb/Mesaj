package com.jarec.mesaj.mama.message;

import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

@SuppressWarnings("DataFlowIssue")
class MongoMessageRepositoryStage7Test {
    private static final String MESSAGE_ID = "m1";

    @Test
    void loadsAndPreparesDurableRecipientDeliveries() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        Document storedDocument = messageDocument(sender, recipient, List.of(), List.of(), "PENDING");
        FakeMongo mongo = new FakeMongo(storedDocument);
        MongoMessageRepository repository = new MongoMessageRepository(mongo.database(), _ -> 1L);
        StoredMessage expected = message(sender, recipient);

        assertThat(repository.pendingForRecipient(recipient)).containsExactly(expected);
        assertThat(repository.findById(MESSAGE_ID)).isEqualTo(expected);
        mongo.document = null;
        assertThat(repository.findById("missing")).isNull();
        mongo.document = storedDocument;
        repository.prepareDelivery(recipient, Set.of(UUID.randomUUID(), UUID.randomUUID()));
        assertThat(mongo.updateManyCalls).isOne();
        assertThatIllegalArgumentException().isThrownBy(() -> repository.pendingForRecipient(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.prepareDelivery(recipient, Set.of()));
        UUID activeSession = UUID.randomUUID();
        assertThatIllegalArgumentException().isThrownBy(() -> repository.prepareDelivery(null, Set.of(activeSession)));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.prepareDelivery(recipient, null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.findById(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.findById(" "));
    }

    @Test
    void persistsPartialAndCompleteAcknowledgmentsAndDisconnectRetryState() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID firstSession = UUID.randomUUID();
        UUID secondSession = UUID.randomUUID();
        FakeMongo partial = new FakeMongo(messageDocument(sender, recipient,
                List.of(firstSession.toString(), secondSession.toString()),
                List.of(firstSession.toString()), "PENDING"));
        MongoMessageRepository partialRepository = new MongoMessageRepository(partial.database(), _ -> 1L);

        assertThat(partialRepository.acknowledgeDelivery(recipient, firstSession, List.of(MESSAGE_ID))).isEmpty();
        assertThat(partial.updateOneCalls).isOne();
        partialRepository.removeDeliverySession(recipient, secondSession);
        assertThat(partial.updateManyCalls).isOne();

        FakeMongo complete = new FakeMongo(messageDocument(sender, recipient,
                List.of(firstSession.toString(), secondSession.toString()),
                List.of(firstSession.toString(), secondSession.toString()), "PENDING"));
        MongoMessageRepository completeRepository = new MongoMessageRepository(complete.database(), _ -> 1L);

        assertThat(completeRepository.acknowledgeDelivery(
                recipient, secondSession, List.of(MESSAGE_ID, MESSAGE_ID)))
                .containsExactly(message(sender, recipient));
        assertThat(complete.updateOneCalls).isEqualTo(2);
        assertThatIllegalArgumentException().isThrownBy(
                () -> completeRepository.acknowledgeDelivery(null, secondSession, List.of(MESSAGE_ID)));
        assertThatIllegalArgumentException().isThrownBy(
                () -> completeRepository.acknowledgeDelivery(recipient, null, List.of(MESSAGE_ID)));
        assertThatIllegalArgumentException().isThrownBy(
                () -> completeRepository.acknowledgeDelivery(recipient, secondSession, null));

        FakeMongo raced = new FakeMongo(messageDocument(sender, recipient,
                List.of(firstSession.toString()), List.of(firstSession.toString()), "PENDING"));
        raced.updateOneMatchedCounts = List.of(1L, 0L);
        MongoMessageRepository racedRepository = new MongoMessageRepository(raced.database(), _ -> 1L);
        assertThat(racedRepository.acknowledgeDelivery(recipient, firstSession, List.of(MESSAGE_ID))).isEmpty();
    }

    @Test
    void retriesOrCompletesDeliveryConfirmationAndPersistsValidatedReadState() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        FakeMongo pending = new FakeMongo(messageDocument(sender, recipient,
                List.of(), List.of(), "DELIVERED"));
        MongoMessageRepository repository = new MongoMessageRepository(pending.database(), _ -> 1L);

        assertThat(repository.pendingDeliveryConfirmations(sender)).containsExactly(message(sender, recipient));
        repository.markDeliveryConfirmationSent(MESSAGE_ID);
        pending.matchedCount = 0;
        pending.document.get("delivery", Document.class).put("confirmationStatus", "SENT");
        repository.markDeliveryConfirmationSent(MESSAGE_ID);
        pending.document.get("delivery", Document.class).put("confirmationStatus", "PENDING");
        assertThatIllegalStateException().isThrownBy(() -> repository.markDeliveryConfirmationSent(MESSAGE_ID));
        pending.document = null;
        assertThatIllegalStateException().isThrownBy(() -> repository.markDeliveryConfirmationSent("missing"));

        pending.document = messageDocument(sender, recipient, List.of(), List.of(), "DELIVERED");
        pending.matchedCount = 1;
        repository.updateReadState(MESSAGE_ID, recipient, sender, true);
        repository.updateReadState(MESSAGE_ID, recipient, sender, false);
        pending.matchedCount = 0;
        assertThatIllegalArgumentException().isThrownBy(
                () -> repository.updateReadState(MESSAGE_ID, recipient, sender, true));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.updateReadState(null, recipient, sender, true));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.updateReadState(" ", recipient, sender, true));
        assertThatIllegalArgumentException().isThrownBy(        () -> repository.updateReadState(MESSAGE_ID, null, sender, true));
        assertThatIllegalArgumentException().isThrownBy(
        () -> repository.updateReadState(MESSAGE_ID, recipient, null, true));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.pendingDeliveryConfirmations(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.markDeliveryConfirmationSent(" "));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.markDeliveryConfirmationSent(null));
    }

    @Test
    void ignoresUnknownOrIneligibleAcknowledgmentsAndRejectsMissingInputs() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        MongoMessageRepository repository = new MongoMessageRepository(
                new FakeMongo(messageDocument(sender, recipient,
                        List.of(), List.of(), "PENDING")).database(), _ -> 1L);

        assertThat(repository.acknowledgeDelivery(recipient, session, List.of(" "))).isEmpty();
        assertThat(repository.acknowledgeDelivery(recipient, session, List.of(MESSAGE_ID))).isEmpty();
        assertThat(repository.acknowledgeDelivery(recipient, session, Collections.singletonList(null))).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(
                () -> repository.acknowledgeDelivery(recipient, null, List.of()));
        assertThatIllegalArgumentException().isThrownBy(
                () -> repository.removeDeliverySession(null, session));
        assertThatIllegalArgumentException().isThrownBy(
                () -> repository.removeDeliverySession(recipient, null));
    }

    @Test
    void acknowledgesOnlyWhenDocumentStillHasACompletePersistedCohort() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        FakeMongo mongo = new FakeMongo(messageDocument(sender, recipient,
                List.of(session.toString()), List.of(), "PENDING"));
        MongoMessageRepository repository = new MongoMessageRepository(mongo.database(), _ -> 1L);

        mongo.matchedCount = 0;
        assertThat(repository.acknowledgeDelivery(recipient, session, List.of(MESSAGE_ID))).isEmpty();

        mongo.matchedCount = 1;
        mongo.document = null;
        assertThat(repository.acknowledgeDelivery(recipient, session, List.of(MESSAGE_ID))).isEmpty();

        mongo.document = messageDocument(sender, recipient, List.of(session.toString()), List.of(), "PENDING");
        mongo.document.get("delivery", Document.class).put("cohort", null);
        assertThat(repository.acknowledgeDelivery(recipient, session, List.of(MESSAGE_ID))).isEmpty();

        mongo.document = messageDocument(sender, recipient, List.of(session.toString()), List.of(), "PENDING");
        mongo.document.get("delivery", Document.class).put("acknowledged", null);
        assertThat(repository.acknowledgeDelivery(recipient, session, List.of(MESSAGE_ID))).isEmpty();
    }

    private static StoredMessage message(UUID sender, UUID recipient) {
        return new StoredMessage(MESSAGE_ID, sender, recipient, "text",
                ConversationId.between(sender, recipient), 1, java.time.Instant.ofEpochMilli(123L));
    }

    private static Document messageDocument(
            UUID sender, UUID recipient, List<String> cohort, List<String> acknowledgments, String deliveryStatus) {
        return new Document("_id", MESSAGE_ID)
                .append("messageId", MESSAGE_ID)
                .append("senderPermanentUuid", sender.toString())
                .append("recipientPermanentUuid", recipient.toString())
                .append("text", "text")
                .append("conversationId", ConversationId.between(sender, recipient).value())
                .append("sequenceNumber", 1L)
                .append("createdAt", 123L)
                .append("delivery", new Document("status", deliveryStatus)
                        .append("cohort", cohort)
                        .append("acknowledged", acknowledgments)
                        .append("confirmationStatus", "PENDING"));
    }

    private static final class FakeMongo {
        private Document document;
        private long matchedCount = 1;
        private int updateOneCalls;
        private int updateManyCalls;
        private List<Long> updateOneMatchedCounts = List.of();

        private FakeMongo(Document document) {
            this.document = document;
        }

        private MongoDatabase database() {
            MongoCollection<Document> collection = collection();
            return (MongoDatabase) Proxy.newProxyInstance(
                    MongoDatabase.class.getClassLoader(), new Class<?>[]{MongoDatabase.class},
                    (_, method, _) -> method.getName().equals("getCollection")
                            ? collection : unsupported(method.getName()));
        }

        @SuppressWarnings("unchecked")
        private MongoCollection<Document> collection() {
            return (MongoCollection<Document>) Proxy.newProxyInstance(
                    MongoCollection.class.getClassLoader(), new Class<?>[]{MongoCollection.class},
                    (_, method, _) -> switch (method.getName()) {
                        case "createIndex" -> "index";
                        case "find" -> findIterable();
                        case "updateOne" -> updateOne();
                        case "updateMany" -> updateMany();
                        default -> unsupported(method.getName());
                    });
        }

        @SuppressWarnings("unchecked")
        private FindIterable<Document> findIterable() {
            return (FindIterable<Document>) Proxy.newProxyInstance(
                    FindIterable.class.getClassLoader(), new Class<?>[]{FindIterable.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "first" -> document;
                        case "sort", "limit" -> proxy;
                        case "into" -> into((Collection<Document>) arguments[0]);
                        default -> unsupported(method.getName());
                    });
        }

        private Collection<Document> into(Collection<Document> target) {
            if (document != null) {
                target.add(document);
            }
            return target;
        }

        private UpdateResult updateOne() {
            updateOneCalls++;
            long resultCount = updateOneCalls <= updateOneMatchedCounts.size()
                    ? updateOneMatchedCounts.get(updateOneCalls - 1) : matchedCount;
            return UpdateResult.acknowledged(resultCount, resultCount, null);
        }

        private UpdateResult updateMany() {
            updateManyCalls++;
            return UpdateResult.acknowledged(matchedCount, matchedCount, null);
        }

        private static Object unsupported(String name) {
            throw new UnsupportedOperationException(name);
        }
    }
}
