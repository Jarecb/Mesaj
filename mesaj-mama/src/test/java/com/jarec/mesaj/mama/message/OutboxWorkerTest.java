package com.jarec.mesaj.mama.message;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class OutboxWorkerTest {
    @Test
    @SuppressWarnings({"DataFlowIssue", "resource"})
    void validatesConstructionAndStartIsSingleUse() throws Exception {
        TestRepository repository = new TestRepository();
        assertThatIllegalArgumentException().isThrownBy(() -> new OutboxWorker(null, _ -> { }));
        assertThatIllegalArgumentException().isThrownBy(() -> new OutboxWorker(repository, null));
        try (OutboxWorker worker = new OutboxWorker(repository, _ -> { })) {
            worker.start();
            assertThat(repository.loaded.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatIllegalStateException().isThrownBy(worker::start);
        }
    }

    @Test
    void logsRepositoryFailuresAndStopsBatchWhenMarkingPublishedFails() {
        TestRepository repository = new TestRepository(message());
        repository.failLoading = true;
        try (OutboxWorker worker = new OutboxWorker(repository, _ -> { })) {
            worker.publishPendingMessages();
            repository.failLoading = false;
            repository.failMarking = true;
            worker.publishPendingMessages();
            assertThat(repository.published).isEmpty();
        }
    }

    @Test
    void marksMessagesPublishedOnlyAfterSuccessfulKafkaPublish() {
        StoredMessage message = message();
        TestRepository repository = new TestRepository(message);
        AtomicInteger publishAttempts = new AtomicInteger();
        try (OutboxWorker worker = new OutboxWorker(repository, _ -> publishAttempts.incrementAndGet())) {
            worker.publishPendingMessages();
            assertThat(publishAttempts).hasValue(1);
            assertThat(repository.published).containsExactly(message.messageId());
        }
    }

    @Test
    void leavesFailedMessagesPendingForRetryAndDoesNotAdvanceTheBatch() {
        StoredMessage first = message();
        StoredMessage second = new StoredMessage("second", first.senderPermanentUuid(),
                first.recipientPermanentUuid(), "another message", first.conversationId(), 2, Instant.now());
        TestRepository repository = new TestRepository(first, second);
        AtomicInteger publishAttempts = new AtomicInteger();
        try (OutboxWorker worker = new OutboxWorker(repository, _ -> {
            publishAttempts.incrementAndGet();
            throw new IOException("broker unavailable");
        })) {
            worker.publishPendingMessages();
            assertThat(publishAttempts).hasValue(1);
            assertThat(repository.published).isEmpty();
        }
    }

    @Test
    void retriesPendingMessageAfterWorkerRestart() {
        StoredMessage message = message();
        TestRepository repository = new TestRepository(message);
        AtomicInteger publishAttempts = new AtomicInteger();
        try (OutboxWorker worker = new OutboxWorker(repository, _ -> {
            publishAttempts.incrementAndGet();
            throw new IOException("broker unavailable");
        })) {
            worker.publishPendingMessages();
        }
        assertThat(repository.pending).containsExactly(message);

        try (OutboxWorker restartedWorker = new OutboxWorker(repository, _ -> publishAttempts.incrementAndGet())) {
            restartedWorker.publishPendingMessages();
        }

        assertThat(publishAttempts).hasValue(2);
        assertThat(repository.published).containsExactly(message.messageId());
        assertThat(repository.pending).isEmpty();
    }

    private static StoredMessage message() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        return new StoredMessage("first", sender, recipient, "hello",
                ConversationId.between(sender, recipient), 1, Instant.now());
    }

    private static final class TestRepository implements MessageRepository {
        private final ArrayList<StoredMessage> pending;
        private final java.util.ArrayList<String> published = new java.util.ArrayList<>();
        private final java.util.concurrent.CountDownLatch loaded = new java.util.concurrent.CountDownLatch(1);
        private boolean failLoading;
        private boolean failMarking;

        private TestRepository(StoredMessage... pending) {
            this.pending = new ArrayList<>(List.of(pending));
        }

        @Override
        public StoredMessage save(UUID senderPermanentUuid, com.jarec.mesaj.common.protocol.SendMessage message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<StoredMessage> pendingOutbox(int limit) {
            loaded.countDown();
            if (failLoading) {
                throw new IllegalStateException("database unavailable");
            }
            return List.copyOf(pending);
        }

        @Override
        public void markPublished(String messageId) {
            if (failMarking) {
                throw new IllegalStateException("database unavailable");
            }
            published.add(messageId);
            pending.removeIf(message -> message.messageId().equals(messageId));
        }

        @Override
        public List<StoredMessage> pendingForRecipient(UUID recipientPermanentUuid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StoredMessage findById(String messageId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void prepareDelivery(UUID recipientPermanentUuid, java.util.Set<UUID> sessionUuids) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<StoredMessage> acknowledgeDelivery(
                UUID recipientPermanentUuid, UUID sessionUuid, List<String> messageIds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void removeDeliverySession(UUID recipientPermanentUuid, UUID sessionUuid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<StoredMessage> pendingDeliveryConfirmations(UUID senderPermanentUuid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void markDeliveryConfirmationSent(String messageId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void updateReadState(
                String messageId, UUID readerPermanentUuid, UUID senderPermanentUuid, boolean read) {
            throw new UnsupportedOperationException();
        }
    }
}
