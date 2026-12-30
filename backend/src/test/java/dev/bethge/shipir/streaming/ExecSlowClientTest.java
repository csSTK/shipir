package dev.bethge.shipir.streaming;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.client.ExecHandle;
import dev.bethge.shipir.docker.client.ExecService;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Console output of an endless command against real TCP clients that do not read, or read slowly. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfiguration.class)
class ExecSlowClientTest {

    static final String PASSWORD = "A-test-Passw0rd-for-exec!";
    private static final int CHUNK = 4096;
    /**
     * The default console bound (1 MiB) plus what the kernel may hold of one loopback connection. Far below what an
     * unbounded producer reaches within a second.
     */
    private static final long HELD_BOUND = 12L * 1024 * 1024;
    private static final Pattern DATA = Pattern.compile("\"data\":\"([^\"]*)\"");

    @LocalServerPort
    int port;
    @Autowired
    ExecSessionHandler consoles;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    DockerHostRepository hosts;
    @Autowired
    JdbcTemplate jdbc;
    @MockitoBean
    ExecService execService;

    /** A fake exec that writes numbered chunks as fast as they are taken, until closed or {@code total} chunks. */
    private static final class FakeExec {
        final ExecHandle handle = mock(ExecHandle.class);
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicLong accepted = new AtomicLong();
        Consumer<byte[]> output;
        Thread producer;

        void produce(long total) {
            producer = Thread.ofPlatform().daemon().start(() -> {
                byte[] chunk = new byte[CHUNK];
                Arrays.fill(chunk, (byte) 'y');
                for (long i = 1; i <= total && !closed.get(); i++) {
                    byte[] number = (i + ":").getBytes(StandardCharsets.US_ASCII);
                    System.arraycopy(number, 0, chunk, 0, number.length);
                    output.accept(chunk.clone());
                    accepted.addAndGet(CHUNK);
                }
            });
        }
    }

    private final List<FakeExec> execs = new ArrayList<>();
    private final List<RawStompClient> clients = new ArrayList<>();
    private final Map<String, String> jar = new HashMap<>();
    private final String username = "execslow-" + UUID.randomUUID().toString().substring(0, 8);
    private String csrf;
    private UUID hostId;

    @BeforeEach
    void setUp() throws Exception {
        User u = new User(username, "x", Role.ADMIN);
        u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        u = users.save(u);
        hostId = hosts.save(DockerHost.local("exec-slow-" + UUID.randomUUID(), u.getId())).getId();
        csrf = RealServerLogin.login(HttpClient.newHttpClient(), jar, port, username, PASSWORD);
        when(execService.open(any(), any(DockerEndpoint.class), anyString(), anyList(), anyInt(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    FakeExec fake = new FakeExec();
                    fake.output = inv.getArgument(6);
                    doAnswer(close -> {
                        fake.closed.set(true);
                        return null;
                    }).when(fake.handle).close();
                    execs.add(fake);
                    return fake.handle;
                });
    }

    @AfterEach
    void cleanUp() {
        execs.forEach(e -> e.closed.set(true));
        consoles.endRevoked(username, null);
        clients.forEach(RawStompClient::close);
        hosts.deleteById(hostId);
    }

    @Test
    void outputForAClientThatDoesNotConsumeStaysBoundedAndTheConsoleEndsCleanly() throws Exception {
        String id = open();
        FakeExec exec = execs.getLast();
        subscribe(connect(), id);
        exec.produce(Long.MAX_VALUE);

        long held = awaitStall(exec);

        assertThat(held).isLessThan(HELD_BOUND);
        assertThat(exec.closed).isFalse();
        // nothing more is queued for this client, so the blocked write itself has to time out
        await().atMost(Duration.ofSeconds(45)).until(() -> exec.closed.get());
        assertThat(exec.producer.join(Duration.ofSeconds(10))).as("producer woken").isTrue();
        verify(exec.handle).close();
        await().atMost(Duration.ofSeconds(10)).until(() -> endReasons().equals(List.of("DISCONNECTED")));
        assertThat(exec.accepted.get()).isLessThan(HELD_BOUND);
    }

    @Test
    void aSlowReaderGetsAllOutputInOrderAndKeepsTheConsole() throws Exception {
        String id = open();
        FakeExec exec = execs.getLast();
        RawStompClient reader = connect();
        subscribe(reader, id);
        int chunks = 8192; // 32 MiB, four times the socket's send buffer limit

        exec.produce(chunks);

        for (int i = 1; i <= chunks; i++) {
            if (i % 50 == 0) {
                Thread.sleep(5);
            }
            assertThat(output(reader.nextMessage())).startsWith(i + ":").hasSize(CHUNK);
        }
        assertThat(exec.closed).isFalse();
    }

    @Test
    void inputGetsThroughAndOtherConsolesRunWhileOutputIsHeldBack() throws Exception {
        String stalledId = open();
        FakeExec stalled = execs.getLast();
        RawStompClient deaf = connect();
        subscribe(deaf, stalledId);
        stalled.produce(Long.MAX_VALUE);
        awaitStall(stalled);

        deaf.sendTo("/app/exec/" + stalledId + "/input", "\u0003");
        deaf.sendTo("/app/exec/" + stalledId + "/resize", "{\"cols\":100,\"rows\":30}");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            verify(stalled.handle).write("\u0003".getBytes(StandardCharsets.UTF_8));
            verify(stalled.handle).resize(100, 30);
        });
        String otherId = open();
        FakeExec other = execs.getLast();
        RawStompClient reader = connect();
        subscribe(reader, otherId);
        other.produce(1000);
        for (int i = 1; i <= 1000; i++) {
            assertThat(output(reader.nextMessage())).startsWith(i + ":");
        }
    }

    /** Waits until the producer stops advancing and returns the bytes it got rid of. */
    private static long awaitStall(FakeExec exec) throws InterruptedException {
        long last = -1;
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            long now = exec.accepted.get();
            if (now == last && now > 0) {
                return now;
            }
            if (now > HELD_BOUND) {
                return now;
            }
            last = now;
            Thread.sleep(1000);
        }
        return exec.accepted.get();
    }

    private String open() {
        return consoles.start(hostId, "web", null, null, null, username, Role.ADMIN, jar.get("JSESSIONID"));
    }

    private RawStompClient connect() throws IOException {
        RawStompClient client = RawStompClient.connect(port, jar, csrf);
        clients.add(client);
        return client;
    }

    private void subscribe(RawStompClient client, String sessionId) throws Exception {
        client.subscribe("/topic/exec/" + sessionId);
        Thread.sleep(500); // no receipt from the simple broker: let the console attach
    }

    private List<String> endReasons() {
        return jdbc.queryForList(
                "SELECT details->>'reason' FROM audit_log WHERE action = 'EXEC_END' AND username = ?",
                String.class, username);
    }

    private static String output(String frame) {
        var m = DATA.matcher(frame);
        assertThat(m.find()).as(frame).isTrue();
        return new String(Base64.getDecoder().decode(m.group(1)), StandardCharsets.US_ASCII);
    }
}
