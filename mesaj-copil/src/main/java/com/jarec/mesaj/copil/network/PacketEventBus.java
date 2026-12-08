package com.jarec.mesaj.copil.network;

import com.jarec.mesaj.common.protocol.ProtocolMessage;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public final class PacketEventBus {
    private final CopyOnWriteArrayList<Consumer<ProtocolMessage>> packetListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<Throwable>> errorListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Runnable> disconnectListeners =
            new CopyOnWriteArrayList<>();

    public void addPacketListener(Consumer<ProtocolMessage> listener) {
        validateListener(listener);
        packetListeners.add(listener);
    }

    public void removePacketListener(Consumer<ProtocolMessage> listener) {
        packetListeners.remove(listener);
    }

    public void addErrorListener(Consumer<Throwable> listener) {
        validateListener(listener);
        errorListeners.add(listener);
    }

    public void addDisconnectListener(Runnable listener) {
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
        disconnectListeners.add(listener);
    }

    public void publish(ProtocolMessage packet) {
        if (packet == null) {
            throw new IllegalArgumentException("packet must not be null");
        }
        for (Consumer<ProtocolMessage> listener : packetListeners) {
            Thread.startVirtualThread(() -> invokePacketListener(listener, packet));
        }
    }

    public void publishError(Throwable error) {
        if (error == null) {
            return;
        }
        for (Consumer<Throwable> listener : errorListeners) {
            Thread.startVirtualThread(() -> listener.accept(error));
        }
    }

    public void publishDisconnect() {
        for (Runnable listener : disconnectListeners) {
            Thread.startVirtualThread(listener);
        }
    }

    private static void invokePacketListener(
            Consumer<ProtocolMessage> listener, ProtocolMessage packet) {
        try {
            listener.accept(packet);
        } catch (RuntimeException _) {
            // Listener failures must not terminate the network reader or affect socket lifecycle.
        }
    }

    private static void validateListener(Object listener) {
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
    }
}
