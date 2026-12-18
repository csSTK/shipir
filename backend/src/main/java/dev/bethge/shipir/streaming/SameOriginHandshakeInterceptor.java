package dev.bethge.shipir.streaming;

import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/**
 * Same-origin check for the WebSocket handshake: the {@code Origin} must equal {@code <scheme>://<Host header>}, host
 * and port compared with default ports normalised. The scheme is {@code https} when {@code shipir.security.https=true}
 * (TLS ends at a proxy in front, so the request itself is plain http) and the request scheme otherwise.
 * {@code X-Forwarded-*} headers are never trusted. A missing Origin is let through (not a browser; the session cookie
 * and the CSRF check on STOMP CONNECT still apply). Replaces Spring's default check, which derives the port from a
 * Host header without port and the scheme from the plain-http hop.
 */
public class SameOriginHandshakeInterceptor implements HandshakeInterceptor {

    private final boolean https;

    public SameOriginHandshakeInterceptor(boolean https) {
        this.https = https;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String origin = request.getHeaders().getFirst("Origin");
        if (origin == null || sameOrigin(origin, request.getHeaders().getFirst("Host"), expectedScheme(request))) {
            return true;
        }
        response.setStatusCode(HttpStatus.FORBIDDEN);
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }

    private String expectedScheme(ServerHttpRequest request) {
        return https ? "https" : request.getURI().getScheme();
    }

    private static boolean sameOrigin(String origin, String hostHeader, String scheme) {
        if (hostHeader == null || scheme == null) {
            return false;
        }
        URI expected = parse(scheme + "://" + hostHeader);
        URI actual = parse(origin);
        if (expected == null || actual == null || expected.getHost() == null || actual.getHost() == null
                || expected.getUserInfo() != null || actual.getUserInfo() != null
                || !isBare(expected) || !isBare(actual)) {
            return false;
        }
        return normalizedScheme(expected).equals(normalizedScheme(actual))
                && expected.getHost().equalsIgnoreCase(actual.getHost())
                && port(expected) == port(actual);
    }

    private static URI parse(String value) {
        try {
            return new URI(value);
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    /** No path, query or fragment: a Host or Origin carrying any is malformed. */
    private static boolean isBare(URI uri) {
        return (uri.getRawPath() == null || uri.getRawPath().isEmpty()) && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
    }

    private static String normalizedScheme(URI uri) {
        return uri.getScheme().toLowerCase(Locale.ROOT);
    }

    private static int port(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equals(normalizedScheme(uri)) ? 443 : 80;
    }
}
