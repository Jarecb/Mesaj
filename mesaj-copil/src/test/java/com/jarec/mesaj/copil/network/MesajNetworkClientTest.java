package com.jarec.mesaj.copil.network;

import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class MesajNetworkClientTest {
    @Test
    @SuppressWarnings({"DataFlowIssue", "resource"})
    void validatesConstructionAndSendLifecycle() throws Exception {
        SSLContext sslContext = SSLContext.getDefault();
        PacketEventBus eventBus = new PacketEventBus();

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MesajNetworkClient(" ", 9090, sslContext));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MesajNetworkClient("localhost", 0, sslContext));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MesajNetworkClient("localhost", 9090, null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MesajNetworkClient("localhost", 9090, sslContext, null));
        assertThatIllegalArgumentException().isThrownBy(() -> eventBus.addPacketListener(null));
        assertThatIllegalArgumentException().isThrownBy(() -> eventBus.addErrorListener(null));
        assertThatIllegalArgumentException().isThrownBy(() -> eventBus.addDisconnectListener(null));

        MesajNetworkClient client = new MesajNetworkClient("localhost", 9090, sslContext, eventBus);
        assertThat(client.eventBus()).isSameAs(eventBus);
        assertThat(client.getEventBus()).isSameAs(eventBus);
        assertThat(client.isConnected()).isFalse();
        assertThat(client.isClosed()).isFalse();
        assertThatIllegalArgumentException().isThrownBy(() -> client.send(null));
        assertThatIllegalStateException().isThrownBy(() -> client.send(new Login("alex")));
        client.close();
        client.close();
        assertThat(client.isClosed()).isTrue();
        assertThatIllegalStateException().isThrownBy(client::connect);
    }

    @Test
    void dispatchesPacketsAndDisconnectsAsynchronously() throws Exception {
        PacketEventBus eventBus = new PacketEventBus();
        CountDownLatch packetReceived = new CountDownLatch(1);
        CountDownLatch disconnected = new CountDownLatch(1);
        AtomicReference<ProtocolMessage> packet = new AtomicReference<>();

        eventBus.addPacketListener(received -> {
            packet.set(received);
            packetReceived.countDown();
        });
        eventBus.addDisconnectListener(disconnected::countDown);

        eventBus.publish(new Login("alex"));
        eventBus.publishDisconnect();

        assertThat(packetReceived.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(disconnected.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(packet.get()).isEqualTo(new Login("alex"));

        PacketEventBus emptyBus = new PacketEventBus();
        emptyBus.publish(new Login("maria"));
        emptyBus.publishDisconnect();
        emptyBus.publishError(null);
        emptyBus.removePacketListener(_ -> { });
    }
}
