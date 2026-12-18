package dev.bethge.shipir.streaming;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;

class SameOriginHandshakeInterceptorTest {

    private MockHttpServletResponse servletResponse;

    /** Runs the handshake check; scheme is the one of the (proxy to backend) request, plain http by default. */
    private boolean accepts(boolean https, String host, String origin, String... extraHeaders) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws");
        req.setScheme("http");
        if (host != null) {
            req.addHeader("Host", host);
        }
        if (origin != null) {
            req.addHeader("Origin", origin);
        }
        for (int i = 0; i < extraHeaders.length; i += 2) {
            req.addHeader(extraHeaders[i], extraHeaders[i + 1]);
        }
        servletResponse = new MockHttpServletResponse();
        return new SameOriginHandshakeInterceptor(https).beforeHandshake(new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(servletResponse), null, new HashMap<>());
    }

    @Test
    void acceptsMatchingOriginOnNonDefaultPort() {
        assertThat(accepts(false, "shipir.lan:8080", "http://shipir.lan:8080")).isTrue();
    }

    @Test
    void acceptsMatchingOriginOnDefaultPort() {
        assertThat(accepts(false, "shipir.lan", "http://shipir.lan")).isTrue();
    }

    @Test
    void normalisesDefaultPortExplicitInOneOfThem() {
        assertThat(accepts(false, "shipir.lan", "http://shipir.lan:80")).isTrue();
        assertThat(accepts(false, "shipir.lan:80", "http://shipir.lan")).isTrue();
        assertThat(accepts(true, "shipir.lan", "https://shipir.lan:443")).isTrue();
    }

    @Test
    void comparesHostCaseInsensitively() {
        assertThat(accepts(false, "Shipir.LAN:8080", "http://shipir.lan:8080")).isTrue();
    }

    @Test
    void acceptsHttpsOriginBehindTlsProxyWhenHttpsIsConfigured() {
        assertThat(accepts(true, "shipir.example.com", "https://shipir.example.com")).isTrue();
    }

    @Test
    void acceptsIpv6Host() {
        assertThat(accepts(false, "[::1]:8080", "http://[::1]:8080")).isTrue();
    }

    @Test
    void acceptsMissingOrigin() {
        assertThat(accepts(false, "shipir.lan", null)).isTrue();
    }

    @Test
    void refusesForeignOriginWith403() {
        assertThat(accepts(false, "shipir.lan", "http://evil.example")).isFalse();
        assertThat(servletResponse.getStatus()).isEqualTo(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void refusesSameHostOnOtherPort() {
        assertThat(accepts(false, "shipir.lan:8080", "http://shipir.lan:9090")).isFalse();
        assertThat(accepts(false, "shipir.lan:8080", "http://shipir.lan")).isFalse();
    }

    /** What nginx sends today: its $host has no port, the browser's Origin has. Stays refused. */
    @Test
    void refusesHostWithoutPortAgainstOriginWithPort() {
        assertThat(accepts(false, "localhost", "http://localhost:8080")).isFalse();
    }

    @Test
    void refusesHttpOriginWhenHttpsIsConfigured() {
        assertThat(accepts(true, "shipir.example.com", "http://shipir.example.com")).isFalse();
    }

    @Test
    void refusesHttpsOriginWhenHttpsIsNotConfigured() {
        assertThat(accepts(false, "shipir.example.com", "https://shipir.example.com")).isFalse();
    }

    @Test
    void ignoresForwardedHostAndProto() {
        assertThat(accepts(false, "internal:8080", "https://shipir.example.com",
                "X-Forwarded-Host", "shipir.example.com", "X-Forwarded-Proto", "https")).isFalse();
        assertThat(accepts(false, "internal:8080", "http://shipir.example.com",
                "X-Forwarded-Host", "shipir.example.com")).isFalse();
    }

    @Test
    void refusesOriginNullAndMalformedValues() {
        assertThat(accepts(false, "shipir.lan", "null")).isFalse();
        assertThat(accepts(false, "shipir.lan", "http://shipir.lan/path")).isFalse();
        assertThat(accepts(false, "shipir.lan", "http://user@shipir.lan")).isFalse();
        assertThat(accepts(false, "shipir.lan", "not a url")).isFalse();
    }

    @Test
    void refusesOriginWithoutHostHeader() {
        assertThat(accepts(false, null, "http://shipir.lan")).isFalse();
    }

    @Test
    void refusesMalformedHostHeader() {
        assertThat(accepts(false, "shipir.lan/evil", "http://shipir.lan")).isFalse();
        assertThat(accepts(false, "evil@shipir.lan", "http://shipir.lan")).isFalse();
    }
}
