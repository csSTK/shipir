package dev.bethge.shipir.streaming;

import dev.bethge.shipir.common.stream.RunStatus;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.broker.OrderedMessageChannelDecorator;
import org.springframework.messaging.support.ExecutorSubscribableChannel;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Subscribing to a run the server does not know (restart, eviction) and to one that has not started yet. */
class ComposeOutputStreamUnknownRunTest {

    private final List<String> frames = new ArrayList<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    private final ComposeOutputStreamService service = service();

    private ComposeOutputStreamService service() {
        ExecutorSubscribableChannel channel = new ExecutorSubscribableChannel();
        OrderedMessageChannelDecorator.configureInterceptor(channel, true);
        channel.subscribe(m -> frames.add(new String((byte[]) m.getPayload(), StandardCharsets.UTF_8)));
        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        return new ComposeOutputStreamService(channel, JsonMapper.builder().build(),
                new StreamProperties(100, Duration.ofMinutes(10), 10), clock);
    }

    private void register(String runId) {
        service.registerRun(runId, UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    void unknownRunGetsOneTerminalFrameAndLeavesNoStreamBehind() {
        service.subscribe("lost", "root", "s1", "a");

        assertThat(frames).singleElement().asString().contains("\"type\":\"UNAVAILABLE\"");
        assertThat(service.subscriberCount("lost")).isZero();
        // nothing stayed behind that a later run of the same id would feed
        var sink = service.start("lost");
        sink.accept("later");
        assertThat(frames).hasSize(1);
    }

    @Test
    void evictedRunCountsAsUnknown() {
        register("old");
        service.start("old").accept("one");
        service.complete("old", RunStatus.DONE);
        now.set(now.get().plus(Duration.ofMinutes(11)));
        register("next");
        service.start("next");

        service.subscribe("old", "root", "s1", "a");

        assertThat(frames).singleElement().asString().contains("\"type\":\"UNAVAILABLE\"");
        assertThat(service.targetOf("old")).isEmpty();
    }

    @Test
    void subscriptionBetweenRegisterAndStartReceivesAllLines() {
        register("run");
        service.subscribe("run", "root", "s1", "a");
        register("other");
        service.start("other"); // another run starting must not forget the pending one

        var sink = service.start("run");
        sink.accept("one");
        sink.accept("two");
        service.complete("run", RunStatus.DONE);

        assertThat(frames).hasSize(3);
        assertThat(frames.get(0)).contains("\"seq\":1").contains("one");
        assertThat(frames.get(1)).contains("\"seq\":2").contains("two");
        assertThat(frames.get(2)).contains("\"status\":\"DONE\"");
    }

    @Test
    void startingAnotherRunKeepsTheTargetOfARegisteredRun() {
        register("pending");
        register("other");
        service.start("other");

        assertThat(service.targetOf("pending")).isPresent();
    }
}
