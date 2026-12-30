package dev.bethge.shipir.proxy;

import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.DockerEventService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.ReconnectingEventStream;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.DockerEventDto;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import dev.bethge.shipir.host.ManagedDeploymentLookup;
import dev.bethge.shipir.host.ContainerRecreatedEvent;
import dev.bethge.shipir.compose.DeploymentRunCompletedEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Keeps published containers attached to the proxy network. Compose recreates a container on redeploy or image update
 * and the manual connection to {@code shipir-proxy} is lost; this watches the Docker events of every host that has a
 * managed proxy and re-attaches the container each route is bound to (by container id, not by name alone).
 *
 * <p>A route follows only the containers Shipir knows: a Compose run of its owning deployment (the container of that
 * project with the routed name) and Shipir's own container recreate rebind it to the new id. A legacy route without an
 * id is bound once, to the container holding the name at the first pass. Any other container that takes the name is
 * not attached and the route is shown as detached (the proxy config is rendered without it).
 *
 * <p>Triggers: a container {@code start} event (only that container is looked at, non-routed ones are ignored), every
 * (re)connect of the event stream (full pass over all routes of the host: covers startup and events missed while the
 * stream was down) and the start of the proxy's own container (the config is synced again, the volume is kept but a
 * sync is cheap and heals a lost file). Connecting is idempotent, so repeated events are no-ops.
 *
 * <p>Deliberately built on {@link ReconnectingEventStream} like {@code host/ContainerHealthWatcher}, not on the
 * STOMP-oriented {@code streaming/DockerEventStreamService} (ref-counted by subscribers). Syncs of the proxy config
 * triggered by the proxy's own start events are limited to one per host per {@code proxy-resync-min-interval}.
 *
 * <p>Event threads never block: events only add to a per-host pending set; one drain per host runs on its own virtual
 * thread, under {@link ProxySyncService#exclusive}, so storms collapse into few passes and never overlap with a sync,
 * setup or route change. It runs as the system, not as any user. A failure (daemon down, container gone, proxy network
 * missing because the proxy was removed) is logged by class name only and never ends the stream or the drain.
 *
 * <p>Failed work is not lost: what a pass could not do (Docker or database not reachable, config not synced, container
 * not attached) is kept per host and retried with a doubling delay up to {@link #RETRY_MAX}. It is taken up earlier by
 * work that comes from Shipir itself or a reconnect, never by a mere start event (a crash-looping proxy would spin).
 * Retries end on shutdown and when the host or its proxy is gone. They live in memory only, like the events.
 */
@Component
@ConditionalOnProperty(name = "shipir.proxy.reconcile.enabled", matchIfMissing = true)
class ProxyRouteReconciler {

    private static final Logger log = LoggerFactory.getLogger(ProxyRouteReconciler.class);
    private static final Duration RECONNECT_INITIAL = Duration.ofSeconds(2);
    private static final Duration RECONNECT_MAX = Duration.ofSeconds(60);
    private static final Duration RETRY_INITIAL = Duration.ofSeconds(2);
    private static final Duration RETRY_MAX = Duration.ofMinutes(5);
    /** Attach failures that can pass by themselves; the others are not retried. */
    private static final Set<DockerErrorCode> TRANSIENT = Set.of(
            DockerErrorCode.UNREACHABLE, DockerErrorCode.TIMEOUT, DockerErrorCode.INVALID_RESPONSE);

    /** A container whose start was seen. */
    private record Seen(String name, String project) {
    }

    /** What is waiting to be done for one host. */
    private static final class Pending {
        final Map<String, Seen> startedById = new LinkedHashMap<>();
        /** Deployments whose compose run just finished: deployment id to Compose project. */
        final Map<UUID, String> ranDeployments = new LinkedHashMap<>();
        /** Containers recreated by Shipir: old id to new id. */
        final Map<String, String> recreated = new LinkedHashMap<>();
        /** Containers whose attach failed. */
        final Set<String> attach = new LinkedHashSet<>();
        /** The config sync failed. */
        boolean resync;
        boolean full;
        /** Failed attempts behind this work; 0 for new work. */
        int failures;

        /** New work, or a reconnect, that is worth trying the waiting work again for. */
        boolean hurriesRetry() {
            return full || !recreated.isEmpty() || !ranDeployments.isEmpty();
        }

        boolean isEmpty() {
            return !hurriesRetry() && !resync && startedById.isEmpty() && attach.isEmpty();
        }

        /** Adds {@code newer}; where both say something about the same thing, {@code newer} wins. */
        Pending merge(Pending newer) {
            startedById.putAll(newer.startedById);
            ranDeployments.putAll(newer.ranDeployments);
            recreated.putAll(newer.recreated);
            attach.addAll(newer.attach);
            resync |= newer.resync;
            full |= newer.full;
            failures = Math.max(failures, newer.failures);
            return this;
        }
    }

    /** What one pass decided; applied at the end. */
    private static final class Outcome {
        final Set<ProxyRoute> changed = new LinkedHashSet<>();
        final Set<String> attach = new LinkedHashSet<>();
        /** The proxy config must be rendered again (a route was rebound or turned detached). */
        boolean resync;
        Map<String, UUID> deployments;
    }

    private final DockerHostRepository hosts;
    private final HostEndpointResolver endpoints;
    private final DockerEventService events;
    private final ProxyInstanceRepository instances;
    private final ProxyRouteRepository routes;
    private final ProxySyncService sync;
    private final NetworkService networks;
    private final ContainerService containers;
    private final ManagedDeploymentLookup managed;
    private final Executor executor;
    private final BiConsumer<Duration, Runnable> retryDelay;
    private final Clock clock;
    private final Duration resyncMinInterval;
    private final Map<UUID, Instant> lastProxySync = new ConcurrentHashMap<>();
    private final Map<UUID, ReconnectingEventStream> workers = new ConcurrentHashMap<>();
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Set<UUID> draining = new HashSet<>();
    /** Failed work waiting for its timer; guarded by {@code pending}. */
    private final Map<UUID, Pending> retries = new HashMap<>();
    private volatile boolean stopped;

    @Autowired
    ProxyRouteReconciler(DockerHostRepository hosts, HostEndpointResolver endpoints, DockerEventService events,
                         ProxyInstanceRepository instances, ProxyRouteRepository routes, ProxySyncService sync,
                         NetworkService networks, ContainerService containers, ManagedDeploymentLookup managed,
                         @Value("${shipir.proxy.reconcile.proxy-resync-min-interval:30s}") Duration resyncMinInterval) {
        this(hosts, endpoints, events, instances, routes, sync, networks, containers, managed,
                task -> Thread.ofVirtual().name("proxy-reconcile").start(task), Clock.systemUTC(), resyncMinInterval,
                (delay, task) -> CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS,
                        later -> Thread.ofVirtual().name("proxy-reconcile-retry").start(later)).execute(task));
    }

    /** Test seam: a direct executor makes the drain run inline. */
    ProxyRouteReconciler(DockerHostRepository hosts, HostEndpointResolver endpoints, DockerEventService events,
                         ProxyInstanceRepository instances, ProxyRouteRepository routes, ProxySyncService sync,
                         NetworkService networks, ContainerService containers, ManagedDeploymentLookup managed,
                         Executor executor, Clock clock,
                         Duration resyncMinInterval, BiConsumer<Duration, Runnable> retryDelay) {
        this.retryDelay = retryDelay;
        this.hosts = hosts;
        this.endpoints = endpoints;
        this.events = events;
        this.instances = instances;
        this.routes = routes;
        this.sync = sync;
        this.networks = networks;
        this.containers = containers;
        this.managed = managed;
        this.executor = executor;
        this.clock = clock;
        this.resyncMinInterval = resyncMinInterval;
    }

    /** Starts a worker for each host that has a managed proxy and stops the others (proxy removed, host deleted). */
    @Scheduled(fixedDelayString = "${shipir.proxy.reconcile.sync-interval:60s}", initialDelay = 5000)
    void syncWorkers() {
        try {
            Set<UUID> wanted = new HashSet<>();
            SystemScope.run(() -> instances.findAll().forEach(i -> {
                if (hosts.existsById(i.getHostId())) {
                    wanted.add(i.getHostId());
                }
            }));
            for (UUID hostId : wanted) {
                workers.computeIfAbsent(hostId, id -> {
                    ReconnectingEventStream loop = watchLoop(id);
                    Thread.ofVirtual().name("proxy-reconcile-events-" + id).start(loop::run);
                    return loop;
                });
            }
            // hosts that lost their proxy or were deleted: stop the worker and drop every per-host entry, the
            // rate-limit stamp included (it is in lastProxySync even when no worker ever started for the host)
            Set<UUID> gone = new HashSet<>(workers.keySet());
            gone.addAll(lastProxySync.keySet());
            synchronized (pending) {
                gone.addAll(retries.keySet());
            }
            gone.removeAll(wanted);
            for (UUID hostId : gone) {
                ReconnectingEventStream worker = workers.remove(hostId);
                if (worker != null) {
                    worker.stop();
                }
                synchronized (pending) {
                    pending.remove(hostId);
                    retries.remove(hostId);
                }
                lastProxySync.remove(hostId);
                sync.forget(hostId);
            }
        } catch (RuntimeException e) {
            log.warn("Could not update the proxy reconcile workers: {}", e.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void shutdown() {
        stopped = true;
        synchronized (pending) {
            pending.clear();
            retries.clear();
        }
        workers.values().forEach(ReconnectingEventStream::stop);
        workers.clear();
    }

    private ReconnectingEventStream watchLoop(UUID hostId) {
        return new ReconnectingEventStream(hostId, events, RECONNECT_INITIAL, RECONNECT_MAX,
                new ReconnectingEventStream.Listener() {
                    @Override
                    public Optional<DockerEndpoint> endpoint() {
                        return hosts.findById(hostId).map(endpoints::endpointOf);
                    }

                    @Override
                    public void onEvent(DockerEventDto event) {
                        handle(hostId, event);
                    }

                    @Override
                    public void onConnected() {
                        requestFullPass(hostId);
                    }
                });
    }

    /** Queues the work one Docker event asks for; never blocks. Package-private for tests. */
    void handle(UUID hostId, DockerEventDto event) {
        if (event.type() != DockerEventDto.Type.CONTAINER || !"start".equals(event.action()) || event.id() == null) {
            return;
        }
        enqueue(hostId, p -> p.startedById.put(event.id(), new Seen(event.name(), event.composeProject())));
    }

    /**
     * A Compose run of a deployment finished (Shipir's own recreate path for compose containers): its routes follow
     * the containers of that project that now hold their names. Only queues.
     */
    @EventListener
    void onDeploymentRun(DeploymentRunCompletedEvent event) {
        enqueue(event.hostId(), p -> p.ranDeployments.put(event.deploymentId(), event.project()));
    }

    /** Shipir recreated a standalone container: the routes bound to the old id move to the new one. Only queues. */
    @EventListener
    void onContainerRecreated(ContainerRecreatedEvent event) {
        enqueue(event.hostId(), p -> p.recreated.put(event.oldContainerId(), event.newContainerId()));
    }

    void requestFullPass(UUID hostId) {
        enqueue(hostId, p -> p.full = true);
    }

    private void enqueue(UUID hostId, java.util.function.Consumer<Pending> change) {
        boolean startDrain;
        synchronized (pending) {
            if (stopped) {
                return;
            }
            change.accept(pending.computeIfAbsent(hostId, k -> new Pending()));
            startDrain = draining.add(hostId);
        }
        if (startDrain) {
            executor.execute(() -> drain(hostId));
        }
    }

    /** Keeps failed work and arms one timer per host; work already waiting is older and only gets added to. */
    private void retryLater(UUID hostId, Pending failed) {
        synchronized (pending) {
            if (stopped) {
                return;
            }
            Pending older = retries.get(hostId);
            if (older != null) {
                older.merge(failed);
                return;
            }
            retries.put(hostId, failed);
        }
        Duration delay = RETRY_INITIAL.multipliedBy(1L << Math.min(failed.failures - 1, 20));
        retryDelay.accept(delay.compareTo(RETRY_MAX) > 0 ? RETRY_MAX : delay, () -> retryNow(hostId, failed));
    }

    /** The timer: queues the waiting work ahead of anything newer, unless it was taken up earlier or forgotten. */
    private void retryNow(UUID hostId, Pending waiting) {
        boolean startDrain;
        synchronized (pending) {
            if (!retries.remove(hostId, waiting)) {
                return;
            }
            Pending newer = pending.get(hostId);
            pending.put(hostId, newer == null ? waiting : waiting.merge(newer));
            startDrain = draining.add(hostId);
        }
        if (startDrain) {
            executor.execute(() -> drain(hostId));
        }
    }

    private void drain(UUID hostId) {
        try {
            while (true) {
                Pending work;
                synchronized (pending) {
                    work = pending.remove(hostId);
                    if (work == null) {
                        draining.remove(hostId);
                        return;
                    }
                    if (work.hurriesRetry() && retries.containsKey(hostId)) {
                        work = retries.remove(hostId).merge(work);
                    }
                }
                Pending current = work;
                Pending failed = new Pending();
                try {
                    SystemScope.run(() -> sync.exclusive(hostId, () -> {
                        reconcile(hostId, current, failed);
                        return null;
                    }));
                } catch (RuntimeException e) {
                    log.warn("Proxy reconcile of host {} failed: {}", hostId, e.getClass().getSimpleName());
                    failed.merge(current);
                }
                if (!failed.isEmpty()) {
                    // a full pass covers the starts, and a replayed one could name a container that is gone by then
                    if (!failed.startedById.isEmpty()) {
                        failed.startedById.clear();
                        failed.full = true;
                    }
                    failed.failures = current.failures + 1;
                    retryLater(hostId, failed);
                }
            }
        } catch (RuntimeException | Error e) {
            synchronized (pending) {
                draining.remove(hostId);
            }
            throw e;
        }
    }

    /** Does the work; whatever could not be done is added to {@code failed} (a thrown exception fails all of it). */
    private void reconcile(UUID hostId, Pending work, Pending failed) {
        Optional<ProxyInstance> found = instances.findByHostId(hostId);
        if (found.isEmpty()) {
            return; // proxy not set up (or removed): nothing to attach to
        }
        ProxyInstance instance = found.get();
        boolean syncProxy = false;
        for (var it = work.startedById.entrySet().iterator(); it.hasNext(); ) {
            var started = it.next();
            if (instance.isProxyContainer(started.getKey(), started.getValue().project())) {
                syncProxy = true;
                it.remove();
            }
        }
        if (syncProxy && !resyncDue(hostId)) {
            log.debug("Proxy config re-sync of host {} skipped, one ran recently", hostId);
        } else if (syncProxy) {
            syncConfig(hostId, failed);
            // stamped after the sync: start events caused by its own restart are drained later and fall in the window
            lastProxySync.put(hostId, clock.instant());
        }
        List<ProxyRoute> hostRoutes = routes.findByHostId(hostId);
        if (hostRoutes.isEmpty()) {
            if (work.resync) {
                syncConfig(hostId, failed);
            }
            return;
        }
        Outcome out = new Outcome();
        out.resync = work.resync;
        // a failed attach is repeated only while a route is still bound to that container
        hostRoutes.stream().map(ProxyRoute::getContainerId).filter(work.attach::contains).forEach(out.attach::add);
        // routes follow what Shipir itself recreated
        work.recreated.forEach((oldId, newId) -> {
            for (ProxyRoute r : hostRoutes) {
                if (oldId.equals(r.getContainerId())) {
                    rebind(out, r, newId);
                }
            }
        });
        DockerEndpoint endpoint = null;
        List<ContainerDto> listed = List.of();
        boolean needsList = work.full || !work.ranDeployments.isEmpty();
        if (needsList || !out.attach.isEmpty() || hasRoutedStart(work, hostRoutes)) {
            var host = hosts.findById(hostId);
            if (host.isEmpty()) {
                return; // deleted meanwhile
            }
            try {
                endpoint = endpoints.endpointOf(host.get());
                if (needsList) {
                    listed = containers.listContainers(hostId, endpoint);
                }
            } catch (RuntimeException e) {
                log.warn("Proxy reconcile of host {} could not reach Docker: {}", hostId, e.getClass().getSimpleName());
                failed.merge(work);
                return;
            }
        }
        List<ContainerDto> all = listed;
        work.ranDeployments.forEach((deploymentId, project) -> {
            // a retried run is old news: the project name may belong to another deployment by now
            if (work.failures > 0 && !deploymentId.equals(managed.managedDeploymentIds(hostId).get(project))) {
                return;
            }
            for (ProxyRoute r : hostRoutes) {
                if (deploymentId.equals(r.getDeploymentId())) {
                    followProject(out, instance, r, project, all);
                }
            }
        });
        work.startedById.forEach((id, seen) -> consider(out, hostId, hostRoutes, id, seen.name(), seen.project()));
        if (work.full) {
            for (ContainerDto c : listed) {
                if (!instance.isProxyContainer(c.id(), c.composeProject())) {
                    consider(out, hostId, hostRoutes, c.id(), c.name(), c.composeProject());
                }
            }
            // a route whose container is gone stays detached: render the config without it
            Set<String> present = new HashSet<>();
            listed.forEach(c -> present.add(c.id()));
            for (ProxyRoute r : hostRoutes) {
                if (r.getContainerId() != null && !present.contains(r.getContainerId())) {
                    out.resync = true;
                }
            }
        }
        apply(hostId, endpoint, out, work, failed);
    }

    private boolean hasRoutedStart(Pending work, List<ProxyRoute> hostRoutes) {
        Set<String> routed = new HashSet<>();
        hostRoutes.forEach(r -> routed.add(r.getContainerName()));
        return work.startedById.values().stream().anyMatch(s -> routed.contains(s.name()));
    }

    /**
     * A container with a routed name. The route's own container is attached; a legacy route (no id yet) is bound once,
     * to the container that holds the name now; any other container is not attached, the route is detached and the
     * config is rendered without it.
     */
    private void consider(Outcome out, UUID hostId, List<ProxyRoute> hostRoutes, String id, String name, String project) {
        for (ProxyRoute r : hostRoutes) {
            if (!r.getContainerName().equals(name)) {
                continue;
            }
            if (r.getContainerId() == null) {
                if (out.deployments == null) {
                    out.deployments = managed.managedDeploymentIds(hostId);
                }
                r.bind(id, project == null ? null : out.deployments.get(project));
                out.changed.add(r);
                out.attach.add(id);
            } else if (r.getContainerId().equals(id)) {
                out.attach.add(id);
            } else {
                out.resync = true;
            }
        }
    }

    /** After a compose run: the container of the deployment's project that holds the route's name is the route's. */
    private void followProject(Outcome out, ProxyInstance instance, ProxyRoute route, String project,
                               List<ContainerDto> listed) {
        for (ContainerDto c : listed) {
            if (c.name().equals(route.getContainerName()) && project.equals(c.composeProject())
                    && !instance.isProxyContainer(c.id(), c.composeProject())) {
                if (!c.id().equals(route.getContainerId())) {
                    rebind(out, route, c.id());
                }
                out.attach.add(c.id());
            }
        }
    }

    private static void rebind(Outcome out, ProxyRoute route, String containerId) {
        route.bind(containerId, route.getDeploymentId());
        out.changed.add(route);
        out.attach.add(containerId);
        out.resync = true;
    }

    private void apply(UUID hostId, DockerEndpoint endpoint, Outcome out, Pending work, Pending failed) {
        if (!out.changed.isEmpty()) {
            try {
                routes.saveAll(out.changed);
            } catch (RuntimeException e) {
                log.warn("Could not store the route bindings of host {}: {}", hostId, e.getClass().getSimpleName());
                failed.merge(work);
                return; // nothing is synced or attached for a binding that is not stored
            }
        }
        if (out.resync) {
            syncConfig(hostId, failed);
        }
        if (endpoint != null) {
            out.attach.forEach(id -> attach(hostId, endpoint, id, failed));
        }
    }

    private void syncConfig(UUID hostId, Pending failed) {
        try {
            sync.sync(hostId);
        } catch (RuntimeException e) {
            log.warn("Proxy config re-sync of host {} failed: {}", hostId, e.getClass().getSimpleName());
            failed.resync = true;
        }
    }

    /**
     * Rate limit for proxy-triggered syncs. A sync may stop or restart the proxy container, and a crash-looping proxy
     * (e.g. invalid custom config) emits start events by itself; without a limit each would sync again and never
     * converge. Events inside the window are dropped, not deferred: the config lives in a kept volume, so a skipped
     * sync loses nothing, and every user-driven change syncs on its own path.
     */
    private boolean resyncDue(UUID hostId) {
        Instant last = lastProxySync.get(hostId);
        return last == null || !last.plus(resyncMinInterval).isAfter(clock.instant());
    }

    /** One failing container (gone again, network missing) must not stop the others. */
    private void attach(UUID hostId, DockerEndpoint endpoint, String containerId, Pending failed) {
        try {
            networks.connectContainer(hostId, endpoint, ProxySyncService.PROXY_NETWORK, containerId);
        } catch (DockerConnectionException e) {
            if (TRANSIENT.contains(e.getCode())) {
                failed.attach.add(containerId);
            }
            if (e.getCode() != DockerErrorCode.NOT_FOUND) {
                log.warn("Could not attach a container of host {} to the proxy network: {}", hostId, e.getCode());
            } else {
                log.debug("Container or proxy network of host {} not found, skipped", hostId);
            }
        } catch (RuntimeException e) {
            log.warn("Could not attach a container of host {} to the proxy network: {}", hostId,
                    e.getClass().getSimpleName());
            failed.attach.add(containerId);
        }
    }
}
