package dev.bethge.shipir.docker;

import com.github.dockerjava.api.DockerClient;
import dev.bethge.shipir.common.net.EgressPolicy;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per host: one shared client for long-running work (streams, pulls, builds, execs) that no timeout ever closes, a
 * small pool of call clients, each lent to one deadline-bound call, and an unpooled client per response body.
 * <p>
 * The {@code client}/{@code callClient}/{@code bodyClient}/{@code createClient} methods hand out docker-java types and are for docker/
 * internals only (e.g. {@code docker.client}); other features use the services and {@link #evict(UUID)}.
 */
@Component
@EnableConfigurationProperties(DockerProperties.class)
public class DockerHostConnectionManager {

    private static final Logger log = LoggerFactory.getLogger(DockerHostConnectionManager.class);

    /** Idle call clients kept per host; more only exist while that many calls run at once. */
    private static final int MAX_IDLE = 8;

    private final Map<UUID, DockerClient> clients = new ConcurrentHashMap<>();
    private final Map<UUID, CallClients> callClients = new ConcurrentHashMap<>();
    private final DockerClientFactory factory;
    private final DockerProperties properties;

    /** Production wiring: TCP host names are resolved once, through the egress policy, and connected as validated. */
    @Autowired
    public DockerHostConnectionManager(DockerProperties properties, EgressPolicy egress) {
        this(new DefaultDockerClientFactory(properties, egress.dnsResolver()), properties);
    }

    /** System DNS, no egress policy: for tests against local daemons only. */
    public DockerHostConnectionManager(DockerProperties properties) {
        this(new DefaultDockerClientFactory(properties, SystemDefaultDnsResolver.INSTANCE), properties);
    }

    DockerHostConnectionManager(DockerClientFactory factory, DockerProperties properties) {
        this.factory = factory;
        this.properties = properties;
    }

    /** The Docker daemon of the machine Shipir runs on. */
    public DockerEndpoint localEndpoint() {
        return new DockerEndpoint.Local(properties.localSocket());
    }

    /**
     * Upper bound for one Docker call. The transport only honors it on TCP; Unix sockets ignore the socket
     * timeout, so callers enforce it themselves.
     */
    public Duration readTimeout() {
        return properties.readTimeout();
    }

    /** Overall deadline of the disk usage read, which walks every volume of the daemon. */
    public Duration diskUsageTimeout() {
        return properties.diskUsageTimeout();
    }

    /** The shared client of {@code hostId}, created from {@code endpoint} on first use. Never closed by a timeout. */
    public DockerClient client(UUID hostId, DockerEndpoint endpoint) {
        return clients.computeIfAbsent(hostId, id -> factory.create(endpoint));
    }

    /**
     * A client for exclusive use by one call until {@link CallClient#close()}; {@link CallClient#discard()} closes it,
     * which frees a hung call without touching any other connection of the host.
     */
    public CallClient callClient(UUID hostId, DockerEndpoint endpoint) {
        return callClients.computeIfAbsent(hostId, id -> new CallClients()).lend(endpoint);
    }

    /**
     * A client of its own for one response body that is read after the call returned: the transport read timeout ends
     * a body that stalls. Never pooled, {@link CallClient#close()} closes it; {@link #evict} closes it too.
     */
    public CallClient bodyClient(UUID hostId, DockerEndpoint endpoint) {
        return callClients.computeIfAbsent(hostId, id -> new CallClients()).lendUnpooled(endpoint);
    }

    /** A new, uncached client; the caller closes it. */
    public DockerClient createClient(DockerEndpoint endpoint) {
        return factory.create(endpoint);
    }

    /** Closes and forgets every client of {@code hostId}, e.g. after it was deleted: streams and calls in flight end. */
    public void evict(UUID hostId) {
        DockerClient client = clients.remove(hostId);
        if (client != null) {
            closeQuietly(client);
        }
        CallClients calls = callClients.remove(hostId);
        if (calls != null) {
            calls.closeAll();
        }
    }

    @PreDestroy
    void closeAll() {
        clients.keySet().forEach(this::evict);
        callClients.keySet().forEach(this::evict);
    }

    private static void closeQuietly(DockerClient client) {
        try {
            client.close();
        } catch (Exception e) {
            log.warn("Closing Docker client failed: {}", e.toString());
        }
    }

    /** A call client on loan. Closing returns it for the next call; after {@link #discard()} that does nothing. */
    public interface CallClient extends AutoCloseable {

        DockerClient client();

        /** Closes the client, so whatever is stuck on it fails and its connection is released. */
        void discard();

        @Override
        void close();
    }

    private static final class Loan implements CallClient {

        private final DockerClient client;
        private final CallClients owner;
        private final boolean pooled;
        private final AtomicBoolean done = new AtomicBoolean();

        private Loan(DockerClient client, CallClients owner, boolean pooled) {
            this.client = client;
            this.owner = owner;
            this.pooled = pooled;
        }

        @Override
        public DockerClient client() {
            return client;
        }

        @Override
        public void discard() {
            if (done.compareAndSet(false, true)) {
                owner.discard(client);
            }
        }

        @Override
        public void close() {
            if (done.compareAndSet(false, true)) {
                if (pooled) {
                    owner.takeBack(client);
                } else {
                    owner.discard(client);
                }
            }
        }
    }

    /** The call clients of one host; guarded by its monitor, clients are created and closed outside of it. */
    private final class CallClients {

        private final Deque<DockerClient> idle = new ArrayDeque<>();
        private final Set<DockerClient> lent = new HashSet<>();
        private boolean closed;

        CallClient lend(DockerEndpoint endpoint) {
            DockerClient client;
            synchronized (this) {
                client = idle.poll();
                if (client != null) {
                    lent.add(client);
                }
            }
            if (client == null) {
                client = register(factory.createForCalls(endpoint));
            }
            return new Loan(client, this, true);
        }

        CallClient lendUnpooled(DockerEndpoint endpoint) {
            return new Loan(register(factory.create(endpoint)), this, false);
        }

        /** Tracks a new client as lent; one created while the host was evicted is closed at once. */
        private DockerClient register(DockerClient client) {
            boolean evicted;
            synchronized (this) {
                evicted = closed;
                lent.add(client);
            }
            if (evicted) {
                discard(client);
            }
            return client;
        }

        void takeBack(DockerClient client) {
            synchronized (this) {
                if (!lent.remove(client)) {
                    return; // closed by an eviction meanwhile
                }
                if (idle.size() < MAX_IDLE) {
                    idle.push(client);
                    return;
                }
            }
            closeQuietly(client);
        }

        void discard(DockerClient client) {
            synchronized (this) {
                if (!lent.remove(client)) {
                    return;
                }
            }
            closeQuietly(client);
        }

        void closeAll() {
            List<DockerClient> all;
            synchronized (this) {
                closed = true;
                all = new ArrayList<>(idle);
                all.addAll(lent);
                idle.clear();
                lent.clear();
            }
            all.forEach(DockerHostConnectionManager::closeQuietly);
        }
    }
}
