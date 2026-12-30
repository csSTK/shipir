package dev.bethge.shipir.streaming;

import dev.bethge.shipir.common.stream.ReplayBudget;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.LogLine;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.io.Closeable;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.regex.Pattern;

/**
 * Combined live logs of a Compose project on {@code /topic/hosts/{hostId}/deployments/{project}/logs}: the output of
 * all containers of the project in arrival order, every frame naming its service and container.
 *
 * <p>Like {@link LogStreamHandler}, subscriptions are reference counted per (host, project, tail, timestamps): the
 * first SUBSCRIBE starts a worker (virtual thread) that follows every current container of the project, later
 * subscribers share it and get a bounded replay, the last UNSUBSCRIBE or disconnect closes all followers and stops the
 * worker. Containers that appear later (scale-up, redeploy, restart) are found by <b>re-listing the project's containers
 * every {@code refresh-interval}</b> while somebody is subscribed; a new container is followed with the subscribed tail,
 * a restarted one (same id, running again) with tail 0, so lines are not repeated. No Docker event stream is used, which
 * keeps the worker independent from {@link DockerEventStreamService}. Lines between a container start and the next
 * refresh are delivered through the tail of the new follow, so none are lost for new containers; for a restarted
 * container, lines written before the refresh noticed it may be missed.
 *
 * <p>Bounds: at most {@code max-containers} followed per project (the rest is reported once as project-level
 * CONTAINER_LIMIT), line length, lines per second per container and for the whole project, bytes per second for the project (excess dropped and
 * summarized in one marker line), and the replay buffer. The replay of the requested tail at the start of a follow is
 * not rate limited ({@link LogStreamSupport.Backlog}); with tail all, the newest lines of it are kept within bounds. Known limit: a container whose follow could not be started
 * (e.g. the daemon refused the log call) is reported once and retried by the worker at most {@link #MAX_START_RETRIES}
 * times with backoff; after that it stays failed until the container is seen stopped and running again (restart), which starts over, or
 * until the last subscriber left and a new SUBSCRIBE starts over.
 * Lines of different containers are not re-sorted by time.
 */
@Service
@EnableConfigurationProperties(DeploymentLogProperties.class)
public class DeploymentLogStreamService {

    private static final Logger log = LoggerFactory.getLogger(DeploymentLogStreamService.class);

    /**
     * A follow that could not be started is retried by the refresh worker itself (no new SUBSCRIBE needed), at most
     * this many times, waiting 1, 2, 4 refresh rounds in between (backoff in rounds, not wall-clock, so it needs no
     * timer and scales with {@code refresh-interval}). Bounded so a container whose log call is refused for good does
     * not hit the daemon for as long as somebody watches; the error is published only for the first failure.
     */
    static final int MAX_START_RETRIES = 3;

    /**
     * Lines of a tail=all replay, shared by the project's containers (as is the byte budget); each keeps at least the
     * largest numeric tail if its share of the bytes allows.
     */
    private static final int ALL_BACKLOG_LINES = 5000;
    private static final int MIN_BACKLOG_LINES = 1000;

    static final String TOPIC_PREFIX = "/topic/hosts/";
    private static final Pattern TOPIC = Pattern.compile(
            "^" + Pattern.quote(TOPIC_PREFIX) + "([0-9a-fA-F-]{36})/deployments/([a-z0-9][a-z0-9_-]{0,62})/logs$");

    /** A parsed log topic. */
    record Target(UUID hostId, String project) {
    }

    /** Parsed SUBSCRIBE options; {@code tail} is the line count per container, negative = all. */
    record Options(int tail, boolean timestamps) {
    }

    private record Key(Target target, Options options) {
    }

    private record Subscription(String username, String sessionId, String subscriptionId, boolean admin) {
    }

    /** One followed container. */
    private static final class Follower {
        final String containerId;
        final String service;
        final String name;
        /** Bytes the origin names add to each of its frames. */
        final int originBytes;
        Closeable follow;
        /** Incremented per follow so callbacks of an older follow are ignored. */
        int generation;
        boolean ended;
        boolean failed;
        /** Set once a line of this container was published; a later follow then starts at tail 0 (no duplicates). */
        boolean delivered;
        /** Consecutive failed starts; reset by a successful start. */
        int failures;
        /** Refresh rounds to wait before the next retry of a failed start. */
        int ticksUntilRetry;
        /** Set while retries are exhausted and the container was seen not running; a later running state resets them. */
        boolean sawStopped;
        final LogStreamSupport.RateWindow rate = new LogStreamSupport.RateWindow();
        /** Replaced for every follow. */
        LogStreamSupport.Backlog backlog;

        Follower(ContainerDto c) {
            this.containerId = c.id();
            this.service = c.composeService();
            this.name = c.name();
            this.originBytes = ReplayBudget.escapedBytes(service) + ReplayBudget.escapedBytes(name)
                    + ReplayBudget.escapedBytes(containerId);
        }
    }

    private static final class Stream {
        final Key key;
        /** The newest frames, for later subscribers. */
        final ReplayBudget.Buffer<DeploymentLogMessage> buffer;
        /** Shared by the containers: what of their numeric tails is not rate limited. */
        final ReplayBudget.Allowance tailAllowance = LogStreamSupport.tailAllowance();
        final List<Subscription> subscribers = new ArrayList<>();
        final Map<String, Follower> followers = new LinkedHashMap<>();
        final Set<String> reportedCodes = new HashSet<>();
        /** Identity of this stream; seq restarts at 1 with every new epoch. */
        final String epoch = UUID.randomUUID().toString();
        long nextSeq = 1;
        boolean closed;
        boolean limitReported;
        final LogStreamSupport.RateWindow rate = new LogStreamSupport.RateWindow();

        Stream(Key key, int maxLines) {
            this.key = key;
            this.buffer = new ReplayBudget.Buffer<>(maxLines, ReplayBudget.BYTES);
        }
    }

    private final Map<Key, Stream> streams = new HashMap<>();
    private final ContainerService containers;
    private final ContainerLogService logs;
    private final DockerHostRepository hosts;
    private final HostEndpointResolver endpoints;
    private final StompFrameSender sender;
    private final DeploymentLogProperties properties;
    private final Clock clock;
    private final ScheduledExecutorService flusher;
    private final StreamViewers viewers;

    DeploymentLogStreamService(ContainerService containers, ContainerLogService logs, DockerHostRepository hosts,
                               HostEndpointResolver endpoints, StompFrameSender sender,
                               DeploymentLogProperties properties, Clock clock, StreamViewers viewers) {
        this.viewers = viewers;
        this.containers = containers;
        this.logs = logs;
        this.hosts = hosts;
        this.endpoints = endpoints;
        this.sender = sender;
        this.properties = properties;
        this.clock = clock;
        this.flusher = LogStreamSupport.startFlusher("deployment-log-flush", this::flushDue);
    }

    @PreDestroy
    void shutdown() {
        flusher.shutdownNow();
    }

    /** Parses a destination; null if it is not a deployment log topic (the project must be a valid Compose project name). */
    static Target parse(String destination) {
        var m = TOPIC.matcher(destination);
        if (!m.matches()) {
            return null;
        }
        try {
            return new Target(UUID.fromString(m.group(1)), m.group(2));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Reads the {@code tail} (100, 200, 500, 1000, all; default from properties) and {@code timestamps} (true, false;
     * default false) SUBSCRIBE headers. Throws {@link IllegalArgumentException} for any other value.
     */
    Options parseOptions(String tailHeader, String timestampsHeader) {
        int tail = LogStreamSupport.parseTail(tailHeader, properties.tail());
        boolean timestamps = LogStreamSupport.parseTimestamps(timestampsHeader);
        return new Options(tail, timestamps);
    }

    /** Registers a subscription, replays the buffer and starts the worker for the first subscriber. */
    void subscribe(Target target, Options options, String username, String sessionId, String subscriptionId) {
        Key key = new Key(target, options);
        boolean admin = viewers.isAdmin(username); // initial value (subscribe thread); refreshAdmin keeps it current
        Stream stream;
        boolean first;
        while (true) {
            synchronized (streams) {
                stream = streams.get(key);
                first = stream == null;
                if (first) {
                    stream = new Stream(key, properties.bufferLines());
                    streams.put(key, stream);
                }
            }
            synchronized (stream) {
                if (stream.closed) {
                    continue; // released concurrently, start over with a fresh stream
                }
                Subscription sub = new Subscription(username, sessionId, subscriptionId, admin);
                stream.subscribers.add(sub);
                for (DeploymentLogMessage m : stream.buffer) {
                    send(stream, sub, m);
                }
                break;
            }
        }
        if (first) {
            Stream started = stream;
            Thread.ofVirtual().name("deployment-logs-" + target.project()).start(() -> run(started));
        }
    }

    /**
     * The user's role changed: frames are chosen per recipient from this flag, so it must follow the role, not stay
     * what it was at SUBSCRIBE (a demoted ADMIN can still see the whole host and must not keep raw codes).
     */
    void refreshAdmin(String username, boolean admin) {
        List<Stream> all;
        synchronized (streams) {
            all = new ArrayList<>(streams.values());
        }
        for (Stream stream : all) {
            synchronized (stream) {
                stream.subscribers.replaceAll(s -> username.equals(s.username) && s.admin != admin
                        ? new Subscription(s.username, s.sessionId, s.subscriptionId, admin) : s);
            }
        }
    }

    void unsubscribe(String sessionId, String subscriptionId) {
        List<Stream> all;
        synchronized (streams) {
            all = new ArrayList<>(streams.values());
        }
        for (Stream stream : all) {
            boolean empty;
            synchronized (stream) {
                stream.subscribers.removeIf(s -> s.sessionId.equals(sessionId)
                        && (subscriptionId == null || s.subscriptionId.equals(subscriptionId)));
                empty = stream.subscribers.isEmpty();
            }
            if (empty) {
                release(stream);
            }
        }
    }

    /**
     * Drops the user's subscriptions to projects they may no longer follow (role, grant or account changed after
     * SUBSCRIBE). Nothing is sent to them any more; the STOMP connection itself stays. Fails closed per stream: if the
     * check throws, that subscription is dropped and the remaining streams are still checked.
     */
    void revalidate(String username, Predicate<Target> stillAllowed) {
        List<Stream> all;
        synchronized (streams) {
            all = new ArrayList<>(streams.values());
        }
        for (Stream stream : all) {
            List<Subscription> own;
            synchronized (stream) {
                own = stream.subscribers.stream().filter(s -> username.equals(s.username)).toList();
            }
            if (own.isEmpty()) {
                continue;
            }
            boolean allowed;
            try {
                allowed = stillAllowed.test(stream.key.target());
            } catch (RuntimeException e) {
                log.warn("Project log access revalidation failed for {} on host {}, dropping the subscription: {}",
                        stream.key.target().project(), stream.key.target().hostId(), e.toString());
                allowed = false;
            }
            if (!allowed) {
                own.forEach(s -> unsubscribe(s.sessionId, s.subscriptionId));
            }
        }
    }

    /**
     * Like {@link #revalidate} for every subscriber, whoever it is: used when something changed that no user event
     * announces (a deleted deployment takes its grants with it). Fails closed per subscription.
     */
    void revalidateAll(java.util.function.BiPredicate<String, Target> stillAllowed) {
        List<Stream> all;
        synchronized (streams) {
            all = new ArrayList<>(streams.values());
        }
        for (Stream stream : all) {
            List<Subscription> subscribers;
            synchronized (stream) {
                subscribers = List.copyOf(stream.subscribers);
            }
            for (String user : subscribers.stream().map(s -> s.username).distinct().toList()) {
                boolean allowed;
                try {
                    allowed = stillAllowed.test(user, stream.key.target());
                } catch (RuntimeException e) {
                    log.warn("Log access revalidation failed on host {}, dropping the subscription: {}",
                            stream.key.target().hostId(), e.getClass().getSimpleName());
                    allowed = false;
                }
                if (!allowed) {
                    subscribers.stream().filter(s -> user.equals(s.username))
                            .forEach(s -> unsubscribe(s.sessionId, s.subscriptionId));
                }
            }
        }
    }

    /** Drops every subscription on a deleted host, whoever holds it. */
    void dropHost(UUID hostId) {
        List<Stream> all;
        synchronized (streams) {
            all = new ArrayList<>(streams.values());
        }
        for (Stream stream : all) {
            if (!stream.key.target().hostId().equals(hostId)) {
                continue;
            }
            List<Subscription> dropped;
            synchronized (stream) {
                dropped = List.copyOf(stream.subscribers);
            }
            dropped.forEach(s -> unsubscribe(s.sessionId, s.subscriptionId));
        }
    }

    /** Subscribers of a project across all option variants. */
    int subscriberCount(Target target) {
        List<Stream> matching;
        synchronized (streams) {
            matching = streams.values().stream().filter(s -> s.key.target().equals(target)).toList();
        }
        int count = 0;
        for (Stream stream : matching) {
            synchronized (stream) {
                count += stream.subscribers.size();
            }
        }
        return count;
    }

    /** The worker ends for good (e.g. host gone): drop the stream from the map and close its followers. */
    private void terminate(Stream stream) {
        List<Closeable> toClose = new ArrayList<>();
        synchronized (streams) {
            synchronized (stream) {
                if (!stream.closed) {
                    stream.closed = true;
                    for (Follower f : stream.followers.values()) {
                        if (f.follow != null) {
                            toClose.add(f.follow);
                            f.follow = null;
                        }
                    }
                }
            }
            streams.remove(stream.key, stream);
        }
        toClose.forEach(LogStreamSupport::closeQuietly);
    }

    private void release(Stream stream) {
        List<Closeable> toClose = new ArrayList<>();
        synchronized (streams) {
            synchronized (stream) {
                if (!stream.subscribers.isEmpty() || stream.closed) {
                    return;
                }
                stream.closed = true;
                for (Follower f : stream.followers.values()) {
                    if (f.follow != null) {
                        toClose.add(f.follow);
                        f.follow = null;
                    }
                }
                stream.notifyAll(); // wakes the worker so it ends
            }
            streams.remove(stream.key, stream);
        }
        toClose.forEach(LogStreamSupport::closeQuietly);
    }

    // ---- worker ----

    private void run(Stream stream) {
        while (true) {
            boolean stop = refresh(stream);
            if (stop) {
                terminate(stream); // a later SUBSCRIBE must get a fresh stream and worker, not this dead one
                return;
            }
            synchronized (stream) {
                if (stream.closed) {
                    return;
                }
                try {
                    stream.wait(Math.max(1, properties.refreshInterval().toMillis()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (stream.closed) {
                    return;
                }
            }
        }
    }

    /** One re-listing of the project's containers; returns true when the worker should stop for good. */
    private boolean refresh(Stream stream) {
        Target target = stream.key.target();
        List<ContainerDto> current;
        DockerEndpoint endpoint;
        try {
            DockerHost host = hosts.findById(target.hostId()).orElseThrow(() ->
                    new DockerConnectionException(DockerErrorCode.NOT_FOUND, "Host not found", null));
            endpoint = endpoints.endpointOf(host);
            current = containers.listContainers(target.hostId(), endpoint).stream()
                    .filter(c -> target.project().equals(c.composeProject()) && c.composeService() != null)
                    .sorted(Comparator.comparing(ContainerDto::name, Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList();
        } catch (DockerConnectionException e) {
            projectError(stream, e.getCode().name());
            return e.getCode() == DockerErrorCode.NOT_FOUND;
        } catch (RuntimeException e) {
            // e.g. undecryptable TLS material or missing encryption key: no detail to the client
            log.warn("Listing containers of project {} failed: {}", target.project(), e.getClass().getSimpleName());
            projectError(stream, "UNAVAILABLE");
            return false;
        }

        List<Follower> toStart = new ArrayList<>();
        List<Integer> tails = new ArrayList<>();
        List<Integer> generations = new ArrayList<>();
        synchronized (stream) {
            if (stream.closed) {
                return true;
            }
            Set<String> listed = new HashSet<>();
            for (ContainerDto c : current) {
                listed.add(c.id());
                Follower f = stream.followers.get(c.id());
                if (f == null) {
                    if (stream.followers.size() >= properties.maxContainers()) {
                        if (!stream.limitReported) {
                            stream.limitReported = true;
                            publish(stream, DeploymentLogMessage.Type.STATUS, null, null, "CONTAINER_LIMIT",
                                    DeploymentLogMessage.Status.ERROR, null);
                        }
                        continue;
                    }
                    f = new Follower(c);
                    stream.followers.put(c.id(), f);
                    toStart.add(f);
                    tails.add(stream.key.options().tail());
                    generations.add(++f.generation);
                } else if (f.ended && f.failed) {
                    boolean running = "running".equals(c.state());
                    if (f.failures > MAX_START_RETRIES) {
                        // retries exhausted: only a restart (seen not running, then running again) starts over
                        if (!running) {
                            f.sawStopped = true;
                        } else if (f.sawStopped) {
                            f.sawStopped = false;
                            f.failures = 0;
                            f.ticksUntilRetry = 0;
                        }
                    }
                    if (f.failures <= MAX_START_RETRIES && --f.ticksUntilRetry <= 0) {
                        f.ended = false;
                        toStart.add(f);
                        tails.add(f.delivered ? 0 : stream.key.options().tail()); // delivered lines are never re-sent
                        generations.add(++f.generation);
                    }
                } else if (f.ended && "running".equals(c.state())) {
                    f.ended = false;
                    toStart.add(f);
                    tails.add(0); // restarted: the old lines were delivered by the previous follow
                    generations.add(++f.generation);
                }
            }
            // containers that are gone free their slot once their stream has ended
            stream.followers.values().removeIf(f -> f.ended && !listed.contains(f.containerId));
        }

        for (int i = 0; i < toStart.size(); i++) {
            startFollow(stream, endpoint, toStart.get(i), tails.get(i), generations.get(i));
        }
        return false;
    }

    private void startFollow(Stream stream, DockerEndpoint endpoint, Follower f, int tail, int generation) {
        synchronized (stream) {
            // before follow(): the replay may arrive while it is still running
            int sharing = Math.max(1, stream.followers.size());
            f.backlog = new LogStreamSupport.Backlog(tail, clock.millis(),
                    Math.max(MIN_BACKLOG_LINES, ALL_BACKLOG_LINES / sharing), ReplayBudget.BYTES / sharing,
                    f.originBytes, stream.tailAllowance);
        }
        try {
            Closeable follow = logs.follow(stream.key.target().hostId(), endpoint, f.containerId, tail,
                    stream.key.options().timestamps(), line -> onLine(stream, f, generation, line),
                    failure -> onEnd(stream, f, generation, failure));
            boolean stop;
            synchronized (stream) {
                stop = stream.closed || f.generation != generation;
                if (!stop) {
                    f.follow = follow;
                    f.failed = false;
                    f.failures = 0;
                }
            }
            if (stop) {
                LogStreamSupport.closeQuietly(follow);
            }
        } catch (DockerConnectionException e) {
            containerFailed(stream, f, e.getCode().name());
        } catch (RuntimeException e) {
            log.warn("Starting log follow for container {} failed: {}", f.containerId, e.getClass().getSimpleName());
            containerFailed(stream, f, "UNAVAILABLE");
        }
    }

    private void containerFailed(Stream stream, Follower f, String code) {
        synchronized (stream) {
            if (stream.closed) {
                return;
            }
            flushFollower(stream, f);
            f.ended = true;
            f.failed = true;
            f.failures++;
            f.ticksUntilRetry = 1 << Math.min(f.failures - 1, MAX_START_RETRIES);
            if (f.failures == 1) { // retries stay silent, the client already knows
                publish(stream, DeploymentLogMessage.Type.STATUS, f, null, code,
                        DeploymentLogMessage.Status.ERROR, null);
            }
        }
    }

    /** Project-level problem, reported once per distinct code; the worker keeps trying. */
    private void projectError(Stream stream, String code) {
        synchronized (stream) {
            if (stream.closed || !stream.reportedCodes.add(code)) {
                return;
            }
            publish(stream, DeploymentLogMessage.Type.STATUS, null, null, code,
                    DeploymentLogMessage.Status.ERROR, null);
        }
    }

    private void onLine(Stream stream, Follower f, int generation, LogLine line) {
        synchronized (stream) {
            if (stream.closed || f.ended || f.generation != generation) {
                return;
            }
            long now = clock.millis();
            if (f.backlog.isDue(now)) {
                releaseBacklog(stream, f);
            }
            String text = LogStreamSupport.capLength(line.text(), properties.maxLineLength());
            String timestamp = LogStreamSupport.timestampOf(line, stream.key.options().timestamps());
            boolean replayed = f.backlog.isHolding() || f.backlog.takeExempt(now, text, timestamp);
            if (!replayed) {
                publishSkipped(stream, null, stream.rate.roll(now / 1000));
                publishSkipped(stream, f, f.rate.roll(now / 1000));
                if (f.rate.isFull(properties.maxLinesPerSecondPerContainer())) {
                    f.rate.drop();
                    return;
                }
                int cost = ReplayBudget.cost(text, timestamp) + f.originBytes;
                if (stream.rate.isFull(properties.maxLinesPerSecond()) || stream.rate.isOverBytes(cost)) {
                    stream.rate.drop();
                    return;
                }
                f.rate.take();
                stream.rate.take(cost);
            }
            if (f.backlog.isHolding()) {
                f.backlog.hold(new LogStreamSupport.HeldLine(line.stream().name(), text, timestamp), now);
            } else {
                publishLine(stream, f, line.stream().name(), text, timestamp);
            }
        }
    }

    /** Releases replays that are over and reports skip counts no later line would bring out. */
    void flushDue() {
        List<Stream> all;
        synchronized (streams) {
            all = new ArrayList<>(streams.values());
        }
        for (Stream stream : all) {
            synchronized (stream) {
                if (stream.closed) {
                    continue;
                }
                long now = clock.millis();
                for (Follower f : stream.followers.values()) {
                    if (f.ended) {
                        continue;
                    }
                    if (f.backlog != null && f.backlog.isDue(now)) {
                        releaseBacklog(stream, f);
                    }
                    publishSkipped(stream, f, f.rate.roll(now / 1000));
                }
                publishSkipped(stream, null, stream.rate.roll(now / 1000));
            }
        }
    }

    /** Publishes everything still pending of a follow that ends. Caller holds the stream lock. */
    private void flushFollower(Stream stream, Follower f) {
        if (f.backlog != null) {
            releaseBacklog(stream, f);
        }
        publishSkipped(stream, f, f.rate.takeDropped());
        publishSkipped(stream, null, stream.rate.takeDropped());
    }

    /** Caller holds the stream lock. */
    private void releaseBacklog(Stream stream, Follower f) {
        for (var held : f.backlog.release()) {
            publishLine(stream, f, held.stream(), held.text(), held.timestamp());
        }
    }

    /** Caller holds the stream lock. */
    private void publishLine(Stream stream, Follower f, String streamName, String text, String timestamp) {
        publish(stream, DeploymentLogMessage.Type.LINE, f, streamName, text, null, timestamp);
        f.delivered = true;
    }

    /** {@code f} null = lines dropped by the project-wide limit. Caller holds the stream lock. */
    private void publishSkipped(Stream stream, Follower f, int skipped) {
        if (skipped > 0) {
            publish(stream, DeploymentLogMessage.Type.LINE, f, "STDERR", LogStreamSupport.skippedMarker(skipped),
                    null, null);
        }
    }

    private void onEnd(Stream stream, Follower f, int generation, Throwable failure) {
        synchronized (stream) {
            if (stream.closed || f.ended || f.generation != generation) {
                return;
            }
            flushFollower(stream, f);
            f.ended = true;
            f.follow = null;
            if (failure == null) {
                publish(stream, DeploymentLogMessage.Type.STATUS, f, null, null,
                        DeploymentLogMessage.Status.ENDED, null);
            } else {
                String code = failure instanceof DockerConnectionException e ? e.getCode().name() : "UNAVAILABLE";
                publish(stream, DeploymentLogMessage.Type.STATUS, f, null, code,
                        DeploymentLogMessage.Status.ERROR, null);
            }
        }
    }

    /** Caller holds the stream lock. {@code f} null = about the whole project. */
    private void publish(Stream stream, DeploymentLogMessage.Type type, Follower f, String streamName, String line,
                         DeploymentLogMessage.Status status, String timestamp) {
        var message = new DeploymentLogMessage(stream.nextSeq++, stream.epoch, type, f == null ? null : f.service,
                f == null ? null : f.name, f == null ? null : f.containerId, streamName, line, status, timestamp);
        stream.buffer.add(message, ReplayBudget.cost(message.line(), message.timestamp(), message.service(),
                message.container(), message.containerId()));
        for (Subscription s : stream.subscribers) {
            send(stream, s, message);
        }
    }

    private void send(Stream stream, Subscription sub, DeploymentLogMessage message) {
        if (message.type() == DeploymentLogMessage.Type.STATUS && message.status() == DeploymentLogMessage.Status.ERROR) {
            // the buffered frame keeps the raw code; each recipient gets the one it may see (also on replay)
            message = new DeploymentLogMessage(message.seq(), message.epoch(), message.type(), message.service(), message.container(),
                    message.containerId(), message.stream(), ViewerErrorCodes.forStreamFrame(message.line(), sub.admin),
                    message.status(), message.timestamp());
        }
        sender.send(sub.sessionId, sub.subscriptionId, destination(stream.key.target()), message);
    }

    static String destination(Target t) {
        return TOPIC_PREFIX + t.hostId() + "/deployments/" + t.project() + "/logs";
    }
}
