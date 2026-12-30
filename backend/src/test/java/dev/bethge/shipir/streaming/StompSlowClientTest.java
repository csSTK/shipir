package dev.bethge.shipir.streaming;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.common.stream.ReplayBudget;
import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.LogLine;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.Closeable;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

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
    @MockitoBean
    ContainerLogService logService;
    @MockitoBean
    ContainerService containerService;

    private record Login(Map<String, String> jar, String csrf) {
    }

    private final Map<String, Login> logins = new HashMap<>();
    private final List<RawStompClient> clients = new ArrayList<>();
    private UUID hostId;

    @BeforeEach
    void setUp() throws Exception {
        for (String username : List.of("slowadmin", "otheradmin")) {
            User u = users.findByUsername(username).orElseGet(() -> new User(username, "x", Role.ADMIN));
            u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
            var admin = users.save(u);
            if (hosts.count() == 0) {
                hosts.save(DockerHost.local("slow-env", admin.getId()));
            }
            Map<String, String> jar = new HashMap<>();
            String csrf = RealServerLogin.login(HttpClient.newHttpClient(), jar, port, username, PASSWORD);
            logins.put(username, new Login(jar, csrf));
        }
        hostId = hosts.findAll().getFirst().getId();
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
            subscribe(i % 2 == 0 ? "slowadmin" : "otheradmin", slowRun);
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

        for (int i = 1; i <= 1500; i++) {
            sink.accept("n-" + i);
        }

        for (int i = 1; i <= 1500; i++) {
            assertThat(reader.nextMessage()).contains("\"line\":\"n-" + i + "\"");
        }
    }

    @Test
    void slowReaderReceivesAFullPlainRunReplay() throws Exception {
        String run = UUID.randomUUID().toString();
        Consumer<String> sink = streams.start(run);
        for (int i = 1; i <= 2000; i++) {
            sink.accept(numbered(i, 2000, "x"));
        }

        RawStompClient reader = subscribe(run);

        for (int i = 1; i <= 2000; i++) {
            assertThat(nextSlowly(reader, i)).contains("\"line\":\"" + i + ":");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u001b", "\u20ac"})
    void runReplayOfExpandingCharactersStaysWithinTheByteBudgetAndKeepsTheNewest(String filler) throws Exception {
        String run = UUID.randomUUID().toString();
        Consumer<String> sink = streams.start(run);
        for (int i = 1; i <= 2000; i++) {
            sink.accept(numbered(i, 2000, filler));
        }
        sink.accept("the-newest");

        RawStompClient reader = subscribe(run);

        long bytes = 0;
        String frame;
        int frames = 0;
        do {
            frame = nextSlowly(reader, ++frames);
            bytes += frame.getBytes(StandardCharsets.UTF_8).length;
        } while (!frame.contains("the-newest"));
        assertThat(bytes).isBetween(ReplayBudget.BYTES / 2L, (long) ReplayBudget.BYTES);
    }

    @Test
    void largestContainerLogReplayReachesASlowReader() throws Exception {
        onFollow((containerId, sink) -> {
            for (int i = 1; i <= 5000; i++) {
                sink.accept(logLine(numbered(i, 800, "x")));
            }
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(containerTopic("all-logs"), "all");

        for (int i = 1; i <= 5000; i++) {
            assertThat(nextSlowly(reader, i)).contains("\"line\":\"" + i + ":");
        }
    }

    @Test
    void lateViewerOfLongContainerLinesGetsTheNewestWithinTheByteBudget() throws Exception {
        AtomicReference<Consumer<LogLine>> follow = new AtomicReference<>();
        onFollow((containerId, sink) -> follow.set(sink));
        RawStompClient first = connect("slowadmin");
        first.subscribe(containerTopic("long-lines"), "1000");
        await().atMost(Duration.ofSeconds(10)).until(() -> follow.get() != null);
        // the first viewer reads while the lines come in
        var reading = Thread.ofVirtual().start(() -> {
            try {
                while (!first.nextMessage().contains("\"line\":\"900:")) {
                    // drain
                }
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        startOfSecond();
        for (int i = 1; i <= 900; i++) {
            follow.get().accept(logLine(numbered(i, 8192, "x")));
        }
        assertThat(reading.join(Duration.ofSeconds(30))).isTrue();

        RawStompClient late = connect("slowadmin");
        late.subscribe(containerTopic("long-lines"), "1000");

        long bytes = 0;
        String frame;
        int frames = 0;
        do {
            frame = nextSlowly(late, ++frames);
            bytes += frame.getBytes(StandardCharsets.UTF_8).length;
        } while (!frame.contains("\"line\":\"900:"));
        assertThat(frames).isGreaterThan(700);
        assertThat(bytes).isLessThanOrEqualTo(ReplayBudget.BYTES);
    }

    @Test
    void largestDeploymentTailAllReplayReachesASlowReader() throws Exception {
        twentyContainers();
        onFollow((containerId, sink) -> {
            for (int i = 1; i <= 250; i++) {
                sink.accept(logLine(numbered(i, 800, "x")));
            }
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(deploymentTopic(), "all");

        for (int i = 1; i <= 5000; i++) {
            assertThat(nextSlowly(reader, i)).contains("\"line\":\"").doesNotContain("skipped");
        }
    }

    @Test
    void deploymentTailBeyondTheBudgetIsRateLimitedAndTheSlowReaderStaysConnected() throws Exception {
        twentyContainers();
        AtomicReference<Consumer<LogLine>> last = new AtomicReference<>();
        AtomicInteger fed = new AtomicInteger();
        onFollow((containerId, sink) -> {
            for (int i = 1; i <= 1000; i++) {
                sink.accept(logLine(numbered(i, 200, "x")));
            }
            last.set(sink);
            fed.incrementAndGet();
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(deploymentTopic(), "1000");
        // the reader starts after every container delivered its tail
        await().atMost(Duration.ofSeconds(30)).until(() -> fed.get() == 20);
        Thread.sleep(1100); // the next rate second
        last.get().accept(logLine("after-the-replay"));

        String frame;
        int lines = 0;
        boolean skipped = false;
        do {
            frame = nextSlowly(reader, ++lines);
            skipped |= frame.contains("lines skipped: rate limit");
        } while (!frame.contains("after-the-replay"));
        assertThat(lines).isBetween(10_000, 19_000);
        assertThat(skipped).isTrue();
    }

    @Test
    void firstViewerOfAThousandLongContainerLinesIsCutByBytesAndStaysConnected() throws Exception {
        AtomicReference<Consumer<LogLine>> follow = new AtomicReference<>();
        List<String> lines = IntStream.rangeClosed(1, 1000).mapToObj(i -> numbered(i, 8192, "x")).toList();
        onFollow((containerId, sink) -> {
            startOfSecond();
            lines.forEach(line -> sink.accept(logLine(line)));
            follow.set(sink);
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(containerTopic("long-tail"), "1000");

        int delivered = readUntilSkipMarker(reader);
        assertThat(delivered).isBetween(900, 999);
        await().atMost(Duration.ofSeconds(10)).until(() -> follow.get() != null);
        follow.get().accept(logLine("still-connected"));
        assertThat(reader.nextMessage()).contains("still-connected");
    }

    @Test
    void firstViewerOfLongDeploymentTailsIsCutByBytesAndStaysConnected() throws Exception {
        twentyContainers();
        AtomicReference<Consumer<LogLine>> last = new AtomicReference<>();
        AtomicInteger fed = new AtomicInteger();
        List<String> lines = IntStream.rangeClosed(1, 1000).mapToObj(i -> numbered(i, 8192, "x")).toList();
        onFollow((containerId, sink) -> {
            if (fed.get() == 0) {
                startOfSecond();
            }
            lines.forEach(line -> sink.accept(logLine(line)));
            last.set(sink);
            fed.incrementAndGet();
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(deploymentTopic(), "1000");

        assertThat(readUntilSkipMarker(reader)).isGreaterThan(900);
        await().atMost(Duration.ofSeconds(30)).until(() -> fed.get() == 20);
        Thread.sleep(1100); // the next rate second
        last.get().accept(logLine("still-connected"));
        String frame;
        int frames = 0;
        do {
            frame = nextSlowly(reader, ++frames);
        } while (!frame.contains("still-connected"));
    }

    @Test
    void liveContainerLinesOfOrdinaryLengthReachTheLineLimit() throws Exception {
        onFollow((containerId, sink) -> {
            startOfSecond();
            // the requested tail, then as many live lines as one second allows
            for (int i = 1; i <= 1100; i++) {
                sink.accept(logLine(numbered(i, 200, "x")));
            }
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(containerTopic("live"), "100");

        for (int i = 1; i <= 1100; i++) {
            assertThat(nextSlowly(reader, i)).contains("\"line\":\"" + i + ":");
        }
    }

    @Test
    void liveDeploymentLinesOfOrdinaryLengthReachTheLineLimit() throws Exception {
        twentyContainers();
        AtomicInteger containersFed = new AtomicInteger();
        onFollow((containerId, sink) -> {
            int index = containersFed.getAndIncrement();
            if (index == 0) {
                startOfSecond();
            }
            // 100 lines of tail each; four containers add their 500 lines per second: 2000 live lines
            for (int i = 1; i <= (index < 4 ? 600 : 100); i++) {
                sink.accept(logLine(numbered(i, 200, "x")));
            }
        });

        RawStompClient reader = connect("slowadmin");
        reader.subscribe(deploymentTopic(), "100");

        for (int i = 1; i <= 4000; i++) {
            assertThat(nextSlowly(reader, i)).contains("\"line\":\"").doesNotContain("skipped");
        }
    }

    @Test
    void userAboveTheSessionLimitIsRefusedOthersAreNotAndAClosedSocketFreesItsPlace() throws Exception {
        List<RawStompClient> mine = new ArrayList<>();
        for (int i = 0; i < WebSocketSessions.MAX_SESSIONS_PER_USER; i++) {
            mine.add(connect("slowadmin"));
        }

        assertThatThrownBy(() -> connect("slowadmin")).isInstanceOfAny(AssertionError.class, IOException.class);
        connect("otheradmin");

        mine.getFirst().close();
        await().atMost(Duration.ofSeconds(10)).ignoreExceptionsMatching(t -> true).until(() -> connect("slowadmin") != null);
    }

    @Test
    void clientThatDoesNotReadAtAllIsStillDisconnected() throws Exception {
        String run = UUID.randomUUID().toString();
        Consumer<String> sink = streams.start(run);
        for (int i = 1; i <= 2000; i++) {
            sink.accept(numbered(i, 2000, "x"));
        }

        subscribe(run);
        await().atMost(Duration.ofSeconds(10)).until(() -> streams.subscriberCount(run) == 1);

        // nothing else is published: the blocked write itself has to time out
        await().atMost(Duration.ofSeconds(40)).until(() -> streams.subscriberCount(run) == 0);
    }

    /** Reads up to the marker of skipped lines and returns how many lines came before it. */
    private static int readUntilSkipMarker(RawStompClient reader) throws Exception {
        int lines = 0;
        while (!nextSlowly(reader, lines + 1).contains("lines skipped: rate limit")) {
            lines++;
        }
        return lines;
    }

    /** Waits for the next second, so that what follows falls into one rate window. */
    private static void startOfSecond() {
        try {
            Thread.sleep(1000 - System.currentTimeMillis() % 1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Reads the next frame, pausing now and then so that the reader is slower than the replay is queued. */
    private static String nextSlowly(RawStompClient reader, int frame) throws Exception {
        if (frame % 50 == 0) {
            Thread.sleep(5);
        }
        return reader.nextMessage();
    }

    /** A line of exactly {@code length} characters that starts with its number. */
    private static String numbered(int number, int length, String filler) {
        String prefix = number + ":";
        return prefix + filler.repeat(length - prefix.length());
    }

    private static LogLine logLine(String text) {
        return new LogLine(LogLine.Stream.STDOUT, text, null);
    }

    private void onFollow(BiConsumer<String, Consumer<LogLine>> script) {
        when(logService.follow(any(), any(), any(), anyInt(), anyBoolean(), any(), any())).thenAnswer(inv -> {
            script.accept(inv.getArgument(2), inv.getArgument(5));
            return (Closeable) () -> {
            };
        });
    }

    private void twentyContainers() {
        List<ContainerDto> twenty = IntStream.range(0, 20).mapToObj(i -> new ContainerDto("c" + i, "shop-s" + i + "-1",
                "img", "running", "running", null, Instant.now(), List.of(), "shop", "s" + i)).toList();
        when(containerService.listContainers(any(), any())).thenReturn(twenty);
    }

    private String containerTopic(String containerId) {
        return "/topic/hosts/" + hostId + "/containers/" + containerId + "/logs";
    }

    private String deploymentTopic() {
        return "/topic/hosts/" + hostId + "/deployments/shop/logs";
    }

    private RawStompClient subscribe(String runId) throws IOException {
        return subscribe("slowadmin", runId);
    }

    private RawStompClient subscribe(String username, String runId) throws IOException {
        RawStompClient client = connect(username);
        client.subscribe("/topic/deployments/" + runId);
        return client;
    }

    private RawStompClient connect(String username) throws IOException {
        Login login = logins.get(username);
        RawStompClient client = RawStompClient.connect(port, login.jar(), login.csrf());
        clients.add(client);
        return client;
    }
}
