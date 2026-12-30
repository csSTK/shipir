package dev.bethge.shipir.compose.validation;

import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionException;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeOptions;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.compose.file.ComposeGraphHasher;
import dev.bethge.shipir.common.util.ReservedNames;
import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.VolumeDto;
import dev.bethge.shipir.host.ProxyImageGuard;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.NetworkDto;
import dev.bethge.shipir.docker.dto.NetworkCreateSpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The central gate that keeps non-ADMIN users from reaching host root through Compose. It mirrors the rules of manual
 * container creation (privileged, host networking, bind mounts need ADMIN) and evaluates the parsed output of
 * {@code docker compose config --format json}, never the raw text, so anchors, {@code extends} and {@code include} cannot
 * hide a setting. Networks: no predefined {@code host}/{@code none}, driver bridge only, external or named networks must belong to this project (shipr-miho.5). Denied for non-ADMIN: {@code privileged}, {@code cap_add}, {@code pid}/{@code ipc}/{@code network_mode}
 * {@code host}, {@code devices}, {@code security_opt}, {@code userns_mode}, every bind mount (also via volume
 * {@code driver_opts}, and {@code secrets}/{@code configs} with {@code file:} that a service mounts, which compose bind-mounts),
 * existing containers or volumes of the deployment that already reach the host's files, {@code use_api_socket}, {@code uts}/{@code cgroup} host, {@code cgroup_parent},
 * {@code device_cgroup_rules}, {@code gpus}, {@code annotations}, device reservations, {@code container:} namespaces, {@code volumes_from}, build
 * {@code privileged}/{@code network: host}/{@code entitlements}/{@code ssh}, build {@code cache_to}, a {@code cache_from} that
 * is more than an image reference, template expressions in build settings, build secrets from variables that steer the build
 * tool, a policy file beside the Dockerfile ({@code <dockerfile>.rego}, which buildx loads by itself), and build {@code context}/{@code dockerfile}/{@code additional_contexts}
 * outside the directory ({@code sysctls} and {@code group_add} are allowed by decision), a building service tagged as an image of
 * the managed proxy, and named volumes outside the allowlist (driver local or unset; no {@code driver_opts.type}, or tmpfs; any
 * other driver or filesystem type such as nfs, cifs, fuse.* is denied, shipr-kqbc.19), plus {@code secrets}/{@code configs} files
 * outside the deployment directory and (see {@link ComposeFilePolicy}) {@code env_file}/{@code include}/{@code extends} paths
 * outside it, and {@code pre_start} hooks and top-level {@code jobs} as a whole (they define containers of their own, none
 * of the rules above look into them). Named volumes stay allowed. Callers decide who is ADMIN; this class only evaluates.
 */
@Service
public class ComposeSecurityPolicy {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final ComposeExecutionService execution;
    private final ComposeFileRepository files;
    private final VolumeService volumeService;
    private final NetworkService networkService;

    private final ContainerService containerService;
    private final ProxyImageGuard proxyImages;

    public ComposeSecurityPolicy(ComposeExecutionService execution, ComposeFileRepository files, VolumeService volumeService,
                                 NetworkService networkService, ContainerService containerService, ProxyImageGuard proxyImages) {
        this.containerService = containerService;
        this.proxyImages = proxyImages;
        this.execution = execution;
        this.files = files;
        this.volumeService = volumeService;
        this.networkService = networkService;
    }

    /**
     * Runs {@code docker compose --profile * config --format json} (services behind a profile are only part of the output
     * when their profile is enabled, and any run may enable them) for the stored deployment and returns the violations (empty = allowed).
     *
     * @param composeFile compose file inside the deployment directory (Git checkout); null = the default file
     * @throws ComposeExecutionException if compose cannot run or its output cannot be read (fail closed)
     * @throws DeploymentException 403 {@code REMOTE_BIND_MOUNT_DENIED} if the file is fine but containers of the
     *         deployment still reach the server's files
     */
    public List<String> violations(UUID hostId, String deploymentName, DockerEndpoint endpoint, Path composeFile) {
        ComposeProcessResult result = execution.execute(hostId, deploymentName, ComposeCommand.CONFIG_JSON, endpoint,
                line -> { }, composeFile, null, ComposeOptions.ofProfiles(List.of(ComposeOptions.ALL_PROFILES)));
        if (!result.success()) {
            throw new ComposeExecutionException("docker compose config failed", null);
        }
        Path allowedDir = files.deploymentDir(hostId, deploymentName);
        JsonNode config = parse(result.output());
        List<String> violations = new ArrayList<>(violationsOf(config, allowedDir));
        violations.addAll(volumeViolationsOnHost(hostId, deploymentName, endpoint, namedVolumes(config)));
        violations.addAll(networkOwnershipViolations(hostId, deploymentName, endpoint, namedNetworks(config), networkModeNames(config)));
        violations.addAll(proxyImageViolations(hostId, config));
        violations.addAll(ComposeFilePolicy.violations(composeFileOf(allowedDir, composeFile), allowedDir, true));
        // only a file that is otherwise fine gets this refusal: one that still names a mount is told what to change first
        if (violations.isEmpty()) {
            requireNoServerMountAttached(hostId, deploymentName, endpoint);
        }
        return violations;
    }

    /**
     * Places where the compose configuration of the stored deployment points into a path the graph hash does not cover
     * ({@code <dir>/.shipir-backups}, {@code <dir>/repo/.git}, {@code <dir>/compose.rollback.yaml}): resolved config values (bind sources, build contexts, ...)
     * and the raw {@code env_file}/{@code include}/{@code extends}/... targets. Empty = nothing references them. A deploy
     * that has references must not store a hash, since content there could change without changing the hash (shipr-kqbc.42).
     *
     * @throws ComposeExecutionException if compose cannot run or its output cannot be read (caller fails closed)
     */
    public List<String> unhashedPathReferences(UUID hostId, String deploymentName, DockerEndpoint endpoint, Path composeFile) {
        ComposeProcessResult result = execution.execute(hostId, deploymentName, ComposeCommand.CONFIG_JSON, endpoint,
                line -> { }, composeFile, null, ComposeOptions.ofProfiles(List.of(ComposeOptions.ALL_PROFILES)));
        if (!result.success()) {
            throw new ComposeExecutionException("docker compose config failed", null);
        }
        Path dir = files.deploymentDir(hostId, deploymentName);
        List<Path> unhashed = new ArrayList<>();
        for (Path p : ComposeGraphHasher.unhashedPaths(dir)) {
            Path real = real(p);
            if (real == null) {
                throw new ComposeExecutionException("Deployment directory cannot be resolved", null);
            }
            unhashed.add(real);
        }
        List<String> references = new ArrayList<>();
        collectUnhashedReferences(parse(result.output()), "", unhashed, references);
        references.addAll(ComposeFilePolicy.unhashedReferences(composeFileOf(dir, composeFile), dir, unhashed));
        return references;
    }

    private static void collectUnhashedReferences(JsonNode node, String where, List<Path> unhashed, List<String> references) {
        if (node.isObject()) {
            node.propertyStream().forEach(e -> collectUnhashedReferences(e.getValue(), where.isEmpty() ? e.getKey() : where + "." + e.getKey(), unhashed, references));
        } else if (node.isArray()) {
            int i = 0;
            for (JsonNode item : node) {
                collectUnhashedReferences(item, where + "[" + i++ + "]", unhashed, references);
            }
        } else if (node.isTextual() && node.asString().startsWith("/")) {
            Path real = real(Path.of(node.asString()));
            if (real != null && unhashed.stream().anyMatch(real::startsWith)) {
                references.add(where + ": " + node.asString());
            }
        }
    }

    /** A top-level volume: the resolved Docker volume name (compose's {@code name}, else the key) and whether it is {@code external}. */
    record NamedVolume(String name, boolean external) { }

    /** All top-level volumes: key in the compose file -> resolved name and external flag. */
    static Map<String, NamedVolume> namedVolumes(JsonNode config) {
        Map<String, NamedVolume> result = new LinkedHashMap<>();
        config.path("volumes").propertyStream().forEach(entry -> result.put(entry.getKey(),
                new NamedVolume(entry.getValue().path("name").asString(entry.getKey()), entry.getValue().path("external").asBoolean(false))));
        return result;
    }

    /**
     * Non-ADMIN may only attach to Docker volumes that belong to this deployment (shipr-kqbc.36), so they cannot mount another
     * deployment's or an ADMIN-created volume by name. This holds for {@code external: true} volumes (must exist and carry this
     * project's label) and for volumes with an explicit {@code name:} (Compose would silently attach to an existing volume of that
     * name): an existing volume of the resolved name must carry this project's {@code com.docker.compose.project} label; a name that
     * does not exist yet is fine. The label is read through the {@code docker/} abstraction; if it cannot be read the check
     * fails closed (an exception, never "allowed").
     *
     * <p>An existing volume of this deployment must also be plain storage: its real driver options count, not only those in
     * the file (an ADMIN's earlier deploy may have created it as a bind of a host folder). Fails closed if it cannot be inspected.
     *
     * <p><b>Residual risk (shipr-kqbc.52):</b> this is a time-of-check/time-of-use check. A volume of a checked name that is
     * created (or relabelled) on the host after this check and before {@code docker compose} starts is not rechecked, so
     * someone with Docker access to the same host could race a foreign volume into the deployment. Same class as the graph
     * hash window between check and process start. Accepted: a recheck after {@code up} would come too late (the container
     * has already mounted it), Compose offers no lock, and creating volumes on the host already needs Docker access of
     * equal or higher trust than the non-ADMIN user.
     */
    private List<String> volumeViolationsOnHost(UUID hostId, String deploymentName, DockerEndpoint endpoint, Map<String, NamedVolume> declared) {
        if (declared.isEmpty()) {
            return List.of();
        }
        List<VolumeDto> existing;
        try {
            existing = volumeService.list(hostId, endpoint);
        } catch (DockerConnectionException e) {
            throw new ComposeExecutionException("Volumes cannot be checked: host unreachable", e);
        }
        List<String> violations = new ArrayList<>();
        declared.forEach((key, volume) -> {
            if (ReservedNames.isReservedVolume(volume.name())) {
                violations.add("volume " + key + ": name " + volume.name() + " is reserved for Shipir. Choose another name.");
                return;
            }
            VolumeDto found = existing.stream().filter(v -> volume.name().equals(v.name())).findFirst().orElse(null);
            boolean own = found != null && deploymentName.equals(found.composeProject());
            if (volume.external() && !own) {
                violations.add("volume " + key + ": external volume " + volume.name() + " does not belong to this deployment");
            } else if (!volume.external() && found != null && !own) {
                violations.add("volume " + key + ": volume " + volume.name() + " belongs to another deployment or is not managed by Compose");
            } else if (found != null && grantsHostAccess(hostId, endpoint, volume.name())) {
                violations.add("volume " + key + ": the existing volume " + volume.name()
                        + " reaches files of the server through its driver options; only the ADMIN role may use it");
            }
        });
        return violations;
    }

    private boolean grantsHostAccess(UUID hostId, DockerEndpoint endpoint, String volume) {
        try {
            return volumeService.grantsHostAccess(hostId, endpoint, volume);
        } catch (DockerConnectionException e) {
            throw new ComposeExecutionException("Volume " + volume + " cannot be inspected", e);
        }
    }

    /**
     * Compose carries mounts of an old container into its successor when the image declares a volume at that path, even if
     * the file no longer names them: binds, and every volume that reaches the host's files (bind, overlay, block device,
     * network share, plugin). So a non-ADMIN run is refused while a container of this project has one; stopping the
     * deployment removes the containers. Fails closed if the host cannot be asked or a volume cannot be inspected.
     * <p>Saving is refused too, because save and run share this check: the user learns at save time that the deployment has
     * to be stopped first. The protection itself is the check before each run; saving starts no container.
     */
    private void requireNoServerMountAttached(UUID hostId, String deploymentName, DockerEndpoint endpoint) {
        List<String> attached = new ArrayList<>();
        try {
            for (ContainerDto container : containerService.listContainers(hostId, endpoint)) {
                if (!deploymentName.equals(container.composeProject())) {
                    continue;
                }
                Set<String> mounts = new LinkedHashSet<>();
                try {
                    mounts.addAll(containerService.bindSources(hostId, endpoint, container.id()));
                    for (ContainerDetailsDto.Mount mount : containerService.inspect(hostId, endpoint, container.id()).mounts()) {
                        if (mount.name() != null && !mount.name().isEmpty()
                                && grantsHostAccess(hostId, endpoint, mount.name())) {
                            mounts.add("volume " + mount.name());
                        }
                    }
                } catch (DockerConnectionException e) {
                    if (e.getCode() == DockerErrorCode.NOT_FOUND) {
                        continue; // removed meanwhile: nothing left to carry over
                    }
                    throw e;
                }
                if (!mounts.isEmpty()) {
                    attached.add("container " + container.name() + ": " + STILL_MOUNTED_MARKER + ": " + String.join(", ", mounts));
                }
            }
        } catch (DockerConnectionException e) {
            throw new ComposeExecutionException("Containers cannot be checked: host unreachable", e);
        }
        if (!attached.isEmpty()) {
            // same code as other bind mount refusals: automatic runs add their explanation by code
            throw new DeploymentException(HttpStatus.FORBIDDEN, "REMOTE_BIND_MOUNT_DENIED",
                    "The deployment is still running with a folder from the server mounted; stop it first, then save and deploy again",
                    attached);
        }
    }

    /**
     * A build stores its result under {@code image} and {@code build.tags}. Under a reference of the managed proxy the next
     * proxy deploy, which does not pull, would run it with the certificate volumes and DNS credentials. Using that image
     * without building it stays allowed. Fails closed if the protected references cannot be determined.
     */
    private List<String> proxyImageViolations(UUID hostId, JsonNode config) {
        List<String> violations = new ArrayList<>();
        config.path("services").propertyStream().forEach(entry -> {
            JsonNode build = entry.getValue().path("build");
            if (!build.isObject()) {
                return;
            }
            List<String> targets = new ArrayList<>();
            targets.add(entry.getValue().path("image").asString(""));
            build.path("tags").forEach(tag -> targets.add(tag.asString("")));
            for (String target : targets) {
                if (target.isBlank()) {
                    continue;
                }
                try {
                    if (proxyImages.isProxyImageReference(hostId, target)) {
                        violations.add(entry.getKey() + ": build tags " + target
                                + ", an image of the managed proxy; choose another name");
                    }
                } catch (RuntimeException e) {
                    violations.add(entry.getKey() + ": build image " + target
                            + " cannot be checked against the managed proxy's images; ask an admin");
                }
            }
        });
        return violations;
    }

    /** A top-level network: the resolved Docker network name (compose's {@code name}, else the key) and whether it is {@code external}. */
    record NamedNetwork(String name, boolean external) { }

    /** All top-level networks: key in the compose file -> resolved name and external flag. */
    static Map<String, NamedNetwork> namedNetworks(JsonNode config) {
        Map<String, NamedNetwork> result = new LinkedHashMap<>();
        config.path("networks").propertyStream().forEach(entry -> result.put(entry.getKey(),
                new NamedNetwork(entry.getValue().path("name").asString(entry.getKey()), entry.getValue().path("external").asBoolean(false))));
        return result;
    }

    /**
     * Same ownership rule as {@link #volumeViolationsOnHost} for networks (shipr-miho.5): an {@code external: true} network
     * (or one with an explicit {@code name:} that already exists) must carry this project's {@code com.docker.compose.project}
     * label or Shipir's role label (set only on networks an ADMIN created through Shipir), so non-ADMIN cannot attach to another deployment's or a hand-made network by name (manual container
     * creation needs ADMIN for that). Networks an ADMIN created before the role label existed need ADMIN. {@link #NETWORK_OWNERSHIP_EXEMPT} skips the check. Fails closed if the host cannot be
     * asked. Same time-of-check/time-of-use residual risk as the volume check (shipr-kqbc.52).
     */
    private List<String> networkOwnershipViolations(UUID hostId, String deploymentName, DockerEndpoint endpoint, Map<String, NamedNetwork> declared,
                                                    Map<String, String> modes) {
        List<String> proxyViolations = new ArrayList<>();
        Map<String, NamedNetwork> checked = new LinkedHashMap<>();
        declared.forEach((key, network) -> {
            if (PROXY_NETWORK.equals(network.name())) {
                proxyViolations.add("network " + key + ": " + PROXY_NETWORK_HINT);
            } else if (!NETWORK_OWNERSHIP_EXEMPT.contains(network.name())) {
                checked.put(key, network);
            }
        });
        Map<String, String> otherModes = new LinkedHashMap<>();
        modes.forEach((service, name) -> {
            if (PROXY_NETWORK.equals(name)) {
                proxyViolations.add(service + ": network_mode " + PROXY_NETWORK_HINT);
            } else {
                otherModes.put(service, name);
            }
        });
        if (checked.isEmpty() && otherModes.isEmpty()) {
            return proxyViolations;
        }
        List<NetworkDto> existing;
        try {
            existing = networkService.list(hostId, endpoint);
        } catch (DockerConnectionException e) {
            throw new ComposeExecutionException("Networks cannot be checked: host unreachable", e);
        }
        List<String> violations = new ArrayList<>();
        checked.forEach((key, network) -> {
            NetworkDto found = existing.stream().filter(n -> network.name().equals(n.name())).findFirst().orElse(null);
            boolean own = found != null && ownedBy(found, deploymentName);
            if (isIdOfOtherNetwork(network.name(), existing, network.external())) {
                violations.add("network " + key + ": name " + network.name() + " is the id of another network");
            } else if (network.external() && !own) {
                violations.add("network " + key + ": external network " + network.name() + " does not belong to this deployment");
            } else if (!network.external() && found != null && !own) {
                violations.add("network " + key + ": network " + network.name() + " belongs to another deployment or is not managed by Compose");
            } else if (found != null && !isBridgeOrAdminCreated(found)) {
                violations.add(driverViolation("network " + key + ": ", "network " + network.name(), found));
            }
        });
        otherModes.forEach((service, name) -> {
            NetworkDto found = existing.stream().filter(n -> name.equals(n.name())).findFirst().orElse(null);
            if (isIdOfOtherNetwork(name, existing, true)) {
                violations.add(service + ": network_mode " + name + " is the id of another network");
            } else if (found == null || !ownedBy(found, deploymentName)) {
                violations.add(service + ": network_mode " + name + " does not belong to this deployment");
            } else if (!isBridgeOrAdminCreated(found)) {
                violations.add(driverViolation(service + ": ", "network_mode " + name, found));
            }
        });
        return violations;
    }

    private static boolean isBridgeOrAdminCreated(NetworkDto network) {
        return "bridge".equals(network.driver()) || NetworkCreateSpec.ADMIN_CREATED_ROLE.equals(network.role());
    }

    /** Violation for an existing network that is neither bridge nor admin-created; an unknown driver is refused too (fail closed). */
    private static String driverViolation(String prefix, String subject, NetworkDto network) {
        String driver = network.driver();
        if (driver == null || driver.isBlank()) {
            return prefix + "the driver of network " + network.name() + " is unknown (only bridge networks are allowed)";
        }
        return prefix + subject + " uses driver " + driver + " (only bridge)";
    }

    /**
     * Docker resolves a network reference by full ID first, then by exact name, then by ID prefix, so a hex name could attach to
     * another network (shipr-kqbc.99). A full ID of another network is always denied. An ID prefix only counts when it would
     * really be resolved as one: no network has exactly that name and the reference is looked up ({@code lookedUp}: external
     * network or {@code network_mode}); a declared network that does not exist yet is created and then found by its name.
     */
    private static boolean isIdOfOtherNetwork(String name, List<NetworkDto> existing, boolean lookedUp) {
        if (!name.matches("[0-9a-fA-F]+")) {
            return false;
        }
        if (existing.stream().anyMatch(n -> name.equalsIgnoreCase(n.id()) && !name.equals(n.name()))) {
            return true;
        }
        return lookedUp && existing.stream().noneMatch(n -> name.equals(n.name()))
                && existing.stream().anyMatch(n -> n.id() != null && n.id().startsWith(name));
    }

    /** The network carries this project's Compose label or the role label Shipir sets on networks an ADMIN created. */
    private static boolean ownedBy(NetworkDto network, String deploymentName) {
        return network != null && (deploymentName.equals(network.composeProject())
                || NetworkCreateSpec.ADMIN_CREATED_ROLE.equals(network.role()));
    }

    /**
     * {@code network_mode} values that are a plain Docker network name (service name -> network name): everything except
     * {@code host}/{@code container:} (denied elsewhere), {@code service:<name>}, {@code none}, the exempt networks, and no value.
     * {@code shipir-proxy} is included so it is refused.
     */
    static Map<String, String> networkModeNames(JsonNode config) {
        Map<String, String> result = new LinkedHashMap<>();
        config.path("services").propertyStream().forEach(entry -> {
            String mode = entry.getValue().path("network_mode").asString("");
            if (!mode.isEmpty() && !"host".equals(mode) && !"none".equals(mode) && !mode.startsWith("container:")
                    && !mode.startsWith("service:") && !NETWORK_OWNERSHIP_EXEMPT.contains(mode)) {
                result.put(entry.getKey(), mode);
            }
        });
        return result;
    }

    /**
     * Networks that skip the ownership check. {@code shipir-proxy} is not one of them: it is refused for every non-ADMIN
     * deployment (shipr-kqbc.90) since routes attach containers through the Docker API, not the Compose file. {@code bridge} is Docker's default network, which containers without network settings are on
     * anyway. {@code host}/{@code none} are denied outright (see {@link #networkViolations}), so they need no lookup.
     */
    private static final Set<String> NETWORK_OWNERSHIP_EXEMPT = Set.of("bridge", "host", "none");

    /** The managed proxy's network: only Shipir's proxy routes attach to it (shipr-kqbc.90); never joinable through Compose without ADMIN. */
    static final String PROXY_NETWORK = "shipir-proxy";
    private static final String PROXY_NETWORK_HINT = "shipir-proxy is managed by Shipir and cannot be joined from a Compose file; "
            + "remove it and publish the container on the Domains page";

    /** Predefined networks that put a container in the host network namespace or none at all; denied for non-ADMIN (same effect as {@code network_mode: host}). */
    private static final Set<String> PREDEFINED_NETWORKS = Set.of("host", "none");

    /**
     * Allowlist for a top-level network (shipr-miho.5), mirroring manual network creation (only {@code bridge} without ADMIN):
     * the resolved name must not be the predefined {@code host} or {@code none} network, and the driver must be unset or
     * {@code bridge} (macvlan, ipvlan and overlay need ADMIN).
     */
    private static void networkViolations(String key, JsonNode network, List<String> violations) {
        String prefix = "network " + key + ": ";
        String name = network.path("name").asString(key);
        if (PREDEFINED_NETWORKS.contains(name)) {
            violations.add(prefix + "predefined network " + name + " not allowed");
        }
        String driver = network.path("driver").asString("");
        if (!driver.isEmpty() && !"bridge".equals(driver)) {
            violations.add(prefix + "driver " + driver + " not allowed (only bridge)");
        }
        if (!network.path("external").asBoolean(false)) {
            // Manual network creation takes neither driver options nor IPAM options (e.g. bridge.name=docker0 would reuse the host bridge).
            if (network.path("driver_opts").size() > 0 && (driver.isEmpty() || "bridge".equals(driver))) {
                violations.add(prefix + "driver_opts not allowed");
            }
            JsonNode ipam = network.path("ipam");
            String ipamDriver = ipam.path("driver").asString("");
            if (!ipamDriver.isEmpty() && !"default".equals(ipamDriver)) {
                violations.add(prefix + "ipam driver " + ipamDriver + " not allowed");
            }
            if (ipam.path("options").size() > 0) {
                violations.add(prefix + "ipam options not allowed");
            }
        }
    }

    /**
     * Cheap check of the raw compose YAML (and the local files it includes) for paths outside the deployment directory.
     * Runs before any {@code docker compose} call so compose never opens such a file for a non-ADMIN author. A file Shipir
     * cannot parse is reported ("compose file X cannot be parsed", answered as 400 INVALID_COMPOSE); {@link #violations} re-checks strictly after compose accepted it.
     */
    public List<String> fileViolations(UUID hostId, String deploymentName, Path composeFile) {
        Path allowedDir = files.deploymentDir(hostId, deploymentName);
        return ComposeFilePolicy.violations(composeFileOf(allowedDir, composeFile), allowedDir, false);
    }

    private static Path composeFileOf(Path deploymentDir, Path composeFile) {
        return composeFile != null ? composeFile : deploymentDir.resolve(ComposeFileRepository.COMPOSE_FILE);
    }

    /**
     * Reads the config object out of the merged stdout/stderr lines. Every line starting with {@code {} is tried as the
     * start; only a complete JSON object that runs to the end of the output (whitespace aside) and looks like a compose
     * config (an object with {@code name}, which {@code config --format json} always emits) is accepted, so a decoy
     * {@code {}} line or trailing noise cannot hide the real config. Anything else fails closed.
     */
    public static JsonNode parse(List<String> output) {
        for (int start = 0; start < output.size(); start++) {
            if (!output.get(start).startsWith("{")) {
                continue;
            }
            JsonNode root = tryParse(String.join("\n", output.subList(start, output.size())));
            if (root != null && root.isObject() && root.has("name") && (!root.has("services") || root.get("services").isObject())) {
                return root;
            }
        }
        throw new ComposeExecutionException("docker compose config output is not a compose configuration", null);
    }

    private static JsonNode tryParse(String text) {
        try (tools.jackson.core.JsonParser parser = JSON.createParser(text)) {
            JsonNode node = parser.readValueAsTree();
            return parser.nextToken() == null ? node : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Part of the violation text for every bind mount of a non-ADMIN run, on every host: the Docker daemon resolves the
     * source again at each container start and follows symlinks, so no check of the path can keep it where it was. Callers
     * map it to the error code {@code REMOTE_BIND_MOUNT_DENIED} (the name dates from when only remote hosts were meant).
     */
    public static final String REMOTE_BIND_MARKER = "bind mount needs the ADMIN role (use a named volume or ask an admin)";
    /** Marks the detail lines about containers that still have such a mount; the UI recognises it. */
    static final String STILL_MOUNTED_MARKER = "still mounts files of the server";

    /** True for boolean {@code true} and for the strings an interpolated value can leave behind ("true", "1", "yes", "on"). */
    private static boolean isTrue(JsonNode node) {
        if (node.isBoolean()) {
            return node.asBoolean(false);
        }
        if (node.isString()) {
            return Set.of("true", "1", "yes", "on", "y").contains(node.asString("").trim().toLowerCase(Locale.ROOT));
        }
        return node.isNumber() && node.asInt(0) != 0;
    }

    /**
     * Pure evaluation of a resolved compose configuration; {@code allowedDir} is the deployment directory, where secrets,
     * configs and build contexts must lie.
     */
    static List<String> violationsOf(JsonNode config, Path allowedDir) {
        List<String> violations = new ArrayList<>();
        Path allowed = real(allowedDir);
        if (allowed == null) {
            throw new ComposeExecutionException("Deployment directory cannot be resolved", null);
        }
        config.path("services").propertyStream().forEach(entry -> {
            String service = entry.getKey();
            JsonNode s = entry.getValue();
            if (s.path("privileged").asBoolean(false)) {
                violations.add(service + ": privileged");
            }
            if (nonEmpty(s.path("cap_add"))) {
                violations.add(service + ": cap_add");
            }
            for (String hooks : List.of("post_start", "pre_stop")) { // hooks run as docker exec; privileged: true grants all capabilities (shipr-miho.6)
                for (JsonNode hook : s.path(hooks)) {
                    if (isTrue(hook.path("privileged"))) {
                        violations.add(service + ": " + hooks + " privileged");
                        break;
                    }
                }
            }
            for (String key : List.of("pid", "ipc", "uts", "cgroup", "network_mode")) {
                String mode = s.path(key).asString("");
                if ("host".equals(mode)) {
                    violations.add(service + ": " + key + " host");
                } else if (CONTAINER_NAMESPACE_KEYS.contains(key) && mode.startsWith("container:")) {
                    violations.add(service + ": " + key + " container:");
                }
            }
            for (String key : NON_EMPTY_DENIED_KEYS) {
                if (nonEmpty(s.path(key))) {
                    violations.add(service + ": " + key);
                }
            }
            if (nonEmpty(s.path("provider"))) { // resolved config: aliases and merge keys are expanded, runs an executable on the Shipir host
                violations.add(service + ": provider");
            }
            if (s.path("use_api_socket").asBoolean(false)) {
                violations.add(service + ": use_api_socket");
            }
            if (nonEmpty(s.path("deploy").path("resources").path("reservations").path("devices"))) {
                violations.add(service + ": deploy reservations devices");
            }
            buildViolations(service, s.path("build"), allowed, violations);
            buildSecretViolations(service, s.path("build"), config, violations);
            if (s.path("build").isObject() && hasTemplate(s.path("image"))) { // a build tags its result with image
                violations.add(service + ": build image: template expression");
            }
            composeLabelViolations(service, "labels", s.path("labels"), violations);
            composeLabelViolations(service, "deploy.labels", s.path("deploy").path("labels"), violations);
            composeLabelViolations(service, "build.labels", s.path("build").path("labels"), violations);
            if (nonEmpty(s.path("devices"))) {
                violations.add(service + ": devices");
            }
            if (nonEmpty(s.path("security_opt"))) {
                violations.add(service + ": security_opt");
            }
            if (nonEmpty(s.path("userns_mode"))) {
                violations.add(service + ": userns_mode");
            }
            for (JsonNode volume : s.path("volumes")) {
                if ("bind".equals(volume.path("type").asString(""))) {
                    violations.add(service + ": " + REMOTE_BIND_MARKER + ": " + volume.path("source").asString(""));
                }
            }
            fileMountViolations(service, s, config, violations);
            // a pre_start hook is a container definition of its own (image, volumes, privileged, ...): refused as a whole
            if (nonEmpty(s.path("pre_start"))) {
                violations.add(service + ": pre_start");
            }
        });
        // every top-level job defines a container and may carry a schedule; newer compose versions list them next to services
        if (nonEmpty(config.path("jobs"))) {
            violations.add("jobs: " + String.join(", ", config.path("jobs").propertyNames()));
        }
        for (String section : List.of("secrets", "configs")) {
            config.path(section).propertyStream().forEach(entry -> {
                String file = entry.getValue().path("file").asString("");
                if (!file.isEmpty() && !insideOf(allowed, file)) {
                    violations.add(section.substring(0, section.length() - 1) + " " + entry.getKey() + ": file " + file);
                }
            });
        }
        config.path("networks").propertyStream().forEach(entry -> {
            composeLabelViolations("network " + entry.getKey(), "labels", entry.getValue().path("labels"), violations);
            networkViolations(entry.getKey(), entry.getValue(), violations);
        });
        config.path("volumes").propertyStream().forEach(entry -> {
            composeLabelViolations("volume " + entry.getKey(), "labels", entry.getValue().path("labels"), violations);
            volumeViolations(entry.getKey(), entry.getValue(), violations);
        });
        return violations;
    }

    /**
     * Compose bind-mounts the file of a file-backed secret or config into the containers of every service that uses it.
     * These texts carry no {@link #REMOTE_BIND_MARKER}: a named volume is no substitute. The UI recognises them.
     */
    private static void fileMountViolations(String service, JsonNode definition, JsonNode config, List<String> violations) {
        for (String section : List.of("secrets", "configs")) {
            boolean secret = "secrets".equals(section);
            for (JsonNode use : definition.path(section)) {
                String name = use.path("source").asString(use.asString(""));
                String file = config.path(section).path(name).path("file").asString("");
                if (!file.isEmpty()) {
                    violations.add(service + ": " + (secret ? "secret " : "config ") + name + " from a file needs the ADMIN role ("
                            + (secret ? "use environment: or ask an admin" : "use content: or environment:, or ask an admin")
                            + "): " + file);
                }
            }
        }
    }

    private static final String COMPOSE_LABEL_PREFIX = "com.docker.compose.";
    /** Labels Shipir sets itself (e.g. the one-shot role label that marks a trusted scanner volume or container). */
    private static final String SHIPIR_LABEL_PREFIX = "dev.bethge.shipir.";

    /**
     * Denies user-set {@code com.docker.compose.*} labels (shipr-kqbc.28). Real {@code docker compose up} overwrites them on
     * the created container (see {@code ComposeProjectLabelRealDockerTest}), but {@code ManagedDeploymentLookup} maps a
     * container to a deployment grant by the project label, so this stays rejected as defence in depth. Handles the map
     * form and the list form ({@code key=value}); compared case-insensitively. Also denies {@code dev.bethge.shipir.*}: the
     * role label there decides which volumes and containers Shipir trusts (vulnerability scanner cache) or hides from scans,
     * so a user must not be able to set it.
     */
    private static void composeLabelViolations(String service, String where, JsonNode labels, List<String> violations) {
        List<String> keys = new ArrayList<>();
        if (labels.isObject()) {
            labels.propertyNames().forEach(keys::add);
        } else if (labels.isArray()) {
            for (JsonNode item : labels) {
                String entry = item.asString("");
                int eq = entry.indexOf('=');
                keys.add(eq < 0 ? entry : entry.substring(0, eq));
            }
        }
        for (String key : keys) {
            String normalized = key.strip().toLowerCase(java.util.Locale.ROOT);
            if (normalized.startsWith(COMPOSE_LABEL_PREFIX)) {
                violations.add(service + ": " + where + " " + key);
            } else if (normalized.startsWith(SHIPIR_LABEL_PREFIX)) {
                violations.add(service + ": " + where + " " + key + " (label reserved for Shipir)");
            }
        }
    }

    /**
     * Allowlist for a top-level volume (shipr-kqbc.19): driver {@code local} (or unset) with no {@code driver_opts.type},
     * or type {@code tmpfs}. A bind of a host path ({@code none}/{@code bind}, or option {@code bind}/{@code rbind}) is a
     * bind mount; every other driver or filesystem type (nfs, cifs, fuse.*, ceph, ...) is denied too.
     */
    private static void volumeViolations(String name, JsonNode volume, List<String> violations) {
        String prefix = "volume " + name + ": ";
        String driver = volume.path("driver").asString("");
        if (!driver.isEmpty() && !"local".equals(driver)) {
            violations.add(prefix + "driver " + driver + " not allowed (only local)");
            return;
        }
        JsonNode opts = volume.path("driver_opts");
        String type = opts.path("type").asString("").strip().toLowerCase(Locale.ROOT);
        boolean bindOption = Arrays.stream(opts.path("o").asString("").toLowerCase(Locale.ROOT).split(","))
                .map(String::strip).anyMatch(o -> o.equals("bind") || o.equals("rbind"));
        if (type.isEmpty() && !bindOption || "tmpfs".equals(type) && !bindOption) {
            return;
        }
        if (NETWORK_FILESYSTEM_TYPES.contains(type)) {
            violations.add(prefix + "network filesystem via driver_opts");
        } else if (bindOption || "none".equals(type) || "bind".equals(type)) {
            violations.add(prefix + REMOTE_BIND_MARKER + " via driver_opts");
        } else {
            violations.add(prefix + "filesystem type " + type + " via driver_opts not allowed");
        }
    }

    /** Filesystem types of the local volume driver that mount remote shares from the Shipir host (denied by decision, shipr-kqbc.4). */
    private static final Set<String> NETWORK_FILESYSTEM_TYPES = Set.of("nfs", "nfs4", "cifs", "smbfs");

    /** Namespace modes that may also join another container ({@code container:<id>}, possibly one outside Shipir's control). */
    private static final Set<String> CONTAINER_NAMESPACE_KEYS = Set.of("pid", "ipc", "network_mode");

    /**
     * Keys that are denied as soon as they carry a value (sysctls and group_add are deliberately allowed).
     * {@code annotations} go to the OCI runtime on the host: runc turns {@code org.systemd.property.*} into properties of
     * the container's systemd unit, other runtimes read keys of their own, so no key is allowed.
     */
    private static final List<String> NON_EMPTY_DENIED_KEYS = List.of("annotations", "cgroup_parent", "device_cgroup_rules",
            "gpus", "volumes_from");

    /**
     * Build section of a service. Compose resolves {@code context} and {@code additional_contexts} paths to absolute ones
     * (which must lie inside the deployment directory); a relative {@code dockerfile} is relative to the context.
     * Additional contexts that reference an image or a service are not file reads and stay allowed.
     */
    private static void buildViolations(String service, JsonNode build, Path allowed, List<String> violations) {
        if (!build.isObject()) {
            return;
        }
        if (build.path("privileged").asBoolean(false)) {
            violations.add(service + ": build privileged");
        }
        if ("host".equals(build.path("network").asString(""))) {
            violations.add(service + ": build network host");
        }
        if (nonEmpty(build.path("entitlements"))) {
            violations.add(service + ": build entitlements");
        }
        if (nonEmpty(build.path("ssh"))) {
            violations.add(service + ": build ssh");
        }
        String context = build.path("context").asString("");
        if (!context.isEmpty() && !insideOf(allowed, context)) {
            violations.add(service + ": build context " + context);
        }
        String dockerfile = build.path("dockerfile").asString("");
        if (!dockerfile.isEmpty() && !insideOf(allowed, resolveAgainst(context, dockerfile))) {
            violations.add(service + ": build dockerfile " + dockerfile);
        }
        build.path("additional_contexts").propertyStream().forEach(entry -> {
            String value = entry.getValue().asString("");
            if (!value.startsWith("docker-image://") && !value.startsWith("service:") && !insideOf(allowed, value)) {
                violations.add(service + ": build additional_contexts " + entry.getKey() + " " + value);
            }
        });
        cacheViolations(service, build, violations);
        build.propertyStream().forEach(entry -> {
            boolean template = switch (entry.getKey()) {
                case "args" -> hasTemplateInArguments(entry.getValue());
                case "dockerfile_inline" -> entry.getValue().asString("").contains(DIRECTIVE);
                default -> hasTemplate(entry.getValue());
            };
            if (template) {
                violations.add(service + ": build " + entry.getKey() + ": template expression");
            }
        });
        policyFileViolations(service, build, context, dockerfile, violations);
    }

    /**
     * buildx loads {@code <dockerfile>.rego} beside a local Dockerfile as a build policy without being asked, following
     * links and without a size limit, so any entry of that name is refused. The Dockerfile's path is taken as compose
     * hands it over: {@code ..} folded as text, the folder's links then resolved. Only this folder is looked at (additional
     * contexts get no policy), and an entry whose absence cannot be confirmed counts as present.
     */
    private static void policyFileViolations(String service, JsonNode build, String context, String dockerfile,
                                             List<String> violations) {
        if (context.isEmpty() || !build.path("dockerfile_inline").asString("").isEmpty()) {
            return;
        }
        try {
            Path path = Path.of(context).resolve(dockerfile.isEmpty() ? "Dockerfile" : dockerfile).normalize();
            Path folder = path.getParent() == null ? null : real(path.getParent());
            if (folder == null || path.getFileName() == null) {
                return; // not a usable path: refused as context or dockerfile outside the directory
            }
            String name = path.getFileName().toString();
            // buildx's own fallback, see handleLowercaseDockerfile
            if (name.equals("Dockerfile") && absent(folder.resolve(name)) && !absent(folder.resolve("dockerfile"))) {
                name = "dockerfile";
            }
            if (!absent(folder.resolve(name + ".rego"))) {
                violations.add(service + ": build: the build tool would load the policy file " + name + ".rego");
            }
        } catch (InvalidPathException e) {
            violations.add(service + ": build dockerfile " + dockerfile);
        }
    }

    private static boolean absent(Path path) {
        return Files.notExists(path, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * A cache destination writes to a folder of the Shipir host or to a registry with the stored logins, and a cache source
     * can name a folder or a storage service: only reading the cache of an image stays allowed.
     */
    private static void cacheViolations(String service, JsonNode build, List<String> violations) {
        if (nonEmpty(build.path("cache_to"))) {
            violations.add(service + ": build cache_to");
        }
        JsonNode from = build.path("cache_from");
        if (from.isMissingNode() || from.isNull()) {
            return;
        }
        for (JsonNode entry : from.isArray() ? from : JSON.createArrayNode().add(from)) {
            if (!entry.isString() || !IMAGE_CACHE_SOURCE.matcher(entry.asString()).matches()) {
                violations.add(service + ": build cache_from " + entry.asString(entry.toString()));
            }
        }
    }

    /** An image reference, alone or as {@code type=registry,ref=...}; without {@code =} or a comma it can mean nothing else. */
    private static final Pattern IMAGE_CACHE_SOURCE = Pattern.compile("(?:type=registry,ref=)?[A-Za-z0-9][A-Za-z0-9._/:@-]*");

    private static final String INTERPOLATION = "${";
    private static final String DIRECTIVE = "%{";

    /**
     * Compose escapes {@code ${} in argument values and in the inline Dockerfile, so there it stays text. It escapes
     * neither argument names nor {@code %{} anywhere.
     */
    private static boolean hasTemplateInArguments(JsonNode args) {
        if (args.isObject()) {
            return args.propertyStream()
                    .anyMatch(e -> isTemplate(e.getKey()) || e.getValue().asString("").contains(DIRECTIVE));
        }
        return hasTemplate(args);
    }

    /**
     * Compose builds through buildx bake, which evaluates {@code ${...}} and {@code %{...}} in the settings it receives:
     * the value it uses would not be the value checked here.
     */
    private static boolean hasTemplate(JsonNode node) {
        if (node.isString()) {
            return isTemplate(node.asString());
        }
        if (node.isObject()) {
            return node.propertyStream().anyMatch(e -> isTemplate(e.getKey()) || hasTemplate(e.getValue()));
        }
        for (JsonNode item : node) {
            if (hasTemplate(item)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTemplate(String text) {
        return text.contains(INTERPOLATION) || text.contains(DIRECTIVE);
    }

    /**
     * Compose hands a build secret to buildx as a comma-separated list, and one from a variable also as that variable of
     * the buildx process, with a value from {@code .env}. So no extra attribute and no variable the tool reads itself.
     */
    private static void buildSecretViolations(String service, JsonNode build, JsonNode config, List<String> violations) {
        for (JsonNode use : build.path("secrets")) {
            String name = use.path("source").asString(use.asString(""));
            JsonNode definition = config.path("secrets").path(name);
            String variable = definition.path("environment").asString("");
            String prefix = service + ": build secret " + name;
            if (!variable.isEmpty() && (!VARIABLE_NAME.matcher(variable).matches() || steersBuildTool(variable))) {
                violations.add(prefix + ": environment variable " + variable + " not allowed");
            }
            String file = definition.path("file").asString("");
            if (Stream.of(name, use.path("target").asString(""), file).anyMatch(v -> ATTRIBUTE_BREAKS.matcher(v).find())) {
                violations.add(prefix + ": name or file has a comma, quote or line break");
            } else if (isTemplate(file) || isTemplate(use.path("target").asString(""))) {
                violations.add(prefix + ": template expression");
            }
        }
    }

    private static final Pattern VARIABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern ATTRIBUTE_BREAKS = Pattern.compile("[,\"\r\n]");
    private static final List<String> BUILD_TOOL_PREFIXES =
            List.of("BUILDX_", "BUILDKIT_", "DOCKER_", "COMPOSE_", "EXPERIMENTAL_", "OTEL_", "XDG_", "LD_", "GIT_",
                    "GITHUB_", "ACTIONS_", "GRPC_");
    private static final Set<String> BUILD_TOOL_VARIABLES = Set.of("HOME", "PATH", "TMPDIR", "GODEBUG", "SSH_AUTH_SOCK",
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR", "KUBECONFIG");

    private static boolean steersBuildTool(String variable) {
        String upper = variable.toUpperCase(Locale.ROOT);
        return BUILD_TOOL_VARIABLES.contains(upper) || BUILD_TOOL_PREFIXES.stream().anyMatch(upper::startsWith);
    }

    private static String resolveAgainst(String context, String relativeOrAbsolute) {
        try {
            if (Path.of(relativeOrAbsolute).isAbsolute() || context.isEmpty()) {
                return relativeOrAbsolute;
            }
            // no lexical normalize: 'link/..' must be resolved through the symlink by real()
            return Path.of(context).resolve(relativeOrAbsolute).toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static boolean nonEmpty(JsonNode node) {
        return !node.isMissingNode() && !node.isNull() && !((node.isArray() || node.isObject()) ? node.isEmpty() : node.asString("").isBlank());
    }

    /** True when {@code source} is an absolute path inside {@code allowed} (symlinks resolved where the path exists). */
    private static boolean insideOf(Path allowed, String source) {
        Path p;
        try {
            p = Path.of(source);
        } catch (RuntimeException e) {
            return false;
        }
        if (!p.isAbsolute()) {
            return false;
        }
        // compose and buildx fold '..' as text, the OS after following a link: both readings must stay inside
        return Stream.of(p, p.normalize()).map(ComposeSecurityPolicy::real)
                .allMatch(resolved -> resolved != null && resolved.startsWith(allowed));
    }

    /**
     * Symlink-resolved absolute path, or null when it cannot be resolved. Components are walked one by one so that
     * {@code ..} after a symlink goes to the link target's parent (as the OS does), not to the link's lexical parent.
     */
    static Path real(Path path) {
        try {
            Path current = path.getRoot() != null ? path.getRoot() : Path.of("/");
            if (path.getRoot() == null) {
                path = path.toAbsolutePath();
                current = path.getRoot();
            }
            for (Path part : path) {
                String name = part.toString();
                if (name.equals(".") || name.isEmpty()) {
                    continue;
                }
                if (name.equals("..")) {
                    Path parent = current.getParent();
                    current = parent == null ? current : parent;
                    continue;
                }
                Path next = current.resolve(name);
                // a symlink (or a path below one) is resolved right away; missing components are appended as-is
                if (Files.exists(next, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    next = next.toRealPath();
                }
                current = next;
            }
            return current.normalize();
        } catch (IOException e) {
            return null; // unresolvable (e.g. symlink loop): fail closed
        }
    }
}
