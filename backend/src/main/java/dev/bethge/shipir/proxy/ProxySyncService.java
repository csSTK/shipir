package dev.bethge.shipir.proxy;

import dev.bethge.shipir.common.security.EncryptionKeyMissingException;
import dev.bethge.shipir.common.security.HostRemovedEvent;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.common.security.SecretDecryptionException;
import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.docker.client.ContainerFileService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ExecHandle;
import dev.bethge.shipir.docker.client.ExecResult;
import dev.bethge.shipir.docker.client.ExecService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.ContainerFileWrite;
import dev.bethge.shipir.proxy.render.ProxyConfigRenderer;
import dev.bethge.shipir.proxy.render.RenderedFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Writes the proxy configuration of a host into its proxy container: the files rendered from the routes, the custom
 * file (always, even when empty, because the Caddyfile imports it and Caddy refuses to load without it) and the
 * uploaded certificates with their keys (decrypted in memory only, never logged). Then Caddy is told to reload;
 * Traefik watches its directory. Files go in through the Docker archive API, so they also reach a stopped container.
 *
 * <p>Syncs and other changes of a host's proxy are serialized per host ({@link #exclusive}); the lock is reentrant.
 * Every failure is a 502 {@code PROXY_SYNC_FAILED} carrying the proxy's own message where there is one.
 */
@Service
public class ProxySyncService {

    /** Name of the Docker network the proxy and its backends share. */
    public static final String PROXY_NETWORK = "shipir-proxy";
    /** Name (= Compose project) of the proxy deployment. */
    public static final String PROXY_DEPLOYMENT = dev.bethge.shipir.common.util.ReservedNames.PROXY_DEPLOYMENT;

    private static final Logger log = LoggerFactory.getLogger(ProxySyncService.class);
    static final String SYNC_FAILED = "PROXY_SYNC_FAILED";
    static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final int STOP_TIMEOUT_SECONDS = 10;
    private static final int MAX_MESSAGE = 500;
    private static final long RELOAD_TIMEOUT_SECONDS = 30;
    /** Fixed command, no input is interpolated. */
    private static final List<String> CADDY_RELOAD = List.of("caddy", "reload", "--config",
            ProxyConfigRenderer.CONFIG_DIR + "/Caddyfile", "--adapter", "caddyfile");

    private final ProxyInstanceRepository instances;
    private final ProxyRouteRepository routes;
    private final ProxyCertificateRepository certificates;
    private final Map<ProxyType, ProxyConfigRenderer> renderers = new EnumMap<>(ProxyType.class);
    private final SecretCipher cipher;
    private final ContainerService containers;
    private final VolumeService volumes;
    private final ContainerFileService files;
    private final ExecService exec;
    private final ProxyHostAccess access;
    private final ConcurrentMap<UUID, HostLock> locks = new ConcurrentHashMap<>();
    /** Hosts whose proxy container Shipir stopped and could not start again; the next sync starts it (not user-stopped ones). Dropped by {@link #forget}. */
    private final Set<UUID> stoppedByShipir = ConcurrentHashMap.newKeySet();

    ProxySyncService(ProxyInstanceRepository instances, ProxyRouteRepository routes, ProxyCertificateRepository certificates,
                     List<ProxyConfigRenderer> renderers, SecretCipher cipher, ContainerService containers,
                     VolumeService volumes, ContainerFileService files, ExecService exec, ProxyHostAccess access) {
        this.instances = instances;
        this.routes = routes;
        this.certificates = certificates;
        renderers.forEach(r -> this.renderers.put(r.type(), r));
        this.cipher = cipher;
        this.containers = containers;
        this.volumes = volumes;
        this.files = files;
        this.exec = exec;
        this.access = access;
    }

    /** Pushes the stored proxy configuration of the host into its proxy container. No permission check: callers did it. */
    public void sync(UUID hostId) {
        exclusive(hostId, () -> {
            doSync(hostId);
            return null;
        });
    }

    /**
     * Removes the files of deleted certificates (their private keys!) from the proxy container. The archive API cannot
     * delete, so each file is first overwritten with empty content (works on a stopped container and destroys the key
     * material for sure), then, if the container runs, unlinked with a fixed {@code rm -f} argument list (no shell; the
     * paths are built from UUIDs only). Nothing to do when there is no proxy or no container. Failure to write is a
     * 502 {@code PROXY_SYNC_FAILED}; failure to unlink only leaves empty files and is logged.
     */
    public void purgeCertificateFiles(UUID hostId, Collection<UUID> certificateIds) {
        if (certificateIds.isEmpty()) {
            return;
        }
        exclusive(hostId, () -> {
            Optional<ProxyInstance> instance = instances.findByHostId(hostId);
            if (instance.isEmpty()) {
                return null;
            }
            DockerEndpoint endpoint = access.endpoint(hostId);
            try {
                Optional<ContainerDto> located = locateContainer(hostId, endpoint, instance.get());
                if (located.isEmpty()) {
                    return null; // no proxy container, so no key files on a volume we can reach
                }
                ContainerDto proxy = located.get();
                List<ContainerFileWrite> blanks = new ArrayList<>();
                List<String> command = new ArrayList<>(List.of("rm", "-f", "--"));
                for (UUID id : certificateIds) {
                    blanks.add(new ContainerFileWrite("certs/" + id + ".crt", new byte[0], 0600));
                    blanks.add(new ContainerFileWrite("certs/" + id + ".key", new byte[0], 0600));
                    command.add(ProxyConfigRenderer.CONFIG_DIR + "/certs/" + id + ".crt");
                    command.add(ProxyConfigRenderer.CONFIG_DIR + "/certs/" + id + ".key");
                }
                boolean stoppedByUs = false;
                if ("restarting".equals(proxy.state())) {
                    // the archive API refuses a restarting container, as in doSync
                    containers.stopContainer(hostId, endpoint, proxy.id(), STOP_TIMEOUT_SECONDS);
                    stoppedByUs = true;
                }
                writeFiles(hostId, endpoint, proxy.id(), blanks, stoppedByUs);
                if ("running".equals(proxy.state())) {
                    unlink(hostId, endpoint, proxy.id(), command);
                } else if (stoppedByUs) {
                    containers.restartContainer(hostId, endpoint, proxy.id(), STOP_TIMEOUT_SECONDS);
                }
            } catch (DockerConnectionException e) {
                throw failed("The certificate files could not be removed from the proxy (" + ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()) + ")");
            }
            return null;
        });
    }

    private void unlink(UUID hostId, DockerEndpoint endpoint, String containerId, List<String> command) {
        CompletableFuture<Void> ended = new CompletableFuture<>();
        ExecHandle handle = null;
        try {
            handle = exec.open(hostId, endpoint, containerId, command, 200, 24, bytes -> { }, failure -> {
                if (failure == null) {
                    ended.complete(null);
                } else {
                    ended.completeExceptionally(failure);
                }
            });
            ended.get(RELOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not unlink the emptied certificate files on host {}: {}", hostId, e.getClass().getSimpleName());
        } finally {
            if (handle != null) {
                handle.close();
            }
        }
    }

    /**
     * Runs {@code action} while holding the host's proxy lock. The lock entry exists only while callers are inside or
     * waiting for it, so the map does not grow with every host ever synced.
     */
    public <T> T exclusive(UUID hostId, Supplier<T> action) {
        HostLock hostLock = locks.compute(hostId, (k, v) -> {
            HostLock h = v == null ? new HostLock() : v;
            h.users++;
            return h;
        });
        try {
            hostLock.lock.lock();
            try {
                return action.get();
            } finally {
                hostLock.lock.unlock();
            }
        } finally {
            locks.computeIfPresent(hostId, (k, v) -> {
                v.users--;
                return v.users == 0 ? null : v;
            });
        }
    }

    /** Forgets what Shipir remembers about a host's proxy: the host or its proxy instance is gone. */
    void forget(UUID hostId) {
        stoppedByShipir.remove(hostId);
    }

    /** A deleted host takes its remembered proxy state with it. Runs after the deleting transaction commits. */
    @TransactionalEventListener(fallbackExecution = true)
    void onHostRemoved(HostRemovedEvent event) {
        forget(event.hostId());
    }

    /** A host's proxy lock and the number of callers holding or waiting for it; guarded by {@code locks.compute}. */
    private static final class HostLock {
        final ReentrantLock lock = new ReentrantLock();
        int users;
    }

    private void doSync(UUID hostId) {
        ProxyInstance instance = instances.findByHostId(hostId).orElseThrow(
                () -> new ProxyException(HttpStatus.NOT_FOUND, "PROXY_NOT_FOUND", "No managed proxy on this environment"));
        DockerEndpoint endpoint = access.endpoint(hostId);
        List<ContainerDto> present;
        try {
            present = containers.listContainers(hostId, endpoint);
        } catch (DockerConnectionException e) {
            throw failed("The proxy configuration could not be written (" + ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()) + ")");
        }
        List<ContainerFileWrite> writes = buildWrites(instance, renderable(routes.findByHostId(hostId), present),
                certificates.findByHostId(hostId));
        try {
            ContainerDto proxy = findContainer(hostId, endpoint, instance);
            boolean running = "running".equals(proxy.state());
            boolean stoppedByUs = stoppedByShipir.contains(hostId) && !running;
            if ("restarting".equals(proxy.state())) {
                // the archive API refuses a container that is restarting (e.g. Caddy without a Caddyfile yet)
                containers.stopContainer(hostId, endpoint, proxy.id(), STOP_TIMEOUT_SECONDS);
                stoppedByUs = true;
            }
            writeFiles(hostId, endpoint, proxy.id(), writes, stoppedByUs);
            if (running && instance.getType() == ProxyType.CADDY) {
                reloadCaddy(hostId, endpoint, proxy.id());
            } else if (!running && (stoppedByUs || instance.getType() == ProxyType.CADDY)) {
                containers.restartContainer(hostId, endpoint, proxy.id(), STOP_TIMEOUT_SECONDS);
            }
            stoppedByShipir.remove(hostId);
        } catch (DockerConnectionException e) {
            throw failed("The proxy configuration could not be written (" + ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()) + ")");
        }
    }

    /**
     * Writes into the proxy container. If the write fails after we stopped a restarting container, it is started again
     * here, so a failed sync or purge does not leave the proxy down. A failing start is logged and attached to the write
     * failure, which is what the caller sees.
     */
    private void writeFiles(UUID hostId, DockerEndpoint endpoint, String containerId, List<ContainerFileWrite> writes,
                            boolean stoppedByUs) {
        try {
            files.writeFiles(hostId, endpoint, containerId, ProxyConfigRenderer.CONFIG_DIR, writes, MAX_BYTES);
        } catch (RuntimeException writeFailure) {
            if (stoppedByUs) {
                try {
                    containers.restartContainer(hostId, endpoint, containerId, STOP_TIMEOUT_SECONDS);
                    stoppedByShipir.remove(hostId);
                } catch (RuntimeException startFailure) {
                    stoppedByShipir.add(hostId);
                    writeFailure.addSuppressed(startFailure);
                    log.warn("Could not start the proxy container again after a failed write on host {}: {}", hostId,
                            startFailure.getClass().getSimpleName());
                }
            }
            throw writeFailure;
        }
    }

    /**
     * Routes that point at the container they were bound to. A route whose container is gone, or whose name another
     * container holds now, is left out: the proxy must not forward to whatever answers to that name. A legacy route
     * without an id is rendered by name until the reconciler binds it.
     */
    static List<ProxyRoute> renderable(List<ProxyRoute> all, List<ContainerDto> present) {
        return all.stream().filter(r -> r.getContainerId() == null || present.stream()
                .anyMatch(c -> r.getContainerId().equals(c.id()) && r.getContainerName().equals(c.name()))).toList();
    }

    /** Certificates first, then the custom file, the generated file last (it is the one that refers to the rest). */
    private List<ContainerFileWrite> buildWrites(ProxyInstance instance, List<ProxyRoute> routeList,
                                                 List<ProxyCertificate> certificateList) {
        Map<UUID, ProxyCertificate> byId = certificateList.stream()
                .collect(Collectors.toMap(ProxyCertificate::getId, c -> c));
        ProxyConfigRenderer renderer = renderers.get(instance.getType());
        List<RenderedFile> rendered;
        try {
            rendered = renderer.render(instance, routeList, byId);
        } catch (IllegalArgumentException e) {
            throw new ProxyException(HttpStatus.UNPROCESSABLE_ENTITY, SYNC_FAILED,
                    "The proxy configuration could not be generated: " + e.getMessage());
        }
        List<ContainerFileWrite> writes = new ArrayList<>();
        for (ProxyCertificate c : certificateList) {
            writes.add(new ContainerFileWrite("certs/" + c.getId() + ".crt", utf8(c.getCertPem()), 0644));
            writes.add(new ContainerFileWrite("certs/" + c.getId() + ".key", utf8(decryptKey(c)), 0600));
        }
        writes.add(new ContainerFileWrite(customFileName(instance.getType()), utf8(instance.getCustomConfig()), 0644));
        for (RenderedFile f : rendered) {
            writes.add(new ContainerFileWrite(f.name(), utf8(f.content()), 0644));
        }
        return writes;
    }

    /** Name of the user-editable file next to the generated one; Caddy imports it, Traefik loads the whole directory. */
    static String customFileName(ProxyType type) {
        return type == ProxyType.CADDY ? "custom.caddy" : "custom.yml";
    }

    private String decryptKey(ProxyCertificate c) {
        try {
            return cipher.decrypt(c.getKeyEncrypted());
        } catch (EncryptionKeyMissingException e) {
            throw new ProxyException(HttpStatus.CONFLICT, "ENCRYPTION_KEY_MISSING",
                    "No encryption key is configured, certificate keys cannot be read");
        } catch (SecretDecryptionException e) {
            throw failed("The key of certificate " + c.getName() + " could not be decrypted");
        }
    }

    private ContainerDto findContainer(UUID hostId, DockerEndpoint endpoint, ProxyInstance instance) {
        return locateContainer(hostId, endpoint, instance)
                .orElseThrow(() -> new ProxyContainerUnidentifiedException("The proxy container does not exist; deploy the proxy again"));
    }

    /**
     * The proxy container, found by Shipir's own record and never by labels alone (an image can carry any label). The
     * recorded id wins while that container exists. Otherwise (never recorded, or stale) the one container that mounts
     * the proxy's config volume is taken and recorded; a non-ADMIN cannot mount that volume. More than one such
     * container, or a config volume that does not carry the proxy deployment's project label, is a 502
     * {@code PROXY_SYNC_FAILED}: nothing is written to or run in any container. Empty when no candidate exists.
     */
    private Optional<ContainerDto> locateContainer(UUID hostId, DockerEndpoint endpoint, ProxyInstance instance) {
        List<ContainerDto> all = containers.listContainers(hostId, endpoint);
        String recorded = instance.getContainerId();
        if (recorded != null) {
            Optional<ContainerDto> known = all.stream().filter(c -> recorded.equals(c.id())).findFirst();
            if (known.isPresent()) {
                return known;
            }
        }
        String service = instance.getType() == ProxyType.CADDY ? "caddy" : "traefik";
        // the labels only narrow the inspect calls; they prove nothing
        List<ContainerDto> candidates = all.stream()
                .filter(c -> PROXY_DEPLOYMENT.equals(c.composeProject()) && service.equals(c.composeService()))
                .toList();
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        if (!configVolumeIsTheProxys(hostId, endpoint)) {
            log.warn("The config volume of the proxy on host {} is missing or not labelled as the proxy's; no container is trusted", hostId);
            throw new ProxyContainerUnidentifiedException("The proxy container could not be verified; deploy the proxy again");
        }
        List<ContainerDto> mounting = candidates.stream().filter(c -> mountsConfigVolume(hostId, endpoint, c.id())).toList();
        if (mounting.size() > 1) {
            log.warn("{} containers mount the proxy config volume on host {}; refusing to pick one", mounting.size(), hostId);
            throw new ProxyContainerUnidentifiedException("More than one container uses the proxy configuration volume; the proxy cannot be identified");
        }
        if (mounting.isEmpty()) {
            return Optional.empty();
        }
        ContainerDto found = mounting.get(0);
        instance.setContainerId(found.id());
        instances.save(instance);
        return Optional.of(found);
    }

    /** The volume exists and carries the proxy deployment's Compose project label (a manually created volume has none). */
    private boolean configVolumeIsTheProxys(UUID hostId, DockerEndpoint endpoint) {
        return volumes.list(hostId, endpoint).stream()
                .anyMatch(v -> ProxySetupService.CONFIG_VOLUME.equals(v.name()) && PROXY_DEPLOYMENT.equals(v.composeProject()));
    }

    private boolean mountsConfigVolume(UUID hostId, DockerEndpoint endpoint, String containerId) {
        try {
            ContainerDetailsDto details = containers.inspect(hostId, endpoint, containerId);
            return details != null && details.mounts() != null && details.mounts().stream()
                    .anyMatch(m -> "volume".equals(m.type()) && ProxySetupService.CONFIG_VOLUME.equals(m.name()));
        } catch (DockerConnectionException e) {
            if (e.getCode() == DockerErrorCode.NOT_FOUND) {
                return false; // removed since the listing
            }
            throw e;
        }
    }

    private ProxyInstance instanceOf(UUID hostId) {
        return instances.findByHostId(hostId).orElseThrow(
                () -> new ProxyException(HttpStatus.NOT_FOUND, "PROXY_NOT_FOUND", "No managed proxy on this environment"));
    }

    /**
     * Records the container of the proxy deployment Shipir just ran: the old record is dropped and the container that
     * mounts the config volume is recorded. Fails closed like a sync (502 {@code PROXY_SYNC_FAILED}) when it cannot be
     * identified. Call after Shipir's own deploy or update of the proxy deployment finished.
     */
    public void recordProxyContainer(UUID hostId) {
        exclusive(hostId, () -> {
            ProxyInstance instance = instanceOf(hostId);
            instance.setContainerId(null);
            try {
                findContainer(hostId, access.endpoint(hostId), instance);
            } catch (DockerConnectionException e) {
                throw failed("The proxy could not be reached (" + ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()) + ")");
            }
            return null;
        });
    }

    private void reloadCaddy(UUID hostId, DockerEndpoint endpoint, String containerId) {
        ExecOutcome result = runExec(hostId, endpoint, containerId, CADDY_RELOAD);
        if (result.exitCode() != 0) {
            throw failed("Caddy rejected the configuration: " + result.output());
        }
    }

    /** Result of {@link #execInProxy}: the exit status and cleaned output. */
    public record ExecOutcome(int exitCode, String output) {
    }

    /**
     * Runs a command inside the running proxy container, as an argument list (no shell sees {@code args}: the exec runs without a shell). Used for Caddy's own
     * validation of a configuration. A failure to run it at all is a 502 {@code PROXY_SYNC_FAILED}.
     */
    public ExecOutcome execInProxy(UUID hostId, ProxyType type, List<String> args) {
        DockerEndpoint endpoint = access.endpoint(hostId);
        try {
            ContainerDto proxy = findContainer(hostId, endpoint, instanceOf(hostId));
            if (!"running".equals(proxy.state())) {
                throw failed("The proxy container is not running");
            }
            return runExec(hostId, endpoint, proxy.id(), args);
        } catch (DockerConnectionException e) {
            throw failed("The proxy could not be reached (" + ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()) + ")");
        }
    }

    /** Id of the proxy container of the host (a running one preferred); 502 {@code PROXY_SYNC_FAILED} when there is none. */
    public String proxyContainerId(UUID hostId, ProxyType type) {
        try {
            return findContainer(hostId, access.endpoint(hostId), instanceOf(hostId)).id();
        } catch (DockerConnectionException e) {
            throw failed("The proxy could not be reached (" + ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()) + ")");
        }
    }

    private ExecOutcome runExec(UUID hostId, DockerEndpoint endpoint, String containerId, List<String> command) {
        ExecResult result = exec.run(hostId, endpoint, containerId, command, Duration.ofSeconds(RELOAD_TIMEOUT_SECONDS));
        return new ExecOutcome(result.exitCode(), printable(result.output()));
    }

    private static ProxyException failed(String message) {
        return new ProxyException(HttpStatus.BAD_GATEWAY, SYNC_FAILED, message);
    }

    /** Control characters out, whitespace collapsed, capped. */
    private static String printable(String s) {
        String clean = s.replaceAll("\\e\\[[0-9;]*[A-Za-z]", "").replaceAll("[\\p{Cntrl}&&[^\\n]]", "")
                .replaceAll("\\s*\\n\\s*", " | ").trim();
        clean = clean.replaceAll("^(\\| )+|( \\|)+$", "");
        return clean.length() <= MAX_MESSAGE ? clean : clean.substring(0, MAX_MESSAGE) + "...";
    }

    private static byte[] utf8(String s) {
        return (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
    }
}
