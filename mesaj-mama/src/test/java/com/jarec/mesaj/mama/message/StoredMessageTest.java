package com.jarec.mesaj.mama.message;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class StoredMessageTest {
    @Test
    void rejectsEachMissingOrInvalidMessageField() {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        ConversationId conversation = ConversationId.between(sender, recipient);
        Instant createdAt = Instant.now();

        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage(null, sender, recipient, "text",
                conversation, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage(" ", sender, recipient, "text",
                conversation, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", null, recipient, "text",
                conversation, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", sender, null, "text",
                conversation, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", sender, recipient, null,
                conversation, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", sender, recipient, " ",
                conversation, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", sender, recipient, "text",
                null, 1, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", sender, recipient, "text",
                conversation, 0, createdAt));
        assertThatIllegalArgumentException().isThrownBy(() -> new StoredMessage("id", sender, recipient, "text",
                conversation, 1, null));
    }
}
