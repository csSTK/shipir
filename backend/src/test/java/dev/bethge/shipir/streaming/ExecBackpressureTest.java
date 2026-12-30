package dev.bethge.shipir.streaming;

import dev.bethge.shipir.audit.AuditService;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ExecHandle;
import dev.bethge.shipir.docker.client.ExecService;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import dev.bethge.shipir.host.ManagedDeploymentLookup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The thread that reads an exec and waits for a client that is behind: what lets it go again. */
class ExecBackpressureTest {

    /** Room for one output frame of {@link #CHUNK}, not for two. */
    private static final int MAX_PENDING = 1024;
    private static final byte[] CHUNK = new byte[600];

    private static final class MutableClock extends Clock {
        Instant now = Instant.now();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private enum End {
        UNSUBSCRIBE((t, id) -> t.handler.detach("ws", "sub")),
        DISCONNECT((t, id) -> t.handler.detach("ws", null)),
        GRANT_REMOVED((t, id) -> t.handler.revalidate("alice", (host, deployment) -> false)),
        ADMIN_LOST((t, id) -> t.handler.endAdminConsoles("alice")),
        SESSIONS_REVOKED((t, id) -> t.handler.endRevoked("alice", null)),
        HOST_DELETED((t, id) -> t.handler.revokeHost(t.hostId)),
        LOGOUT((t, id) -> t.handler.endForHttpSession("h")),
        OTHER_USER_SIGNS_IN((t, id) -> t.handler.endForOtherUsers("h", "bob")),
        IDLE_TIMEOUT((t, id) -> {
            t.clock.now = t.clock.now.plus(Duration.ofMinutes(16));
            t.handler.sweep();
        });

        final BiConsumer<ExecBackpressureTest, String> action;

        End(BiConsumer<ExecBackpressureTest, String> action) {
            this.action = action;
        }
    }

    private final ExecService exec = mock(ExecService.class);
    private final ExecHandle handle = mock(ExecHandle.class);
    private final MutableClock clock = new MutableClock();
    private final UUID hostId = UUID.randomUUID();
    private final AtomicInteger delivered = new AtomicInteger();
    private ExecSessionHandler handler;
    private String consoleId;
    private Thread producer;
    private volatile boolean stop;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void producerIsHeldBack() {
        DockerHostRepository hosts = mock(DockerHostRepository.class);
        SessionRegistry registry = mock(SessionRegistry.class);
        StreamAccess access = mock(StreamAccess.class);
        when(hosts.findById(any())).thenReturn(Optional.of(mock(DockerHost.class)));
        when(access.roleOf("alice")).thenReturn(Optional.of(Role.ADMIN));
        when(registry.getSessionInformation("h")).thenReturn(new SessionInformation("alice", "h", new java.util.Date()));
        when(exec.open(any(), any(), anyString(), anyList(), anyInt(), anyInt(), any(), any())).thenReturn(handle);
        handler = new ExecSessionHandler(exec, hosts, mock(HostEndpointResolver.class), mock(UserRepository.class),
                access, mock(ContainerService.class), mock(ManagedDeploymentLookup.class), mock(StompFrameSender.class),
                mock(AuditService.class),
                new ExecProperties(Duration.ofMinutes(15), 5, 1024, 1024, Duration.ofSeconds(10), false, MAX_PENDING),
                JsonMapper.builder().build(), clock, registry);
        consoleId = handler.start(hostId, "c1", null, null, null, "alice", Role.ADMIN, "h");
        assertThat(handler.attach("alice", consoleId, "ws", "sub")).isTrue();
        ArgumentCaptor<Consumer<byte[]>> output = ArgumentCaptor.forClass(Consumer.class);
        verify(exec).open(any(), any(), anyString(), anyList(), anyInt(), anyInt(), output.capture(), any());
        producer = Thread.ofPlatform().daemon().start(() -> {
            while (!stop) {
                output.getValue().accept(CHUNK);
                delivered.incrementAndGet();
            }
        });
        awaitHeldBack();
        assertThat(delivered).hasValue(1);
    }

    @AfterEach
    void stopProducer() {
        stop = true;
        handler.releaseProducers();
    }

    @ParameterizedTest
    @EnumSource(End.class)
    void theEndOfTheConsoleWakesTheProducer(End end) throws Exception {
        end.action.accept(this, consoleId);

        // the woken producer finds the console gone: it keeps returning at once
        await().atMost(Duration.ofSeconds(5)).until(() -> delivered.get() > 100);
        verify(handle).close();
    }

    @Test
    void shutdownWakesTheProducer() {
        handler.releaseProducers();

        await().atMost(Duration.ofSeconds(5)).until(() -> delivered.get() > 100);
    }

    @Test
    void onlyAFrameOfThisConsoleWrittenToItsOwnSocketMakesRoom() throws Exception {
        WebSocketSession own = socket("ws");
        WebSocketSession foreign = socket("other");

        handler.observeWrites(foreign).sendMessage(frame("/topic/exec/" + consoleId, "{}"));
        handler.observeWrites(own).sendMessage(frame("/topic/exec/unknown", "{}"));
        handler.observeWrites(own).sendMessage(
                frame("/topic/deployments/1", "\ndestination:/topic/exec/" + consoleId + "\n"));
        Thread.sleep(200);
        assertThat(delivered).hasValue(1);

        handler.observeWrites(own).sendMessage(frame("/topic/exec/" + consoleId, "{}"));

        await().atMost(Duration.ofSeconds(5)).until(() -> delivered.get() == 2);
        awaitHeldBack();
        assertThat(delivered).hasValue(2);
    }

    private void awaitHeldBack() {
        await().atMost(Duration.ofSeconds(5))
                .until(() -> delivered.get() > 0 && producer.getState() == Thread.State.WAITING);
    }

    private static WebSocketSession socket(String id) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        return session;
    }

    private static TextMessage frame(String destination, String body) {
        return new TextMessage("MESSAGE\ndestination:" + destination + "\nsubscription:sub\n\n" + body + "\0");
    }
}
