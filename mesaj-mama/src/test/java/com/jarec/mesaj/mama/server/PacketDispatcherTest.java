package com.jarec.mesaj.mama.server;

import com.jarec.mesaj.common.protocol.GetUsers;
import com.jarec.mesaj.common.protocol.Login;
import com.jarec.mesaj.common.protocol.ProtocolMessage;
import com.jarec.mesaj.common.protocol.UserList;
import com.jarec.mesaj.mama.session.ClientSession;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class PacketDispatcherTest {
    @Test
    @SuppressWarnings("DataFlowIssue")
    void dispatchesRegisteredPacketsAndRejectsInvalidInput() throws Exception {
        PacketDispatcher dispatcher = new PacketDispatcher(Map.of(
                GetUsers.class, (_, _) -> new UserList(Map.of()),
                Login.class, (message, _) -> message));
        ConnectionContext context = new ConnectionContext(new DataOutputStream(new ByteArrayOutputStream()));

        assertThat(dispatcher.dispatch(new GetUsers(), context)).isEqualTo(new UserList(Map.of()));
        assertThat(dispatcher.dispatch(new Login("alex"), context)).isEqualTo(new Login("alex"));
        assertThatIllegalArgumentException().isThrownBy(() -> dispatcher.dispatch(null, context));
        assertThatIllegalArgumentException().isThrownBy(() -> dispatcher.dispatch(new GetUsers(), null));
        assertThatIllegalArgumentException().isThrownBy(
                () -> dispatcher.dispatch(new UserList(Map.of()), context));
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void connectionContextWritesBeforeAndAfterAuthenticationAndRejectsInvalidLoginState() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        ConnectionContext context = new ConnectionContext(output);
        ProtocolMessage response = new UserList(Map.of());
        context.send(response);
        assertThat(context.isAuthenticated()).isFalse();
        assertThat(context.session()).isNull();
        assertThat(context.output()).isSameAs(output);
        assertThatIllegalStateException().isThrownBy(() -> context.authenticate(null));

        ClientSession session = new ClientSession(UUID.randomUUID(), UUID.randomUUID(),
                new DataOutputStream(new ByteArrayOutputStream()));
        context.authenticate(session);
        assertThat(context.isAuthenticated()).isTrue();
        assertThat(context.session()).isSameAs(session);
        context.send(response);
        assertThat(bytes.size()).isPositive();
        assertThatIllegalStateException().isThrownBy(() -> context.authenticate(session));
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsEmptyOrMissingHandlerMap() {
        assertThatIllegalArgumentException().isThrownBy(() -> new PacketDispatcher(null));
        assertThatIllegalArgumentException().isThrownBy(() -> new PacketDispatcher(Map.of()));
    }
}
