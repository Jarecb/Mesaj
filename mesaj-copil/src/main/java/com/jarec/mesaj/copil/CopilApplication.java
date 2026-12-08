package com.jarec.mesaj.copil;

import com.jarec.mesaj.common.PacketDecoder;
import com.jarec.mesaj.common.PacketEncoder;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.LoginSuccess;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.copil.local.CopilProfileSession;
import com.jarec.mesaj.copil.local.Profile;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.Console;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.function.Consumer;

public final class CopilApplication {
    private CopilApplication() {
    }

    static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        execute(args, systemConsole(), System.getenv(), SSLContext.getDefault());
    }

    static void execute(String[] args, ConsoleIO console, Map<String, String> environment, SSLContext sslContext)
            throws IOException {
        if (console == null || !console.isAvailable()) {
            throw new IllegalStateException("Copil requires an interactive console");
        }
        String username = args.length > 0 ? args[0] : promptForUsername(console);
        String host = environment.getOrDefault("COPIL_MAMA_HOST", "localhost");
        int port = Integer.parseInt(environment.getOrDefault("COPIL_MAMA_PORT", "9090"));
        run(username, host, port, sslContext, () -> console.readLine(null), console::writeLine);
    }

    static ConsoleIO systemConsole() {
        Console console = System.console();
        return new ConsoleIO() {
            @Override
            public boolean isAvailable() {
                return console != null;
            }

            @Override
            public String readLine(String prompt) {
                return console.readLine(prompt);
            }

            @Override
            public void writeLine(String line) {
                console.format("%s%n", line);
            }
        };
    }

    static void run(
            String username, String host, int port, SSLContext sslContext,
            InputLineReader input, Consumer<String> output) throws IOException {
        try (CopilProfileSession session = CopilProfileSession.open(username)) {
            session.savedProfile().ifPresentOrElse(
                    profile -> output.accept("Found saved profile for " + profile.username() + "."),
                    () -> output.accept("No saved profile found; Mama will register this username if it is new."));
            try (SSLSocket socket = connect(host, port, sslContext)) {
                LoginSuccess login = authenticate(socket, username);
                session.saveLoginProfile(new Profile(login.username(),
                        java.util.UUID.fromString(login.permanentUuid()),
                        java.util.UUID.fromString(login.sessionUuid())));
                output.accept("Logged in as " + login.username() + ". Press Enter to quit.");
                if (input.readLine() != null) {
                    output.accept("Disconnecting.");
                }
            }
        }
    }

    private static String promptForUsername(ConsoleIO console) throws IOException {
        String username = console.readLine("Username: ");
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("a non-blank username is required");
        }
        return username;
    }

    private static SSLSocket connect(String host, int port, SSLContext sslContext) throws IOException {
        if (host == null || host.isBlank() || port < 1 || port > 65535 || sslContext == null) {
            throw new IllegalArgumentException("a host, valid Mama port, and TLS context are required");
        }
        SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket(host, port);
        try {
            socket.startHandshake();
            return socket;
        } catch (IOException exception) {
            closeSocketAfterHandshakeFailure(socket, exception);
            throw exception;
        }
    }

    private static void closeSocketAfterHandshakeFailure(SSLSocket socket, IOException handshakeFailure) {
        try {
            socket.close();
        } catch (IOException closeFailure) {
            handshakeFailure.addSuppressed(closeFailure);
        }
    }

    private static LoginSuccess authenticate(SSLSocket socket, String username) throws IOException {
        socket.getOutputStream().write(PacketEncoder.encode(new Login(username)));
        socket.getOutputStream().flush();
        ProtocolMessage response = PacketDecoder.decode(socket.getInputStream());
        if (!(response instanceof LoginSuccess(String responseUsername, String permanentUuid, String sessionUuid))
                || !username.equals(responseUsername)) {
            throw new IOException("Mama returned an invalid login response");
        }
        return new LoginSuccess(responseUsername, permanentUuid, sessionUuid);
    }

    @FunctionalInterface
    interface InputLineReader {
        String readLine() throws IOException;
    }

    interface ConsoleIO {
        boolean isAvailable();

        String readLine(String prompt) throws IOException;

        void writeLine(String line);
    }
}
