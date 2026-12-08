package com.jarec.mesaj.common;

import com.jarec.mesaj.common.protocol.AckBatch;
import com.jarec.mesaj.common.protocol.BatchDelivery;
import com.jarec.mesaj.common.protocol.GetUsers;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.LoginSuccess;
import com.jarec.mesaj.common.protocol.DeliveryMessage;
import com.jarec.mesaj.common.protocol.MessageDelivered;
import com.jarec.mesaj.common.protocol.MessageReceived;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.common.protocol.ReadReceiptUpdate;
import com.jarec.mesaj.common.protocol.SendMessage;
import com.jarec.mesaj.common.protocol.UserList;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolValidationTest {
    @Test
    void protocolTypesAreStableAndCollectionsAreImmutable() {
        assertThat(new Login("alex").type()).isEqualTo("LOGIN");
        assertThat(new LoginSuccess("alex", "user", "session").type()).isEqualTo("LOGIN_SUCCESS");
        assertThat(new GetUsers().type()).isEqualTo("GET_USERS");
        assertThat(new UserList(Map.of("alex", "user")).type()).isEqualTo("USER_LIST");
        assertThat(new SendMessage("recipient", "message", "hello").type()).isEqualTo("SEND_MSG");
        assertThat(new MessageReceived("message", "sender", 1).type()).isEqualTo("MESSAGE_RECEIVED");
        assertThat(new MessageDelivered("message", "recipient", 1).type()).isEqualTo("MESSAGE_DELIVERED");
        assertThat(new BatchDelivery(List.of("message"), "recipient", "sender").type())
                .isEqualTo("BATCH_DELIVERY");
        assertThat(new AckBatch("recipient", List.of("message")).type()).isEqualTo("ACK_BATCH");
        assertThat(new ReadReceiptUpdate("user", "partner", "message", true).type())
                .isEqualTo("READ_RECEIPT_UPDATE");

        Map<String, String> users = new HashMap<>(Map.of("alex", "user"));
        UserList userList = new UserList(users);
        users.put("maria", "user-2");
        assertThat(userList.users()).containsOnlyKeys("alex");
        Map<String, String> exposedUsers = userList.users();
        assertThatThrownBy(() -> exposedUsers.put("maria", "user-2"))
                .isInstanceOf(UnsupportedOperationException.class);
        List<String> deliveryMessageIds = new BatchDelivery(List.of("message"), "recipient", "sender")
                .messageIds();
        assertThatThrownBy(() -> deliveryMessageIds.add("another"))
                .isInstanceOf(UnsupportedOperationException.class);
        List<String> acknowledgedMessageIds = new AckBatch("recipient", List.of("message")).messageIds();
        assertThatThrownBy(() -> acknowledgedMessageIds.add("another"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsBlankLoginFields() {
        assertThatThrownBy(() -> new Login(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Login(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginSuccess(null, "user", "session"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginSuccess(" ", "user", "session"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginSuccess("alex", " ", "session"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginSuccess("alex", null, "session"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginSuccess("alex", "user", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginSuccess("alex", "user", " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBlankMessageFields() {
        assertThatThrownBy(() -> new SendMessage(null, "message", "text"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SendMessage(" ", "message", "text"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SendMessage("recipient", " ", "text"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SendMessage("recipient", null, "text"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SendMessage("recipient", "message", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SendMessage("recipient", "message", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBlankMessageAndBatchDeliveryFields() {
        assertThatThrownBy(() -> new MessageReceived(null, "sender", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageReceived(" ", "sender", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageReceived("message", null, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageReceived("message", " ", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageReceived("message", "sender", 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BatchDelivery(List.of(), null, "sender"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BatchDelivery(List.of(), " ", "sender"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BatchDelivery(List.of(), "recipient", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BatchDelivery(List.of(), "recipient", " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBlankAcknowledgmentAndReadReceiptFields() {
        assertThatThrownBy(() -> new AckBatch(null, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AckBatch(" ", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadReceiptUpdate(null, "partner", "message", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadReceiptUpdate(" ", "partner", "message", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadReceiptUpdate("user", null, "message", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadReceiptUpdate("user", " ", "message", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadReceiptUpdate("user", "partner", null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadReceiptUpdate("user", "partner", " ", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageDelivered(null, "recipient", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageDelivered(" ", "recipient", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageDelivered("message", null, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageDelivered("message", " ", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageDelivered("message", "recipient", 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage(null, "sender", "text", "conversation", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage(" ", "sender", "text", "conversation", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", null, "text", "conversation", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", " ", "text", "conversation", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", "sender", null, "conversation", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", "sender", " ", "conversation", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", "sender", "text", null, 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", "sender", "text", " ", 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", "sender", "text", "conversation", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryMessage("id", "sender", "text", "conversation", 1, -1))
                .isInstanceOf(IllegalArgumentException.class);
        DeliveryMessage deliveryMessage = new DeliveryMessage("different", "sender", "text", "conversation", 1, 0);
        List<DeliveryMessage> deliveryMessages = List.of(deliveryMessage);
        List<String> messageIds = List.of("id");
        assertThatThrownBy(() -> new BatchDelivery(messageIds, "recipient", "sender", deliveryMessages))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNullProtocolCollections() {
        assertThatThrownBy(() -> new UserList(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BatchDelivery(null, "recipient", "sender"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BatchDelivery(List.of(), "recipient", "sender", null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new AckBatch("recipient", null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void decodesFragmentedFramesAndRejectsMalformedOrIncompleteFrames() throws Exception {
        byte[] frame = encodePacket(new Login("alex"));
        InputStream fragmented = new FilterInputStream(new ByteArrayInputStream(frame)) {
            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                return super.read(bytes, offset, Math.min(length, 2));
            }
        };
        assertThat(PacketDecoder.decode(fragmented)).isEqualTo(new Login("alex"));

        assertThatThrownBy(() -> PacketDecoder.decode(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PacketDecoder.decode(new ByteArrayInputStream(new byte[] {0, 0})))
                .isInstanceOf(IOException.class);
        assertDecodeFailure(frameWithPayload(new byte[] {0, 0, 0, 1}), IOException.class);
        assertDecodeFailure(frameWithPayload(new byte[0]), IllegalArgumentException.class);
        assertDecodeFailure(frameWithLength(-1), IllegalArgumentException.class);
        assertDecodeFailure(frameWithLength(PacketDecoder.MAX_FRAME_SIZE + 1), IllegalArgumentException.class);
        assertDecodeFailure(frameWithPayload("{".getBytes(StandardCharsets.UTF_8)), IOException.class);
        assertDecodeFailure(frameWithPayload("{\"type\":\"UNKNOWN\"}".getBytes(StandardCharsets.UTF_8)),
                IOException.class);
        assertDecodeFailure(frameWithPayload("{\"type\":\"LOGIN\"}".getBytes(StandardCharsets.UTF_8)),
                IOException.class);
    }

    @Test
    void encoderRejectsNullAndWritesUtf8PayloadLength() throws Exception {
        //noinspection DataFlowIssue
        assertThatThrownBy(() -> encodePacket(null)).isInstanceOf(IllegalArgumentException.class);

        byte[] encoded = PacketEncoder.encode(new SendMessage("recipient", "message", "hi 🌍"));
        int length = java.nio.ByteBuffer.wrap(encoded).getInt();
        assertThat(length).isEqualTo(encoded.length - Integer.BYTES);
        assertThat(PacketDecoder.decode(new ByteArrayInputStream(encoded)))
                .isEqualTo(new SendMessage("recipient", "message", "hi 🌍"));
    }

    private static InputStream frameWithPayload(byte[] payload) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(payload.length);
            output.write(payload);
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }

    private static void assertDecodeFailure(InputStream input, Class<? extends Throwable> expectedException)
            throws IOException {
        try (input) {
            assertThatThrownBy(() -> PacketDecoder.decode(input)).isInstanceOf(expectedException);
        }
    }

    private static InputStream frameWithLength(int length) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(length);
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }

    private static byte[] encodePacket(ProtocolMessage message) throws IOException {
        return PacketEncoder.encode(message);
    }
}
