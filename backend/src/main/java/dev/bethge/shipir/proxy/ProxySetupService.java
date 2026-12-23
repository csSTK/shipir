package dev.bethge.shipir.proxy;

import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.common.security.EncryptionKeyMissingException;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.common.security.SecretDecryptionException;
import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.compose.DeploymentRepository;
import dev.bethge.shipir.compose.DeploymentRunService;
import dev.bethge.shipir.compose.DeploymentService;
import dev.bethge.shipir.compose.DeploymentStatus;
import dev.bethge.shipir.compose.DeploymentVersionRepository;
import dev.bethge.shipir.compose.dto.DeploymentCreateRequest;
import dev.bethge.shipir.compose.dto.DeploymentDetailResponse;
import dev.bethge.shipir.compose.dto.DeploymentRunResponse;
import dev.bethge.shipir.compose.dto.DeploymentUpdateRequest;
import dev.bethge.shipir.compose.dto.EnvEntry;
import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.NetworkCreateSpec;
import dev.bethge.shipir.host.HostPortsService;
import dev.bethge.shipir.host.HostResourcesService;
import dev.bethge.shipir.host.ManagedProxyRemoval;
import dev.bethge.shipir.host.dto.HostPortsResponse;
import dev.bethge.shipir.host.dto.ProxyDetectionResponse;
import dev.bethge.shipir.common.exception.CodedException;
import dev.bethge.shipir.proxy.dto.ProxyInstanceView;
import dev.bethge.shipir.proxy.dto.ProxyManagedResponse;
import dev.bethge.shipir.proxy.dto.ProxySetupRequest;
import dev.bethge.shipir.proxy.dto.ProxySetupResponse;
import dev.bethge.shipir.proxy.dto.ProxyUpdateRequest;
import dev.bethge.shipir.proxy.dto.SetupBlockedReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Sets up, changes and removes the managed reverse proxy of a host. The proxy is an ordinary Compose deployment
 * ({@value ProxySyncService#PROXY_DEPLOYMENT}) built from {@link ManagedProxyTemplates}; its {@code .env} carries the
 * ACME e-mail and the DNS provider settings. After a deploy has finished the routes and certificates are pushed into
 * the container by {@link ProxySyncService}.
 *
 * <p>Writes need ADMIN and OPERATE on the host. DNS credentials exist as {@link SecretCipher} ciphertext plus a hint
 * and appear in the deployment's encrypted env only; they are never returned, audited or logged.
 */
@Service
public class ProxySetupService implements ManagedProxyRemoval {

    private static final Logger log = LoggerFactory.getLogger(ProxySetupService.class);

    /** Leftover entry of an asked removal that could not look at the host; the UI translates it. */
    private static final String VOLUMES_UNCHECKED = "proxy volumes not checked";

    static final Duration DEPLOY_WAIT = Duration.ofMinutes(15);
    static final long POLL_MILLIS = 500;
    /** Compose project name + volume name of the template's config volume. */
    static final String CONFIG_VOLUME = ProxySyncService.PROXY_DEPLOYMENT + "_shipir-proxy-config";
    /** The same for the Traefik template's ACME storage. */
    static final String ACME_VOLUME = ProxySyncService.PROXY_DEPLOYMENT + "_shipir-proxy-acme";
    /** The same for the Caddy template's data volume: ACME account key and all issued private keys. */
    static final String DATA_VOLUME = ProxySyncService.PROXY_DEPLOYMENT + "_shipir-proxy-data";
    /**
     * Every volume of every managed template. The setup check and the removal use all of them whatever the proxy type,
     * because a host that switched types keeps the other type's volume.
     */
    static final List<String> VOLUMES = List.of(CONFIG_VOLUME, ACME_VOLUME, DATA_VOLUME);
    private static final List<Integer> PROXY_PORTS = List.of(80, 443);

    private final ProxyInstanceRepository instances;
    private final ProxyRouteRepository routes;
    private final DeploymentRepository deploymentRepository;
    private final DeploymentService deployments;
    private final DeploymentVersionRepository versions;
    private final DeploymentRunService runs;
    private final ManagedProxyTemplates templates;
    private final ProxySyncService sync;
    private final ProxyHostAccess access;
    private final HostResourcesService resources;
    private final HostPortsService ports;
    private final NetworkService networks;
    private final VolumeService volumes;
    private final SecretCipher cipher;

    ProxySetupService(ProxyInstanceRepository instances, ProxyRouteRepository routes,
                      DeploymentRepository deploymentRepository, DeploymentService deployments, DeploymentRunService runs,
                      ManagedProxyTemplates templates, ProxySyncService sync, ProxyHostAccess access,
                      HostResourcesService resources, HostPortsService ports, NetworkService networks, VolumeService volumes, SecretCipher cipher,
                      DeploymentVersionRepository versions) {
        this.versions = versions;
        this.instances = instances;
        this.routes = routes;
        this.deploymentRepository = deploymentRepository;
        this.deployments = deployments;
        this.runs = runs;
        this.templates = templates;
        this.sync = sync;
        this.access = access;
        this.resources = resources;
        this.ports = ports;
        this.networks = networks;
        this.volumes = volumes;
        this.cipher = cipher;
    }

    /** The managed proxy, or why none can be set up. Any role that sees the host. */
    public ProxyManagedResponse view(UUID hostId) {
        access.requireView(hostId);
        return instances.findByHostId(hostId)
                .map(i -> new ProxyManagedResponse(toView(i), null, List.of()))
                .orElseGet(() -> new ProxyManagedResponse(null, blockedReason(hostId),
                        access.isAdmin() ? ownVolumes(hostId) : List.of()));
    }

    @Auditable(action = "PROXY_SETUP", targetType = "PROXY", targetId = "#hostId",
            details = "{'type': #request.type()?.name(), 'defaultCertMode': #request.defaultCertMode()?.name()}")
    public ProxySetupResponse setup(UUID hostId, ProxySetupRequest request, String username) {
        access.requireAdminOperate(hostId);
        ProxySetupRules.validate(request);
        return sync.exclusive(hostId, () -> setupLocked(hostId, request, username));
    }

    private ProxySetupResponse setupLocked(UUID hostId, ProxySetupRequest r, String username) {
        if (instances.findByHostId(hostId).isPresent()) {
            throw new ProxyException(HttpStatus.CONFLICT, "PROXY_EXISTS", "This environment already has a managed proxy");
        }
        SetupBlockedReason blocked = blockedReason(hostId);
        // UNKNOWN only occurs for callers who do not see the whole host; a setup needs ADMIN, who always does
        if (blocked != null && blocked != SetupBlockedReason.UNKNOWN) {
            throw new ProxyException(HttpStatus.CONFLICT, "PROXY_SETUP_BLOCKED",
                    blocked == SetupBlockedReason.EXISTING_PROXY
                            ? "Another reverse proxy already runs on this environment"
                            : "Port 80 or 443 is already in use on this environment",
                    List.of(blocked.name()));
        }
        Map<String, String> credentials = r.dnsCredentials() == null ? Map.of() : r.dnsCredentials();
        String email = blankToNull(r.acmeEmail());
        ProxyInstance instance = ProxyInstance.create(hostId, r.type(), email, r.defaultCertMode());
        if (!credentials.isEmpty()) {
            instance.setDnsCredentials(r.dnsProvider(), encrypt(ProxyEnv.serialize(credentials)), ProxyEnv.hint(credentials));
        } else {
            instance.setDnsCredentials(r.dnsProvider(), null, null);
        }
        DockerEndpoint endpoint = access.endpoint(hostId);
        requireNoForeignVolumes(hostId, endpoint);
        ensureNetwork(hostId, endpoint);
        try {
            instance = instances.saveAndFlush(instance);
        } catch (DataIntegrityViolationException e) {
            throw new ProxyException(HttpStatus.CONFLICT, "PROXY_EXISTS", "This environment already has a managed proxy");
        }
        DeploymentDetailResponse deployment;
        try {
            deployment = deployments.createSystemManaged(hostId, new DeploymentCreateRequest(ProxySyncService.PROXY_DEPLOYMENT,
                    templates.yaml(r.type()), ProxyEnv.entries(r.type(), email, r.dnsProvider(), credentials)), username);
        } catch (DeploymentException e) {
            instances.delete(instance);
            throw fromDeployment(e);
        }
        instance.linkDeployment(deployment.id());
        instance = instances.save(instance);
        DeploymentRunResponse run;
        try {
            run = runs.deploy(hostId, deployment.id(), username);
        } catch (DeploymentException e) {
            rollbackSetup(hostId, deployment.id(), instance);
            throw fromDeployment(e);
        }
        syncWhenDeployed(hostId, deployment.id());
        return new ProxySetupResponse(toView(instance), run.runId());
    }

    @Auditable(action = "PROXY_UPDATE", targetType = "PROXY", targetId = "#hostId",
            details = "{'defaultCertMode': #request.defaultCertMode()?.name(), 'dnsCredentialsReplaced': "
                    + "#request.dnsCredentials() != null && !#request.dnsCredentials().isEmpty(), "
                    + "'dnsCredentialsRemoved': #request.removeDnsCredentials() == true}")
    public ProxySetupResponse update(UUID hostId, ProxyUpdateRequest request, String username) {
        access.requireAdminOperate(hostId);
        ProxySetupRules.validate(request);
        return sync.exclusive(hostId, () -> updateLocked(hostId, request, username));
    }

    private ProxySetupResponse updateLocked(UUID hostId, ProxyUpdateRequest r, String username) {
        ProxyInstance instance = instances.findByHostId(hostId).orElseThrow(ProxySetupService::notFound);
        ProxyType type = instance.getType();
        boolean replace = r.dnsCredentials() != null && !r.dnsCredentials().isEmpty();
        boolean remove = Boolean.TRUE.equals(r.removeDnsCredentials());

        String email = r.acmeEmail() == null ? instance.getAcmeEmail() : blankToNull(r.acmeEmail());
        CertMode mode = r.defaultCertMode() == null ? instance.getDefaultCertMode() : r.defaultCertMode();
        ProxySetupRules.validateEmail(type, email);
        ProxySetupRules.validateMode(type, mode);
        if (type == ProxyType.CADDY && (replace || remove || r.dnsProvider() != null)) {
            throw new ProxyException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_FOR_PROXY",
                    "DNS provider credentials are only supported with Traefik");
        }

        String provider = remove ? null : r.dnsProvider() != null ? r.dnsProvider() : instance.getDnsProvider();
        Map<String, String> credentials = remove ? Map.of()
                : replace ? r.dnsCredentials() : storedCredentials(instance);
        if (!remove && !replace && !Objects.equals(provider, instance.getDnsProvider())) {
            throw new ProxyException(HttpStatus.BAD_REQUEST, "DNS_CREDENTIALS_REQUIRED",
                    "Changing the DNS provider needs its credentials");
        }
        boolean dnsNeeded = mode == CertMode.ACME_DNS || routes.findByHostId(hostId).stream()
                .anyMatch(rt -> rt.getCertMode() == CertMode.ACME_DNS);
        if (dnsNeeded && (provider == null || credentials.isEmpty())) {
            throw new ProxyException(remove ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST,
                    remove ? "DNS_IN_USE" : "DNS_CREDENTIALS_REQUIRED",
                    "The DNS challenge is in use and needs a DNS provider and its credentials");
        }

        boolean staticChanged = type == ProxyType.TRAEFIK && (!Objects.equals(email, instance.getAcmeEmail())
                || !Objects.equals(provider, instance.getDnsProvider()) || replace || remove);
        if (staticChanged && instance.getDeploymentId() == null) {
            throw new ProxyException(HttpStatus.CONFLICT, "PROXY_DEPLOYMENT_MISSING",
                    "The proxy deployment no longer exists; remove the proxy and set it up again");
        }
        byte[] encryptedCredentials = replace ? encrypt(ProxyEnv.serialize(credentials)) : null;
        // Redeploy first, persist after: if the compose update or the deploy fails, the stored state still differs
        // from what runs, so a retry with the same body recomputes staticChanged and redeploys again.
        String runId = null;
        UUID redeployed = null;
        UUID deploymentId = instance.getDeploymentId();
        if (deploymentId != null) {
            try {
                String yaml = deployments.get(hostId, deploymentId).yaml();
                // a proxy set up before the templates named digests: every settings change stores the pinned image
                String pinned = templates.pinImage(type, yaml);
                if (staticChanged || !pinned.equals(yaml)) {
                    // null keeps the stored .env, with whatever an admin added to it
                    deployments.update(hostId, deploymentId, new DeploymentUpdateRequest(pinned,
                            staticChanged ? ProxyEnv.entries(type, email, provider, credentials) : null), username);
                }
                if (staticChanged) {
                    runId = runs.deploy(hostId, deploymentId, username).runId();
                    redeployed = deploymentId;
                }
            } catch (DeploymentException e) {
                if (staticChanged) {
                    throw fromDeployment(e);
                }
                // the change itself needs no compose file; the next one tries again
                log.warn("Could not pin the proxy image of host {}: {}", hostId, e.code());
            }
        }
        instance.configure(email, mode);
        if (replace) {
            instance.setDnsCredentials(provider, encryptedCredentials, ProxyEnv.hint(credentials));
        } else if (remove) {
            instance.setDnsCredentials(null, null, null);
        }
        instance = instances.save(instance);
        if (redeployed != null) {
            syncWhenDeployed(hostId, redeployed);
        } else {
            sync.sync(hostId);
        }
        return new ProxySetupResponse(toView(instance), runId);
    }

    /**
     * Stops and deletes the proxy deployment, detaches the routed containers from the proxy network and deletes the
     * instance with its routes. Uploaded certificates stay. The config volume (it holds the decrypted certificate keys) is deleted
     * unless the proxy's project did not create it; the certificate storage volumes (Traefik ACME, Caddy data) and the network stay.
     */
    @Auditable(action = "PROXY_REMOVE", targetType = "PROXY", targetId = "#hostId")
    public void remove(UUID hostId) {
        access.requireAdminOperate(hostId);
        sync.exclusive(hostId, () -> {
            removeLocked(hostId);
            return null;
        });
    }

    /** Returns whether no config volume of ours is left (a failure there never fails the removal). */
    private boolean removeLocked(UUID hostId) {
        ProxyInstance instance = instances.findByHostId(hostId).orElseThrow(ProxySetupService::notFound);
        if (instance.getDeploymentId() != null) {
            try {
                deployments.delete(hostId, instance.getDeploymentId());
            } catch (DeploymentException e) {
                if (!"DEPLOYMENT_NOT_FOUND".equals(e.code())) {
                    throw fromDeployment(e);
                }
            }
        }
        List<ProxyRoute> hostRoutes = routes.findByHostId(hostId);
        DockerEndpoint endpoint = access.endpoint(hostId);
        Set<String> containerNames = new LinkedHashSet<>();
        hostRoutes.forEach(rt -> containerNames.add(rt.getContainerName()));
        for (String container : containerNames) {
            try {
                networks.disconnectContainer(hostId, endpoint, ProxySyncService.PROXY_NETWORK, container);
            } catch (DockerConnectionException e) {
                if (e.getCode() != DockerErrorCode.NOT_FOUND) {
                    log.warn("Could not detach container {} from {} on host {}: {}", container,
                            ProxySyncService.PROXY_NETWORK, hostId, e.getCode());
                }
            }
        }
        routes.deleteAll(hostRoutes);
        instances.delete(instance);
        return removeConfigVolume(hostId, endpoint);
    }

    /**
     * Used when the environment is deleted with "also remove the managed proxy": the normal removal (compose down,
     * routes, config volume), then the certificate storage volumes and the proxy network if no container uses it. Any Docker or
     * Compose failure is reported in the result instead of thrown, so the host can still be deleted. Runs
     * synchronously; compose down is bounded by {@code shipir.compose.timeout}, the Docker calls by their own timeouts.
     */
    @Override
    public List<String> removeBestEffort(UUID hostId) {
        access.requireAdminOperate(hostId);
        if (instances.findByHostId(hostId).isEmpty()) {
            return removeKeptVolumes(hostId);
        }
        List<String> volumesAndNetwork = new ArrayList<>(VOLUMES.stream().map(v -> "volume " + v).toList());
        volumesAndNetwork.add("network " + ProxySyncService.PROXY_NETWORK);
        List<String> everything = new ArrayList<>(List.of("project " + ProxySyncService.PROXY_DEPLOYMENT));
        everything.addAll(volumesAndNetwork);
        boolean configVolumeGone;
        try {
            configVolumeGone = sync.exclusive(hostId, () -> removeLocked(hostId));
        } catch (ProxyException e) {
            if ("PROXY_NOT_FOUND".equals(e.code())) {
                return List.of();
            }
            log.warn("Could not remove the managed proxy of host {}: {}", hostId, e.code());
            return everything;
        } catch (RuntimeException e) {
            log.warn("Could not remove the managed proxy of host {}: {}", hostId, e.toString());
            return everything;
        }
        List<String> leftovers = new ArrayList<>();
        try {
            DockerEndpoint endpoint = access.endpoint(hostId);
            Set<String> foreign = foreignVolumes(hostId, endpoint);
            for (String volume : VOLUMES) {
                if (foreign.contains(volume)) {
                    continue; // not ours: neither removed nor reported
                }
                // the normal removal above already tried the config volume
                boolean gone = CONFIG_VOLUME.equals(volume) ? configVolumeGone : removeVolumeQuietly(hostId, endpoint, volume);
                if (!gone) {
                    leftovers.add("volume " + volume);
                }
            }
            if (!removeNetworkIfUnused(hostId, endpoint)) {
                leftovers.add("network " + ProxySyncService.PROXY_NETWORK);
            }
        } catch (RuntimeException e) {
            log.warn("Could not clean up the proxy volumes and network of host {}: {}", hostId, e.toString());
            return volumesAndNetwork;
        }
        return leftovers;
    }

    @Override
    public List<String> keptVolumes(UUID hostId) {
        if (!access.isAdmin() || instances.findByHostId(hostId).isPresent()) {
            return List.of();
        }
        return ownVolumes(hostId).stream().map(v -> "volume " + v).toList();
    }

    /** Removes what a removed proxy kept; returns what is still there. */
    private List<String> removeKeptVolumes(UUID hostId) {
        try {
            // exclusive: a setup running meanwhile would adopt the very volumes this deletes
            return sync.exclusive(hostId, () -> {
                if (instances.findByHostId(hostId).isPresent()) {
                    return List.<String>of();
                }
                DockerEndpoint endpoint = access.endpoint(hostId);
                logKept(hostId, foreignVolumes(hostId, endpoint));
                List<String> own = listOwnVolumes(hostId);
                if (own.isEmpty()) {
                    return List.<String>of();
                }
                return own.stream().filter(v -> !removeVolumeQuietly(hostId, endpoint, v)).map(v -> "volume " + v).toList();
            });
        } catch (RuntimeException e) {
            log.warn("Could not clean up the kept proxy volumes of host {}: {}", hostId, e.getClass().getSimpleName());
            return List.of(VOLUMES_UNCHECKED);
        }
    }

    /**
     * The volumes of the proxy's names that its own Compose project created; a foreign one of that name is not listed.
     * Empty when the host cannot be asked: nobody knows then whether there ever was a proxy.
     */
    private List<String> ownVolumes(UUID hostId) {
        try {
            return listOwnVolumes(hostId);
        } catch (RuntimeException e) {
            log.warn("Could not look for proxy volumes on host {}: {}", hostId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    private List<String> listOwnVolumes(UUID hostId) {
        return volumes.list(hostId, access.endpoint(hostId)).stream()
                .filter(v -> VOLUMES.contains(v.name()) && ProxySyncService.PROXY_DEPLOYMENT.equals(v.composeProject()))
                .map(v -> v.name()).sorted().toList();
    }

    private boolean removeVolumeQuietly(UUID hostId, DockerEndpoint endpoint, String name) {
        try {
            volumes.removeVolume(hostId, endpoint, name);
            return true;
        } catch (DockerConnectionException e) {
            if (e.getCode() == DockerErrorCode.NOT_FOUND) {
                return true;
            }
            log.warn("Could not remove volume {} on host {}: {}", name, hostId, e.getCode());
            return false;
        }
    }

    /** True when the network is gone afterwards; false when it is still used by a container or could not be removed. */
    private boolean removeNetworkIfUnused(UUID hostId, DockerEndpoint endpoint) {
        try {
            var network = networks.list(hostId, endpoint).stream()
                    .filter(n -> ProxySyncService.PROXY_NETWORK.equals(n.name())).findFirst();
            if (network.isEmpty()) {
                return true;
            }
            if (network.get().containerCount() > 0) {
                return false;
            }
            networks.removeNetwork(hostId, endpoint, network.get().id());
            return true;
        } catch (DockerConnectionException e) {
            if (e.getCode() == DockerErrorCode.NOT_FOUND) {
                return true;
            }
            log.warn("Could not remove network {} on host {}: {}", ProxySyncService.PROXY_NETWORK, hostId, e.getCode());
            return false;
        }
    }

    /** The config volume holds the decrypted certificate keys; the certificate storage volumes stay. Best effort. */
    private boolean removeConfigVolume(UUID hostId, DockerEndpoint endpoint) {
        try {
            Set<String> foreign = foreignVolumes(hostId, endpoint);
            logKept(hostId, foreign);
            if (foreign.contains(CONFIG_VOLUME)) {
                return true;
            }
        } catch (RuntimeException e) {
            log.warn("Could not check the owner of the proxy config volume on host {}: {}", hostId,
                    e.getClass().getSimpleName());
            return false;
        }
        return removeVolumeQuietly(hostId, endpoint, CONFIG_VOLUME);
    }

    private static void logKept(UUID hostId, Set<String> foreign) {
        foreign.forEach(name -> log.warn("Keeping volume {} on host {}: the managed proxy's project did not create it",
                name, hostId));
    }

    /** EXISTING_PROXY, PORTS_IN_USE, UNKNOWN (caller does not see the whole host) or null (a setup is possible). */
    private SetupBlockedReason blockedReason(UUID hostId) {
        try {
            ProxyDetectionResponse detected = resources.proxy(hostId);
            if (!detected.visible()) {
                return SetupBlockedReason.UNKNOWN;
            }
            if (detected.proxy() != null) {
                return SetupBlockedReason.EXISTING_PROXY;
            }
            HostPortsResponse report = ports.report(hostId, "80,443");
            boolean busy = report.suggestions().stream()
                    .anyMatch(s -> PROXY_PORTS.contains(s.preferred()) && !Integer.valueOf(s.preferred()).equals(s.free()));
            return busy ? SetupBlockedReason.PORTS_IN_USE : null;
        } catch (ProxyException e) {
            throw e;
        } catch (RuntimeException e) {
            if (e instanceof CodedException coded) {
                // HostException: its status is not visible here; the codes it uses for "not there" are these
                HttpStatus status = switch (coded.code()) {
                    case "HOST_NOT_FOUND" -> HttpStatus.NOT_FOUND;
                    case "FORBIDDEN" -> HttpStatus.FORBIDDEN;
                    default -> HttpStatus.BAD_GATEWAY;
                };
                throw new ProxyException(status, coded.code(), e.getMessage());
            }
            throw e;
        }
    }

    /**
     * Refuses a setup while a volume of the proxy's names exists that its own deployment did not create (shipr-kqbc.97):
     * Compose would reuse it and the proxy would write its ACME account keys and certificates into storage someone else
     * controls. Compose labels the volumes it creates with the project, so a volume labelled {@code shipir-proxy} is the
     * proxy's own (left by an earlier failed setup, or kept when the proxy was removed) and is reused; a volume with no or
     * another project label (made by hand, or by another deployment) is refused. Non-ADMIN users can no longer create
     * these names; this catches volumes from before that rule. Fails closed when the volumes cannot be listed.
     */
    private void requireNoForeignVolumes(UUID hostId, DockerEndpoint endpoint) {
        Set<String> foreign;
        try {
            foreign = foreignVolumes(hostId, endpoint);
        } catch (DockerConnectionException e) {
            throw access.dockerFailure(e);
        }
        if (!foreign.isEmpty()) {
            throw new ProxyException(HttpStatus.CONFLICT, "PROXY_VOLUME_FOREIGN", "The volume " + String.join(", ", foreign)
                    + " already exists but was not created by the managed proxy, so it may be readable by others. Check what uses it,"
                    + " delete it on the Volumes page, then set up the proxy again.", List.copyOf(foreign));
        }
    }

    /** Existing volumes of the proxy's names that its own Compose project did not create. */
    private Set<String> foreignVolumes(UUID hostId, DockerEndpoint endpoint) {
        return volumes.list(hostId, endpoint).stream()
                .filter(v -> VOLUMES.contains(v.name()))
                .filter(v -> !ProxySyncService.PROXY_DEPLOYMENT.equals(v.composeProject()))
                .map(v -> v.name()).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void ensureNetwork(UUID hostId, DockerEndpoint endpoint) {
        try {
            boolean exists = networks.list(hostId, endpoint).stream()
                    .anyMatch(n -> ProxySyncService.PROXY_NETWORK.equals(n.name()));
            if (!exists) {
                networks.createNetwork(hostId, endpoint,
                        new NetworkCreateSpec(ProxySyncService.PROXY_NETWORK, null, false, null));
            }
        } catch (DockerConnectionException e) {
            if (e.getCode() != DockerErrorCode.NAME_TAKEN) {
                throw access.dockerFailure(e);
            }
        }
    }

    /**
     * Waits (on a virtual thread) until the deployment run has finished, then syncs if the deployment is running. A
     * failed sync is logged; the next change or an update of the proxy retries it.
     */
    private void syncWhenDeployed(UUID hostId, UUID deploymentId) {
        Thread.ofVirtual().name("proxy-sync-" + hostId).start(() -> SystemScope.run(() -> {
            try {
                if (!awaitRun(deploymentId)) {
                    log.warn("Proxy deployment {} did not finish in time; configuration not synced", deploymentId);
                    return;
                }
                DeploymentStatus status = deploymentRepository.findById(deploymentId)
                        .map(d -> d.getStatus()).orElse(null);
                if (status != DeploymentStatus.RUNNING) {
                    log.warn("Proxy deployment {} ended as {}; configuration not synced", deploymentId, status);
                    return;
                }
                sync.recordProxyContainer(hostId);
                sync.sync(hostId);
            } catch (RuntimeException e) {
                log.warn("Proxy configuration of host {} could not be synced after the deploy: {}", hostId, e.toString());
            }
        }));
    }

    private boolean awaitRun(UUID deploymentId) {
        long deadline = System.nanoTime() + DEPLOY_WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                // the lock is held for the length of a run; getting it means the run is over
                deployments.whileNoRunInProgress(deploymentId, () -> null);
                return true;
            } catch (DeploymentException e) {
                if (!"DEPLOYMENT_IN_PROGRESS".equals(e.code())) {
                    throw e;
                }
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private void rollbackSetup(UUID hostId, UUID deploymentId, ProxyInstance instance) {
        try {
            deployments.delete(hostId, deploymentId);
        } catch (RuntimeException e) {
            log.warn("Could not remove proxy deployment {} after a failed start: {}", deploymentId, e.toString());
        }
        instances.delete(instance);
    }

    private Map<String, String> storedCredentials(ProxyInstance instance) {
        byte[] encrypted = instance.getDnsCredentialsEncrypted();
        if (encrypted == null) {
            return Map.of();
        }
        try {
            return ProxyEnv.parse(cipher.decrypt(encrypted));
        } catch (EncryptionKeyMissingException e) {
            throw keyMissing();
        } catch (SecretDecryptionException e) {
            throw new ProxyException(HttpStatus.BAD_GATEWAY, "DECRYPTION_FAILED",
                    "Stored DNS credentials could not be decrypted");
        }
    }

    private byte[] encrypt(String text) {
        try {
            return cipher.encrypt(text);
        } catch (EncryptionKeyMissingException e) {
            throw keyMissing();
        }
    }

    private ProxyInstanceView toView(ProxyInstance i) {
        DeploymentStatus status = i.getDeploymentId() == null ? null
                : deploymentRepository.findById(i.getDeploymentId()).map(d -> d.getStatus()).orElse(null);
        return new ProxyInstanceView(i.getType(), i.getAcmeEmail(), i.getDefaultCertMode(), i.getDnsProvider(),
                i.getDnsCredentialsHint(), i.getDeploymentId(), status, redeployNeeded(i.getDeploymentId()));
    }

    private boolean redeployNeeded(UUID deploymentId) {
        return deploymentId != null && access.isAdmin() && versions.findByDeploymentIdOrderByCreatedAtDesc(deploymentId)
                .stream().findFirst()
                // only a successful run proves what runs: a failed or interrupted one leaves the old container
                .map(v -> !v.isDeploySucceeded() || !templates.pin(v.getYamlContent()).equals(v.getYamlContent()))
                .orElse(false);
    }

    private static ProxyException fromDeployment(DeploymentException e) {
        // Compose output can echo interpolated .env values (DNS credentials): the message of a DeploymentException
        // is a fixed text, its detail lines are compose output and are not passed on.
        return new ProxyException(e.status(), e.code(), e.getMessage());
    }

    private static ProxyException keyMissing() {
        return new ProxyException(HttpStatus.CONFLICT, "ENCRYPTION_KEY_MISSING",
                "DNS credentials need shipir.encryption-key (SHIPIR_ENCRYPTION_KEY) to be stored");
    }

    private static ProxyException notFound() {
        return new ProxyException(HttpStatus.NOT_FOUND, "PROXY_NOT_FOUND", "No managed proxy on this environment");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
