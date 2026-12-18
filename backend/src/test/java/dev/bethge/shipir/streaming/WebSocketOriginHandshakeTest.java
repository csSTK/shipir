package dev.bethge.shipir.streaming;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real {@code /ws} upgrade requests (raw socket, so Host and Origin are exactly what a proxy would send) against a
 * random-port server with {@code shipir.security.https} unset: the status line tells accepted (101) from refused
 * (403) and unauthenticated (401).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfiguration.class)
class WebSocketOriginHandshakeTest {

    static final String PASSWORD = "A-test-Passw0rd-for-ws-origin!";

    @LocalServerPort
    int port;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, String> jar = new HashMap<>();
    private UUID userId;

    @BeforeEach
    void setUp() throws Exception {
        String name = "wsorigin-" + UUID.randomUUID().toString().substring(0, 8);
        User u = new User(name, "x", Role.VIEWER);
        u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        userId = users.save(u).getId();
        RealServerLogin.login(http, jar, port, name, PASSWORD);
    }

    @AfterEach
    void cleanUp() {
        users.deleteById(userId);
    }

    /** Sends a WebSocket upgrade to /ws and returns the HTTP status code of the response. */
    static int upgradeStatus(int port, String host, String origin, String cookies, String... extraHeaders)
            throws Exception {
        StringBuilder req = new StringBuilder("GET /ws HTTP/1.1\r\n");
        if (host != null) {
            req.append("Host: ").append(host).append("\r\n");
        }
        if (origin != null) {
            req.append("Origin: ").append(origin).append("\r\n");
        }
        if (cookies != null) {
            req.append("Cookie: ").append(cookies).append("\r\n");
        }
        for (int i = 0; i < extraHeaders.length; i += 2) {
            req.append(extraHeaders[i]).append(": ").append(extraHeaders[i + 1]).append("\r\n");
        }
        req.append("Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n")
                .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n");
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(req.toString().getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            String statusLine = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
            assertThat(statusLine).as("status line").startsWith("HTTP/1.1 ");
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    private String cookies() {
        return jar.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; "));
    }

    private int status(String host, String origin, String... extra) throws Exception {
        return upgradeStatus(port, host, origin, cookies(), extra);
    }

    @Test
    void acceptsOriginMatchingHostWithNonDefaultPort() throws Exception {
        assertThat(status("shipir.lan:8080", "http://shipir.lan:8080")).isEqualTo(101);
    }

    @Test
    void acceptsHandshakeWithoutOrigin() throws Exception {
        assertThat(status("127.0.0.1:" + port, null)).isEqualTo(101);
    }

    /** The nginx replay: $host drops the port, the browser's Origin keeps it. Still refused after the fix. */
    @Test
    void refusesHostWithoutPortAgainstOriginWithPort() throws Exception {
        assertThat(status("localhost", "http://localhost:" + port)).isEqualTo(403);
    }

    @Test
    void refusesForeignOrigin() throws Exception {
        assertThat(status("shipir.lan:8080", "http://evil.example")).isEqualTo(403);
    }

    @Test
    void refusesSameHostOnOtherPort() throws Exception {
        assertThat(status("shipir.lan:8080", "http://shipir.lan:9090")).isEqualTo(403);
    }

    @Test
    void refusesHttpsOriginWhenHttpsIsNotConfigured() throws Exception {
        assertThat(status("shipir.example.com", "https://shipir.example.com")).isEqualTo(403);
    }

    @Test
    void refusesMatchingForwardedHostWithNonMatchingHost() throws Exception {
        assertThat(status("internal:8080", "http://shipir.example.com:8080",
                "X-Forwarded-Host", "shipir.example.com:8080")).isEqualTo(403);
    }

    @Test
    void unauthenticatedHandshakeStillGets401() throws Exception {
        assertThat(upgradeStatus(port, "shipir.lan:8080", null, null)).isEqualTo(401);
        assertThat(upgradeStatus(port, "shipir.lan:8080", "http://shipir.lan:8080", null)).isEqualTo(401);
    }
}
