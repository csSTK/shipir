package dev.bethge.shipir.host;

import dev.bethge.shipir.common.exception.CodedException;
import dev.bethge.shipir.common.util.ReservedNames;
import dev.bethge.shipir.common.security.EncryptionKeyMissingException;
import dev.bethge.shipir.common.security.SecretDecryptionException;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.ImageDto;
import dev.bethge.shipir.docker.dto.NetworkDto;
import dev.bethge.shipir.docker.dto.PruneCandidateDto;
import dev.bethge.shipir.docker.dto.VolumeDto;
import dev.bethge.shipir.permission.CurrentAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * The managed proxy deployment is system-managed: its containers and volumes (certificate keys, DNS config) are
 * ADMIN only, whatever host-level or deployment grants a caller has. This is the one place that decides which
 * containers and volumes of a host belong to a system-managed project; services that act on a container or volume by id
 * ask it. The proxy's volumes and image references stay protected after the proxy is removed (and before it is set up):
 * reserved volume names, volumes labelled with the reserved project and the templates' images need no proxy deployment.
 * ADMIN callers are never looked up. Fails closed: if the owner cannot be determined (Docker unreachable) the
 * caller gets a 502, not access.
 */
@Component
class SystemManagedGuard implements ProxyImageGuard {

    private static final Logger log = LoggerFactory.getLogger(SystemManagedGuard.class);

    /** External network the managed proxy template attaches to ({@code managed-*.yaml}); routed containers join it too. */
    static final String PROXY_NETWORK = "shipir-proxy";

    private final ManagedDeploymentLookup managed;
    private final CurrentAccess access;
    private final ContainerService containers;
    private final VolumeService volumes;
    private final NetworkService networks;
    private final ImageService images;
    private final DockerHostRepository hosts;
    private final HostEndpointResolver endpoints;

    /** Shipir's stacks directory, where the deployment directories lie. */
    private final Path stacksDir;

    SystemManagedGuard(ManagedDeploymentLookup managed, CurrentAccess access, ContainerService containers,
                       VolumeService volumes, NetworkService networks, ImageService images,
                       DockerHostRepository hosts, HostEndpointResolver endpoints,
                       @Value("${shipir.stacks.base-dir:./data/stacks}") Path stacksDir) {
        this.stacksDir = stacksDir.toAbsolutePath().normalize();
        this.networks = networks;
        this.images = images;
        this.managed = managed;
        this.access = access;
        this.containers = containers;
        this.volumes = volumes;
        this.hosts = hosts;
        this.endpoints = endpoints;
    }

    /** Names of the system-managed Compose projects of the host that this caller must not touch (empty for ADMIN). */
    Set<String> restrictedProjects(UUID hostId) {
        return access.isAdmin() ? Set.of() : managed.systemManagedNames(hostId);
    }

    /** 403 when the container belongs to a system-managed project and the caller is not ADMIN. */
    void requireNotSystemManaged(UUID hostId, ContainerDetailsDto details) {
        if (details != null && details.composeProject() != null
                && restrictedProjects(hostId).contains(details.composeProject())) {
            throw forbidden();
        }
    }

    /**
     * Looks the container up and applies {@link #requireNotSystemManaged}. A container Docker does not know is left
     * to the action itself to report (404).
     */
    void requireNotSystemManagedContainer(UUID hostId, String containerId) {
        if (restrictedProjects(hostId).isEmpty()) {
            return;
        }
        ContainerDetailsDto details;
        try {
            details = call(hostId, (id, endpoint) -> containers.inspect(id, endpoint, containerId));
        } catch (NotFound e) {
            return;
        }
        requireNotSystemManaged(hostId, details);
    }

    /**
     * 403 ADMIN_REQUIRED when a non-ADMIN would have Docker start a container that mounts from Shipir's stacks directory,
     * or from a place that cannot be told: the daemon resolves a bind source again at every start and follows symlinks,
     * which deployments can create there. Unlike the rest of this guard it concerns every container of the host; one that
     * does not exist is left to the action to report. Docker's own restart policy does not pass through here.
     */
    void requireNoStacksBind(UUID hostId, String containerId) {
        if (access.isAdmin()) {
            return;
        }
        List<String> sources;
        try {
            sources = call(hostId, (id, endpoint) -> containers.bindSources(id, endpoint, containerId));
        } catch (NotFound e) {
            return;
        }
        if (sources.stream().anyMatch(this::mayLieInStacks)) {
            throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "This container mounts a folder or file of a deployment from the server; only the ADMIN role may start it."
                            + " Use a named volume or ask an admin.");
        }
    }

    /** True for a path inside the stacks directory, and for one this cannot be decided for (fail closed). */
    private boolean mayLieInStacks(String source) {
        try {
            Path path = Path.of(source);
            if (!path.isAbsolute() || StreamSupport.stream(path.spliterator(), false).anyMatch(p -> p.toString().equals(".."))) {
                return true;
            }
            return path.normalize().startsWith(stacksDir) || resolved(path).startsWith(resolved(stacksDir));
        } catch (InvalidPathException | IOException e) {
            return true;
        }
    }

    private static Path resolved(Path path) throws IOException {
        return Files.exists(path) ? path.toRealPath() : path.normalize();
    }

    /** 403 when the caller is not ADMIN and the volume is one of the proxy's ({@link #isProxyVolume}). */
    void requireNotSystemManagedVolume(UUID hostId, String volume) {
        if (!access.isAdmin() && isProxyVolume(hostId, volume)) {
            throw forbidden();
        }
    }

    /**
     * True for a reserved volume name ({@link ReservedNames#isReservedVolume}, also before the volume exists), a volume
     * labelled with the proxy's or a system-managed project, or one mounted by such a project's container. No role
     * check, for runs that have no caller. 502 if the host cannot be asked.
     */
    boolean isProxyVolume(UUID hostId, String volume) {
        return ReservedNames.isReservedVolume(volume) || proxyVolumeNames(hostId).contains(volume);
    }

    /**
     * 403 ADMIN_REQUIRED when a non-ADMIN would have Shipir mount an existing volume that reaches the host
     * ({@link VolumeService#grantsHostAccess}, e.g. a bind of a host directory): that is a bind mount in effect. Unlike
     * the rest of this guard it concerns every volume of the host; a volume that does not exist yet passes.
     */
    void requireNoHostAccessVolume(UUID hostId, String volume) {
        if (!access.isAdmin() && volumeReachesHost(hostId, volume)) {
            throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "The volume " + volume + " has a driver or driver options that reach the host; only the ADMIN role may use it");
        }
    }

    /** {@link VolumeService#grantsHostAccess} without a role check, for runs that have no caller. 502 if not inspectable. */
    boolean volumeReachesHost(UUID hostId, String volume) {
        return call(hostId, (id, endpoint) -> volumes.grantsHostAccess(id, endpoint, volume));
    }

    /** All volumes of the host that reach it, without a role check. 502 if the host cannot be asked. */
    Set<String> hostAccessVolumes(UUID hostId) {
        return call(hostId, volumes::listHostAccessVolumes);
    }

    /**
     * Prune candidates without the volumes that reach the host (unchanged for ADMIN): deleting one would release its
     * name, and with it the guard on archives already stored under that name.
     */
    List<PruneCandidateDto> withoutHostAccessVolumes(UUID hostId, List<PruneCandidateDto> candidates) {
        if (access.isAdmin() || candidates.isEmpty()) {
            return candidates;
        }
        Set<String> reaching = hostAccessVolumes(hostId);
        return candidates.stream().filter(c -> !reaching.contains(c.name())).toList();
    }

    /** The volumes of {@code volumeNames} the caller must not touch, see {@link #isProxyVolume} (empty for ADMIN). */
    Set<String> restrictedVolumeNames(UUID hostId, Collection<String> volumeNames) {
        if (access.isAdmin() || volumeNames.isEmpty()) {
            return Set.of();
        }
        Set<String> proxy = proxyVolumeNames(hostId);
        return volumeNames.stream().filter(n -> ReservedNames.isReservedVolume(n) || proxy.contains(n))
                .collect(Collectors.toSet());
    }

    /** Prune candidates without reserved names and volumes of the proxy project (unchanged for ADMIN). */
    List<PruneCandidateDto> withoutReservedVolumes(List<PruneCandidateDto> candidates) {
        if (access.isAdmin()) {
            return candidates;
        }
        return candidates.stream().filter(c -> !ReservedNames.isReservedVolume(c.name())
                && !ReservedNames.PROXY_DEPLOYMENT.equals(c.composeProject())).toList();
    }

    /** Existing volumes labelled with, or mounted by a container of, the proxy's or a system-managed project. */
    private Set<String> proxyVolumeNames(UUID hostId) {
        Set<String> systemManaged = managed.systemManagedNames(hostId);
        Set<String> labels = new HashSet<>(systemManaged);
        labels.add(ReservedNames.PROXY_DEPLOYMENT);
        Set<String> names = new HashSet<>();
        try {
            for (VolumeDto v : call(hostId, volumes::list)) {
                if (v.composeProject() != null && labels.contains(v.composeProject())) {
                    names.add(v.name());
                }
            }
            List<ContainerDto> all = systemManaged.isEmpty() ? List.of() : call(hostId, containers::listContainers);
            for (ContainerDto c : all) {
                if (c.composeProject() == null || !systemManaged.contains(c.composeProject())) {
                    continue;
                }
                ContainerDetailsDto details = call(hostId, (id, endpoint) -> containers.inspect(id, endpoint, c.id()));
                if (details != null && details.mounts() != null) {
                    details.mounts().stream().map(ContainerDetailsDto.Mount::name).filter(n -> n != null).forEach(names::add);
                }
            }
        } catch (NotFound e) {
            // a container that vanished meanwhile has no mounts left to protect
        }
        return names;
    }

    /**
     * 403 when the network (id, id prefix or name) belongs to a system-managed project: the external proxy network,
     * a network a container of the project is attached to, or a Compose default network of the project. Anything
     * Docker does not know is left to the action itself to report (404).
     */
    void requireNotSystemManagedNetwork(UUID hostId, String network) {
        Set<String> restricted = restrictedNetworkNames(hostId);
        if (restricted.isEmpty()) {
            return;
        }
        for (NetworkDto n : call(hostId, networks::list)) {
            if (matchesNetwork(n, network) && restricted.contains(n.name())) {
                throw forbidden();
            }
        }
    }

    /** 403 when a network of that name would be created that the system-managed project uses (name squatting). */
    void requireNotSystemManagedNetworkName(UUID hostId, String name) {
        if (restrictedNetworkNames(hostId).contains(name)) {
            throw forbidden();
        }
    }

    /** Prune candidates without the networks of system-managed projects (unchanged for ADMIN). */
    List<PruneCandidateDto> withoutRestrictedNetworks(UUID hostId, List<PruneCandidateDto> candidates) {
        Set<String> restricted = restrictedNetworkNames(hostId);
        return restricted.isEmpty() ? candidates : candidates.stream().filter(c -> !restricted.contains(c.name())).toList();
    }

    /**
     * 403 when the image (id, id prefix or tag) is the image of a container of a system-managed project. 409
     * PROXY_IMAGE_UNRESOLVED when a proxy compose image reference cannot be resolved: the guard cannot tell which image
     * is protected, so it fails closed for every image of the host (ADMIN is never checked). Logs a WARN without values.
     */
    void requireNotSystemManagedImage(UUID hostId, String image) {
        if (!restrictedProjects(hostId).isEmpty() && hasUnresolvedProxyImage(hostId)) {
            log.warn("Image delete on host {} blocked: a managed proxy compose image reference is unresolved", hostId);
            throw new HostException(HttpStatus.CONFLICT, "PROXY_IMAGE_UNRESOLVED",
                    "The proxy's image reference cannot be resolved, so image deletes are blocked for now. Ask an admin.");
        }
        Set<String> used = restrictedImageRefs(hostId);
        if (used.isEmpty()) {
            return;
        }
        for (ImageDto i : call(hostId, images::list)) {
            if (matchesImage(i, image) && isRestrictedImage(i, used)) {
                throw forbidden();
            }
        }
    }

    /**
     * Prune candidates without the images of system-managed projects (unchanged for ADMIN). Rule (shipr-kqbc.80): when
     * a proxy compose image reference of the host cannot be resolved, the protected set is unknown, so ALL images are
     * excluded (empty list, same fail-closed decision as {@link #requireNotSystemManagedImage}) and a WARN naming only
     * the host is logged. Containers, networks and volumes are not affected. Resolvable references exclude only their
     * own images.
     */
    List<PruneCandidateDto> withoutRestrictedImages(UUID hostId, List<PruneCandidateDto> candidates) {
        if (!restrictedProjects(hostId).isEmpty() && hasUnresolvedProxyImage(hostId)) {
            log.warn("Image prune on host {} excludes all images: a managed proxy compose image reference is unresolved", hostId);
            return List.of();
        }
        Set<String> used = restrictedImageRefs(hostId);
        if (used.isEmpty()) {
            return candidates;
        }
        List<ImageDto> all = call(hostId, images::list);
        return candidates.stream().filter(c -> all.stream().noneMatch(i -> i.id().equals(c.id())
                && isRestrictedImage(i, used))).toList();
    }

    /**
     * Prune candidates without the images the managed proxy is pinned to by digest, for every role (shipr-asen.2): an
     * image pulled as {@code name:tag@sha256:..} has no tag, so after {@code compose down} it is a dangling image, and a
     * host without registry access could not redeploy the proxy. Matches the sha256 digest of the stored proxy compose
     * files and the bundled templates against the image's RepoDigests (repository ignored: keeping more is fine). An
     * unreadable stored compose falls back to the templates for ADMIN (WARN naming only the host); a non-ADMIN gets the
     * 409 as everywhere else in this guard.
     */
    List<PruneCandidateDto> withoutProxyPinnedImages(UUID hostId, List<PruneCandidateDto> candidates) {
        if (candidates.isEmpty()) {
            return candidates;
        }
        Set<String> references = new HashSet<>(ManagedProxyTemplateResources.images());
        try {
            references.addAll(storedProxyResources(hostId).images());
        } catch (HostException e) {
            if (!access.isAdmin()) {
                throw e;
            }
            log.warn("Image prune on host {} keeps only the bundled proxy template digests: a managed proxy compose file cannot be read", hostId);
        }
        Set<String> digests = references.stream().map(SystemManagedGuard::digestPart).filter(d -> d != null).collect(Collectors.toSet());
        if (digests.isEmpty()) {
            return candidates;
        }
        List<ImageDto> all = call(hostId, images::list);
        return candidates.stream().filter(c -> all.stream().noneMatch(i -> i.id() != null && i.id().equals(c.id())
                && i.repoDigests() != null && i.repoDigests().stream().anyMatch(d -> digests.stream().anyMatch(d::endsWith)))).toList();
    }

    /** {@code @sha256:<hex>} of a reference that pins a digest; null without one or with an unresolved token. */
    private static String digestPart(String reference) {
        int at = reference.indexOf("@sha256:");
        if (at < 0) {
            return null;
        }
        String digest = reference.substring(at);
        return digest.matches("@sha256:[0-9a-f]{64}") ? digest : null;
    }

    /**
     * 403 when a non-ADMIN would put a local image under a reference the managed proxy runs: an image of the bundled
     * templates or of its stored compose file, also before a proxy exists. The next proxy deploy does not pull, so it
     * would run whatever carries that name. Fails closed: a target that cannot be parsed is refused, and a stored
     * reference that cannot be resolved or parsed gives 409 PROXY_IMAGE_UNRESOLVED.
     */
    void requireNotProxyImageReference(UUID hostId, String reference) {
        if (!access.isAdmin() && isProxyImageReference(hostId, reference)) {
            throw forbidden();
        }
    }

    @Override
    public boolean isProxyImageReference(UUID hostId, String reference) {
        Set<String> protectedKeys = new HashSet<>();
        Stream.concat(storedProxyResources(hostId).images().stream(), ManagedProxyTemplateResources.images().stream())
                .forEach(configured -> {
                    ImageReference parsed = ImageReference.parse(configured);
                    if (parsed != null) {
                        protectedKeys.add(parsed.key());
                    } else if (!isDigestOnly(configured)) {
                        log.warn("Image tag on host {} blocked: a managed proxy compose image reference is unresolved", hostId);
                        throw new HostException(HttpStatus.CONFLICT, "PROXY_IMAGE_UNRESOLVED",
                                "The proxy's image reference cannot be resolved, so image tagging is blocked for now. Ask an admin.");
                    }
                });
        ImageReference wanted = ImageReference.parse(reference);
        return wanted == null || protectedKeys.contains(wanted.key());
    }

    /** {@code repository@sha256:..} without a tag: no tag command can take such a name, so nothing needs protecting. */
    private static boolean isDigestOnly(String reference) {
        return reference.contains("@") && ImageReferenceRules.isValidReference(reference);
    }

    /** Networks the caller must not touch (empty for ADMIN or without a system-managed project). */
    private Set<String> restrictedNetworkNames(UUID hostId) {
        Set<String> projects = restrictedProjects(hostId);
        if (projects.isEmpty()) {
            return Set.of();
        }
        Set<String> names = new HashSet<>();
        names.add(PROXY_NETWORK);
        names.addAll(ManagedProxyTemplateResources.networks());
        names.addAll(storedProxyResources(hostId).networks());
        try {
            for (ContainerDto c : call(hostId, containers::listContainers)) {
                if (c.composeProject() == null || !projects.contains(c.composeProject())) {
                    continue;
                }
                ContainerDetailsDto details = call(hostId, (id, endpoint) -> containers.inspect(id, endpoint, c.id()));
                if (details != null && details.networks() != null) {
                    details.networks().stream().map(ContainerDetailsDto.Network::name).filter(n -> n != null).forEach(names::add);
                }
            }
            for (NetworkDto n : call(hostId, networks::list)) {
                for (String project : projects) {
                    if (n.name() != null && n.name().startsWith(project + "_")) {
                        names.add(n.name());
                    }
                }
            }
        } catch (NotFound e) {
            // a container that vanished meanwhile has no networks left to protect
        }
        return names;
    }

    /** References as given used by containers of system-managed projects, plus the images of the bundled proxy templates. */
    private Set<String> restrictedImageRefs(UUID hostId) {
        Set<String> projects = restrictedProjects(hostId);
        if (projects.isEmpty()) {
            return Set.of();
        }
        // the bundled proxy templates' images count too: after compose down no container names them
        Set<String> refs = new HashSet<>(ManagedProxyTemplateResources.images());
        // and so do the images of the proxy's stored compose file (ADMIN-customised, or before a template bump)
        refs.addAll(storedProxyResources(hostId).images());
        for (ContainerDto c : call(hostId, containers::listContainers)) {
            if (c.composeProject() != null && projects.contains(c.composeProject()) && c.image() != null) {
                refs.add(c.image());
            }
        }
        // tag@digest matches by digest only: keep the tag protected as well (an image held under it, e.g. an older pull)
        refs.addAll(refs.stream().map(SystemManagedGuard::tagPart).filter(t -> t != null).toList());
        return refs;
    }

    /** {@code name:tag} of a {@code name:tag@digest} reference, or null when there is no digest or no tag. */
    private static String tagPart(String reference) {
        int at = reference.indexOf('@');
        if (at < 0) {
            return null;
        }
        String name = reference.substring(0, at);
        return name.indexOf(':', name.lastIndexOf('/') + 1) < 0 ? null : name;
    }

    /** True when a stored proxy compose image still holds an interpolation token after resolving what is known. */
    private boolean hasUnresolvedProxyImage(UUID hostId) {
        return storedProxyResources(hostId).images().stream().anyMatch(i -> i.indexOf('$') >= 0);
    }

    /** Images and networks the system-managed deployments' stored compose files declare. */
    private ManagedProxyTemplateResources.Resources storedProxyResources(UUID hostId) {
        Set<String> imageRefs = new HashSet<>();
        Set<String> networkNames = new HashSet<>();
        List<String> composeFiles;
        try {
            composeFiles = managed.systemManagedComposeFiles(hostId);
        } catch (RuntimeException e) {
            // e.g. a stored proxy compose over the size cap: the protected set is unknown, so fail closed (409)
            String reason = e instanceof CodedException coded ? coded.code() : e.getClass().getSimpleName();
            log.warn("Guarded operation on host {} blocked: a managed proxy compose file cannot be read ({})", hostId, reason);
            throw new HostException(HttpStatus.CONFLICT, "PROXY_COMPOSE_UNREADABLE",
                    "The proxy's compose file cannot be read, so this action is blocked for now. Ask an admin.");
        }
        for (String compose : composeFiles) {
            ManagedProxyTemplateResources.Resources r = ManagedProxyTemplateResources.parse(compose);
            imageRefs.addAll(r.images());
            networkNames.addAll(r.networks());
        }
        return new ManagedProxyTemplateResources.Resources(imageRefs, networkNames);
    }

    private static boolean matchesNetwork(NetworkDto n, String ref) {
        return ref != null && (ref.equals(n.name()) || (n.id() != null && !ref.isEmpty() && n.id().startsWith(ref)));
    }

    /**
     * True when {@code ref} (id, id prefix with or without {@code sha256:}, tag with or without {@code :latest}, or a
     * digest reference) names this image. Digest-pulled images have no tags, so repoDigests are compared too.
     */
    private static boolean matchesImage(ImageDto i, String ref) {
        if (ref == null || ref.isEmpty()) {
            return false;
        }
        String id = i.id() == null ? "" : stripSha(i.id());
        if (ref.matches("(sha256:)?[0-9a-f]+") && id.startsWith(stripSha(ref))) {
            return true;
        }
        if (i.repoTags() != null && i.repoTags().stream().anyMatch(t -> withLatest(t).equals(withLatest(ref)))) {
            return true;
        }
        int at = ref.indexOf("@sha256:");
        if (at >= 0 && i.repoDigests() != null) {
            String digest = ref.substring(at);
            return i.repoDigests().stream().anyMatch(d -> d.endsWith(digest));
        }
        return false;
    }

    private static boolean isRestrictedImage(ImageDto image, Set<String> used) {
        return used.stream().anyMatch(u -> matchesImage(image, u));
    }

    private static String stripSha(String s) {
        return s.startsWith("sha256:") ? s.substring("sha256:".length()) : s;
    }

    /** A tag reference without a tag part means {@code :latest}; ids and digest references stay as they are. */
    private static String withLatest(String ref) {
        if (ref.contains("@")) {
            return ref;
        }
        int slash = ref.lastIndexOf('/');
        return ref.indexOf(':', slash + 1) < 0 ? ref + ":latest" : ref;
    }

    private HostException forbidden() {
        return new HostException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
    }

    /** Internal marker: Docker reported the looked-up resource as missing. */
    private static final class NotFound extends RuntimeException {
        NotFound() {
            super(null, null, false, false);
        }
    }

    private <T> T call(UUID hostId, BiFunction<UUID, DockerEndpoint, T> query) {
        DockerHost host = hosts.findById(hostId).orElseThrow(
                () -> new HostException(HttpStatus.NOT_FOUND, "HOST_NOT_FOUND", "Environment not found"));
        try {
            return query.apply(host.getId(), endpoints.endpointOf(host));
        } catch (DockerConnectionException e) {
            if (e.getCode() == DockerErrorCode.NOT_FOUND) {
                throw new NotFound();
            }
            throw new HostException(HttpStatus.BAD_GATEWAY, ViewerErrorCodes.forViewer(e.getCode(), false),
                    "Environment could not be reached");
        } catch (EncryptionKeyMissingException e) {
            throw new HostException(HttpStatus.BAD_GATEWAY, "ENCRYPTION_KEY_MISSING", "No encryption key is configured");
        } catch (SecretDecryptionException e) {
            throw new HostException(HttpStatus.BAD_GATEWAY, "DECRYPTION_FAILED",
                    "Stored connection secrets could not be decrypted");
        }
    }
}
