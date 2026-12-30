package dev.bethge.shipir.streaming;

import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.dto.LogLine;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.Closeable;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Frame identity of the container log (shipr-miho.14): every frame carries the {@code epoch} of its stream. A stream
 * that was released (last viewer gone) restarts at seq 1 with a new epoch, so a client that stayed on the old seq
 * can tell a new stream from a replay.
 */
class LogStreamEpochTest {

    private final ContainerLogService logs = mock(ContainerLogService.class);
    private final DockerHostRepository hosts = mock(DockerHostRepository.class);
    private final StompFrameSender sender = mock(StompFrameSender.class);
    private final LogStreamHandler handler = new LogStreamHandler(logs, hosts, mock(HostEndpointResolver.class), sender,
            new LogStreamProperties(200, 500, 8192, 1000, Duration.ofSeconds(5)), Clock.systemUTC(), mock(StreamViewers.class));
    private final List<Consumer<LogLine>> lineSinks = new CopyOnWriteArrayList<>();
    private final List<Consumer<Throwable>> endSinks = new CopyOnWriteArrayList<>();
    private final LogStreamHandler.Target target = new LogStreamHandler.Target(UUID.randomUUID(), "web");
    private final LogStreamHandler.Options options = new LogStreamHandler.Options(100, false);

    private void mockFollow() throws Exception {
        when(hosts.findById(any())).thenReturn(Optional.of(mock(DockerHost.class)));
        when(logs.follow(any(), any(), any(), anyInt(), anyBoolean(), any(), any())).thenAnswer(inv -> {
            lineSinks.add(inv.getArgument(5));
            endSinks.add(inv.getArgument(6));
            return mock(Closeable.class);
        });
        when(logs.follow(any(), any(), any(), anyInt(), any(java.time.Instant.class), anyBoolean(), any(), any())).thenAnswer(inv -> {
            lineSinks.add(inv.getArgument(6));
            endSinks.add(inv.getArgument(7));
            return mock(Closeable.class);
        });
    }

    private List<LogStreamMessage> framesTo(String session, String sub) {
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sender, atLeastOnce()).send(eq(session), eq(sub), any(), payload.capture());
        List<LogStreamMessage> all = new ArrayList<>();
        payload.getAllValues().forEach(p -> all.add((LogStreamMessage) p));
        return all;
    }

    private static LogLine out(String text) {
        return new LogLine(LogLine.Stream.STDOUT, text, null);
    }

    @Test
    void resubscribingAfterTheLastViewerLeftStartsANewEpochAtSeqOne() throws Exception {
        mockFollow();
        handler.subscribe(target, options, "alice", "s1", "a");
        await().atMost(5, TimeUnit.SECONDS).until(() -> lineSinks.size() == 1);
        lineSinks.get(0).accept(out("first"));
        handler.unsubscribe("s1", null); // socket dropped: the stream is released

        handler.subscribe(target, options, "alice", "s2", "b"); // reconnect
        await().atMost(5, TimeUnit.SECONDS).until(() -> lineSinks.size() == 2);
        lineSinks.get(1).accept(out("again"));

        LogStreamMessage before = framesTo("s1", "a").get(0);
        LogStreamMessage after = framesTo("s2", "b").get(0);
        assertThat(before.epoch()).isNotBlank();
        assertThat(after.epoch()).isNotBlank().isNotEqualTo(before.epoch());
        assertThat(after.seq()).isEqualTo(1);
    }

    @Test
    void viewersOfOneStreamShareTheEpochAndAReplayKeepsIt() throws Exception {
        mockFollow();
        handler.subscribe(target, options, "alice", "s1", "a");
        await().atMost(5, TimeUnit.SECONDS).until(() -> lineSinks.size() == 1);
        lineSinks.get(0).accept(out("one"));
        handler.subscribe(target, options, "bob", "s2", "b"); // joins, gets the buffered line

        assertThat(framesTo("s2", "b").get(0).epoch()).isEqualTo(framesTo("s1", "a").get(0).epoch());
    }

    @Test
    void anEndedStreamReplacedWhileViewersStayKeepsItsEpochBecauseSeqGoesOn() throws Exception {
        mockFollow();
        handler.subscribe(target, options, "alice", "s1", "a");
        await().atMost(5, TimeUnit.SECONDS).until(() -> lineSinks.size() == 1);
        lineSinks.get(0).accept(out("one"));
        endSinks.get(0).accept(null); // container stopped, alice stays
        handler.subscribe(target, options, "bob", "s2", "b"); // restarted container: fresh follow, seq continues
        await().atMost(5, TimeUnit.SECONDS).until(() -> lineSinks.size() == 2);
        lineSinks.get(1).accept(out("after restart"));

        // the replay of the replacement follow is held until it goes quiet
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(framesTo("s1", "a")).hasSizeGreaterThanOrEqualTo(3));
        List<LogStreamMessage> alice = framesTo("s1", "a");
        assertThat(alice).extracting(LogStreamMessage::epoch).containsOnly(alice.get(0).epoch());
        assertThat(alice.get(alice.size() - 1).seq()).isGreaterThan(alice.get(0).seq());
    }
}
