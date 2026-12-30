package dev.bethge.shipir.proxy;

import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.DockerEventService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.DockerEventDto;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.compose.DeploymentRunCompletedEvent;
import dev.bethge.shipir.host.ContainerRecreatedEvent;
import dev.bethge.shipir.host.HostEndpointResolver;
import dev.bethge.shipir.host.ManagedDeploymentLookup;
import dev.bethge.shipir.MutableClock;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the reconciler attaches, ignores and survives; Docker and the repositories are stubbed, the drain runs inline. */
class ProxyRouteReconcilerTest {

    private static final UUID HOST = UUID.randomUUID();
    private static final DockerEndpoint ENDPOINT = new DockerEndpoint.Local("unix:///var/run/docker.sock");

    private final DockerHostRepository hosts = mock(DockerHostRepository.class);
    private final HostEndpointResolver endpoints = mock(HostEndpointResolver.class);
    private final ProxyInstanceRepository instances = mock(ProxyInstanceRepository.class);
    private final ProxyRouteRepository routes = mock(ProxyRouteRepository.class);
    private final ProxySyncService sync = mock(ProxySyncService.class);
    private final NetworkService networks = mock(NetworkService.class);
    private final ContainerService containers = mock(ContainerService.class);
    private final ManagedDeploymentLookup managed = mock(ManagedDeploymentLookup.class);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private ProxyRouteReconciler reconciler;
    private final List<String> order = new ArrayList<>();
    /** Retries the reconciler asked for; run by hand so no test waits. */
    private final List<Retry> retries = new ArrayList<>();

    private record Retry(Duration delay, Runnable task) {
    }

    private void retry(int index) {
        retries.get(index).task().run();
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        reconciler = new ProxyRouteReconciler(hosts, endpoints, mock(DockerEventService.class), instances, routes, sync,
                networks, containers, managed, Runnable::run, clock, Duration.ofSeconds(30),
                (delay, task) -> retries.add(new Retry(delay, task)));
        DockerHost host = mock(DockerHost.class);
        when(hosts.findById(HOST)).thenReturn(Optional.of(host));
        when(endpoints.endpointOf(host)).thenReturn(ENDPOINT);
        when(instances.findByHostId(HOST)).thenReturn(Optional.of(
                ProxyInstance.create(HOST, ProxyType.CADDY, "ops@example.com", CertMode.ACME_HTTP)));
        when(routes.findByHostId(HOST)).thenReturn(List.of(route("web")));
        when(sync.exclusive(any(), any())).thenAnswer(inv -> {
            order.add("lock");
            return ((Supplier<Object>) inv.getArgument(1)).get();
        });
    }

    private static ProxyRoute route(String container) {
        return ProxyRoute.create(HOST, container + ".example.com", List.of(), container, 80, BackendScheme.HTTP, null,
                null, CertMode.ACME_HTTP, null, true, Map.of(), Map.of());
    }

    private static DockerEventDto start(String name, String id, String project) {
        return new DockerEventDto(DockerEventDto.Type.CONTAINER, "start", id, name, project, Instant.now());
    }

    @Test
    void startOfARoutedContainerAttachesItToTheProxyNetwork() {
        AtomicBoolean asSystem = new AtomicBoolean();
        doAnswer(inv -> {
            asSystem.set(SystemScope.active());
            return null;
        }).when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");

        reconciler.handle(HOST, start("web", "c1", "myapp"));

        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
        assertThat(asSystem).as("runs as the system, not a user").isTrue();
        assertThat(order).as("under the per-host proxy lock").containsExactly("lock");
    }

    @Test
    void nonRoutedContainersAndOtherEventsAreIgnored() {
        reconciler.handle(HOST, start("db", "c2", "myapp"));
        reconciler.handle(HOST, new DockerEventDto(DockerEventDto.Type.CONTAINER, "die", "c1", "web", null, Instant.now()));
        reconciler.handle(HOST, new DockerEventDto(DockerEventDto.Type.NETWORK, "start", "n1", "web", null, Instant.now()));

        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
        verify(sync, never()).sync(any());
    }

    @Test
    void repeatedEventsAttachEachTimeThroughTheIdempotentCallAndNeverFail() {
        reconciler.handle(HOST, start("web", "c1", null));
        reconciler.handle(HOST, start("web", "c1", null));

        // connectContainer is idempotent by contract (already connected = no-op), so a repeat is harmless
        verify(networks, times(2)).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    @Test
    void nothingHappensWithoutAManagedProxy() {
        when(instances.findByHostId(HOST)).thenReturn(Optional.empty());

        reconciler.handle(HOST, start("web", "c1", null));
        reconciler.requestFullPass(HOST);

        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
        verify(containers, never()).listContainers(any(), any());
    }

    @Test
    void aFailureIsSwallowedAndTheNextEventStillWorks() {
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "secret-detail token=abc", null))
                .doThrow(new IllegalStateException("password=hunter2"))
                .doNothing()
                .when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");

        reconciler.handle(HOST, start("web", "c1", null));
        reconciler.handle(HOST, start("web", "c1", null));
        reconciler.handle(HOST, start("web", "c1", null));

        verify(networks, times(3)).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    @Test
    void aVanishedContainerOrMissingProxyNetworkIsSkipped() {
        doThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "no such network", null))
                .when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");

        reconciler.handle(HOST, start("web", "c1", null));

        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    @Test
    void fullPassAttachesEveryRoutedContainerButNotTheProxyItself() {
        when(routes.findByHostId(HOST)).thenReturn(List.of(route("web"), route("api")));
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                container("w", "web", null), container("a", "api", null), container("d", "db", null),
                container("p", "web", "shipir-proxy")));

        reconciler.requestFullPass(HOST);

        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "w");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "a");
        verify(networks, never()).connectContainer(eq(HOST), any(), anyString(), eq("d"));
        verify(networks, never()).connectContainer(eq(HOST), any(), anyString(), eq("p"));
    }

    @Test
    void dockerBeingDownDuringAFullPassDoesNotThrow() {
        when(containers.listContainers(HOST, ENDPOINT))
                .thenThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null));

        reconciler.requestFullPass(HOST);

        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
    }

    @Test
    void startOfTheProxyItselfSyncsItsConfigAgainAndAFailureStaysContained() {
        doThrow(new ProxyException(org.springframework.http.HttpStatus.BAD_GATEWAY, "PROXY_SYNC_FAILED", "boom"))
                .when(sync).sync(HOST);

        reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", "shipir-proxy"));

        verify(sync).sync(HOST);
        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
    }

    @Test
    void proxyStartEventsWithinTheWindowSyncOnceAndOneAfterItSyncsAgain() {
        for (int i = 0; i < 10; i++) {
            reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", "shipir-proxy"));
            clock.advance(Duration.ofSeconds(2));
        }
        verify(sync, times(1)).sync(HOST);

        clock.advance(Duration.ofSeconds(30));
        reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", "shipir-proxy"));
        verify(sync, times(2)).sync(HOST);
    }

    @Test
    void failuresAreLoggedWithoutMessagesOrSecrets() {
        Logger logger = (Logger) LoggerFactory.getLogger(ProxyRouteReconciler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "secret-detail token=abc", null))
                    .doThrow(new IllegalStateException("password=hunter2"))
                    .when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
            reconciler.handle(HOST, start("web", "c1", null));
            reconciler.handle(HOST, start("web", "c1", null));
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).isNotEmpty();
        String output = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", String::concat);
        assertThat(output).doesNotContain("hunter2", "token=abc", "secret-detail")
                .contains("UNREACHABLE", "IllegalStateException");
        assertThat(appender.list).allMatch(e -> e.getThrowableProxy() == null);
    }

    @Test
    void anEventStormCollapsesIntoOnePassWhileADrainIsRunning() {
        List<Runnable> queued = new ArrayList<>();
        ProxyRouteReconciler deferred = new ProxyRouteReconciler(hosts, endpoints, mock(DockerEventService.class),
                instances, routes, sync, networks, containers, managed, queued::add, clock, Duration.ofSeconds(30),
                (delay, task) -> retries.add(new Retry(delay, task)));

        for (int i = 0; i < 50; i++) {
            deferred.handle(HOST, start("web", "c1", null));
        }

        assertThat(queued).as("one drain per host").hasSize(1);
        queued.get(0).run();
        verify(networks, times(1)).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    private static final UUID DEPLOYMENT = UUID.randomUUID();

    private ProxyRoute boundRoute(String container, String containerId, UUID deployment) {
        ProxyRoute r = route(container);
        r.setContainerId(containerId);
        r.setDeploymentId(deployment);
        when(routes.findByHostId(HOST)).thenReturn(List.of(r));
        return r;
    }

    @Test
    void aForeignContainerTakingTheNameOfABoundRouteIsNotAttachedAndTheRouteIsRenderedAgainWithoutIt() {
        ProxyRoute r = boundRoute("web", "c1", null);

        reconciler.handle(HOST, start("web", "c9", "other-project"));
        reconciler.handle(HOST, start("web", "c8", null));

        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
        assertThat(r.getContainerId()).as("not rebound by a start event").isEqualTo("c1");
        verify(sync, times(2)).sync(HOST); // re-rendered: the route is detached now
    }

    @Test
    void theBoundContainerStartingAgainIsAttached() {
        boundRoute("web", "c1", null);

        reconciler.handle(HOST, start("web", "c1", null));

        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    @Test
    void aLegacyRouteIsBoundOnceToTheContainerHoldingTheNameAndAnotherOneAfterThatIsRefused() {
        ProxyRoute legacy = route("web");
        when(routes.findByHostId(HOST)).thenReturn(List.of(legacy));
        when(managed.managedDeploymentIds(HOST)).thenReturn(Map.of("myapp", DEPLOYMENT));

        reconciler.handle(HOST, start("web", "c1", "myapp"));
        reconciler.handle(HOST, start("web", "c9", "evil"));

        assertThat(legacy.getContainerId()).isEqualTo("c1");
        assertThat(legacy.getDeploymentId()).isEqualTo(DEPLOYMENT);
        verify(routes).saveAll(any());
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
        verify(networks, never()).connectContainer(eq(HOST), any(), anyString(), eq("c9"));
    }

    @Test
    void aFullPassBindsALegacyRouteAndLeavesAGoneContainersRouteDetachedWithoutAttachingAnotherOne() {
        ProxyRoute legacy = route("web");
        ProxyRoute gone = route("api");
        gone.setContainerId("a1");
        when(routes.findByHostId(HOST)).thenReturn(List.of(legacy, gone));
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                container("w1", "web", null), container("a2", "api", null)));

        reconciler.requestFullPass(HOST);

        assertThat(legacy.getContainerId()).isEqualTo("w1");
        assertThat(gone.getContainerId()).isEqualTo("a1");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "w1");
        verify(networks, never()).connectContainer(eq(HOST), any(), anyString(), eq("a2"));
        verify(sync).sync(HOST);
    }

    @Test
    void aComposeRunOfTheOwningDeploymentRebindsTheRouteToTheRecreatedContainerAndKeepsItWorking() {
        ProxyRoute r = boundRoute("web", "c1", DEPLOYMENT);
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                container("c2", "web", "myapp"), container("x", "web2", "myapp")));

        reconciler.handle(HOST, start("web", "c2", "myapp")); // docker's start event arrives first, route not rebound yet
        reconciler.onDeploymentRun(new DeploymentRunCompletedEvent(HOST, DEPLOYMENT, "myapp"));

        assertThat(r.getContainerId()).isEqualTo("c2");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c2");
        verify(routes).saveAll(any());
        verify(sync, atLeastOnce()).sync(HOST); // rendered again
    }

    @Test
    void aComposeRunDoesNotRebindToAContainerOfAnotherProjectOrARouteOfAnotherDeployment() {
        ProxyRoute own = route("web");
        own.setContainerId("c1");
        own.setDeploymentId(DEPLOYMENT);
        ProxyRoute foreignDeployment = route("api");
        foreignDeployment.setContainerId("a1");
        foreignDeployment.setDeploymentId(UUID.randomUUID());
        when(routes.findByHostId(HOST)).thenReturn(List.of(own, foreignDeployment));
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                container("evil", "web", "evil-project"), container("a2", "api", "myapp")));

        reconciler.onDeploymentRun(new DeploymentRunCompletedEvent(HOST, DEPLOYMENT, "myapp"));

        assertThat(own.getContainerId()).isEqualTo("c1");
        assertThat(foreignDeployment.getContainerId()).isEqualTo("a1");
        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
    }

    @Test
    void aContainerRecreateByShipirRebindsTheRouteToTheNewIdAndAttachesIt() {
        ProxyRoute r = boundRoute("web", "old", null);

        reconciler.onContainerRecreated(new ContainerRecreatedEvent(HOST, "old", "new"));

        assertThat(r.getContainerId()).isEqualTo("new");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "new");
        verify(sync, atLeastOnce()).sync(HOST);
    }

    @Test
    void theProxyIsRecognisedByItsRecordedIdAndNotByLabelsOnceTheIdIsKnown() {
        ProxyInstance instance = ProxyInstance.create(HOST, ProxyType.CADDY, "ops@example.com", CertMode.ACME_HTTP);
        instance.setContainerId("p1");
        when(instances.findByHostId(HOST)).thenReturn(Optional.of(instance));

        // an unrelated image carrying the proxy's compose labels is an ordinary container
        reconciler.handle(HOST, start("web", "c1", "shipir-proxy"));
        verify(sync, never()).sync(HOST);
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");

        // the recorded container is the proxy, whatever its labels say
        reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", null));
        verify(sync).sync(HOST);
    }

    private static DockerConnectionException unreachable() {
        return new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null);
    }

    /** A bound route read afresh on every pass, as from the database: only {@code saveAll} changes what is stored. */
    private List<ProxyRoute> freshlyReadRoute(String containerId) {
        List<ProxyRoute> read = new ArrayList<>();
        AtomicReference<String> stored = new AtomicReference<>(containerId);
        when(routes.findByHostId(HOST)).thenAnswer(inv -> {
            ProxyRoute r = route("web");
            r.bind(stored.get(), DEPLOYMENT);
            read.add(r);
            return List.of(r);
        });
        when(routes.saveAll(any())).thenAnswer(inv -> {
            Iterable<ProxyRoute> saved = inv.getArgument(0);
            saved.forEach(r -> stored.set(r.getContainerId()));
            return List.of();
        });
        return read;
    }

    private void deploymentRan() {
        reconciler.onDeploymentRun(new DeploymentRunCompletedEvent(HOST, DEPLOYMENT, "myapp"));
    }

    private void managedDeployment() {
        when(managed.managedDeploymentIds(HOST)).thenReturn(Map.of("myapp", DEPLOYMENT));
    }

    @Test
    void aFailedListingAfterADeploymentRunIsRetriedAndTheRouteFollowsTheRecreatedContainer() {
        ProxyRoute r = boundRoute("web", "c1", DEPLOYMENT);
        managedDeployment();
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable())
                .thenReturn(List.of(container("c2", "web", "myapp")));

        deploymentRan();
        assertThat(retries).hasSize(1);
        retry(0);

        assertThat(r.getContainerId()).isEqualTo("c2");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c2");
        verify(sync).sync(HOST);
        assertThat(retries).as("done, nothing left to retry").hasSize(1);
    }

    @Test
    void aRetriedDeploymentRunStillDoesNotBindAForeignContainerWithTheSameName() {
        ProxyRoute r = boundRoute("web", "c1", DEPLOYMENT);
        managedDeployment();
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable())
                .thenReturn(List.of(container("evil", "web", "other")));

        deploymentRan();
        retry(0);

        assertThat(r.getContainerId()).isEqualTo("c1");
        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
    }

    @Test
    void aRetriedRunIsDroppedWhenTheProjectNameBelongsToAnotherDeploymentByThen() {
        ProxyRoute r = boundRoute("web", "c1", DEPLOYMENT);
        when(managed.managedDeploymentIds(HOST)).thenReturn(Map.of("myapp", UUID.randomUUID()));
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable())
                .thenReturn(List.of(container("c2", "web", "myapp")));

        deploymentRan();
        retry(0);

        assertThat(r.getContainerId()).isEqualTo("c1");
        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
    }

    @Test
    void rebindsCollectedInAFailedPassAreNotLost() {
        List<ProxyRoute> read = freshlyReadRoute("old");
        List<Runnable> queued = new ArrayList<>();
        ProxyRouteReconciler deferred = new ProxyRouteReconciler(hosts, endpoints, mock(DockerEventService.class),
                instances, routes, sync, networks, containers, managed, queued::add, clock, Duration.ofSeconds(30),
                (delay, task) -> retries.add(new Retry(delay, task)));
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable())
                .thenReturn(List.of(container("new", "web", null)));

        deferred.onContainerRecreated(new ContainerRecreatedEvent(HOST, "old", "new"));
        deferred.requestFullPass(HOST);
        queued.removeFirst().run();
        verify(routes, never()).saveAll(any());
        retry(0);
        queued.removeFirst().run();

        assertThat(read.getLast().getContainerId()).isEqualTo("new");
        verify(routes).saveAll(any());
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "new");
    }

    @Test
    void retriesSlowDownForAHostThatStaysUnreachableAndOnlyOneIsWaiting() {
        boundRoute("web", "c1", DEPLOYMENT);
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable());

        deploymentRan();
        for (int i = 0; i < 12; i++) {
            assertThat(retries).as("one retry per failed attempt").hasSize(i + 1);
            retry(i);
        }

        assertThat(retries).extracting(Retry::delay).startsWith(Duration.ofSeconds(2), Duration.ofSeconds(4),
                Duration.ofSeconds(8)).endsWith(Duration.ofMinutes(5), Duration.ofMinutes(5));
    }

    @Test
    void anOrdinaryStartEventDoesNotHurryAWaitingRetry() {
        boundRoute("web", "c1", DEPLOYMENT);
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable());

        deploymentRan();
        for (int i = 0; i < 20; i++) {
            reconciler.handle(HOST, start("db", "d" + i, "myapp"));
        }

        verify(containers, times(1)).listContainers(HOST, ENDPOINT);
        assertThat(retries).hasSize(1);
    }

    @Test
    void aReconnectTakesTheWaitingWorkAtOnceAndTheOldTimerDoesNothing() {
        ProxyRoute r = boundRoute("web", "c1", DEPLOYMENT);
        managedDeployment();
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable())
                .thenReturn(List.of(container("c2", "web", "myapp")));

        deploymentRan();
        reconciler.requestFullPass(HOST);
        assertThat(r.getContainerId()).isEqualTo("c2");
        retry(0);

        verify(containers, times(2)).listContainers(HOST, ENDPOINT);
    }

    @Test
    void aNewerRecreateIsMergedWithTheWaitingOne() {
        ProxyRoute r = boundRoute("web", "a", null);
        when(routes.findByHostId(HOST)).thenThrow(new IllegalStateException("db")).thenReturn(List.of(r));

        reconciler.onContainerRecreated(new ContainerRecreatedEvent(HOST, "a", "b"));
        reconciler.onContainerRecreated(new ContainerRecreatedEvent(HOST, "b", "c"));

        assertThat(r.getContainerId()).isEqualTo("c");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c");
    }

    @Test
    void aFailedRouteSaveIsRetriedAndNothingIsAttachedBeforeItIsStored() {
        List<ProxyRoute> read = new ArrayList<>();
        when(routes.findByHostId(HOST)).thenAnswer(inv -> {
            ProxyRoute fresh = route("web");
            fresh.bind("old", null);
            read.add(fresh);
            return List.of(fresh);
        });
        when(routes.saveAll(any())).thenThrow(new IllegalStateException("db")).thenReturn(List.of());

        reconciler.onContainerRecreated(new ContainerRecreatedEvent(HOST, "old", "new"));
        verify(networks, never()).connectContainer(any(), any(), anyString(), anyString());
        verify(sync, never()).sync(HOST);
        retry(0);

        assertThat(read.getLast().getContainerId()).isEqualTo("new");
        verify(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "new");
        verify(sync).sync(HOST);
    }

    @Test
    void aFailedConfigSyncAfterARebindIsRetried() {
        freshlyReadRoute("old");
        doThrow(new IllegalStateException("boom")).doNothing().when(sync).sync(HOST);

        reconciler.onContainerRecreated(new ContainerRecreatedEvent(HOST, "old", "new"));
        retry(0);

        verify(sync, times(2)).sync(HOST);
        assertThat(retries).hasSize(1);
    }

    @Test
    void aFailedSyncAfterAProxyStartIsRetriedEvenWithoutAnyRoute() {
        when(routes.findByHostId(HOST)).thenReturn(List.of());
        doThrow(new IllegalStateException("boom")).doNothing().when(sync).sync(HOST);

        reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", "shipir-proxy"));
        retry(0);

        verify(sync, times(2)).sync(HOST);
    }

    @Test
    void anAttachThatCouldNotReachDockerIsRetried() {
        boundRoute("web", "c1", null);
        doThrow(unreachable()).doNothing().when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");

        reconciler.handle(HOST, start("web", "c1", null));
        retry(0);

        verify(networks, times(2)).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    @Test
    void aRetriedAttachIsDroppedWhenNoRouteIsBoundToThatContainerAnyMore() {
        boundRoute("web", "c1", null);
        doThrow(unreachable()).when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
        reconciler.handle(HOST, start("web", "c1", null));
        when(routes.findByHostId(HOST)).thenReturn(List.of());

        retry(0);

        verify(networks, times(1)).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");
    }

    @Test
    void aVanishedContainerIsNotRetried() {
        doThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "gone", null))
                .when(networks).connectContainer(HOST, ENDPOINT, "shipir-proxy", "c1");

        reconciler.handle(HOST, start("web", "c1", null));

        assertThat(retries).isEmpty();
    }

    @Test
    void shutdownAndADeletedHostEndTheRetries() {
        boundRoute("web", "c1", DEPLOYMENT);
        when(containers.listContainers(HOST, ENDPOINT)).thenThrow(unreachable());
        deploymentRan();
        when(instances.findAll()).thenReturn(List.of());
        reconciler.syncWorkers();
        retry(0);
        verify(containers, times(1)).listContainers(HOST, ENDPOINT);

        deploymentRan();
        reconciler.shutdown();
        retry(1);

        verify(containers, times(2)).listContainers(HOST, ENDPOINT);
        assertThat(retries).hasSize(2);
    }

    private static ContainerDto container(String id, String name, String project) {
        return new ContainerDto(id, name, "img", "running", "Up", null, Instant.now(), List.of(), project, null);
    }

    @Test
    void aHostWhoseProxyIsGoneIsForgottenByTheWorkerCleanup() {
        reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", "shipir-proxy"));
        verify(sync).sync(HOST);
        assertThat(lastProxySyncOf()).containsKey(HOST);
        when(instances.findAll()).thenReturn(List.of());

        reconciler.syncWorkers();

        verify(sync).forget(HOST);
        assertThat(lastProxySyncOf()).as("rate-limit entry dropped with the proxy").isEmpty();
    }

    @Test
    void aDeletedHostIsForgottenByTheWorkerCleanupEvenIfItsProxyRowStillExists() {
        reconciler.handle(HOST, start("shipir-proxy-caddy-1", "p1", "shipir-proxy"));
        when(instances.findAll()).thenReturn(List.of(
                ProxyInstance.create(HOST, ProxyType.CADDY, "ops@example.com", CertMode.ACME_HTTP)));
        when(hosts.existsById(HOST)).thenReturn(false);

        reconciler.syncWorkers();

        verify(sync).forget(HOST);
        assertThat(lastProxySyncOf()).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, Instant> lastProxySyncOf() {
        return (Map<UUID, Instant>) ReflectionTestUtils.getField(reconciler, "lastProxySync");
    }

}
