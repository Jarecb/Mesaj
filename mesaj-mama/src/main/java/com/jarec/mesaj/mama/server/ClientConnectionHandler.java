package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.protocol.GetUsers;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.LoginSuccess;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.common.protocol.UserList;
import com.jarec.mesaj.mama.auth.AuthService;
import com.jarec.mesaj.mama.message.MessageRepository;
import com.jarec.mesaj.mama.message.OfflineDeliveryCoordinator;
import com.jarec.mesaj.mama.message.ReadReceiptService;
import com.jarec.mesaj.mama.session.ClientSession;
import com.jarec.mesaj.mama.session.SessionRegistry;

import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.util.Map;
import java.util.UUID;

public final class ClientConnectionHandler {
    private final AuthService authService;
    private final SessionRegistry sessionRegistry;
    private final MessageRepository messageRepository;
    private final OfflineDeliveryCoordinator offlineDelivery;
    private final ReadReceiptService readReceiptService;

    public ClientConnectionHandler(
            AuthService authService, SessionRegistry sessionRegistry, MessageRepository messageRepository) {
        this(authService, sessionRegistry, messageRepository,
                new OfflineDeliveryCoordinator(messageRepository, sessionRegistry),
                new ReadReceiptService(messageRepository, sessionRegistry));
    }

    public ClientConnectionHandler(
            AuthService authService,
            SessionRegistry sessionRegistry,
            MessageRepository messageRepository,
            OfflineDeliveryCoordinator offlineDelivery,
            ReadReceiptService readReceiptService) {
        if (authService == null || sessionRegistry == null || messageRepository == null
                || offlineDelivery == null || readReceiptService == null) {
            throw new IllegalArgumentException("all connection handler dependencies must not be null");
        }
        this.authService = authService;
        this.sessionRegistry = sessionRegistry;
        this.messageRepository = messageRepository;
        this.offlineDelivery = offlineDelivery;
        this.readReceiptService = readReceiptService;
    }

    public void handle(Socket socket) throws IOException {
        if (socket == null) {
            throw new IllegalArgumentException("socket must not be null");
        }
        ConnectionContext context = null;
        try (socket; DataOutputStream output = new DataOutputStream(socket.getOutputStream())) {
            context = new ConnectionContext(output);
            PacketDispatcher dispatcher = createDispatcher();
            while (!socket.isClosed()) {
                ProtocolMessage request;
                try {
                    request = PacketDecoder.decode(socket.getInputStream());
                } catch (EOFException _) {
                    break;
                }
                ProtocolMessage response = dispatcher.dispatch(request, context);
                context.send(response);
                if (response instanceof LoginSuccess) {
                    offlineDelivery.deliverPendingMessages(context.session().permanentUuid());
                }
            }
        } finally {
            if (context != null && context.session() != null) {
                ClientSession session = context.session();
                sessionRegistry.unregister(session.permanentUuid(), session.sessionUuid());
                offlineDelivery.sessionDisconnected(session.permanentUuid(), session.sessionUuid());
            }
        }
    }

    private PacketDispatcher createDispatcher() {
        return new PacketDispatcher(Map.of(
                Login.class, (message, context) -> handleLogin((Login) message, context),
                GetUsers.class, (_, context) -> handleGetUsers(context),
                com.jarec.mesaj.common.protocol.SendMessage.class,
                new SendMessageHandler(messageRepository),
                com.jarec.mesaj.common.protocol.AckBatch.class,
                new AckBatchHandler(offlineDelivery),
                com.jarec.mesaj.common.protocol.ReadReceiptUpdate.class,
                new ReadReceiptHandler(readReceiptService)));
    }

    private LoginSuccess handleLogin(Login login, ConnectionContext context) {
        if (context.isAuthenticated()) {
            throw new IllegalStateException("connection is already authenticated");
        }
        LoginSuccess result = authService.login(login);
        ClientSession session = new ClientSession(UUID.fromString(result.permanentUuid()),
                UUID.fromString(result.sessionUuid()), context.output());
        sessionRegistry.register(session);
        context.authenticate(session);
        return result;
    }

    private UserList handleGetUsers(ConnectionContext context) {
        if (!context.isAuthenticated()) {
            throw new IllegalStateException("login is required before requesting the user directory");
        }
        return authService.getUsers();
    }
}
