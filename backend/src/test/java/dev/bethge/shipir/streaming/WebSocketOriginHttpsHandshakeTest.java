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

import java.net.http.HttpClient;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real {@code /ws} upgrades with {@code shipir.security.https=true}: TLS ends at a proxy, so the request is plain http
 * but the browser's Origin is https (documented Caddy/Traefik setup).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "shipir.security.https=true")
@Import(PostgresTestConfiguration.class)
class WebSocketOriginHttpsHandshakeTest {

    static final String PASSWORD = "A-test-Passw0rd-for-ws-https!";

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
        String name = "wshttps-" + UUID.randomUUID().toString().substring(0, 8);
        User u = new User(name, "x", Role.VIEWER);
        u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        userId = users.save(u).getId();
        RealServerLogin.login(http, jar, port, name, PASSWORD);
    }

    @AfterEach
    void cleanUp() {
        users.deleteById(userId);
    }

    private int status(String host, String origin) throws Exception {
        String cookies = jar.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("; "));
        return WebSocketOriginHandshakeTest.upgradeStatus(port, host, origin, cookies);
    }

    @Test
    void acceptsHttpsOriginMatchingHostBehindTlsProxy() throws Exception {
        assertThat(status("shipir.example.com", "https://shipir.example.com")).isEqualTo(101);
    }

    @Test
    void refusesHttpOriginWhenHttpsIsConfigured() throws Exception {
        assertThat(status("shipir.example.com", "http://shipir.example.com")).isEqualTo(403);
    }
}
