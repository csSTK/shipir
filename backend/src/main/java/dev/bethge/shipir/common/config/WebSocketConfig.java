package dev.bethge.shipir.common.config;

import dev.bethge.shipir.streaming.CsrfHandshakeInterceptor;
import dev.bethge.shipir.streaming.ExecProperties;
import dev.bethge.shipir.streaming.SameOriginHandshakeInterceptor;
import dev.bethge.shipir.streaming.StompSecurityInterceptor;
import dev.bethge.shipir.streaming.WebSocketSessions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;

/**
 * STOMP over plain WebSocket at {@code /ws}. The handshake is an HTTP request and therefore goes through the
 * session-cookie security filter chain (unauthenticated: 401); cross-origin handshakes are refused by
 * {@link SameOriginHandshakeInterceptor} (Origin must equal scheme and Host header, port included). Frame-level
 * rules (CSRF on CONNECT, subscription destinations) live in the inbound interceptor. Outbound frames are written on
 * virtual threads: a write to a client that does not read blocks its thread, and a fixed pool could be used up by a
 * few such clients, stalling everyone. {@link WebSocketSessions} ends the sockets of revoked HTTP sessions.
 * Every socket takes binary messages up to one full console input frame ({@link ExecProperties#maxFrameBytes()});
 * anything larger closes it.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSocketMessageBroker
class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    /** Spring's default limit for one STOMP message. */
    private static final int DEFAULT_STOMP_MESSAGE_BYTES = 64 * 1024;

    private final StompSecurityInterceptor stompSecurityInterceptor;

    private final WebSocketSessions webSocketSessions;

    private final boolean https;

    private final ExecProperties execProperties;

    WebSocketConfig(StompSecurityInterceptor stompSecurityInterceptor, WebSocketSessions webSocketSessions,
                    ExecProperties execProperties, @Value("${shipir.security.https:false}") boolean https) {
        this.execProperties = execProperties;
        this.stompSecurityInterceptor = stompSecurityInterceptor;
        this.webSocketSessions = webSocketSessions;
        this.https = https;
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // "*" switches off Spring's built-in origin check (it compares against the Host header without a proxy's port
        // and against the plain-http hop); SameOriginHandshakeInterceptor is the check and runs before it.
        registry.addEndpoint("/ws").setAllowedOriginPatterns("*")
                .addInterceptors(new SameOriginHandshakeInterceptor(https), new CsrfHandshakeInterceptor());
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic");
        registry.setPreservePublishOrder(true);
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        // revoked sessions first: the security interceptor consumes console SENDs itself
        registration.interceptors(webSocketSessions, stompSecurityInterceptor);
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registry) {
        registry.addDecoratorFactory(webSocketSessions);
        registry.addDecoratorFactory(this::allowInputFrames);
        registry.setMessageSizeLimit(Math.max(DEFAULT_STOMP_MESSAGE_BYTES, execProperties.maxFrameBytes()));
    }

    /**
     * The servlet container's default buffer (8 KB) is far below an input frame, and the STOMP endpoint takes no
     * partial messages. Set per socket: the browser sends input as binary, text messages keep the default.
     */
    private WebSocketHandler allowInputFrames(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                session.setBinaryMessageSizeLimit(execProperties.maxFrameBytes());
                super.afterConnectionEstablished(session);
            }
        };
    }

    @Override
    public void configureClientOutboundChannel(ChannelRegistration registration) {
        var executor = new SimpleAsyncTaskExecutor("stomp-out-");
        executor.setVirtualThreads(true);
        registration.executor(executor);
    }
}
