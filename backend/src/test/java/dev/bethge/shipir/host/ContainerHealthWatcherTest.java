package dev.bethge.shipir.host;

import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.DockerEventService;
import dev.bethge.shipir.docker.dto.DockerEventDto;
import dev.bethge.shipir.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Unit test with stubbed Docker events: classification, dedupe window, deployment lookup, per-host workers. */
class ContainerHealthWatcherTest {

    private static final Instant T0 = Instant.parse("2026-10-24T10:00:00Z");

    private static final String SCANNER_ROLE = "vulnerability-scanner";
    private static final String SCANNER_IMAGE = "aquasec/trivy@sha256:" + "a".repeat(64);
    /** Like the real implementation: the role label alone is not enough, the image must match too. */
    private static final HelperContainers SCANNER_ONLY = (role, image) -> SCANNER_ROLE.equals(role) && SCANNER_IMAGE.equals(image);

    private final UUID hostId = UUID.randomUUID();
    private final UUID deploymentId = UUID.randomUUID();
    private final DockerHostRepository hosts = mock(DockerHostRepository.class);
    private final HostEndpointResolver endpoints = mock(HostEndpointResolver.class);
    private final ManagedDeploymentLookup managed = mock(ManagedDeploymentLookup.class);
    private final List<Object> published = new CopyOnWriteArrayList<>();
    private final MutableClock clock = new MutableClock(T0);
    private DockerHost host;
    private ContainerHealthWatcher watcher;
    private FakeEvents fake;

    @BeforeEach
    void setUp() {
        host = mock(DockerHost.class);
        when(host.getId()).thenReturn(hostId);
        when(host.getName()).thenReturn("prod");
        when(hosts.findById(hostId)).thenReturn(Optional.of(host));
        when(hosts.findAll()).thenReturn(List.of(host));
        when(endpoints.endpointOf(any())).thenReturn(new DockerEndpoint.Local("/var/run/docker.sock"));
        when(managed.managedDeploymentIds(hostId)).thenReturn(Map.of("shop", deploymentId));
        fake = new FakeEvents();
        watcher = new ContainerHealthWatcher(hosts, endpoints, fake, managed, published::add, clock,
                new ContainerWatchProperties(true, Duration.ofMinutes(1), Duration.ofMinutes(10),
                        Duration.ofMillis(10), Duration.ofMillis(50), 3, Duration.ofMinutes(5)),
                List.of(SCANNER_ONLY));
    }

    private static DockerEventDto container(String action, String id, String project, Integer exit) {
        return new DockerEventDto(DockerEventDto.Type.CONTAINER, action, id, "web-1", project, T0, exit);
    }

    private static DockerEventDto kill(String id, String signal) {
        return new DockerEventDto(DockerEventDto.Type.CONTAINER, "kill", id, "web-1", null, T0, null, signal);
    }

    private static DockerEventDto labelled(String action, String role, String image) {
        return new DockerEventDto(DockerEventDto.Type.CONTAINER, action, "scan1", "trivy", null, T0, "die".equals(action) ? 1 : null,
                null, role, image);
    }

    @Test
    void theRealScannerDyingOrUnhealthyRaisesNoEvent() {
        watcher.handle(hostId, labelled("die", SCANNER_ROLE, SCANNER_IMAGE));
        watcher.handle(hostId, labelled("health_status: unhealthy", SCANNER_ROLE, SCANNER_IMAGE));
        assertThat(published).isEmpty();
        watcher.handle(hostId, container("die", "c1", null, 1));
        assertThat(published).hasSize(1);
    }

    @Test
    void aForeignImageCarryingTheScannerRoleLabelStillRaisesEvents() {
        watcher.handle(hostId, labelled("die", SCANNER_ROLE, "evil/app:1"));
        watcher.handle(hostId, labelled("health_status: unhealthy", SCANNER_ROLE, null));
        assertThat(published).hasSize(2);
    }

    @Test
    void aForeignRoleValueStillRaisesEvents() {
        watcher.handle(hostId, labelled("die", "something-else", SCANNER_IMAGE));
        assertThat(published).hasSize(1);
    }

    @Test
    void nonTerminatingSignalDoesNotSuppressLaterCrash() {
        watcher.handle(hostId, kill("c1", "1")); // docker kill -s HUP: reload, the process lives on
        watcher.handle(hostId, kill("c1", "10")); // USR1
        watcher.handle(hostId, container("die", "c1", null, 137));
        assertThat(published).hasSize(1);
        assertThat(watcher.pendingKills()).isZero();
    }

    @Test
    void killWithoutSignalIsIgnoredAndDoesNotSuppress() {
        watcher.handle(hostId, kill("c1", null));
        watcher.handle(hostId, container("die", "c1", null, 137));
        assertThat(published).hasSize(1);
        assertThat(watcher.pendingKills()).isZero();
    }

    @Test
    void terminatingSignalsSuppress() {
        for (String signal : List.of("2", "3", "9", "15")) {
            watcher.handle(hostId, kill("c" + signal, signal));
            watcher.handle(hostId, container("die", "c" + signal, null, 137));
        }
        assertThat(published).isEmpty();
    }

    @Test
    void syncEvictsExpiredKillsAndKillsOfRemovedHosts() {
        UUID gone = UUID.randomUUID();
        watcher.handle(gone, kill("x", "9"));
        watcher.handle(hostId, kill("old", "9"));
        clock.advance(Duration.ofMinutes(4));
        watcher.handle(hostId, kill("fresh", "9"));
        clock.advance(Duration.ofMinutes(2)); // "old" and "x" are now 6 minutes old, "fresh" 2
        assertThat(watcher.pendingKills()).isEqualTo(3);
        watcher.sync();
        watcher.shutdown();
        assertThat(watcher.pendingKills()).isEqualTo(1); // only the fresh kill of a known host
    }

    @Test
    void deletedHostDropsItsPendingKills() {
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 1);
        watcher.handle(hostId, kill("c1", "9"));
        when(hosts.findAll()).thenReturn(List.of());
        watcher.sync();
        assertThat(watcher.pendingKills()).isZero();
    }

    @Test
    void nonZeroExitIsReportedAsCrashWithContainerAndHost() {
        watcher.handle(hostId, container("die", "c1", null, 1));
        assertThat(published).singleElement().isInstanceOfSatisfying(ContainerProblemEvent.class, e -> {
            assertThat(e.kind()).isEqualTo(ContainerProblemEvent.Kind.CRASHED);
            assertThat(e.hostId()).isEqualTo(hostId);
            assertThat(e.hostName()).isEqualTo("prod");
            assertThat(e.containerId()).isEqualTo("c1");
            assertThat(e.containerName()).isEqualTo("web-1");
            assertThat(e.exitCode()).isEqualTo(1);
            assertThat(e.deploymentId()).isNull();
            assertThat(e.occurredAt()).isEqualTo(T0);
        });
    }

    @Test
    void cleanExitSigtermAndOtherEventsAreIgnored() {
        watcher.handle(hostId, container("die", "c1", null, 0));
        watcher.handle(hostId, container("die", "c1", null, ContainerHealthWatcher.SIGTERM_EXIT));
        watcher.handle(hostId, container("die", "c1", null, null));
        watcher.handle(hostId, container("start", "c1", null, null));
        watcher.handle(hostId, container("health_status: healthy", "c1", null, null));
        watcher.handle(hostId, new DockerEventDto(DockerEventDto.Type.IMAGE, "die", "i", null, null, T0, 1));
        assertThat(published).isEmpty();
    }

    @Test
    void dieAfterKillEventOfSameContainerIsNotReported() {
        watcher.handle(hostId, kill("c1", "15"));
        watcher.handle(hostId, container("die", "c1", null, 137));
        assertThat(published).isEmpty();
    }

    @Test
    void killOfOtherContainerOrExpiredKillDoesNotSuppressCrash() {
        watcher.handle(hostId, kill("c2", "15"));
        watcher.handle(hostId, container("die", "c1", null, 137));
        assertThat(published).hasSize(1);

        watcher.handle(hostId, kill("c3", "9"));
        clock.advance(Duration.ofMinutes(6));
        watcher.handle(hostId, container("die", "c3", null, 137));
        assertThat(published).hasSize(2);
    }

    @Test
    void killSuppressesOnlyTheNextDie() {
        watcher.handle(hostId, kill("c1", "15"));
        watcher.handle(hostId, container("die", "c1", null, 137));
        clock.advance(Duration.ofMinutes(11)); // past the dedupe window
        watcher.handle(hostId, container("die", "c1", null, 137)); // later crash without a kill
        assertThat(published).hasSize(1);
    }

    @Test
    void unhealthyIsReported() {
        watcher.handle(hostId, container("health_status: unhealthy", "c1", null, null));
        assertThat(published).singleElement().isInstanceOfSatisfying(ContainerProblemEvent.class, e -> {
            assertThat(e.kind()).isEqualTo(ContainerProblemEvent.Kind.UNHEALTHY);
            assertThat(e.exitCode()).isNull();
        });
    }

    @Test
    void repeatedCrashWithinWindowIsReportedOnceAndAgainAfterIt() {
        watcher.handle(hostId, container("die", "c1", null, 1));
        clock.advance(Duration.ofMinutes(5));
        watcher.handle(hostId, container("die", "c1", null, 1));
        assertThat(published).hasSize(1);

        watcher.handle(hostId, container("die", "c2", null, 1)); // other container
        watcher.handle(hostId, container("health_status: unhealthy", "c1", null, null)); // other kind
        assertThat(published).hasSize(3);

        clock.advance(Duration.ofMinutes(6));
        watcher.handle(hostId, container("die", "c1", null, 1));
        assertThat(published).hasSize(4);
    }

    @Test
    void crashesReachingTheThresholdWithinTheWindowAreReportedOnceAsRestartLoopWithCount() {
        watcher.handle(hostId, container("die", "c1", null, 1));
        clock.advance(Duration.ofMinutes(1));
        watcher.handle(hostId, container("die", "c1", null, 1));
        assertThat(published).hasSize(1);
        assertThat(((ContainerProblemEvent) published.get(0)).restartCount()).isNull();

        clock.advance(Duration.ofMinutes(1));
        watcher.handle(hostId, container("die", "c1", null, 1)); // 3rd crash: threshold
        assertThat(published).hasSize(2);
        ContainerProblemEvent loop = (ContainerProblemEvent) published.get(1);
        assertThat(loop.kind()).isEqualTo(ContainerProblemEvent.Kind.CRASHED);
        assertThat(loop.restartCount()).isEqualTo(3);
        assertThat(loop.restartWindow()).isEqualTo(Duration.ofMinutes(5));

        clock.advance(Duration.ofSeconds(30));
        watcher.handle(hostId, container("die", "c1", null, 1)); // no spam: still inside the dedupe window
        watcher.handle(hostId, container("die", "c1", null, 1));
        assertThat(published).hasSize(2);
    }

    @Test
    void crashesSpreadBeyondTheLoopWindowAreNoRestartLoop() {
        for (int i = 0; i < 4; i++) {
            watcher.handle(hostId, container("die", "c1", null, 1));
            clock.advance(Duration.ofMinutes(6)); // older than the 5 minute loop window each time
        }
        assertThat(published).allSatisfy(e -> assertThat(((ContainerProblemEvent) e).restartCount()).isNull());
    }

    @Test
    void restartLoopIsCountedPerContainerAndFiresAgainInTheNextDedupeWindow() {
        watcher.handle(hostId, container("die", "c1", null, 1));
        watcher.handle(hostId, container("die", "c2", null, 1));
        watcher.handle(hostId, container("die", "c1", null, 1));
        watcher.handle(hostId, container("die", "c2", null, 1));
        assertThat(published).hasSize(2); // 2 crashes each: below threshold

        clock.advance(Duration.ofMinutes(11));
        for (int i = 0; i < 3; i++) {
            watcher.handle(hostId, container("die", "c1", null, 1));
        }
        assertThat(published).hasSize(4); // first crash normal, third one the loop report
        assertThat(((ContainerProblemEvent) published.get(3)).restartCount()).isEqualTo(3);
    }

    @Test
    void thresholdZeroDisablesRestartLoopDetection() {
        watcher = new ContainerHealthWatcher(hosts, endpoints, fake, managed, published::add, clock,
                new ContainerWatchProperties(true, Duration.ofMinutes(1), Duration.ofMinutes(10),
                        Duration.ofMillis(10), Duration.ofMillis(50), 0, Duration.ofMinutes(5)), List.of(SCANNER_ONLY));
        for (int i = 0; i < 5; i++) {
            watcher.handle(hostId, container("die", "c1", null, 1));
        }
        assertThat(published).singleElement().satisfies(e -> assertThat(((ContainerProblemEvent) e).restartCount()).isNull());
    }

    @Test
    void containerOfManagedProjectCarriesDeployment() {
        watcher.handle(hostId, container("die", "c1", "shop", 2));
        watcher.handle(hostId, container("die", "c2", "unmanaged", 2));
        assertThat(published).hasSize(2);
        assertThat(((ContainerProblemEvent) published.get(0)).deploymentId()).isEqualTo(deploymentId);
        assertThat(((ContainerProblemEvent) published.get(0)).deploymentName()).isEqualTo("shop");
        assertThat(((ContainerProblemEvent) published.get(1)).deploymentId()).isNull();
    }

    @Test
    void syncStartsOneStreamPerHostAndForwardsEvents() {
        watcher.sync();
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 1);
        fake.opened.get(0).accept(container("die", "c9", null, 3));
        assertThat(published).hasSize(1);
        watcher.shutdown();
    }

    @Test
    void droppedStreamIsReopenedAndUnreachableHostIsRetried() {
        fake.failFirst = 1;
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 1);
        fake.ends.get(0).accept(null);
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 2);
        watcher.shutdown();
    }

    @Test
    void aDieReplayedAfterAReconnectIsReportedOnce() {
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 1);
        fake.ends.get(0).accept(null);
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 2);
        assertThat(fake.sinces.get(1)).isEmpty();
        fake.opened.get(1).accept(container("die", "c1", null, 1)); // replayed from the gap
        assertThat(published).singleElement().isInstanceOfSatisfying(ContainerProblemEvent.class,
                e -> assertThat(e.kind()).isEqualTo(ContainerProblemEvent.Kind.CRASHED));
        watcher.shutdown();
    }

    @Test
    void aDieDeliveredBeforeTheDropIsNotReportedAgainWhenReplayed() {
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 1);
        fake.opened.get(0).accept(container("die", "c1", null, 1));
        assertThat(published).hasSize(1);
        fake.ends.get(0).accept(null);
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 2);
        assertThat(fake.sinces.get(1)).contains(T0);
        fake.opened.get(1).accept(container("die", "c1", null, 1));
        assertThat(published).hasSize(1);
        watcher.shutdown();
    }

    @Test
    void deletedHostWorkerIsStopped() {
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.opened.size() == 1);
        when(hosts.findAll()).thenReturn(List.of());
        watcher.sync();
        await().atMost(5, SECONDS).until(() -> fake.closed.get() >= 1);
    }

    private static final class FakeEvents implements DockerEventService {
        final List<Consumer<DockerEventDto>> opened = new CopyOnWriteArrayList<>();
        final List<Consumer<Throwable>> ends = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger closed = new java.util.concurrent.atomic.AtomicInteger();
        final List<java.util.Optional<java.time.Instant>> sinces = new CopyOnWriteArrayList<>();
        volatile int failFirst;

        @Override
        public Closeable stream(UUID hostId, DockerEndpoint endpoint, Consumer<DockerEventDto> onEvent) {
            return stream(hostId, endpoint, onEvent, e -> { });
        }

        @Override
        public Closeable stream(UUID hostId, DockerEndpoint endpoint, Consumer<DockerEventDto> onEvent,
                                Consumer<Throwable> onEnd) {
            return stream(hostId, endpoint, null, onEvent, onEnd);
        }

        @Override
        public synchronized Closeable stream(UUID hostId, DockerEndpoint endpoint, java.time.Instant since,
                                             Consumer<DockerEventDto> onEvent, Consumer<Throwable> onEnd) {
            sinces.add(java.util.Optional.ofNullable(since));
            if (failFirst-- > 0) {
                throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null);
            }
            opened.add(onEvent);
            ends.add(onEnd);
            return closed::incrementAndGet;
        }
    }

}
