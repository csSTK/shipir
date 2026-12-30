package dev.bethge.shipir.streaming;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.LogLine;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.io.Closeable;
import java.lang.reflect.Type;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real server and STOMP client; Docker is replaced by a scripted {@link ContainerService} (project containers) and
 * {@link ContainerLogService} (one scripted follow per container).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "shipir.streaming.deployment-logs.max-line-length=1000",
        "shipir.streaming.deployment-logs.max-containers=3",
        "shipir.streaming.deployment-logs.max-lines-per-second-per-container=5",
        "shipir.streaming.deployment-logs.max-lines-per-second=8",
        "shipir.streaming.deployment-logs.buffer-lines=4",
        "shipir.streaming.deployment-logs.refresh-interval=200ms"})
@Import({PostgresTestConfiguration.class, DeploymentLogStreamTest.FixedClockConfig.class})
@org.junit.jupiter.api.Timeout(60)
class DeploymentLogStreamTest {

    static final String PASSWORD = "A-test-Passw0rd-for-streams!";

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.ofEpochMilli(1_000_000_000L));
        }
    }

    @LocalServerPort
    int port;
    @Autowired
    UserRepository users;
    @Autowired
    DockerHostRepository hosts;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired
    DeploymentLogStreamService service;
    @Autowired
    MutableClock clock;
    @MockitoBean
    ContainerLogService logService;
    @MockitoBean
    ContainerService containerService;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, String> jar = new HashMap<>();
    private String csrf;
    private UUID hostId;
    private User user;

    private final Map<String, Consumer<LogLine>> lineSinks = new ConcurrentHashMap<>();
    private final Map<String, Consumer<Throwable>> endSinks = new ConcurrentHashMap<>();
    private final Map<String, Closeable> closeables = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> follows = new ConcurrentHashMap<>();
    private final AtomicReference<List<ContainerDto>> containers = new AtomicReference<>();

    private static ContainerDto container(String id, String service, String project, String state) {
        return new ContainerDto(id, project + "-" + service + "-1", "img", state, state, null, Instant.now(),
                List.of(), project, service);
    }

    private int followsOf(String id) {
        return follows.getOrDefault(id, new AtomicInteger()).get();
    }

    @BeforeEach
    void setUp() throws Exception {
        clock.set(Instant.ofEpochMilli(1_000_000_000L));
        user = users.findByUsername("viewer").orElseGet(() -> new User("viewer", "x", Role.VIEWER));
        user.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        user = users.save(user);
        hostId = hosts.save(DockerHost.local("dlogs-" + UUID.randomUUID(), user.getId())).getId();
        jdbc.update("INSERT INTO permissions (user_id, host_id, level) VALUES (?, ?, 'VIEW')", user.getId(), hostId);
        containers.set(List.of(container("c-web", "web", "shop", "running"), container("c-db", "db", "shop", "running"),
                container("c-other", "x", "other", "running")));
        when(containerService.listContainers(any(), any(DockerEndpoint.class))).thenAnswer(inv -> containers.get());
        when(logService.follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    String id = inv.getArgument(2);
                    follows.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
                    lineSinks.put(id, inv.getArgument(5));
                    endSinks.put(id, inv.getArgument(6));
                    return closeables.computeIfAbsent(id, k -> mock(Closeable.class));
                });
        login();
    }

    @AfterEach
    void cleanUp() {
        hosts.deleteById(hostId);
    }

    private void login() throws Exception {
        csrf = RealServerLogin.login(http, jar, port, "viewer", PASSWORD);
    }

    private StompSession connect() throws Exception {
        WebSocketHttpHeaders h = new WebSocketHttpHeaders();
        h.add("Cookie", "JSESSIONID=" + jar.get("JSESSIONID") + "; XSRF-TOKEN=" + jar.get("XSRF-TOKEN"));
        WebSocketStompClient c = new WebSocketStompClient(new StandardWebSocketClient());
        c.setMessageConverter(new RawBytesConverter());
        StompHeaders connect = new StompHeaders();
        connect.add("X-XSRF-TOKEN", csrf);
        return c.connectAsync("ws://127.0.0.1:" + port + "/ws", h, connect, new StompSessionHandlerAdapter() {
        }).get(5, TimeUnit.SECONDS);
    }

    private String topic(String project) {
        return "/topic/hosts/" + hostId + "/deployments/" + project + "/logs";
    }

    private BlockingQueue<String> subscribe(StompSession s, String destination, String... headers) {
        StompHeaders h = new StompHeaders();
        h.setDestination(destination);
        for (int i = 0; i < headers.length; i += 2) {
            h.add(headers[i], headers[i + 1]);
        }
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        s.subscribe(h, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return byte[].class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                q.add(new String((byte[]) payload, StandardCharsets.UTF_8));
            }
        });
        return q;
    }

    private static LogLine line(String text) {
        return new LogLine(LogLine.Stream.STDOUT, text, null);
    }

    private long listings() {
        return org.mockito.Mockito.mockingDetails(containerService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("listContainers")).count();
    }

    /**
     * Waits until {@code rounds} refresh rounds have completed. A round starts with one container listing and the worker
     * runs rounds one after the other, so the listing of round n+1 proves round n (follow attempts included) is done.
     */
    private void awaitRefreshRounds(int rounds) {
        long target = listings() + rounds + 1;
        await().atMost(10, TimeUnit.SECONDS).until(() -> listings() >= target);
    }

    private void awaitFollowing(String... ids) {
        await().atMost(5, TimeUnit.SECONDS).until(() -> {
            for (String id : ids) {
                if (!lineSinks.containsKey(id)) {
                    return false;
                }
            }
            return true;
        });
    }

    private List<String> drain(BlockingQueue<String> q, long quietMillis) throws Exception {
        List<String> out = new ArrayList<>();
        String f;
        // hard deadline: a producer that never goes quiet must make the caller's assertion fail, not hang the test
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(quietMillis * 10, 5000));
        while (System.nanoTime() < deadline && (f = q.poll(quietMillis, TimeUnit.MILLISECONDS)) != null) {
            out.add(f);
        }
        return out;
    }

    @Test
    void mergesContainersOfTheProjectWithServiceNames() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web", "c-db");
        lineSinks.get("c-web").accept(line("from web"));
        lineSinks.get("c-db").accept(new LogLine(LogLine.Stream.STDERR, "from db", null));
        String first = q.poll(5, TimeUnit.SECONDS);
        assertThat(first).contains("\"seq\":1").contains("\"type\":\"LINE\"").contains("\"service\":\"web\"")
                .contains("\"container\":\"shop-web-1\"").contains("\"containerId\":\"c-web\"")
                .contains("\"stream\":\"STDOUT\"").contains("\"line\":\"from web\"");
        String second = q.poll(5, TimeUnit.SECONDS);
        assertThat(second).contains("\"seq\":2").contains("\"service\":\"db\"").contains("\"stream\":\"STDERR\"")
                .contains("from db");
        s.disconnect();
    }

    @Test
    void containersOfOtherProjectsAreNotFollowed() throws Exception {
        StompSession s = connect();
        subscribe(s, topic("shop"));
        awaitFollowing("c-web", "c-db");
        verify(logService, never()).follow(any(), any(DockerEndpoint.class), eq("c-other"), anyInt(), anyBoolean(),
                any(), any());
        s.disconnect();
    }

    @Test
    void secondSubscriberSharesFollowersAndGetsRecentLines() throws Exception {
        StompSession s1 = connect();
        BlockingQueue<String> q1 = subscribe(s1, topic("shop"));
        awaitFollowing("c-web", "c-db");
        lineSinks.get("c-web").accept(line("early"));
        assertThat(q1.poll(5, TimeUnit.SECONDS)).contains("early");

        StompSession s2 = connect();
        BlockingQueue<String> q2 = subscribe(s2, topic("shop"));
        assertThat(q2.poll(5, TimeUnit.SECONDS)).contains("early").contains("\"service\":\"web\"");
        lineSinks.get("c-db").accept(line("later"));
        assertThat(q1.poll(5, TimeUnit.SECONDS)).contains("later");
        assertThat(q2.poll(5, TimeUnit.SECONDS)).contains("later");
        assertThat(followsOf("c-web")).isEqualTo(1);
        assertThat(followsOf("c-db")).isEqualTo(1);
        s1.disconnect();
        s2.disconnect();
    }

    @Test
    void replayBufferIsBounded() throws Exception {
        StompSession s1 = connect();
        BlockingQueue<String> q1 = subscribe(s1, topic("shop"));
        awaitFollowing("c-web");
        for (int i = 0; i < 4; i++) {
            lineSinks.get("c-web").accept(line("old" + i));
        }
        clock.advance(Duration.ofMillis(1000));
        for (int i = 4; i < 8; i++) {
            lineSinks.get("c-web").accept(line("old" + i));
        }
        assertThat(drain(q1, 700)).hasSize(8);

        StompSession s2 = connect();
        BlockingQueue<String> q2 = subscribe(s2, topic("shop"));
        List<String> replay = drain(q2, 700);
        assertThat(replay).hasSize(4);
        assertThat(replay.get(0)).contains("old4");
        s1.disconnect();
        s2.disconnect();
    }

    @Test
    void followersStopOnlyAfterLastSubscriberLeaves() throws Exception {
        StompSession s1 = connect();
        StompSession s2 = connect();
        subscribe(s1, topic("shop"));
        subscribe(s2, topic("shop"));
        awaitFollowing("c-web", "c-db");
        var target = DeploymentLogStreamService.parse(topic("shop"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(target) == 2);

        s1.disconnect();
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(target) == 1);
        verify(closeables.get("c-web"), never()).close();
        verify(closeables.get("c-db"), never()).close();

        s2.disconnect();
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(target) == 0);
        verify(closeables.get("c-web"), times(1)).close();
        verify(closeables.get("c-db"), times(1)).close();
    }

    @Test
    void noMoreRefreshingAfterTheLastSubscriberLeft() throws Exception {
        StompSession s = connect();
        subscribe(s, topic("shop"));
        awaitFollowing("c-web", "c-db");
        s.disconnect();
        var target = DeploymentLogStreamService.parse(topic("shop"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(target) == 0);
        // the stream is closed under its lock before it leaves the map, so no refresh can start a follow any more
        containers.set(List.of(container("c-late", "late", "shop", "running")));
        // inherently a negative check: a worker that kept refreshing (every 200ms) would follow c-late inside the window
        await().during(600, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                verify(logService, never()).follow(any(), any(DockerEndpoint.class), eq("c-late"), anyInt(),
                        anyBoolean(), any(), any()));
    }

    @Test
    void tailAndTimestampsHeadersApplyToEveryContainer() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"), "tail", "500", "timestamps", "true");
        awaitFollowing("c-web", "c-db");
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("c-web"), eq(500), eq(true), any(), any());
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("c-db"), eq(500), eq(true), any(), any());
        lineSinks.get("c-web").accept(new LogLine(LogLine.Stream.STDOUT, "stamped", Instant.parse("2026-01-02T03:04:05.123Z")));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"timestamp\":\"2026-01-02T03:04:05.123Z\"");
        s.disconnect();
    }

    @Test
    void defaultTailComesFromProperties() throws Exception {
        StompSession s = connect();
        subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("c-web"), eq(100), eq(false), any(), any());
        s.disconnect();
    }

    @Test
    void invalidOptionsAreRefusedWithoutFollow() throws Exception {
        for (String[] bad : new String[][]{{"tail", "50"}, {"tail", "-1"}, {"tail", "abc"}, {"timestamps", "yes"}}) {
            StompSession s = connect();
            subscribe(s, topic("shop"), bad);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !s.isConnected());
        }
        verify(logService, never()).follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any());
    }

    @Test
    void malformedProjectDestinationsAreRefused() throws Exception {
        for (String bad : new String[]{
                "/topic/hosts/not-a-uuid/deployments/shop/logs",
                "/topic/hosts/" + hostId + "/deployments/../logs",
                "/topic/hosts/" + hostId + "/deployments/Shop/logs",
                "/topic/hosts/" + hostId + "/deployments/-shop/logs",
                "/topic/hosts/" + hostId + "/deployments/sh op/logs",
                "/topic/hosts/" + hostId + "/deployments/" + "a".repeat(64) + "/logs",
                "/topic/hosts/" + hostId + "/deployments/shop/logs/extra",
                "/topic/hosts/" + hostId + "/deployments/shop"}) {
            StompSession s = connect();
            subscribe(s, bad);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !s.isConnected());
        }
        verify(logService, never()).follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any());
    }

    @Test
    void unknownHostIsRefused() throws Exception {
        StompSession s = connect();
        subscribe(s, "/topic/hosts/" + UUID.randomUUID() + "/deployments/shop/logs");
        await().atMost(5, TimeUnit.SECONDS).until(() -> !s.isConnected());
    }

    @Test
    void endedContainerIsReportedOthersKeepStreaming() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web", "c-db");
        endSinks.get("c-web").accept(null);
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"type\":\"STATUS\"").contains("\"status\":\"ENDED\"")
                .contains("\"service\":\"web\"");
        lineSinks.get("c-db").accept(line("still here"));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("still here");
        s.disconnect();
    }

    @Test
    void failingContainerFollowIsReportedWithItsServiceAndOthersContinue() throws Exception {
        when(logService.follow(any(), any(DockerEndpoint.class), eq("c-db"), anyInt(), anyBoolean(), any(), any()))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "gone", null));
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"status\":\"ERROR\"").contains("\"line\":\"NOT_FOUND\"")
                .contains("\"service\":\"db\"");
        lineSinks.get("c-web").accept(line("alive"));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("alive");
        s.disconnect();
    }

    @Test
    void failedFollowIsRetriedAndLinesFlowOnceItSucceeds() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        when(logService.follow(any(), any(DockerEndpoint.class), eq("c-db"), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null);
                    }
                    lineSinks.put("c-db", inv.getArgument(5));
                    endSinks.put("c-db", inv.getArgument(6));
                    return mock(Closeable.class);
                });
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"status\":\"ERROR\"").contains("\"service\":\"db\"");
        awaitFollowing("c-db"); // picked up by a later refresh without a new SUBSCRIBE
        lineSinks.get("c-db").accept(line("back again"));
        assertThat(drain(q, 500)).anyMatch(f -> f.contains("back again") && f.contains("\"service\":\"db\""));
        assertThat(attempts.get()).isEqualTo(2);
        s.disconnect();
    }

    @Test
    void failedFollowIsRetriedOnlyAFewTimesAndErrorIsReportedOnce() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        when(logService.follow(any(), any(DockerEndpoint.class), eq("c-db"), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    attempts.incrementAndGet();
                    throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null);
                });
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        await().atMost(10, TimeUnit.SECONDS).until(() -> attempts.get() >= 4);
        awaitRefreshRounds(10); // more rounds than the longest backoff (4 rounds) needs: no further attempt
        assertThat(attempts.get()).isEqualTo(4); // first try + 3 retries
        assertThat(drain(q, 300).stream().filter(f -> f.contains("\"service\":\"db\"")).count()).isEqualTo(1);
        s.disconnect();
    }

    @Test
    void containerWhoseRetriesWereExhaustedIsFollowedAgainAfterItRestarted() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        when(logService.follow(any(), any(DockerEndpoint.class), eq("c-db"), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    if (attempts.incrementAndGet() <= 4) { // first try + 3 retries fail
                        throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null);
                    }
                    lineSinks.put("c-db", inv.getArgument(5));
                    endSinks.put("c-db", inv.getArgument(6));
                    return mock(Closeable.class);
                });
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        await().atMost(10, TimeUnit.SECONDS).until(() -> attempts.get() >= 4);
        awaitRefreshRounds(10);
        assertThat(attempts.get()).isEqualTo(4); // given up while it kept running

        containers.set(List.of(container("c-web", "web", "shop", "running"), container("c-db", "db", "shop", "exited")));
        awaitRefreshRounds(2);
        containers.set(List.of(container("c-web", "web", "shop", "running"), container("c-db", "db", "shop", "running")));
        awaitFollowing("c-db");
        lineSinks.get("c-db").accept(line("after restart"));
        assertThat(drain(q, 500)).anyMatch(f -> f.contains("after restart") && f.contains("\"service\":\"db\""));
        s.disconnect();
    }

    @Test
    void retryAfterFailedRestartOfAContainerThatDeliveredUsesNoTail() throws Exception {
        List<Integer> dbTails = new CopyOnWriteArrayList<>();
        when(logService.follow(any(), any(DockerEndpoint.class), eq("c-db"), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    int n = dbTails.size();
                    dbTails.add(inv.getArgument(3));
                    if (n == 1) { // the restart follow fails once
                        throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null);
                    }
                    lineSinks.put("c-db", inv.getArgument(5));
                    endSinks.put("c-db", inv.getArgument(6));
                    return mock(Closeable.class);
                });
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-db", "c-web");
        lineSinks.get("c-db").accept(line("old line"));
        assertThat(drain(q, 300)).anyMatch(f -> f.contains("old line"));
        endSinks.get("c-db").accept(null); // ended, container still reported running: restart follow, which fails
        await().atMost(10, TimeUnit.SECONDS).until(() -> dbTails.size() >= 3);
        assertThat(dbTails.get(0)).isEqualTo(100);
        assertThat(dbTails.subList(1, 3)).containsExactly(0, 0); // restart and its retry never re-send old lines
        s.disconnect();
    }

    @Test
    void containerStartedLaterIsPickedUpByTheRefresh() throws Exception {
        containers.set(List.of(container("c-web", "web", "shop", "running")));
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        assertThat(lineSinks).doesNotContainKey("c-db");

        containers.set(List.of(container("c-web", "web", "shop", "running"), container("c-db", "db", "shop", "running")));
        awaitFollowing("c-db");
        lineSinks.get("c-db").accept(line("hello late"));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("hello late").contains("\"service\":\"db\"");
        // the already followed container is not followed a second time
        assertThat(followsOf("c-web")).isEqualTo(1);
        s.disconnect();
    }

    @Test
    void restartedContainerIsFollowedAgainWithoutTail() throws Exception {
        StompSession s = connect();
        subscribe(s, topic("shop"));
        awaitFollowing("c-web", "c-db");
        containers.set(List.of(container("c-web", "web", "shop", "exited"), container("c-db", "db", "shop", "running")));
        endSinks.get("c-web").accept(null);
        awaitRefreshRounds(2);
        assertThat(followsOf("c-web")).isEqualTo(1); // not running: not followed again
        containers.set(List.of(container("c-web", "web", "shop", "running"), container("c-db", "db", "shop", "running")));
        await().atMost(5, TimeUnit.SECONDS).until(() -> followsOf("c-web") == 2);
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("c-web"), eq(0), eq(false), any(), any());
        s.disconnect();
    }

    /** shipr-0qbh.92: unlike LogStreamHandler there is no stream-level "ended"; the worker keeps the stream alive. */
    @Test
    void viewerJoiningAfterAContainerEndedGetsLinesOnceItRestarted() throws Exception {
        StompSession s1 = connect();
        subscribe(s1, topic("shop"));
        awaitFollowing("c-web", "c-db");
        containers.set(List.of(container("c-web", "web", "shop", "exited"), container("c-db", "db", "shop", "running")));
        endSinks.get("c-web").accept(null);
        awaitRefreshRounds(2);

        StompSession s2 = connect(); // late joiner while web is stopped
        BlockingQueue<String> q2 = subscribe(s2, topic("shop"));
        assertThat(q2.poll(5, TimeUnit.SECONDS)).contains("\"status\":\"ENDED\"").contains("\"service\":\"web\"");

        containers.set(List.of(container("c-web", "web", "shop", "running"), container("c-db", "db", "shop", "running")));
        await().atMost(5, TimeUnit.SECONDS).until(() -> followsOf("c-web") == 2);
        lineSinks.get("c-web").accept(line("web is back"));
        assertThat(drain(q2, 500)).anyMatch(f -> f.contains("web is back") && f.contains("\"service\":\"web\""));
        s1.disconnect();
        s2.disconnect();
    }

    @Test
    void containersAboveTheLimitAreIgnoredAndReportedOnce() throws Exception {
        containers.set(List.of(container("c1", "a", "shop", "running"), container("c2", "b", "shop", "running"),
                container("c3", "c", "shop", "running"), container("c4", "d", "shop", "running")));
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c1", "c2", "c3");
        awaitRefreshRounds(3);
        assertThat(lineSinks).doesNotContainKey("c4");
        List<String> frames = drain(q, 300);
        assertThat(frames.stream().filter(f -> f.contains("CONTAINER_LIMIT")).count()).isEqualTo(1);
        assertThat(frames.stream().filter(f -> f.contains("CONTAINER_LIMIT")).findFirst().orElseThrow())
                .contains("\"status\":\"ERROR\"").doesNotContain("\"service\"");
        s.disconnect();
    }

    /** Longer than the time in which the lines Docker replays at follow start are not rate limited. */
    private static final Duration AFTER_BACKLOG = Duration.ofSeconds(6);

    private static List<String> linesOf(List<String> frames) {
        return frames.stream().map(f -> f.replaceAll(".*\"line\":\"([^\"]*)\".*", "$1")).toList();
    }

    private void send(String container, String prefix, int count) {
        for (int i = 0; i < count; i++) {
            lineSinks.get(container).accept(line(prefix + i));
        }
    }

    @Test
    void burstOfTheRequestedTailIsDeliveredCompletely() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"), "tail", "1000");
        awaitFollowing("c-web", "c-db");
        send("c-web", "w", 1000);
        send("c-db", "d", 1000);
        List<String> lines = linesOf(drain(q, 700));
        assertThat(lines).hasSize(2000).contains("w0", "w999", "d0", "d999");
        s.disconnect();
    }

    @Test
    void linesBeyondTheRequestedTailAreRateLimitedAgain() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"), "tail", "100");
        awaitFollowing("c-web");
        send("c-web", "w", 200);
        assertThat(linesOf(drain(q, 500))).hasSize(105).contains("w99", "w104").doesNotContain("w105");
        s.disconnect();
    }

    @Test
    void pendingSkipMarkerIsSentWithoutFurtherLines() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        clock.advance(AFTER_BACKLOG);
        send("c-web", "spam", 20);
        assertThat(drain(q, 500)).hasSize(5);
        clock.advance(Duration.ofMillis(1000));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("15 lines skipped").contains("\"service\":\"web\"");
        s.disconnect();
    }

    @Test
    void containerEndingRightAfterDroppingSendsTheMarkerBeforeStatus() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        clock.advance(AFTER_BACKLOG);
        send("c-web", "spam", 20);
        endSinks.get("c-web").accept(null);
        List<String> frames = drain(q, 500);
        assertThat(frames).hasSize(7);
        assertThat(frames.get(5)).contains("15 lines skipped");
        assertThat(frames.get(6)).contains("\"status\":\"ENDED\"");
        s.disconnect();
    }

    @Test
    void allAboveTheCapDeliversTheNewestLinesWithAMarker() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"), "tail", "all");
        awaitFollowing("c-web", "c-db");
        send("c-web", "w", 3000);
        clock.advance(Duration.ofSeconds(1)); // the replay went quiet
        List<String> lines = linesOf(drain(q, 700));
        // two containers share the 5000 line backlog of the project
        assertThat(lines).hasSize(2501);
        assertThat(lines.get(0)).contains("500 older lines skipped");
        assertThat(lines.get(1)).isEqualTo("w500");
        assertThat(lines.get(2500)).isEqualTo("w2999");
        s.disconnect();
    }

    @Test
    void allIsAlsoBoundedInBytes() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"), "tail", "all");
        awaitFollowing("c-web", "c-db");
        String filler = "\u20ac".repeat(990); // three bytes each
        for (int i = 0; i < 2400; i++) {
            lineSinks.get("c-web").accept(line(i + "-" + filler));
        }
        clock.advance(Duration.ofSeconds(1));
        List<String> lines = linesOf(drain(q, 700));
        assertThat(lines.get(0)).contains("older lines skipped");
        assertThat(lines.size()).isBetween(900, 1100); // half of the byte budget
        assertThat(lines.get(lines.size() - 1)).startsWith("2399-");
        s.disconnect();
    }

    @Test
    void perContainerRateCapDropsExcessLinesAndSummarizes() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        clock.advance(AFTER_BACKLOG);
        for (int i = 0; i < 20; i++) {
            lineSinks.get("c-web").accept(line("spam" + i));
        }
        assertThat(drain(q, 500)).hasSize(5);
        clock.advance(Duration.ofMillis(1000));
        lineSinks.get("c-web").accept(line("next second"));
        List<String> next = drain(q, 500);
        assertThat(next).hasSize(2);
        assertThat(next.get(0)).contains("15 lines skipped");
        assertThat(next.get(1)).contains("next second");
        s.disconnect();
    }

    @Test
    void overallRateCapAppliesAcrossContainers() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web", "c-db");
        clock.advance(AFTER_BACKLOG);
        for (int i = 0; i < 5; i++) {
            lineSinks.get("c-web").accept(line("w" + i));
            lineSinks.get("c-db").accept(line("d" + i));
        }
        // 10 lines offered, each container within its own cap of 5, the project cap is 8
        assertThat(drain(q, 500)).hasSize(8);
        s.disconnect();
    }

    @Test
    void longLinesAreCut() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        lineSinks.get("c-web").accept(line("x".repeat(5000)));
        String frame = q.poll(5, TimeUnit.SECONDS);
        assertThat(frame).contains("[truncated]");
        assertThat(frame.length()).isLessThan(1500);
        s.disconnect();
    }

    @Test
    void subscribeAfterTheWorkerStoppedForGoodGetsAFreshWorker() throws Exception {
        when(containerService.listContainers(any(), any(DockerEndpoint.class)))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "gone", null));
        StompSession s1 = connect();
        BlockingQueue<String> q1 = subscribe(s1, topic("shop"));
        assertThat(q1.poll(5, TimeUnit.SECONDS)).contains("\"status\":\"ERROR\"").contains("NOT_FOUND");
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(DeploymentLogStreamService.parse(topic("shop"))) == 0); // the dead stream left the map

        when(containerService.listContainers(any(), any(DockerEndpoint.class))).thenAnswer(inv -> containers.get());
        StompSession s2 = connect();
        BlockingQueue<String> q2 = subscribe(s2, topic("shop"));
        awaitFollowing("c-web", "c-db");
        lineSinks.get("c-web").accept(line("back"));
        assertThat(q2.poll(5, TimeUnit.SECONDS)).contains("back");
        s1.disconnect();
        s2.disconnect();
    }

    @Autowired
    org.springframework.context.ApplicationEventPublisher events;

    @Test
    void revokedGrantStopsProjectLogFrames() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        lineSinks.get("c-web").accept(line("before"));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("before");

        jdbc.update("DELETE FROM permissions WHERE user_id = ? AND host_id = ?", user.getId(), hostId);
        events.publishEvent(new dev.bethge.shipir.common.security.UserAccessChangedEvent("viewer"));

        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(
                new DeploymentLogStreamService.Target(hostId, "shop")) == 0);
        Consumer<LogLine> sink = lineSinks.get("c-web");
        if (sink != null) {
            sink.accept(line("after revoke"));
        }
        assertThat(drain(q, 500)).noneMatch(f -> f.contains("after revoke"));
        s.disconnect();
    }

    @Test
    void removedHostDropsProjectLogSubscriptions() throws Exception {
        StompSession s = connect();
        subscribe(s, topic("shop"));
        awaitFollowing("c-web");
        events.publishEvent(new dev.bethge.shipir.common.security.HostRemovedEvent(hostId));
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.subscriberCount(
                new DeploymentLogStreamService.Target(hostId, "shop")) == 0);
        s.disconnect();
    }

    /** No Spring here: nothing but the service itself can release the held lines. */
    @Test
    void heldReplayIsReleasedWithoutTheApplicationScheduler() throws Exception {
        ContainerService listing = mock(ContainerService.class);
        ContainerLogService follower = mock(ContainerLogService.class);
        DockerHostRepository hostRepository = mock(DockerHostRepository.class);
        StompFrameSender sender = mock(StompFrameSender.class);
        MutableClock own = new MutableClock(Instant.ofEpochMilli(1_000_000_000L));
        DeploymentLogStreamService direct = new DeploymentLogStreamService(listing, follower, hostRepository,
                mock(dev.bethge.shipir.host.HostEndpointResolver.class), sender,
                new DeploymentLogProperties(100, 1000, 8192, 20, 500, 2000, Duration.ofHours(1)), own,
                mock(StreamViewers.class));
        AtomicReference<Consumer<LogLine>> sink = new AtomicReference<>();
        when(hostRepository.findById(any())).thenReturn(java.util.Optional.of(mock(DockerHost.class)));
        when(listing.listContainers(any(), any()))
                .thenReturn(List.of(container("c-web", "web", "shop", "running")));
        when(follower.follow(any(), any(), any(), anyInt(), anyBoolean(), any(), any())).thenAnswer(inv -> {
            sink.set(inv.getArgument(5));
            return mock(Closeable.class);
        });

        direct.subscribe(new DeploymentLogStreamService.Target(UUID.randomUUID(), "shop"),
                new DeploymentLogStreamService.Options(-1, false), "viewer", "s", "a");
        await().atMost(5, TimeUnit.SECONDS).until(() -> sink.get() != null);
        sink.get().accept(line("held"));
        own.advance(Duration.ofSeconds(1));
        verify(sender, org.mockito.Mockito.timeout(5000)).send(eq("s"), eq("a"), any(), any());
        direct.unsubscribe("s", null);
    }

    /** Accepts any content type so the test sees the raw JSON bytes the server sent. */
    private static final class RawBytesConverter extends org.springframework.messaging.converter.AbstractMessageConverter {
        RawBytesConverter() {
            super(org.springframework.util.MimeTypeUtils.ALL);
        }

        @Override
        protected boolean supports(Class<?> clazz) {
            return clazz == byte[].class;
        }

        @Override
        protected Object convertFromInternal(org.springframework.messaging.Message<?> message, Class<?> targetClass, Object hint) {
            return message.getPayload();
        }

        @Override
        protected Object convertToInternal(Object payload, org.springframework.messaging.MessageHeaders headers, Object hint) {
            return payload;
        }
    }
}
