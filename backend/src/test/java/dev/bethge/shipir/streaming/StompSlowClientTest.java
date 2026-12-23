package dev.bethge.shipir.streaming;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Real server and real TCP clients: clients that stop reading must not delay others, and order is kept. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfiguration.class)
class StompSlowClientTest {

    static final String PASSWORD = "A-test-Passw0rd-for-streams!";

    @LocalServerPort
    int port;
    @Autowired
    ComposeOutputStreamService streams;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    DockerHostRepository hosts;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, String> jar = new HashMap<>();
    private final List<RawStompClient> clients = new ArrayList<>();
    private String csrf;

    @BeforeEach
    void setUp() throws Exception {
        User u = users.findByUsername("slowadmin").orElseGet(() -> new User("slowadmin", "x", Role.ADMIN));
        u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        var admin = users.save(u);
        if (hosts.count() == 0) {
            hosts.save(DockerHost.local("slow-env", admin.getId()));
        }
        csrf = RealServerLogin.login(http, jar, port, "slowadmin", PASSWORD);
    }

    @AfterEach
    void closeClients() {
        clients.forEach(RawStompClient::close);
    }

    @Test
    void stalledClientsDoNotDelayTheFramesOfOtherSessions() throws Exception {
        String slowRun = UUID.randomUUID().toString();
        String fastRun = UUID.randomUUID().toString();
        Consumer<String> slow = streams.start(slowRun);
        Consumer<String> fast = streams.start(fastRun);
        // more stalled sessions than a default channel pool (two threads per core) could serve
        int stalled = Runtime.getRuntime().availableProcessors() * 2 + 2;
        for (int i = 0; i < stalled; i++) {
            subscribe(slowRun);
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> streams.subscriberCount(slowRun) == stalled);
        RawStompClient reader = subscribe(fastRun);
        await().atMost(Duration.ofSeconds(10)).until(() -> streams.subscriberCount(fastRun) == 1);

        // one frame larger than the TCP buffers: each write blocks without filling Spring's per-session buffer
        slow.accept("x".repeat(8 * 1024 * 1024));
        Thread.sleep(1000);
        for (int i = 1; i <= 50; i++) {
            fast.accept("fast-" + i);
        }

        for (int i = 1; i <= 50; i++) {
            assertThat(reader.nextMessage()).contains("\"line\":\"fast-" + i + "\"");
        }
    }

    @Test
    void framesOfOneSessionArriveInPublishOrder() throws Exception {
        String run = UUID.randomUUID().toString();
        Consumer<String> sink = streams.start(run);
        RawStompClient reader = subscribe(run);
        await().atMost(Duration.ofSeconds(10)).until(() -> streams.subscriberCount(run) == 1);

        // the reader starts after the last publish: 1500 frames of at most 236 bytes (measured, headers included) are
        // about 350 KB, so they fit Spring's 512 KB per-session send buffer even if the kernel took none of them
        for (int i = 1; i <= 1500; i++) {
            sink.accept("n-" + i);
        }

        for (int i = 1; i <= 1500; i++) {
            assertThat(reader.nextMessage()).contains("\"line\":\"n-" + i + "\"");
        }
    }

    private RawStompClient subscribe(String runId) throws IOException {
        RawStompClient client = RawStompClient.connect(port, jar, csrf);
        clients.add(client);
        client.subscribe("/topic/deployments/" + runId);
        return client;
    }
}
