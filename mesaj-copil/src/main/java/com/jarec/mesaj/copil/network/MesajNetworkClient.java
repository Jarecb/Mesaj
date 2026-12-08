package com.jarec.mesaj.copil.network;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.PacketEncoder;
import com.jarec.mesaj.common.protocol.ProtocolMessage;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class MesajNetworkClient implements AutoCloseable {
    private static final long QUEUE_POLL_MILLIS = 25;

    private final String host;
    private final int port;
    private final SSLContext sslContext;
    private final PacketEventBus eventBus;
    private final BlockingQueue<ProtocolMessage> outbound = new LinkedBlockingQueue<>();
    private final AtomicReference<SSLSocket> socket = new AtomicReference<>();
    private final AtomicBoolean connected = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public MesajNetworkClient(String host, int port, SSLContext sslContext) {
        this(host, port, sslContext, new PacketEventBus());
    }

    public MesajNetworkClient(SSLContext sslContext, String host, int port) {
        this(host, port, sslContext);
    }

    public MesajNetworkClient(PacketEventBus eventBus, String host, int port, SSLContext sslContext) {
        this(host, port, sslContext, eventBus);
    }

    public MesajNetworkClient(String host, int port, SSLContext sslContext, PacketEventBus eventBus) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        if (sslContext == null) {
            throw new IllegalArgumentException("sslContext must not be null");
        }
        if (eventBus == null) {
            throw new IllegalArgumentException("eventBus must not be null");
        }
        this.host = host;
        this.port = port;
        this.sslContext = sslContext;
        this.eventBus = eventBus;
    }

    public PacketEventBus eventBus() {
        return eventBus;
    }

    public PacketEventBus getEventBus() {
        return eventBus;
    }

    public synchronized void connect() throws IOException {
        if (closed.get()) {
            throw new IllegalStateException("network client is closed");
        }
        if (connected.get()) {
            throw new IllegalStateException("network client is already connected");
        }

        SSLSocket connectedSocket = (SSLSocket) sslContext.getSocketFactory().createSocket(host, port);
        try {
            connectedSocket.startHandshake();
        } catch (IOException handshakeFailure) {
            closeAfterHandshakeFailure(connectedSocket, handshakeFailure);
            throw handshakeFailure;
        }

        socket.set(connectedSocket);
        connected.set(true);
        Thread.ofVirtual().name("mesaj-copil-reader").start(this::runReaderLoop);
        Thread.ofVirtual().name("mesaj-copil-writer").start(this::runWriterLoop);
    }

    public void send(ProtocolMessage packet) {
        if (packet == null) {
            throw new IllegalArgumentException("packet must not be null");
        }
        if (!connected.get() || closed.get()) {
            throw new IllegalStateException("network client is not connected");
        }
        if (!outbound.offer(packet)) {
            throw new IllegalStateException("network outbound queue rejected the packet");
        }
    }

    public void addPacketListener(Consumer<ProtocolMessage> listener) {
        eventBus.addPacketListener(listener);
    }

    public void addErrorListener(Consumer<Throwable> listener) {
        eventBus.addErrorListener(listener);
    }

    public boolean isConnected() {
        return connected.get() && !closed.get();
    }

    public boolean isClosed() {
        return closed.get();
    }

    private void runReaderLoop() {
        SSLSocket activeSocket = socket.get();
        if (activeSocket == null) {
            return;
        }
        try {
            while (!closed.get() && activeSocket.isConnected() && !activeSocket.isClosed()) {
                ProtocolMessage packet = PacketDecoder.decode(activeSocket.getInputStream());
                eventBus.publish(packet);
            }
        } catch (EOFException | SocketException exception) {
            handleRemoteDisconnect(exception);
        } catch (IOException | RuntimeException exception) {
            handleNetworkError(exception);
        }
    }

    private void runWriterLoop() {
        SSLSocket activeSocket = socket.get();
        if (activeSocket == null) {
            return;
        }
        try (DataOutputStream output = new DataOutputStream(activeSocket.getOutputStream())) {
            while (!closed.get()) {
                ProtocolMessage packet = outbound.poll(QUEUE_POLL_MILLIS, TimeUnit.MILLISECONDS);
                if (packet != null) {
                    output.write(PacketEncoder.encode(packet));
                    output.flush();
                }
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (IOException exception) {
            handleNetworkError(exception);
        }
    }

    private void handleRemoteDisconnect(Throwable disconnect) {
        if (closed.get()) {
            return;
        }
        connected.set(false);
        eventBus.publishError(disconnect instanceof EOFException ? null : disconnect);
        eventBus.publishDisconnect();
        closeSocketQuietly(socket.getAndSet(null));
    }

    private void handleNetworkError(Throwable error) {
        if (closed.get()) {
            return;
        }
        connected.set(false);
        eventBus.publishError(error);
        eventBus.publishDisconnect();
        closeSocketQuietly(socket.getAndSet(null));
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected.set(false);
        outbound.clear();
        SSLSocket activeSocket = socket.getAndSet(null);
        IOException closeFailure = closeSocket(activeSocket);
        eventBus.publishDisconnect();
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    private static void closeAfterHandshakeFailure(SSLSocket socket, IOException handshakeFailure) {
        IOException closeFailure = closeSocket(socket);
        if (closeFailure != null) {
            handshakeFailure.addSuppressed(closeFailure);
        }
    }

    private static void closeSocketQuietly(SSLSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException _) {
                // Remote disconnect and error notifications are best-effort cleanup.
            }
        }
    }

    private static IOException closeSocket(SSLSocket socket) {
        if (socket == null) {
            return null;
        }
        try {
            socket.close();
            return null;
        } catch (IOException exception) {
            return exception;
        }
    }
}
