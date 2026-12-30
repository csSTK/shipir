package dev.bethge.shipir.streaming;

import dev.bethge.shipir.MutableClock;
import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.dto.LogLine;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Real server and STOMP client; Docker is replaced by a scripted {@link ContainerLogService}. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "shipir.streaming.logs.max-line-length=1000")
@Import(PostgresTestConfiguration.class)
class LogStreamTest {

    static final String PASSWORD = "A-test-Passw0rd-for-streams!";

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
    LogStreamHandler handler;
    @MockitoBean
    ContainerLogService logService;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, String> jar = new HashMap<>();
    private String csrf;
    private UUID hostId;
    private User user;

    // written by the follow worker thread (virtual), read by the test thread
    private volatile Consumer<LogLine> onLine;
    private volatile Consumer<Throwable> onEnd;
    private final Closeable closeable = mock(Closeable.class);
    private final AtomicInteger follows = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        user = users.findByUsername("viewer").orElseGet(() -> new User("viewer", "x", Role.VIEWER));
        user.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        user = users.save(user);
        hostId = hosts.save(DockerHost.local("logs-" + UUID.randomUUID(), user.getId())).getId();
        jdbc.update("INSERT INTO permissions (user_id, host_id, level) VALUES (?, ?, \'VIEW\')", user.getId(), hostId);
        when(logService.follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    follows.incrementAndGet();
                    onLine = inv.getArgument(5);
                    onEnd = inv.getArgument(6);
                    return closeable;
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

    private WebSocketHttpHeaders handshakeHeaders() {
        WebSocketHttpHeaders h = new WebSocketHttpHeaders();
        h.add("Cookie", "JSESSIONID=" + jar.get("JSESSIONID") + "; XSRF-TOKEN=" + jar.get("XSRF-TOKEN"));
        return h;
    }

    private StompSession connect() throws Exception {
        WebSocketStompClient c = new WebSocketStompClient(new StandardWebSocketClient());
        c.setMessageConverter(new RawBytesConverter());
        StompHeaders connect = new StompHeaders();
        connect.add("X-XSRF-TOKEN", csrf);
        CompletableFuture<StompSession> f = c.connectAsync("ws://127.0.0.1:" + port + "/ws", handshakeHeaders(),
                connect, new StompSessionHandlerAdapter() {
                });
        return f.get(5, TimeUnit.SECONDS);
    }

    private String topic(String cid) {
        return "/topic/hosts/" + hostId + "/containers/" + cid + "/logs";
    }

    private BlockingQueue<String> subscribe(StompSession s, String destination) {
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        s.subscribe(destination, new StompFrameHandler() {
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

    private void awaitFollowing(String cid, int subscribers) {
        var target = LogStreamHandler.parse(topic(cid));
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.subscriberCount(target) >= subscribers && onLine != null);
    }

    @Test
    void subscriberReceivesLines() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("web"));
        awaitFollowing("web", 1);
        onLine.accept(line("hello"));
        onLine.accept(new LogLine(LogLine.Stream.STDERR, "oops", null));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"seq\":1").contains("\"type\":\"LINE\"")
                .contains("\"stream\":\"STDOUT\"").contains("\"line\":\"hello\"");
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"seq\":2").contains("\"stream\":\"STDERR\"").contains("oops");
        s.disconnect();
    }

    @Test
    void secondSubscriberSharesTheStreamAndGetsRecentLines() throws Exception {
        StompSession s1 = connect();
        BlockingQueue<String> q1 = subscribe(s1, topic("shared"));
        awaitFollowing("shared", 1);
        onLine.accept(line("early"));
        assertThat(q1.poll(5, TimeUnit.SECONDS)).contains("early");

        StompSession s2 = connect();
        BlockingQueue<String> q2 = subscribe(s2, topic("shared"));
        assertThat(q2.poll(5, TimeUnit.SECONDS)).contains("early");
        onLine.accept(line("later"));
        assertThat(q1.poll(5, TimeUnit.SECONDS)).contains("later");
        assertThat(q2.poll(5, TimeUnit.SECONDS)).contains("later");
        assertThat(follows.get()).isEqualTo(1);
        s1.disconnect();
        s2.disconnect();
    }

    @Test
    void followStopsOnlyAfterLastSubscriberLeaves() throws Exception {
        StompSession s1 = connect();
        StompSession s2 = connect();
        subscribe(s1, topic("refs"));
        subscribe(s2, topic("refs"));
        awaitFollowing("refs", 2);

        s1.disconnect();
        var target = LogStreamHandler.parse(topic("refs"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.subscriberCount(target) == 1);
        verify(closeable, never()).close();

        s2.disconnect();
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.subscriberCount(target) == 0);
        verify(closeable, timeout(5000).times(1)).close();
    }

    @Test
    void unsubscribeOfLastSubscriptionStopsFollowAndResubscribeRestarts() throws Exception {
        StompSession s = connect();
        var sub = s.subscribe(topic("again"), new StompSessionHandlerAdapter() {
        });
        awaitFollowing("again", 1);
        sub.unsubscribe();
        var target = LogStreamHandler.parse(topic("again"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.subscriberCount(target) == 0);
        verify(closeable, timeout(5000).atLeastOnce()).close();

        subscribe(s, topic("again"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> follows.get() == 2);
        s.disconnect();
    }

    @Test
    void containerExitSendsStatusEnded() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("exits"));
        awaitFollowing("exits", 1);
        onLine.accept(line("bye"));
        onEnd.accept(null);
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("bye");
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"type\":\"STATUS\"").contains("\"status\":\"ENDED\"");
        onLine.accept(line("after end"));
        assertThat(q.poll(500, TimeUnit.MILLISECONDS)).isNull();
        s.disconnect();
    }

    @Test
    void unknownContainerSendsStatusError() throws Exception {
        when(logService.follow(any(), any(DockerEndpoint.class), eq("ghost"), anyInt(), anyBoolean(), any(), any()))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "no such container", null));
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("ghost"));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"status\":\"ERROR\"").contains("\"line\":\"NOT_FOUND\"");
        s.disconnect();
    }

    @Test
    void unknownHostIsRefusedLikeAnInvisibleOne() throws Exception {
        StompSession s = connect();
        subscribe(s, "/topic/hosts/" + UUID.randomUUID() + "/containers/web/logs");
        await().atMost(5, TimeUnit.SECONDS).until(() -> !s.isConnected());
    }

    @Test
    void longLinesAreCut() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("long"));
        awaitFollowing("long", 1);
        onLine.accept(line("x".repeat(5000)));
        String frame = q.poll(5, TimeUnit.SECONDS);
        assertThat(frame).contains("[truncated]");
        assertThat(frame.length()).isLessThan(1500);
        s.disconnect();
    }

    @Test
    void unauthenticatedHandshakeIsRefused() {
        WebSocketStompClient c = new WebSocketStompClient(new StandardWebSocketClient());
        assertThatThrownBy(() -> c.connectAsync("ws://127.0.0.1:" + port + "/ws", new WebSocketHttpHeaders(),
                new StompHeaders(), new StompSessionHandlerAdapter() {
                }).get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
    }

    @Test
    void malformedLogDestinationsAreRefused() throws Exception {
        for (String bad : new String[]{
                "/topic/hosts/not-a-uuid/containers/web/logs",
                "/topic/hosts/" + hostId + "/containers/../logs",
                "/topic/hosts/" + hostId + "/containers/web/logs/extra",
                "/topic/hosts/" + hostId + "/containers/web"}) {
            StompSession s = connect();
            subscribe(s, bad);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !s.isConnected());
        }
        verify(logService, never()).follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any());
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

    /** Every value of the frontend TailOption list (logStream.ts). */
    @ParameterizedTest
    @CsvSource({"100, 100", "200, 200", "500, 500", "1000, 1000", "all, -1"})
    void tailHeaderIsPassedToDocker(String header, int tail) throws Exception {
        StompSession s = connect();
        subscribe(s, topic("tail" + header), "tail", header);
        await().atMost(5, TimeUnit.SECONDS).until(() -> follows.get() == 1);
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("tail" + header), eq(tail), eq(false), any(), any());
        s.disconnect();
    }

    @Test
    void defaultTailComesFromProperties() throws Exception {
        StompSession s = connect();
        subscribe(s, topic("deftail"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> follows.get() == 1);
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("deftail"), eq(200), eq(false), any(), any());
        s.disconnect();
    }

    @Test
    void invalidOptionsAreRefusedWithoutFollow() throws Exception {
        for (String[] bad : new String[][]{{"tail", "50"}, {"tail", "-1"}, {"tail", "abc"}, {"timestamps", "yes"}}) {
            StompSession s = connect();
            subscribe(s, topic("badopt"), bad);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !s.isConnected());
        }
        verify(logService, never()).follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any());
    }

    @Test
    void timestampsAreOnlyInFramesWhenRequested() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("ts"), "timestamps", "true");
        awaitFollowing("ts", 1);
        verify(logService).follow(any(), any(DockerEndpoint.class), eq("ts"), eq(200), eq(true), any(), any());
        onLine.accept(new LogLine(LogLine.Stream.STDOUT, "stamped", Instant.parse("2026-01-02T03:04:05.123Z")));
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"timestamp\":\"2026-01-02T03:04:05.123Z\"");
        s.disconnect();

        // Root cause of a rare failure here (shipr-bq7o): onLine still held the first stream's consumer, so
        // awaitFollowing("nots") returned before the second follow started and "plain" went to the closed first stream.
        onLine = null;
        StompSession plain = connect();
        BlockingQueue<String> pq = subscribe(plain, topic("nots"));
        awaitFollowing("nots", 1);
        onLine.accept(line("plain"));
        assertThat(pq.poll(5, TimeUnit.SECONDS)).doesNotContain("timestamp");
        plain.disconnect();
    }

    @Test
    void sameOptionsShareOneFollowDifferentOptionsGetOwn() throws Exception {
        StompSession a = connect();
        StompSession b = connect();
        StompSession c = connect();
        subscribe(a, topic("opts"), "tail", "100");
        subscribe(b, topic("opts"), "tail", "100");
        var target = LogStreamHandler.parse(topic("opts"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.subscriberCount(target) == 2);
        // the follow starts on a virtual thread, so wait for it; the assert then proves b joined a's stream
        await().atMost(5, TimeUnit.SECONDS).until(() -> follows.get() >= 1);
        assertThat(follows.get()).isEqualTo(1);
        subscribe(c, topic("opts"), "tail", "100", "timestamps", "true");
        await().atMost(5, TimeUnit.SECONDS).until(() -> follows.get() == 2);
        assertThat(handler.activeStreams()).isEqualTo(2);

        a.disconnect();
        b.disconnect();
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.subscriberCount(target) == 1);
        verify(closeable, timeout(5000).times(1)).close();
        // timeout() returns as soon as the count hits 1, so also assert strictly that c's stream was not closed early
        verify(closeable, times(1)).close();
        c.disconnect();
        await().atMost(5, TimeUnit.SECONDS).until(() -> handler.activeStreams() == 0);
        verify(closeable, timeout(5000).times(2)).close();
    }

    private static List<String> drain(BlockingQueue<String> q) throws InterruptedException {
        List<String> out = new ArrayList<>();
        String f;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline && (f = q.poll(1500, TimeUnit.MILLISECONDS)) != null) {
            out.add(f);
        }
        return out;
    }

    @Test
    void allAboveTheCapDeliversTheNewestLinesWithAMarker() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("bigall"), "tail", "all");
        awaitFollowing("bigall", 1);
        for (int i = 0; i < 6000; i++) {
            onLine.accept(line("l" + i));
        }
        List<String> frames = drain(q);
        assertThat(frames).hasSize(5001);
        assertThat(frames.get(0)).contains("1000 older lines skipped");
        assertThat(frames.get(1)).contains("\"line\":\"l1000\"");
        assertThat(frames.get(5000)).contains("\"line\":\"l5999\"");
        s.disconnect();
    }

    @Test
    void allThatEndsDuringTheReplaySendsTheLinesBeforeStatus() throws Exception {
        StompSession s = connect();
        BlockingQueue<String> q = subscribe(s, topic("shortall"), "tail", "all");
        awaitFollowing("shortall", 1);
        onLine.accept(line("only"));
        onEnd.accept(null);
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("only");
        assertThat(q.poll(5, TimeUnit.SECONDS)).contains("\"status\":\"ENDED\"");
        s.disconnect();
    }

    @Test
    void followOfARestartedContainerDeliversTheNewestLinesOfItsReplay() throws Exception {
        List<String> frames = linesOfDirectStream(d -> {
            d.lines().accept(line("old"));
            d.end().accept(null);
            DirectStream next = d.rejoin().get();
            for (int i = 0; i < 300; i++) { // more than the tail of 100 plus the rate limit of 5
                next.lines().accept(line("new" + i));
            }
            next.end().accept(null);
        });
        assertThat(frames).contains("new0", "new150", "new299").doesNotContain("[195 lines skipped: rate limit]");
    }

    /** No Spring here: nothing but the handler itself can release the held lines. */
    @Test
    void heldReplayIsReleasedWithoutTheApplicationScheduler() throws Exception {
        ContainerLogService logs = mock(ContainerLogService.class);
        DockerHostRepository hostRepository = mock(DockerHostRepository.class);
        StompFrameSender sender = mock(StompFrameSender.class);
        MutableClock clock = new MutableClock(Instant.ofEpochMilli(1_000_000_000L));
        LogStreamHandler direct = new LogStreamHandler(logs, hostRepository, mock(HostEndpointResolver.class), sender,
                new LogStreamProperties(200, 500, 8192, 5, Duration.ofSeconds(5)), clock, mock(StreamViewers.class));
        Map<String, Consumer<LogLine>> sinks = new java.util.concurrent.ConcurrentHashMap<>();
        when(hostRepository.findById(any())).thenReturn(Optional.of(mock(DockerHost.class)));
        when(logs.follow(any(), any(), any(), anyInt(), anyBoolean(), any(), any())).thenAnswer(inv -> {
            sinks.put(inv.getArgument(2), inv.getArgument(5));
            return mock(Closeable.class);
        });
        // a failing run must not end the later ones
        org.mockito.Mockito.doThrow(new IllegalStateException("broker gone")).when(sender)
                .send(eq("s"), eq("broken"), any(), any());
        var all = new LogStreamHandler.Options(-1, false);
        UUID host = UUID.randomUUID();
        for (String cid : new String[]{"broken", "quiet"}) {
            direct.subscribe(new LogStreamHandler.Target(host, cid), all, "viewer", "s", cid);
            await().atMost(5, TimeUnit.SECONDS).until(() -> sinks.containsKey(cid));
            sinks.get(cid).accept(line("held " + cid));
            clock.advance(Duration.ofSeconds(1));
            verify(sender, timeout(5000)).send(eq("s"), eq(cid), any(), any());
        }
    }

    /** A handler of its own with a tiny rate limit and a clock that only moves when the test says so. */
    private static List<String> linesOfDirectStream(Consumer<DirectStream> script) throws Exception {
        ContainerLogService logs = mock(ContainerLogService.class);
        DockerHostRepository hostRepository = mock(DockerHostRepository.class);
        StompFrameSender sender = mock(StompFrameSender.class);
        MutableClock clock = new MutableClock(Instant.ofEpochMilli(1_000_000_000L));
        LogStreamHandler direct = new LogStreamHandler(logs, hostRepository, mock(HostEndpointResolver.class), sender,
                new LogStreamProperties(200, 500, 8192, 5, Duration.ofSeconds(5)), clock, mock(StreamViewers.class));
        BlockingQueue<DirectStream> opened = new LinkedBlockingQueue<>();
        var target = new LogStreamHandler.Target(UUID.randomUUID(), "web");
        var options = new LogStreamHandler.Options(100, false);
        AtomicInteger viewers = new AtomicInteger();
        java.util.function.Supplier<DirectStream> rejoin = () -> {
            int n = viewers.incrementAndGet();
            direct.subscribe(target, options, "viewer", "s" + n, "a");
            try {
                return opened.poll(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        when(hostRepository.findById(any())).thenReturn(Optional.of(mock(DockerHost.class)));
        java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<DirectStream>> again =
                new java.util.concurrent.atomic.AtomicReference<>(rejoin);
        when(logs.follow(any(), any(), any(), anyInt(), anyBoolean(), any(), any())).thenAnswer(inv -> {
            opened.add(new DirectStream(inv.getArgument(5), inv.getArgument(6), clock, again.get()));
            return mock(Closeable.class);
        });
        when(logs.follow(any(), any(), any(), anyInt(), any(Instant.class), anyBoolean(), any(), any())).thenAnswer(inv -> {
            opened.add(new DirectStream(inv.getArgument(6), inv.getArgument(7), clock, again.get()));
            return mock(Closeable.class);
        });
        script.accept(rejoin.get());
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sender, atLeastOnce()).send(eq("s1"), eq("a"), any(), payload.capture());
        return payload.getAllValues().stream().map(p -> (LogStreamMessage) p)
                .map(m -> m.type() == LogStreamMessage.Type.STATUS ? "STATUS " + m.status() : m.line()).toList();
    }

    private record DirectStream(Consumer<LogLine> lines, Consumer<Throwable> end, MutableClock clock,
                                java.util.function.Supplier<DirectStream> rejoin) {
    }

    @Test
    void streamEndingRightAfterDroppingSendsTheMarkerBeforeStatus() throws Exception {
        List<String> frames = linesOfDirectStream(d -> {
            d.clock().advance(Duration.ofSeconds(6)); // past the replayed backlog
            for (int i = 0; i < 20; i++) {
                d.lines().accept(line("spam" + i));
            }
            d.end().accept(null);
        });
        assertThat(frames).containsExactly("spam0", "spam1", "spam2", "spam3", "spam4",
                "[15 lines skipped: rate limit]", "STATUS ENDED");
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
