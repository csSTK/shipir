package dev.bethge.shipir.streaming;

import dev.bethge.shipir.common.security.SessionUserChangedEvent;
import dev.bethge.shipir.common.security.SessionsRevokedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ExecutorChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.web.session.HttpSessionDestroyedEvent;
import org.springframework.security.web.session.HttpSessionIdChangedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;

import java.io.IOException;
import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The open WebSocket sessions and the HTTP session each was opened from. When HTTP sessions are revoked
 * ({@link SessionsRevokedEvent}) or destroyed (logout, timeout) their consoles and subscriptions end at once, every further frame of their sockets is
 * refused and the sockets are closed; no request of the browser is needed. The same happens to what a user has bound to
 * an HTTP session that another user signs in on ({@link SessionUserChangedEvent}). A socket registered after the revocation
 * (handshake racing it) is caught by asking the {@link SessionRegistry} once it is registered.
 * A user has at most {@link #MAX_SESSIONS_PER_USER} sockets open, because each may hold a send buffer full of unsent
 * frames; one above that is closed at once and never reaches the STOMP layer.
 */
@Component
public class WebSocketSessions implements WebSocketHandlerDecoratorFactory, ExecutorChannelInterceptor {

    private static final Logger log = LoggerFactory.getLogger(WebSocketSessions.class);
    /** A client that does not read keeps the closing ERROR frame from being written: cut the socket then. */
    private static final Duration FORCE_CLOSE_AFTER = Duration.ofSeconds(10);

    /** The frontend opens a socket per topic, about five per page: room for several tabs. */
    static final int MAX_SESSIONS_PER_USER = 24;

    private static final class Socket {
        final WebSocketSession session;
        final String username;
        volatile String httpSessionId;
        volatile boolean revoked;

        Socket(WebSocketSession session, String username, String httpSessionId) {
            this.session = session;
            this.username = username;
            this.httpSessionId = httpSessionId;
        }
    }

    private final Map<String, Socket> sockets = new ConcurrentHashMap<>();
    private final SessionRegistry registry;
    private final ExecSessionHandler execSessions;
    private final StompSecurityInterceptor subscriptions;
    private final StompFrameSender sender;

    private final Duration forceCloseAfter;

    @Autowired
    WebSocketSessions(SessionRegistry registry, ExecSessionHandler execSessions,
                      StompSecurityInterceptor subscriptions, StompFrameSender sender) {
        this(registry, execSessions, subscriptions, sender, FORCE_CLOSE_AFTER);
    }

    WebSocketSessions(SessionRegistry registry, ExecSessionHandler execSessions,
                      StompSecurityInterceptor subscriptions, StompFrameSender sender, Duration forceCloseAfter) {
        this.forceCloseAfter = forceCloseAfter;
        this.registry = registry;
        this.execSessions = execSessions;
        this.subscriptions = subscriptions;
        this.sender = sender;
    }

    @Override
    public WebSocketHandler decorate(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                Principal principal = session.getPrincipal();
                String httpSessionId = (String) session.getAttributes()
                        .get(CsrfHandshakeInterceptor.HTTP_SESSION_ATTRIBUTE);
                Socket socket = new Socket(session, principal == null ? null : principal.getName(), httpSessionId);
                if (!register(socket)) {
                    log.warn("Refused a WebSocket: the user has too many open");
                    session.close(CloseStatus.POLICY_VIOLATION);
                    return;
                }
                super.afterConnectionEstablished(execSessions.observeWrites(session));
                // registered first, checked second: a revocation either finds the socket or is seen here
                if (!alive(socket.httpSessionId)) {
                    revoke(socket);
                }
            }

            @Override
            public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) throws Exception {
                if (sockets.containsKey(session.getId())) {
                    super.handleMessage(session, message);
                }
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                // a refused socket was never registered and the wrapped handler does not know it
                if (sockets.remove(session.getId()) != null) {
                    super.afterConnectionClosed(session, status);
                }
            }
        };
    }

    /** Counts and adds in one step, so that concurrent connects cannot pass the limit together. */
    private boolean register(Socket socket) {
        synchronized (sockets) {
            long open = sockets.values().stream().filter(s -> Objects.equals(s.username, socket.username)).count();
            if (open >= MAX_SESSIONS_PER_USER) {
                return false;
            }
            sockets.put(socket.session.getId(), socket);
            return true;
        }
    }

    /** Fails closed: a session the registry does not know (destroyed) counts as revoked. */
    private boolean alive(String httpSessionId) {
        if (httpSessionId == null) {
            return false;
        }
        var info = registry.getSessionInformation(httpSessionId);
        return info != null && !info.isExpired();
    }

    @TransactionalEventListener(fallbackExecution = true)
    void onSessionsRevoked(SessionsRevokedEvent event) {
        var revoked = sockets.values().stream()
                .filter(s -> event.username().equals(s.username))
                .filter(s -> event.keptHttpSessionId() == null || !event.keptHttpSessionId().equals(s.httpSessionId))
                .toList();
        // mark all before anything else: no further frame of any of them is accepted from here on
        revoked.forEach(s -> s.revoked = true);
        // by HTTP session, not by socket: also consoles that nobody has subscribed to yet
        isolated("exec", () -> execSessions.endRevoked(event.username(), event.keptHttpSessionId()));
        revoked.forEach(this::revoke);
    }

    /**
     * Logout or timeout: whatever is bound to that HTTP session ends, other sessions of the user stay. A change of the
     * session id is no destruction. At shutdown, when every session is destroyed, a failing step is only logged.
     */
    @EventListener
    void onHttpSessionDestroyed(HttpSessionDestroyedEvent event) {
        String httpSessionId = event.getId();
        // forgotten first: a socket or console registered from here on is refused (the registry's own listener may
        // run after this one)
        isolated("registry", () -> registry.removeSessionInformation(httpSessionId));
        var ended = sockets.values().stream()
                .filter(s -> !s.revoked && httpSessionId.equals(s.httpSessionId))
                .toList();
        ended.forEach(s -> s.revoked = true);
        // before the subscriptions are dropped, so the console still reports why it ended
        isolated("exec", () -> execSessions.endForHttpSession(httpSessionId));
        ended.forEach(this::revoke);
    }

    /** Someone else signs in on the session: what is bound to it must not follow it to them. */
    @EventListener
    void onSessionUserChanged(SessionUserChangedEvent event) {
        var others = sockets.values().stream()
                .filter(s -> !s.revoked && event.httpSessionId().equals(s.httpSessionId))
                .filter(s -> !event.username().equals(s.username))
                .toList();
        others.forEach(s -> s.revoked = true);
        isolated("exec", () -> execSessions.endForOtherUsers(event.httpSessionId(), event.username()));
        others.forEach(this::revoke);
    }

    private void revoke(Socket socket) {
        socket.revoked = true;
        String id = socket.session.getId();
        isolated("subscription", () -> subscriptions.dropSubscriptions(id));
        // an ERROR frame queued behind the frames already sent (e.g. "access revoked"); it closes the socket
        isolated("disconnect", () -> sender.disconnect(id));
        CompletableFuture.delayedExecutor(forceCloseAfter.toMillis(), TimeUnit.MILLISECONDS, Thread::startVirtualThread)
                .execute(() -> forceClose(socket.session));
    }

    private static void forceClose(WebSocketSession session) {
        if (session.isOpen()) {
            try {
                session.close(CloseStatus.POLICY_VIOLATION);
            } catch (IOException | RuntimeException e) {
                log.debug("Closing a revoked WebSocket failed: {}", e.getClass().getSimpleName());
            }
        }
    }

    @EventListener
    void onHttpSessionIdChanged(HttpSessionIdChangedEvent event) {
        for (Socket s : sockets.values()) {
            if (event.getOldSessionId().equals(s.httpSessionId)) {
                s.httpSessionId = event.getNewSessionId();
            }
        }
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }
        switch (accessor.getCommand()) {
            case CONNECT, STOMP, SUBSCRIBE, SEND -> {
                if (refused(accessor.getSessionId())) {
                    throw new MessageDeliveryException("Session ended");
                }
            }
            default -> {
                // UNSUBSCRIBE, DISCONNECT and heartbeats only give things up
            }
        }
        return message;
    }

    /** A SUBSCRIBE that passed {@link #preSend} while the revocation ran may have registered after the drop. */
    @Override
    public void afterMessageHandled(Message<?> message, MessageChannel channel, MessageHandler handler, Exception ex) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor != null && accessor.getCommand() == StompCommand.SUBSCRIBE && refused(accessor.getSessionId())) {
            subscriptions.dropSubscriptions(accessor.getSessionId());
        }
    }

    private boolean refused(String socketId) {
        Socket socket = socketId == null ? null : sockets.get(socketId);
        return socket == null || socket.revoked;
    }

    private static void isolated(String step, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("Revoking a WebSocket ({}) failed: {}", step, e.getClass().getSimpleName());
        }
    }
}
