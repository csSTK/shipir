package dev.bethge.shipir.streaming;

import dev.bethge.shipir.common.security.SessionsRevokedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.web.session.HttpSessionDestroyedEvent;
import org.springframework.security.web.session.HttpSessionIdChangedEvent;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import java.security.Principal;
import java.time.Duration;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which WebSocket sessions a revocation hits, and that a revoked one can do nothing any more. */
class WebSocketSessionsTest {

    private final SessionRegistry registry = mock(SessionRegistry.class);
    private final ExecSessionHandler exec = mock(ExecSessionHandler.class);
    private final StompSecurityInterceptor subscriptions = mock(StompSecurityInterceptor.class);
    private final StompFrameSender sender = mock(StompFrameSender.class);
    private final WebSocketSessions sessions = new WebSocketSessions(registry, exec, subscriptions, sender);
    private final MessageChannel channel = mock(MessageChannel.class);

    private void httpSession(String id, boolean expired) {
        SessionInformation info = new SessionInformation("alice", id, new Date());
        if (expired) {
            info.expireNow();
        }
        when(registry.getSessionInformation(id)).thenReturn(info);
    }

    private void open(String socketId, String user, String httpSessionId) throws Exception {
        WebSocketSession socket = mock(WebSocketSession.class);
        Principal principal = () -> user;
        when(socket.getId()).thenReturn(socketId);
        when(socket.getPrincipal()).thenReturn(principal);
        when(socket.getAttributes()).thenReturn(Map.of(CsrfHandshakeInterceptor.HTTP_SESSION_ATTRIBUTE, httpSessionId));
        sessions.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(socket);
    }

    private static Message<byte[]> frame(StompCommand command, String socketId) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId(socketId);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private void assertRefused(String socketId) {
        for (StompCommand c : new StompCommand[] {StompCommand.CONNECT, StompCommand.STOMP, StompCommand.SUBSCRIBE,
                StompCommand.SEND}) {
            assertThatThrownBy(() -> sessions.preSend(frame(c, socketId), channel))
                    .as(c.name()).isInstanceOf(MessageDeliveryException.class);
        }
    }

    private void assertAccepted(String socketId) {
        var send = frame(StompCommand.SEND, socketId);
        assertThat(sessions.preSend(send, channel)).isSameAs(send);
    }

    @Test
    void revocationRefusesFramesOfTheRevokedSocketsOnly() throws Exception {
        httpSession("kept", false);
        httpSession("stolen", false);
        httpSession("other", false);
        open("s-kept", "alice", "kept");
        open("s-stolen", "alice", "stolen");
        open("s-other", "bob", "other");

        sessions.onSessionsRevoked(new SessionsRevokedEvent("alice", "kept"));

        assertRefused("s-stolen");
        assertAccepted("s-kept");
        assertAccepted("s-other");
        verify(exec).endRevoked("alice", "kept");
        verify(subscriptions).dropSubscriptions("s-stolen");
        verify(subscriptions, never()).dropSubscriptions("s-kept");
        verify(sender).disconnect("s-stolen");
        verify(sender, never()).disconnect("s-kept");
        verify(sender, never()).disconnect("s-other");
    }

    @Test
    void aSocketWhoseHttpSessionWasRevokedBeforeItWasRegisteredIsRefusedAtOnce() throws Exception {
        httpSession("expired", true);

        open("late", "alice", "expired");
        open("gone", "alice", "destroyed");

        assertRefused("late");
        assertRefused("gone");
        verify(sender).disconnect("late");
        verify(sender).disconnect("gone");
    }

    @Test
    void framesOfAnUnregisteredSocketAreRefused() {
        assertRefused("unknown");
    }

    @Test
    void aSubscriptionRegisteredWhileTheRevocationRanIsDroppedAgain() throws Exception {
        httpSession("stolen", false);
        open("s", "alice", "stolen");
        sessions.onSessionsRevoked(new SessionsRevokedEvent("alice", null));

        sessions.afterMessageHandled(frame(StompCommand.SUBSCRIBE, "s"), channel, mock(MessageHandler.class), null);

        verify(subscriptions, org.mockito.Mockito.times(2)).dropSubscriptions("s");
    }

    @Test
    void aSocketWhoseClientNeverTakesTheErrorFrameIsCutAfterTheDelay() throws Exception {
        var quick = new WebSocketSessions(registry, exec, subscriptions, sender, Duration.ofMillis(20));
        httpSession("stolen", false);
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("stalled");
        when(socket.getPrincipal()).thenReturn(() -> "alice");
        when(socket.getAttributes()).thenReturn(Map.of(CsrfHandshakeInterceptor.HTTP_SESSION_ATTRIBUTE, "stolen"));
        when(socket.isOpen()).thenReturn(true);
        quick.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(socket);

        quick.onSessionsRevoked(new SessionsRevokedEvent("alice", null));

        verify(socket, timeout(5000)).close(CloseStatus.POLICY_VIOLATION);
    }

    private static HttpSessionDestroyedEvent destroyed(String httpSessionId) {
        var httpSession = mock(jakarta.servlet.http.HttpSession.class);
        when(httpSession.getId()).thenReturn(httpSessionId);
        when(httpSession.getAttributeNames()).thenReturn(java.util.Collections.emptyEnumeration());
        return new HttpSessionDestroyedEvent(httpSession);
    }

    @Test
    void aDestroyedHttpSessionEndsItsSocketsAndNoOthers() throws Exception {
        httpSession("gone", false);
        httpSession("stays", false);
        open("tab-1", "alice", "gone");
        open("tab-2", "alice", "gone");
        open("elsewhere", "alice", "stays");

        sessions.onHttpSessionDestroyed(destroyed("gone"));

        assertRefused("tab-1");
        assertRefused("tab-2");
        assertAccepted("elsewhere");
        verify(exec).endForHttpSession("gone");
        verify(subscriptions).dropSubscriptions("tab-1");
        verify(subscriptions).dropSubscriptions("tab-2");
        verify(subscriptions, never()).dropSubscriptions("elsewhere");
        verify(sender).disconnect("tab-1");
        verify(sender).disconnect("tab-2");
        verify(sender, never()).disconnect("elsewhere");
    }

    @Test
    void theRegistryForgetsADestroyedSessionBeforeItsSocketsAreLookedFor() throws Exception {
        httpSession("gone", false);
        open("s", "alice", "gone");

        sessions.onHttpSessionDestroyed(destroyed("gone"));

        // a socket or console registered from here on sees the session as unknown and is refused
        var order = org.mockito.Mockito.inOrder(registry, exec, sender);
        order.verify(registry).removeSessionInformation("gone");
        order.verify(exec).endForHttpSession("gone");
        order.verify(sender).disconnect("s");
    }

    @Test
    void aRotatedSessionIdIsNotADestruction() throws Exception {
        httpSession("old", false);
        open("s", "alice", "old");
        var rotated = mock(jakarta.servlet.http.HttpSession.class);
        when(rotated.getId()).thenReturn("new");
        sessions.onHttpSessionIdChanged(new HttpSessionIdChangedEvent(rotated, "old"));

        sessions.onHttpSessionDestroyed(destroyed("old"));
        assertAccepted("s");

        sessions.onHttpSessionDestroyed(destroyed("new"));
        assertRefused("s");
    }

    @Test
    void theKeptSessionIsRecognisedByItsRotatedId() throws Exception {
        httpSession("old", false);
        open("s", "alice", "old");
        var httpSession = mock(jakarta.servlet.http.HttpSession.class);
        when(httpSession.getId()).thenReturn("new");

        sessions.onHttpSessionIdChanged(new HttpSessionIdChangedEvent(
                httpSession, "old"));
        sessions.onSessionsRevoked(new SessionsRevokedEvent("alice", "new"));

        assertAccepted("s");
    }

    private WebSocketSession socket(String socketId, String user) {
        WebSocketSession socket = mock(WebSocketSession.class);
        Principal principal = () -> user;
        when(socket.getId()).thenReturn(socketId);
        when(socket.getPrincipal()).thenReturn(principal);
        when(socket.getAttributes()).thenReturn(Map.of(CsrfHandshakeInterceptor.HTTP_SESSION_ATTRIBUTE, "kept"));
        return socket;
    }

    @Test
    void refusesTheSocketAboveTheLimitOfItsUserOnly() throws Exception {
        httpSession("kept", false);
        WebSocketHandler delegate = mock(WebSocketHandler.class);
        WebSocketHandler handler = sessions.decorate(delegate);
        for (int i = 0; i < WebSocketSessions.MAX_SESSIONS_PER_USER; i++) {
            handler.afterConnectionEstablished(socket("a" + i, "alice"));
        }
        WebSocketSession surplus = socket("surplus", "alice");
        WebSocketSession other = socket("other", "bob");

        handler.afterConnectionEstablished(surplus);
        handler.afterConnectionEstablished(other);

        verify(surplus).close(CloseStatus.POLICY_VIOLATION);
        verify(delegate, never()).afterConnectionEstablished(surplus);
        verify(other, never()).close(CloseStatus.POLICY_VIOLATION);
        assertRefused("surplus");
        assertAccepted("other");
    }

    @Test
    void aClosedSocketFreesItsPlaceButClosingARefusedOneDoesNot() throws Exception {
        httpSession("kept", false);
        WebSocketHandler delegate = mock(WebSocketHandler.class);
        WebSocketHandler handler = sessions.decorate(delegate);
        WebSocketSession first = socket("a0", "alice");
        handler.afterConnectionEstablished(first);
        for (int i = 1; i < WebSocketSessions.MAX_SESSIONS_PER_USER; i++) {
            handler.afterConnectionEstablished(socket("a" + i, "alice"));
        }
        WebSocketSession surplus = socket("surplus", "alice");
        handler.afterConnectionEstablished(surplus);

        handler.afterConnectionClosed(surplus, CloseStatus.POLICY_VIOLATION);
        WebSocketSession stillSurplus = socket("surplus2", "alice");
        handler.afterConnectionEstablished(stillSurplus);
        verify(stillSurplus).close(CloseStatus.POLICY_VIOLATION);
        verify(delegate, never()).afterConnectionClosed(surplus, CloseStatus.POLICY_VIOLATION);

        handler.afterConnectionClosed(first, CloseStatus.NORMAL);
        WebSocketSession replacement = socket("new", "alice");
        handler.afterConnectionEstablished(replacement);
        verify(replacement, never()).close(CloseStatus.POLICY_VIOLATION);
        assertAccepted("new");
    }

    @Test
    void concurrentConnectsNeverExceedTheLimit() throws Exception {
        httpSession("kept", false);
        WebSocketHandler handler = sessions.decorate(mock(WebSocketHandler.class));
        int attempts = WebSocketSessions.MAX_SESSIONS_PER_USER * 8;
        var sockets = java.util.stream.IntStream.range(0, attempts).mapToObj(i -> socket("c" + i, "alice")).toList();
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (WebSocketSession socket : sockets) {
                executor.submit(() -> {
                    start.await();
                    handler.afterConnectionEstablished(socket);
                    return null;
                });
            }
            start.countDown();
        }

        long admitted = sockets.stream().filter(s -> {
            try {
                sessions.preSend(frame(StompCommand.SEND, s.getId()), channel);
                return true;
            } catch (MessageDeliveryException e) {
                return false;
            }
        }).count();
        assertThat(admitted).isEqualTo(WebSocketSessions.MAX_SESSIONS_PER_USER);
    }
}
