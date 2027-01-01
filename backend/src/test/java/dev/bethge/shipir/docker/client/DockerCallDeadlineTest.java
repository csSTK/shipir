package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.DockerProperties;
import dev.bethge.shipir.docker.dto.ContainerCreateSpec;
import dev.bethge.shipir.docker.dto.DockerEventDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Deadlines against a fake daemon on a Unix socket (the transport that ignores socket timeouts) and on TCP.
 * No Docker needed.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DockerCallDeadlineTest {

    /** Generous for the calls that must succeed on a loaded machine; every timed-out call costs this long. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration LONG = Duration.ofSeconds(20);

    private final UUID hostId = UUID.randomUUID();
    private final List<SocketChannel> accepted = new CopyOnWriteArrayList<>();
    /** One entry per request, {@code connection -> path}, in arrival order. */
    private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();
    private final CountDownLatch releaseVersion = new CountDownLatch(1);
    private volatile Duration diskUsageDelay;
    /** How long the fake daemon takes for removals, container create and container list; null = never answers. */
    private volatile Duration slowDelay = Duration.ZERO;
    private ServerSocketChannel server;
    private Path socket;
    private DockerEndpoint endpoint;
    private DockerHostConnectionManager manager;
    private DockerCallSupport calls;

    private record Request(SocketChannel channel, String line, CountDownLatch closed) {
    }

    private void start(boolean tcp) throws IOException {
        if (tcp) {
            server = ServerSocketChannel.open();
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            endpoint = new DockerEndpoint.Tcp("127.0.0.1",
                    ((InetSocketAddress) server.getLocalAddress()).getPort(), null);
        } else {
            socket = Files.createTempFile("shipir", ".sock");
            Files.delete(socket);
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.bind(UnixDomainSocketAddress.of(socket));
            endpoint = new DockerEndpoint.Local("unix://" + socket);
        }
        manager = new DockerHostConnectionManager(new DockerProperties("unix:///unused.sock",
                Duration.ofSeconds(1), READ_TIMEOUT, Duration.ofSeconds(10)));
        calls = new DockerCallSupport(manager);
        ServerSocketChannel listening = server;
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    SocketChannel c = listening.accept();
                    accepted.add(c);
                    Thread.ofVirtual().start(() -> serve(c));
                }
            } catch (IOException ignored) {
                // server closed
            }
        });
    }

    /** Reads requests until the client closes the connection, which {@link Request#closed} then records. */
    private void serve(SocketChannel channel) {
        ByteBuffer buffer = ByteBuffer.allocate(8192);
        CountDownLatch closed = new CountDownLatch(1);
        try {
            StringBuilder request = new StringBuilder();
            while (channel.read(buffer) != -1) {
                request.append(StandardCharsets.US_ASCII.decode(buffer.flip()));
                buffer.clear();
                if (!request.toString().contains("\r\n\r\n")) continue;
                String line = request.substring(0, request.indexOf("\r\n"));
                request.setLength(0);
                // headers of the open responses go out first, so a chunk the test sends cannot overtake them
                if (line.contains("/events") || line.contains("/archive")) {
                    send(channel, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n");
                }
                requests.add(new Request(channel, line, closed));
                Thread.ofVirtual().start(() -> answer(channel, line));
            }
        } catch (IOException ignored) {
            // the client reset the connection
        }
        closed.countDown();
    }

    /** {@code /info} never answers; {@code /events} and the archive stay open for the test to feed. */
    private void answer(SocketChannel channel, String line) {
        try {
            if (line.contains("/_ping")) {
                send(channel, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK");
            } else if (line.contains("/version")) {
                releaseVersion.await();
                json(channel, "{\"Version\":\"1.2.3\"}");
            } else if (line.startsWith("DELETE ") && line.contains("/images/")) {
                slow();
                json(channel, "[]");
            } else if (line.startsWith("DELETE ")) {
                slow();
                send(channel, "HTTP/1.1 204 No Content\r\n\r\n");
            } else if (line.startsWith("GET ") && line.contains("/images/") && line.contains("/json")) {
                json(channel, "{\"Id\":\"sha256:abc\",\"Config\":{}}");
            } else if (line.startsWith("GET ") && line.contains("/containers/json")) {
                slow();
                json(channel, "[]");
            } else if (line.startsWith("GET ") && line.contains("/containers/c1/json")) {
                json(channel, "{\"Id\":\"c1\",\"Image\":\"sha256:abc\"}");
            } else if (line.startsWith("POST ") && line.contains("/containers/create")) {
                slow();
                json(channel, "{\"Id\":\"c1\",\"Warnings\":[]}");
            } else if (line.contains("/system/df") && diskUsageDelay != null) {
                Thread.sleep(diskUsageDelay);
                json(channel, "{\"LayersSize\":7}");
            }
        } catch (IOException | InterruptedException ignored) {
            // the test is over or the client gave up
        }
    }

    private void slow() throws InterruptedException {
        Duration delay = slowDelay;
        if (delay == null) {
            new CountDownLatch(1).await(); // never answers; the client gives up
        } else {
            Thread.sleep(delay);
        }
    }

    private static void json(SocketChannel channel, String body) throws IOException {
        send(channel, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
                + "\r\n\r\n" + body);
    }

    private static void chunk(SocketChannel channel, String data) throws IOException {
        send(channel, Integer.toHexString(data.length()) + "\r\n" + data + "\r\n");
    }

    private static void send(SocketChannel channel, String text) throws IOException {
        ByteBuffer out = ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
        while (out.hasRemaining()) channel.write(out);
    }

    private Request awaitRequest(String path) throws InterruptedException {
        while (true) {
            Request request = requests.poll(5, TimeUnit.SECONDS);
            assertThat(request).as("request " + path).isNotNull();
            if (request.line().contains(path)) return request;
        }
    }

    private void timeOutOneCall() {
        assertThatThrownBy(() -> calls.call(hostId, endpoint, client -> client.infoCmd().exec()))
                .isInstanceOfSatisfying(DockerConnectionException.class,
                        e -> assertThat(e.getCode()).isEqualTo(DockerErrorCode.TIMEOUT));
    }

    private static void event(SocketChannel channel, String id) throws IOException {
        chunk(channel, "{\"Type\":\"container\",\"Action\":\"start\",\"Actor\":{\"ID\":\"" + id
                + "\",\"Attributes\":{}},\"time\":1,\"timeNano\":1}\n");
    }

    @AfterEach
    void stop() throws IOException {
        releaseVersion.countDown();
        for (SocketChannel c : accepted) c.close();
        if (server != null) server.close();
        if (socket != null) Files.deleteIfExists(socket);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void openEventStreamKeepsDeliveringAfterAnotherCallTimedOut(boolean tcp) throws Exception {
        start(tcp);
        BlockingQueue<DockerEventDto> events = new LinkedBlockingQueue<>();
        try (Closeable stream = new DockerEventServiceImpl(manager).stream(hostId, endpoint, events::add)) {
            SocketChannel channel = awaitRequest("/events").channel();
            event(channel, "before");
            assertThat(events.poll(5, TimeUnit.SECONDS)).extracting(DockerEventDto::id).isEqualTo("before");

            // the TCP transport ends a stream that stays silent for the read timeout, so events keep coming meanwhile
            CompletableFuture<Void> timedOut = CompletableFuture.runAsync(this::timeOutOneCall);
            while (!timedOut.isDone()) {
                event(channel, "during");
                Thread.sleep(50);
            }
            timedOut.join();

            event(channel, "after");
            DockerEventDto next;
            do {
                next = events.poll(5, TimeUnit.SECONDS);
            } while (next != null && next.id().equals("during"));
            assertThat(next).isNotNull().extracting(DockerEventDto::id).isEqualTo("after");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void openDownloadKeepsDeliveringAfterALaterCallTimedOut(boolean tcp) throws Exception {
        start(tcp);
        // a finished call first, so a reused client is what the download and the next call would share
        calls.call(hostId, endpoint, client -> client.pingCmd().exec());
        try (InputStream download = new ContainerFileServiceImpl(manager, new ContainerDirectoryExecLister(manager))
                .download(hostId, endpoint, "c1", "/tmp", 1024)) {
            SocketChannel channel = awaitRequest("/archive").channel();
            chunk(channel, "ab");
            assertThat(download.readNBytes(2)).asString().isEqualTo("ab");

            timeOutOneCall();

            chunk(channel, "cd");
            assertThat(download.readNBytes(2)).asString().isEqualTo("cd");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closingAHalfReadDownloadReturnsPromptlyAndClosesItsConnection(boolean tcp) throws Exception {
        start(tcp);
        InputStream download = new ContainerFileServiceImpl(manager, new ContainerDirectoryExecLister(manager))
                .download(hostId, endpoint, "c1", "/tmp", 1024);
        Request archive = awaitRequest("/archive");
        chunk(archive.channel(), "ab");
        assertThat(download.readNBytes(2)).asString().isEqualTo("ab");

        CompletableFuture.runAsync(() -> {
            try {
                download.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }).get(5, TimeUnit.SECONDS);

        assertThat(archive.closed().await(5, TimeUnit.SECONDS)).as("connection closed").isTrue();
    }

    @Test
    void aStalledDownloadFailsAfterTheReadTimeoutAndClosesItsConnection() throws Exception {
        start(true);
        Request archive;
        try (InputStream download = new ContainerFileServiceImpl(manager, new ContainerDirectoryExecLister(manager))
                .download(hostId, endpoint, "c1", "/tmp", 1024)) {
            archive = awaitRequest("/archive");
            chunk(archive.channel(), "ab");
            assertThat(download.readNBytes(2)).asString().isEqualTo("ab");

            CompletableFuture<Integer> next = CompletableFuture.supplyAsync(() -> {
                try {
                    return download.read();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            assertThatThrownBy(() -> next.get(READ_TIMEOUT.multipliedBy(3).toMillis(), TimeUnit.MILLISECONDS))
                    .hasCauseInstanceOf(UncheckedIOException.class);
        }

        assertThat(archive.closed().await(5, TimeUnit.SECONDS)).as("connection closed").isTrue();
    }

    @Test
    void aSlowButSteadyDownloadMayTakeLongerThanTheReadTimeout() throws Exception {
        start(true);
        try (InputStream download = new ContainerFileServiceImpl(manager, new ContainerDirectoryExecLister(manager))
                .download(hostId, endpoint, "c1", "/tmp", 1024)) {
            SocketChannel channel = awaitRequest("/archive").channel();
            for (int i = 0; i < 5; i++) {
                Thread.sleep(READ_TIMEOUT.dividedBy(4));
                chunk(channel, "ab");
                assertThat(download.readNBytes(2)).asString().isEqualTo("ab");
            }
            chunk(channel, "");
            assertThat(download.read()).isEqualTo(-1);
        }
    }

    @Test
    void aDownloadNeverBorrowsAPooledCallClient() throws Exception {
        start(false);
        DockerClient[] pooled = new DockerClient[1];
        calls.call(hostId, endpoint, client -> pooled[0] = client);
        try (InputStream download = new ContainerFileServiceImpl(manager, new ContainerDirectoryExecLister(manager))
                .download(hostId, endpoint, "c1", "/tmp", 1024)) {
            SocketChannel channel = awaitRequest("/archive").channel();
            chunk(channel, "ab");
            chunk(channel, "");
            assertThat(download.readAllBytes()).asString().isEqualTo("ab");
        }

        assertThat((Object) calls.call(hostId, endpoint, client -> client)).isSameAs(pooled[0]);
    }

    @Test
    void anotherCallInFlightIsNotDisturbedByATimeout() throws Exception {
        start(false);
        CompletableFuture<String> slow = CompletableFuture.supplyAsync(() ->
                calls.call(hostId, endpoint, LONG, client -> client.versionCmd().exec().getVersion()));
        awaitRequest("/version");

        timeOutOneCall();
        releaseVersion.countDown();

        assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo("1.2.3");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedTimeoutsFreeTheirThreadAndConnection(boolean tcp) throws Exception {
        start(tcp);
        int timeouts = 3;
        CountDownLatch ended = new CountDownLatch(timeouts);

        for (int i = 0; i < timeouts; i++) {
            assertThatThrownBy(() -> calls.call(hostId, endpoint, client -> {
                try {
                    return client.infoCmd().exec();
                } finally {
                    ended.countDown();
                }
            })).isInstanceOfSatisfying(DockerConnectionException.class,
                    e -> assertThat(e.getCode()).isEqualTo(DockerErrorCode.TIMEOUT));
        }

        for (int i = 0; i < timeouts; i++) {
            assertThat(awaitRequest("/info").closed().await(5, TimeUnit.SECONDS)).as("connection %s closed", i).isTrue();
        }
        assertThat(ended.await(5, TimeUnit.SECONDS)).as("call threads ended: %s left", ended.getCount()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void diskUsageHasItsOwnLongerDeadline(boolean tcp) throws Exception {
        start(tcp);
        diskUsageDelay = READ_TIMEOUT.plusMillis(500);

        assertThat(new DockerSystemServiceImpl(manager).diskUsage(hostId, endpoint).images().totalSize()).isEqualTo(7);
    }

    @Test
    void evictClosesTheStreamsTheCallsInFlightAndTheIdleConnections() throws Exception {
        start(false);
        calls.call(hostId, endpoint, client -> client.pingCmd().exec());
        Request idle = awaitRequest("/_ping");
        new DockerEventServiceImpl(manager).stream(hostId, endpoint, event -> { });
        Request stream = awaitRequest("/events");
        CompletableFuture<Object> inFlight = CompletableFuture.supplyAsync(() ->
                calls.call(hostId, endpoint, LONG, client -> client.infoCmd().exec()));
        Request hanging = awaitRequest("/info");

        manager.evict(hostId);

        assertThat(idle.closed().await(5, TimeUnit.SECONDS)).as("idle").isTrue();
        assertThat(stream.closed().await(5, TimeUnit.SECONDS)).as("stream").isTrue();
        assertThat(hanging.closed().await(5, TimeUnit.SECONDS)).as("in flight").isTrue();
        assertThatThrownBy(() -> inFlight.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(DockerConnectionException.class);
    }

    private static final Duration PAST_READ_TIMEOUT = READ_TIMEOUT.plusMillis(700);

    private static ContainerCreateSpec createSpec() {
        return new ContainerCreateSpec("web", "img:1", List.of(), java.util.Map.of(), List.of(), List.of(), List.of(),
                null, false, false, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void imageRemovalMayOutlastTheReadTimeout(boolean tcp) throws Exception {
        start(tcp);
        slowDelay = PAST_READ_TIMEOUT;

        new ImageServiceImpl(manager).removeImage(hostId, endpoint, "img1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void volumeRemovalMayOutlastTheReadTimeout(boolean tcp) throws Exception {
        start(tcp);
        slowDelay = PAST_READ_TIMEOUT;

        new VolumeServiceImpl(manager).removeVolume(hostId, endpoint, "vol1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void containerRemovalMayOutlastTheReadTimeout(boolean tcp) throws Exception {
        start(tcp);
        slowDelay = PAST_READ_TIMEOUT;

        new ContainerServiceImpl(manager).removeContainer(hostId, endpoint, "c1", false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void containerCreateMayOutlastTheReadTimeout(boolean tcp) throws Exception {
        start(tcp);
        slowDelay = PAST_READ_TIMEOUT;

        assertThat(new ContainerServiceImpl(manager).createContainer(hostId, endpoint, createSpec()).id()).isEqualTo("c1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPlainReadStillFailsAtTheReadTimeout(boolean tcp) throws Exception {
        start(tcp);
        slowDelay = PAST_READ_TIMEOUT;

        long started = System.nanoTime();
        assertThatThrownBy(() -> calls.call(hostId, endpoint, client -> client.listContainersCmd().exec()))
                .isInstanceOfSatisfying(DockerConnectionException.class,
                        e -> assertThat(e.getCode()).isEqualTo(DockerErrorCode.TIMEOUT));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(PAST_READ_TIMEOUT.plusMillis(500));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRemovalThatNeverAnswersStillTimesOutAfterTheExtra(boolean tcp) throws Exception {
        start(tcp);
        slowDelay = null;
        Duration extra = Duration.ofSeconds(1);

        long started = System.nanoTime();
        assertThatThrownBy(() -> calls.call(hostId, endpoint, extra, client -> {
            client.removeVolumeCmd("vol1").exec();
            return null;
        })).isInstanceOfSatisfying(DockerConnectionException.class,
                e -> assertThat(e.getCode()).isEqualTo(DockerErrorCode.TIMEOUT));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(READ_TIMEOUT.plus(extra).minusMillis(100));
    }

    @Test
    void theExtraDeadlinesStayBelowNginxsDefaultProxyReadTimeout() {
        Duration defaultReadTimeout = Duration.ofSeconds(10); // DockerProperties default
        Duration nginxProxyReadTimeout = Duration.ofSeconds(60);

        assertThat(defaultReadTimeout.plus(DockerCallSupport.REMOVE_EXTRA)).isGreaterThan(Duration.ofSeconds(15))
                .isLessThan(nginxProxyReadTimeout);
        assertThat(defaultReadTimeout.plus(DockerCallSupport.CREATE_EXTRA)).isGreaterThan(Duration.ofSeconds(15))
                .isLessThan(nginxProxyReadTimeout);
    }
}
