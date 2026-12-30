package dev.bethge.shipir.compose;

import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.common.security.DeploymentRemovedEvent;
import dev.bethge.shipir.common.security.EncryptionKeyMissingException;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.common.security.SecretDecryptionException;
import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.common.util.ReservedNames;
import dev.bethge.shipir.compose.dto.EnvEntry;
import dev.bethge.shipir.compose.dto.AutoUpdateRequest;
import dev.bethge.shipir.compose.dto.ImageAutoUpdateInfo;
import dev.bethge.shipir.compose.dto.ImageAutoUpdateRequest;
import dev.bethge.shipir.compose.dto.GitInfo;
import dev.bethge.shipir.compose.dto.ProfilesRequest;
import dev.bethge.shipir.compose.dto.ServicesResponse;
import dev.bethge.shipir.compose.dto.DeploymentCreateRequest;
import dev.bethge.shipir.compose.dto.DeploymentDetailResponse;
import dev.bethge.shipir.compose.dto.DeploymentEnvResponse;
import dev.bethge.shipir.compose.dto.DeploymentSummaryResponse;
import dev.bethge.shipir.compose.dto.DeploymentUpdateRequest;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionException;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeOptions;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.compose.validation.ComposeFileUnparseable;
import dev.bethge.shipir.compose.validation.ComposeFileViolation;
import dev.bethge.shipir.compose.validation.ComposeSecurityPolicy;
import dev.bethge.shipir.compose.validation.ComposeValidationService;
import dev.bethge.shipir.compose.validation.ValidationResult;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.git.GitCheckout;
import dev.bethge.shipir.git.GitRepositoryService;
import dev.bethge.shipir.host.HostEndpointResolver;
import dev.bethge.shipir.permission.CurrentAccess;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * CRUD of managed deployments. The compose file and .env are written to disk (where {@code docker compose} reads them) and
 * validated with {@code docker compose config} before a change counts; the .env content is additionally stored
 * encrypted in the current {@link DeploymentVersion}. A failed validation leaves the previous state untouched. Neither
 * YAML nor env values are ever logged or audited.
 */
@Service
public class DeploymentService {

    private static final int MAX_ERROR_LINES = 20;

    private final DeploymentRepository deployments;
    private final DeploymentVersionRepository versions;
    private final DockerHostRepository hosts;
    private final UserRepository users;
    private final HostEndpointResolver endpoints;
    private final ComposeFileRepository files;
    private final ComposeValidationService validation;
    private final ComposeExecutionService execution;
    private final SecretCipher cipher;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final DeploymentLocks locks;
    private final GitRepositoryService git;
    private final CurrentAccess access;
    private final ComposeSecurityPolicy policy;
    private final ApplicationEventPublisher events;
    private final ContainerService containers;

    DeploymentService(DeploymentRepository deployments, DeploymentVersionRepository versions, DockerHostRepository hosts,
                 UserRepository users, HostEndpointResolver endpoints, ComposeFileRepository files,
                 ComposeValidationService validation, ComposeExecutionService execution, SecretCipher cipher,
                 Clock clock, PlatformTransactionManager txManager, DeploymentLocks locks,
                 GitRepositoryService git, CurrentAccess access, ComposeSecurityPolicy policy,
                 ApplicationEventPublisher events, ContainerService containers) {
        this.containers = containers;
        this.deployments = deployments;
        this.versions = versions;
        this.hosts = hosts;
        this.users = users;
        this.endpoints = endpoints;
        this.files = files;
        this.validation = validation;
        this.execution = execution;
        this.cipher = cipher;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
        this.locks = locks;
        this.git = git;
        this.access = access;
        this.policy = policy;
        this.events = events;
    }

    /** Validated on-disk directory of a managed deployment (may not exist before the first write); for the config editor. */
    public java.nio.file.Path directoryOf(UUID hostId, UUID id) {
        requireHost(hostId);
        return files.deploymentDir(hostId, requireDeployment(hostId, id).getName());
    }

    /** Validated Git staging directory of a deployment (may not exist): what step 1 of "Pull &amp; redeploy" fetched, for the staged review read. */
    public java.nio.file.Path stagingDirectoryOf(UUID hostId, UUID id) {
        requireHost(hostId);
        return files.stagingDir(hostId, requireDeployment(hostId, id).getName());
    }

    public List<DeploymentSummaryResponse> list(UUID hostId) {
        requireHostView(hostId);
        requireHost(hostId);
        var visible = access.visibleDeploymentIds(hostId);
        return deployments.findByHostIdOrderByNameAsc(hostId).stream()
                .filter(s -> visible.isEmpty() || visible.get().contains(s.getId()))
                .map(s -> new DeploymentSummaryResponse(s.getId(), s.getName(), s.getStatus(), s.getSourceType(),
                        s.getLastDeployedAt(), s.getCreatedAt(), s.isSystemManaged(),
                        access.canOperate(hostId, s.getId())))
                .toList();
    }

    /** Current YAML and the names of the env variables; values stay masked (see {@link #env}). */
    public DeploymentDetailResponse get(UUID hostId, UUID id) {
        requireView(hostId, id);
        requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        requireAdminIfSystemManaged(deployment);
        String yaml = currentVersion(deployment).getYamlContent();
        List<String> keys = files.readEnv(hostId, deployment.getName())
                .map(text -> EnvFile.parse(text).stream().map(EnvEntry::key).toList())
                .orElse(List.of());
        return toDetail(deployment, yaml, keys);
    }

    /**
     * Unmasked env values from the encrypted store. Needs OPERATE on the deployment (ADMIN always); a VIEW-only grant
     * gets 403 ENV_VALUES_RESTRICTED and sees the names via {@link #get} only, like the config editor's env-like files.
     */
    public DeploymentEnvResponse env(UUID hostId, UUID id) {
        requireView(hostId, id);
        if (!access.canOperate(hostId, id)) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "ENV_VALUES_RESTRICTED",
                    "Environment variable values can only be read with operate access");
        }
        requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        requireAdminIfSystemManaged(deployment);
        byte[] ciphertext = currentVersion(deployment).getEnvCiphertext();
        if (ciphertext == null) {
            return new DeploymentEnvResponse(List.of());
        }
        try {
            return new DeploymentEnvResponse(EnvFile.parse(cipher.decrypt(ciphertext)));
        } catch (EncryptionKeyMissingException e) {
            throw keyMissing();
        } catch (SecretDecryptionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "DECRYPTION_FAILED",
                    "Stored environment variables could not be decrypted");
        }
    }

    @Auditable(action = "DEPLOYMENT_CREATE", targetType = "DEPLOYMENT", targetId = "#result?.id")
    public DeploymentDetailResponse create(UUID hostId, DeploymentCreateRequest request, String username) {
        requireHostOperate(hostId);
        DockerHost host = requireHost(hostId);
        if (request.source() == DeploymentSource.GIT) {
            return createGit(hostId, host, request, username);
        }
        if (request.yaml() == null || request.yaml().isBlank()) {
            throw missing("yaml");
        }
        return createFile(hostId, host, validName(request.name()), request.yaml(), request.env(), username,
                VersionSource.MANUAL);
    }

    /**
     * Creates the deployment of a system feature (the managed proxy) flagged system-managed from the start, so it is
     * never readable by non-ADMIN callers, not even between creation and a later flagging. ADMIN only.
     */
    @Auditable(action = "DEPLOYMENT_CREATE", targetType = "DEPLOYMENT", targetId = "#result?.id")
    public DeploymentDetailResponse createSystemManaged(UUID hostId, DeploymentCreateRequest request, String username) {
        requireHostOperate(hostId);
        if (!access.isAdmin()) {
            throw forbidden();
        }
        DockerHost host = requireHost(hostId);
        if (request.source() == DeploymentSource.GIT || request.yaml() == null || request.yaml().isBlank()) {
            throw missing("yaml");
        }
        return createFile(hostId, host, validName(request.name()), request.yaml(), request.env(), username,
                VersionSource.MANUAL, true);
    }

    DeploymentDetailResponse createFile(UUID hostId, DockerHost host, String name, String yaml, List<EnvEntry> env,
                                        String username, VersionSource source) {
        return createFile(hostId, host, name, yaml, env, username, source, false);
    }

    /** FILE deployment from pasted or adopted YAML; the caller has already checked permissions. */
    private DeploymentDetailResponse createFile(UUID hostId, DockerHost host, String name, String yaml, List<EnvEntry> env,
                                                String username, VersionSource source, boolean systemManaged) {
        String envText = renderEnv(env);
        UUID userId = users.findByUsername(username).orElseThrow().getId();
        DockerEndpoint endpoint = endpointOf(host);
        if (source != VersionSource.ADOPTED) {
            requireNoUnmanagedProject(hostId, name, endpoint);
        }

        Deployment deployment;
        try {
            deployment = tx.execute(status -> {
                Deployment fresh = new Deployment(name, hostId,
                        hostId + "/" + name + "/" + ComposeFileRepository.COMPOSE_FILE, userId, clock.instant());
                if (systemManaged) {
                    fresh.markSystemManaged();
                }
                Deployment s = deployments.saveAndFlush(fresh);
                DeploymentVersion v = versions.save(new DeploymentVersion(s.getId(), yaml, encrypt(envText), source, userId,
                        clock.instant()));
                s.setCurrentVersionId(v.getId());
                return deployments.save(s);
            });
        } catch (DataIntegrityViolationException e) {
            throw new DeploymentException(HttpStatus.CONFLICT, "DEPLOYMENT_NAME_TAKEN",
                    "A deployment with this name already exists on this environment");
        }
        requireFreeDirectory(deployment);
        try {
            writeAndValidate(hostId, name, yaml, envText, endpoint, null);
        } catch (RuntimeException e) {
            discardCreated(deployment);
            throw e;
        }
        return toDetail(deployment, yaml, envKeys(envText));
    }

    /**
     * Creates a deployment from a repository: the deployment row exists first (claims the name, so a checkout can never clobber
     * another deployment's directory), then the ref is fetched and the compose file read and validated. Any failure removes
     * the row and the directory again.
     */
    private DeploymentDetailResponse createGit(UUID hostId, DockerHost host, DeploymentCreateRequest r, String username) {
        String name = validName(r.name());
        requireText(r.repoUrl(), "repoUrl");
        requireText(r.ref(), "ref");
        requireText(r.composePath(), "composePath");
        git.validateUrl(r.repoUrl());
        // validate and store the same trimmed ref, so a padded input can never pass validation and then be used unchecked
        String ref = GitRepositoryService.validateRef(r.ref());
        // only an ADMIN attaches a stored credential (it is the ADMIN's approval of this repository); checked first, so an
        // unknown id is refused the same way and no authenticated fetch can happen
        if (r.credentialId() != null && !access.isAdmin()) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "Only an ADMIN may attach a stored Git credential to a repository");
        }
        // before the row exists: a credential for another host is a 400, the token is never read for it
        git.requireCredentialForUrl(r.credentialId(), r.repoUrl());
        String envText = renderEnv(r.env());
        UUID userId = users.findByUsername(username).orElseThrow().getId();
        DockerEndpoint endpoint = endpointOf(host);
        String repoUrl = r.repoUrl().trim();
        requireNoUnmanagedProject(hostId, name, endpoint);

        Deployment deployment;
        try {
            deployment = tx.execute(status -> {
                Deployment s = new Deployment(name, hostId, hostId + "/" + name + "/" + ComposeFileRepository.COMPOSE_FILE,
                        userId, clock.instant());
                s.useGit(repoUrl, ref, r.composePath().trim(), r.credentialId());
                s = deployments.saveAndFlush(s);
                DeploymentVersion v = versions.save(new DeploymentVersion(s.getId(), "", encrypt(envText), VersionSource.GIT,
                        userId, clock.instant()));
                s.setCurrentVersionId(v.getId());
                return deployments.save(s);
            });
        } catch (DataIntegrityViolationException e) {
            throw new DeploymentException(HttpStatus.CONFLICT, "DEPLOYMENT_NAME_TAKEN",
                    "A deployment with this name already exists on this environment");
        }
        requireFreeDirectory(deployment);
        try {
            GitCheckout checkout = git.sync(files.repoDir(hostId, name), repoUrl, ref, r.composePath().trim(),
                    r.credentialId());
            writeAndValidate(hostId, name, checkout.composeYaml(), envText, endpoint,
                    files.repoComposeFile(hostId, name, r.composePath().trim()));
            tx.executeWithoutResult(status -> {
                DeploymentVersion v = versions.findById(deployment.getCurrentVersionId()).orElseThrow();
                v.replaceContent(checkout.composeYaml(), v.getEnvCiphertext());
                v.setCommitSha(checkout.commitSha());
                versions.save(v);
                Deployment s = deployments.findById(deployment.getId()).orElseThrow();
                s.setLastCommitSha(checkout.commitSha());
                deployments.save(s);
            });
            return toDetail(deployments.findById(deployment.getId()).orElseThrow(), checkout.composeYaml(), envKeys(envText));
        } catch (RuntimeException e) {
            discardCreated(deployment);
            throw e;
        }
    }

    /**
     * 409 PROJECT_NAME_IN_USE when containers of a Compose project with this name, running or stopped, exist on the host and
     * no deployment owns the name: its stop and delete would take them down. A host that cannot be asked does not block, so
     * a draft can be prepared for it (see {@link #requireNoForeignProject}). The containers are not named: the caller may not
     * be allowed to see them.
     */
    private void requireNoUnmanagedProject(UUID hostId, String name, DockerEndpoint endpoint) {
        if (deployments.findByHostIdOrderByNameAsc(hostId).stream().anyMatch(d -> d.getName().equals(name))) {
            return; // refused as DEPLOYMENT_NAME_TAKEN when the row is written
        }
        boolean inUse;
        try {
            inUse = hasProjectContainers(hostId, name, endpoint);
        } catch (DockerConnectionException e) {
            return;
        }
        if (inUse) {
            throw new DeploymentException(HttpStatus.CONFLICT, "PROJECT_NAME_IN_USE",
                    "Containers of a Compose project with this name already exist on this environment. Adopt that project "
                            + "or choose another name");
        }
    }

    /**
     * Whether delete must skip {@code compose down}: Shipir never started or adopted this deployment, so containers under
     * its name are not its own. When the host cannot be asked they are assumed to be there.
     */
    private boolean leavesContainersAlone(Deployment deployment, DockerEndpoint endpoint) {
        if (!neverStarted(deployment)) {
            return false;
        }
        try {
            return hasProjectContainers(deployment.getHostId(), deployment.getName(), endpoint);
        } catch (DockerConnectionException e) {
            return true;
        }
    }

    /**
     * Before a run or stop of a deployment Shipir never started or adopted, which would take over or take down what runs
     * under its name: 409 PROJECT_NAME_IN_USE_BY_DRAFT when containers are there, 502 when the host cannot be asked.
     */
    void requireNoForeignProject(Deployment deployment, DockerEndpoint endpoint) {
        if (!neverStarted(deployment)) {
            return;
        }
        boolean foreign;
        try {
            foreign = hasProjectContainers(deployment.getHostId(), deployment.getName(), endpoint);
        } catch (DockerConnectionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, ViewerErrorCodes.forViewer(e.getCode(), false),
                    "The Docker host could not be reached");
        }
        if (foreign) {
            throw new DeploymentException(HttpStatus.CONFLICT, "PROJECT_NAME_IN_USE_BY_DRAFT",
                    "Containers of a Compose project with this name, which Shipir did not start, exist on this environment. "
                            + "Delete this deployment (the containers stay), then adopt the project or create it under another name");
        }
    }

    /** No version was ever used for a run (marked before the first {@code up}, so a failed one counts) or adopted. */
    private boolean neverStarted(Deployment deployment) {
        return deployment.getLastDeployedAt() == null
                && versions.findByDeploymentIdOrderByCreatedAtDesc(deployment.getId()).stream()
                        .noneMatch(v -> v.isDeployed() || v.getSource() == VersionSource.ADOPTED);
    }

    private boolean hasProjectContainers(UUID hostId, String name, DockerEndpoint endpoint) {
        return containers.listContainers(hostId, endpoint).stream().anyMatch(c -> name.equals(c.composeProject()));
    }

    /**
     * A new deployment never takes over files it did not write (left by a removed one, for example): the name is claimed
     * by the row already, so on refusal only the row is removed again and the directory stays as it is.
     */
    private void requireFreeDirectory(Deployment created) {
        boolean free = false;
        try {
            free = files.isDeploymentDirFree(created.getHostId(), created.getName());
        } finally {
            if (!free) { // a check that failed must not leave the row behind either
                deployments.deleteById(created.getId());
            }
        }
        if (!free) {
            throw new DeploymentException(HttpStatus.CONFLICT, "DEPLOYMENT_DIR_NOT_EMPTY",
                    "The Shipir server still has files under this deployment name. Choose another name or ask an admin "
                            + "to remove the folder");
        }
    }

    /** Takes back a failed create: the files first, while the row still holds the name. */
    private void discardCreated(Deployment created) {
        try {
            files.delete(created.getHostId(), created.getName());
        } finally {
            deployments.deleteById(created.getId());
        }
    }

    /** Turns Git polling on or off for a Git deployment. 400 NOT_A_GIT_DEPLOYMENT / VALIDATION_ERROR (no interval). */
    @Auditable(action = "DEPLOYMENT_AUTO_UPDATE_CONFIG", targetType = "DEPLOYMENT", targetId = "#id")
    public DeploymentDetailResponse configureAutoUpdate(UUID hostId, UUID id, AutoUpdateRequest request) {
        requireOperate(hostId, id);
        requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        if (deployment.getSourceType() != DeploymentSource.GIT) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "NOT_A_GIT_DEPLOYMENT", "This deployment is not sourced from Git");
        }
        if (request.enabled() && request.intervalSeconds() == null && deployment.getAutoUpdateIntervalSeconds() == null) {
            throw missing("intervalSeconds");
        }
        deployment.configureAutoUpdate(request.enabled(), request.intervalSeconds());
        deployments.save(deployment);
        return get(hostId, id);
    }

    /**
     * Turns the scheduled image update on or off for a FILE deployment and sets its daily UTC window. Git deployments
     * have their own auto-update and are rejected: 400 NOT_A_FILE_DEPLOYMENT; 400 VALIDATION_ERROR for a bad window.
     */
    @Auditable(action = "DEPLOYMENT_IMAGE_AUTO_UPDATE_CONFIG", targetType = "DEPLOYMENT", targetId = "#id")
    public DeploymentDetailResponse configureImageAutoUpdate(UUID hostId, UUID id, ImageAutoUpdateRequest request) {
        requireOperate(hostId, id);
        requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        if (deployment.getSourceType() != DeploymentSource.FILE) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "NOT_A_FILE_DEPLOYMENT",
                    "Image auto-update is only available for deployments with a compose file; Git deployments use the Git auto-update");
        }
        ImageUpdateWindow window = ImageUpdateWindow.parse(request.windowStart(), request.windowEnd());
        deployment.configureImageAutoUpdate(request.enabled(), window);
        deployments.save(deployment);
        return get(hostId, id);
    }

    /**
     * Sets the compose profiles activated for every run of the deployment (empty list = none; duplicates dropped, order kept).
     * Takes effect with the next run; running containers are not touched.
     */
    @Auditable(action = "DEPLOYMENT_PROFILES_UPDATE", targetType = "DEPLOYMENT", targetId = "#id",
            details = "{'profiles': #request.profiles()}")
    public DeploymentDetailResponse configureProfiles(UUID hostId, UUID id, ProfilesRequest request) {
        requireOperate(hostId, id);
        requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        deployment.setProfiles(request.profiles().stream().distinct().toList());
        deployments.save(deployment);
        return get(hostId, id);
    }

    /** Services and profiles named in the deployment's compose file; services behind a profile are included. Non-ADMIN: 403 ADMIN_REQUIRED if the file references files outside the deployment dir. */
    public ServicesResponse services(UUID hostId, UUID id) {
        requireView(hostId, id);
        DockerHost host = requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        requireAdminIfSystemManaged(deployment);
        DockerEndpoint endpoint = endpointOf(host);
        // compose reads env_file/include before it lists anything: non-ADMIN callers must not trigger that for outside files
        enforceFileAccess(hostId, deployment.getName(), composeFileOf(deployment), access.isAdmin());
        return new ServicesResponse(composeNames(deployment, ComposeCommand.CONFIG_SERVICES, endpoint),
                composeNames(deployment, ComposeCommand.CONFIG_PROFILES, endpoint));
    }

    /**
     * 400 UNKNOWN_SERVICE unless {@code service} is in the {@code docker compose config} output of the file on disk. The
     * name itself was validated by the caller, so it never reaches a command before it is known to the compose file.
     */
    void requireService(Deployment deployment, DockerEndpoint endpoint, String service) {
        if (!composeNames(deployment, ComposeCommand.CONFIG_SERVICES, endpoint).contains(service)) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "UNKNOWN_SERVICE",
                    "The compose file has no service with this name");
        }
    }

    private List<String> composeNames(Deployment deployment, ComposeCommand command, DockerEndpoint endpoint) {
        ComposeProcessResult result;
        try {
            result = execution.execute(deployment.getHostId(), deployment.getName(), command, endpoint, line -> { },
                    composeFileOf(deployment), null, ComposeOptions.ofProfiles(List.of(ComposeOptions.ALL_PROFILES)));
        } catch (ComposeExecutionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_UNAVAILABLE", "docker compose could not run");
        }
        if (!result.success()) {
            List<String> output = result.output().stream().filter(l -> !l.isBlank()).toList();
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_COMPOSE", "The compose file is invalid",
                    output.subList(Math.max(0, output.size() - MAX_ERROR_LINES), output.size()));
        }
        // stdout and stderr are merged: warnings ("WARN[0000] ...") never match a plain name
        return result.output().stream().map(String::strip).filter(l -> ComposeOptions.NAME.matcher(l).matches())
                .distinct().sorted().toList();
    }

    /**
     * Runs a compose command for the deployment with its stored profiles (and {@code services}, if any). Without profiles
     * and services the plain execution overloads are used. {@code down} always activates all profiles: the stored ones may
     * have changed since the containers were started.
     */
    ComposeProcessResult runCompose(Deployment deployment, ComposeCommand command, DockerEndpoint endpoint,
                                    java.util.function.Consumer<String> onLine, Path overrideFile, List<String> services) {
        List<String> profiles = command == ComposeCommand.DOWN
                ? List.of(ComposeOptions.ALL_PROFILES) : deployment.getProfiles();
        ComposeOptions options = ComposeOptions.ofProfiles(profiles)
                .withServices(services == null ? List.of() : services);
        // the deployment's own compose file (null = default compose.yaml; Git checkout file otherwise) also with an override on top
        Path composeFile = composeFileOf(deployment);
        if (options.isEmpty()) {
            return overrideFile == null
                    ? execution.execute(deployment.getHostId(), deployment.getName(), command, endpoint, onLine, composeFile)
                    : execution.execute(deployment.getHostId(), deployment.getName(), command, endpoint, onLine, composeFile,
                            overrideFile);
        }
        return execution.execute(deployment.getHostId(), deployment.getName(), command, endpoint, onLine,
                composeFile, overrideFile, options);
    }

    /**
     * Runs {@code action} while holding the deployment lock, so it cannot overlap a deploy, rollback, stop or update. The
     * config editor wraps its file changes in this: a run checks the compose policy and starts {@code up} later on a worker
     * thread, and an include/extends/env_file target changed in between would run unchecked.
     *
     * @throws DeploymentException 409 DEPLOYMENT_IN_PROGRESS if a run holds the lock
     */
    public <T> T whileNoRunInProgress(UUID deploymentId, Supplier<T> action) {
        locks.acquire(deploymentId);
        try {
            return action.get();
        } finally {
            locks.release(deploymentId);
        }
    }

    @Auditable(action = "DEPLOYMENT_UPDATE", targetType = "DEPLOYMENT", targetId = "#id")
    public DeploymentDetailResponse update(UUID hostId, UUID id, DeploymentUpdateRequest request, String username) {
        requireOperate(hostId, id);
        DockerHost host = requireHost(hostId);
        Deployment found = requireDeployment(hostId, id);
        locks.acquire(found.getId());
        try {
            // re-read under the lock: a deployment that just finished may have changed the current version
            return updateLocked(hostId, host, requireDeployment(hostId, id), request, username);
        } finally {
            locks.release(found.getId());
        }
    }

    private DeploymentDetailResponse updateLocked(UUID hostId, DockerHost host, Deployment deployment, DeploymentUpdateRequest request,
                                             String username) {
        String name = deployment.getName();
        DeploymentVersion version = currentVersion(deployment);
        boolean gitManaged = deployment.getSourceType() == DeploymentSource.GIT;
        String yaml = request.yaml();
        if (gitManaged) {
            if (yaml != null && !yaml.equals(version.getYamlContent())) {
                throw new DeploymentException(HttpStatus.BAD_REQUEST, "GIT_MANAGED",
                        "The compose file of a Git deployment comes from the repository and cannot be edited here");
            }
            yaml = version.getYamlContent();
        } else if (yaml == null || yaml.isBlank()) {
            throw missing("yaml");
        }
        String newYaml = yaml;
        String previousYaml = files.readCompose(hostId, name).orElse(null);
        String previousEnv = files.readEnv(hostId, name).orElse(null);
        String envText = request.env() == null ? previousEnv : renderEnv(request.env());
        byte[] envCiphertext = request.env() == null ? version.getEnvCiphertext() : encrypt(envText);
        DockerEndpoint endpoint = endpointOf(host);

        try {
            writeAndValidate(hostId, name, newYaml, envText, endpoint, composeFileOf(deployment));
            UUID userId = users.findByUsername(username).orElseThrow().getId();
            tx.executeWithoutResult(status -> {
                if (version.isDeployed()) {
                    // deployed versions are immutable (rollback must restore what really ran): start a new draft
                    DeploymentVersion draft = new DeploymentVersion(deployment.getId(), newYaml, envCiphertext,
                            gitManaged ? VersionSource.GIT : VersionSource.MANUAL, userId, clock.instant());
                    draft.setCommitSha(version.getCommitSha());
                    draft = versions.save(draft);
                    deployment.setCurrentVersionId(draft.getId());
                    deployments.save(deployment);
                } else {
                    version.replaceContent(newYaml, envCiphertext);
                    versions.save(version);
                }
            });
        } catch (RuntimeException e) {
            restore(hostId, name, previousYaml, previousEnv);
            throw e;
        }
        return toDetail(deployment, newYaml, envKeys(envText));
    }

    /** Runs {@code docker compose down} (see {@link #leavesContainersAlone}), then removes the files and the deployment record. */
    @Auditable(action = "DEPLOYMENT_DELETE", targetType = "DEPLOYMENT", targetId = "#id")
    public void delete(UUID hostId, UUID id) {
        requireOperate(hostId, id);
        DockerHost host = requireHost(hostId);
        Deployment deployment = requireDeployment(hostId, id);
        DockerEndpoint endpoint = endpointOf(host);
        locks.acquire(deployment.getId());
        try {
            deleteLocked(hostId, deployment, endpoint);
        } finally {
            locks.release(deployment.getId());
        }
    }

    private void deleteLocked(UUID hostId, Deployment deployment, DockerEndpoint endpoint) {
        // without a stacks directory there is no file to guard or to run: the record must still be deletable
        boolean stored = !files.hasNothingStored();
        if (stored) {
            requireNoHostExecution(deployment);
        }
        if (leavesContainersAlone(deployment, endpoint)) {
            removeRecordAndFiles(hostId, deployment, false);
            return;
        }
        ComposeProcessResult result;
        Path composeFile = stored ? composeFileOf(deployment) : null;
        if (stored && composeFile == null) {
            composeFile = files.deploymentDir(hostId, deployment.getName()).resolve(ComposeFileRepository.COMPOSE_FILE);
        }
        try {
            // without a compose file compose finds the containers by their project label
            result = !stored || files.isMissing(composeFile)
                    ? execution.executeProject(deployment.getName(), ComposeCommand.DOWN, endpoint, line -> { })
                    : runCompose(deployment, ComposeCommand.DOWN, endpoint, line -> { }, null, null);
        } catch (ComposeExecutionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_DOWN_FAILED", "docker compose down could not run");
        }
        if (!result.success()) {
            List<String> output = result.output().stream().filter(l -> !l.isBlank()).toList();
            List<String> tail = output.subList(Math.max(0, output.size() - MAX_ERROR_LINES), output.size());
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_DOWN_FAILED",
                    result.timedOut() ? "docker compose down timed out" : "docker compose down failed", tail);
        }
        removeRecordAndFiles(hostId, deployment, true);
    }

    /**
     * Inside the transaction the directory only loses its name (one rename, taken back if the commit fails), so the name
     * is free exactly when the record is gone. After the commit the removal is published (live streams are revoked without
     * waiting for a large directory) and only then the content is deleted.
     */
    private void removeRecordAndFiles(UUID hostId, Deployment deployment, boolean stopped) {
        ComposeFileRepository.Detached[] detached = new ComposeFileRepository.Detached[1];
        try {
            tx.executeWithoutResult(status -> {
                deployments.delete(deployment);
                deployments.flush();
                detached[0] = files.detach(hostId, deployment.getName(), deployment.getId());
                if (detached[0].blocked()) {
                    throw new DeploymentException(HttpStatus.CONFLICT, "DEPLOYMENT_FILES_NOT_REMOVED",
                            (stopped ? "The deployment was stopped but kept" : "The deployment was kept")
                                    + ": its files could not be removed from the Shipir server. "
                                    + "Ask an admin to check the permissions of its folder, then delete it again");
                }
            });
        } catch (RuntimeException e) {
            if (detached[0] != null) {
                files.reattach(detached[0]);
            }
            markStopped(deployment.getId(), e);
            throw e;
        }
        try {
            events.publishEvent(new DeploymentRemovedEvent(deployment.getId()));
        } finally {
            files.discard(detached[0]);
        }
    }

    /** {@code compose down} already ran: a record that is kept after all must say so. */
    private void markStopped(UUID deploymentId, RuntimeException cause) {
        try {
            tx.executeWithoutResult(status -> deployments.findById(deploymentId).ifPresent(kept -> {
                kept.setStatus(DeploymentStatus.STOPPED);
                deployments.save(kept);
            }));
        } catch (RuntimeException e) {
            cause.addSuppressed(e); // the caller gets the reason the delete failed
        }
    }

    /**
     * Compose file Shipir runs for the deployment: {@code null} for FILE deployments (the stored {@code compose.yaml}); for Git
     * deployments the file inside the checkout, so its relative paths resolve against the repository.
     */
    Path composeFileOf(Deployment deployment) {
        if (deployment.getSourceType() != DeploymentSource.GIT) {
            return null;
        }
        try {
            return files.repoComposeFile(deployment.getHostId(), deployment.getName(), deployment.getGitComposePath());
        } catch (PathValidationException e) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_COMPOSE_PATH",
                    "The compose file path must be a relative path inside the repository");
        }
    }

    private void writeAndValidate(UUID hostId, String name, String yaml, String envText, DockerEndpoint endpoint,
                                  Path composeFile) {
        files.write(hostId, name, yaml, envText);
        enforceFileAccess(hostId, name, composeFile, access.isAdmin());
        ValidationResult result;
        try {
            result = validation.validate(hostId, name, endpoint, composeFile);
        } catch (ComposeExecutionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_UNAVAILABLE", "docker compose could not run");
        }
        if (!result.valid()) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_COMPOSE", "The compose file is invalid",
                    result.errors());
        }
        enforcePolicy(hostId, name, endpoint, composeFile, access.isAdmin());
    }

    /**
     * Non-ADMIN callers may not deploy host-level features (privileged, host namespaces, devices, bind mounts outside the
     * deployment directory, ...): 403 ADMIN_REQUIRED listing the offending settings. Evaluated on the resolved
     * {@code docker compose config} output, so it holds for every path that writes or runs a compose file.
     */
    void enforcePolicy(UUID hostId, String name, DockerEndpoint endpoint, Path composeFile, boolean unrestricted) {
        if (unrestricted) {
            return;
        }
        // lenient raw-YAML check first: compose must not open a forbidden file even for the config call below
        enforceFileAccess(hostId, name, composeFile, false);
        List<String> violations;
        try {
            violations = policy.violations(hostId, name, endpoint, composeFile);
        } catch (ComposeExecutionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_UNAVAILABLE", "docker compose could not run");
        }
        if (violations.stream().anyMatch(v -> v.contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER))) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "REMOTE_BIND_MOUNT_DENIED",
                    "Bind mounts (folders or files from the server) need the ADMIN role; use a named volume or ask an admin", violations);
        }
        if (!violations.isEmpty()) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "Privileged mode, host namespaces, devices, security options, host bind mounts, pre_start hooks, jobs and "
                            + "annotations need the ADMIN role",
                    violations);
        }
    }

    /**
     * Before {@code docker compose down} (stop, delete): a non-ADMIN may not make compose execute or load anything on the Shipir
     * host. Compose starts a {@code provider:} service's executable even for {@code down}, and a file stored before the write-time
     * check (or edited since) is not re-checked by stop/delete. Every finding of the raw file policy refuses, except references
     * to data files ({@code env_file}, {@code label_file}, {@code secrets}/{@code configs} files, see
     * {@link ComposeFileViolation.Kind#DATA_FILE_REFERENCE}), which compose only reads: older files that break other, newer
     * rules (shipir-proxy, network drivers; they are not part of the file policy) stay stoppable and deletable. A new kind of
     * finding is refused by default. A missing file is left to compose to fail.
     *
     * @throws DeploymentException 403 ADMIN_REQUIRED
     */
    void requireNoHostExecution(Deployment deployment) {
        if (access.isAdmin()) {
            return;
        }
        Path allowedDir = files.deploymentDir(deployment.getHostId(), deployment.getName());
        Path composeFile = composeFileOf(deployment);
        List<String> risks = ComposeFileViolation.executionRisks(
                composeFile != null ? composeFile : allowedDir.resolve(ComposeFileRepository.COMPOSE_FILE), allowedDir)
                .stream().map(ComposeFileViolation::message).toList();
        if (!risks.isEmpty()) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "Shipir cannot verify that stopping or deleting this deployment is safe: its compose file has a provider "
                            + "service, aliases, includes or content that make compose run or load something on the Shipir host. "
                            + "An ADMIN can stop or delete it, or the compose file has to be corrected first",
                    risks);
        }
    }

    /**
     * Whether the compose configuration points into a path the graph hash does not cover (config editor backups, Git
     * metadata). Such a deploy must not store a hash, so later automatic runs stay restricted (shipr-kqbc.42). Fails
     * closed: if compose cannot be asked, the answer is "yes".
     */
    boolean referencesUnhashedPaths(UUID hostId, String name, DockerEndpoint endpoint, Path composeFile) {
        try {
            return !policy.unhashedPathReferences(hostId, name, endpoint, composeFile).isEmpty();
        } catch (ComposeExecutionException e) {
            return true;
        }
    }

    /**
     * Before compose runs at all: non-ADMIN callers may not reference files outside the deployment directory
     * ({@code env_file}, {@code include}, {@code extends}, secrets/configs), since compose reads them on the Shipir server
     * (other deployments' {@code .env}, {@code /proc/self/environ}). Checked on the raw YAML because compose inlines
     * env_file contents; also keeps the file contents out of {@code docker compose config} error output.
     * A file Shipir cannot parse (compose may accept it, e.g. multi-document YAML) is 400 INVALID_COMPOSE and never reaches compose.
     */
    void enforceFileAccess(UUID hostId, String name, Path composeFile, boolean unrestricted) {
        if (unrestricted) {
            return;
        }
        List<String> violations = policy.fileViolations(hostId, name, composeFile);
        if (violations.stream().anyMatch(ComposeFileUnparseable::isUnparseable)) {
            // what Shipir cannot parse never reaches compose (it might accept and open files): no compose output, no details
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_COMPOSE", "The compose file is invalid");
        }
        if (!violations.isEmpty()) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "Files outside the deployment directory (env_file, include, extends, secrets, configs) need the ADMIN role",
                    violations);
        }
    }

    private void restore(UUID hostId, String name, String yaml, String env) {
        if (yaml == null) {
            files.takeBackCompose(hostId, name, env); // only what the update wrote: data and a checkout stay
        } else {
            files.write(hostId, name, yaml, env);
        }
    }

    private String renderEnv(List<EnvEntry> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        String text = EnvFile.render(env);
        if (!cipher.isConfigured()) {
            throw keyMissing();
        }
        return text;
    }

    private byte[] encrypt(String envText) {
        return envText == null ? null : cipher.encrypt(envText);
    }

    private static List<String> envKeys(String envText) {
        return envText == null ? List.of() : EnvFile.parse(envText).stream().map(EnvEntry::key).toList();
    }

    private String validName(String name) {
        String valid;
        try {
            valid = PathValidationUtil.validateDeploymentName(name);
        } catch (PathValidationException e) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_DEPLOYMENT_NAME",
                    "The name must be 1-63 characters: lowercase letters, digits, - and _, starting with a letter or digit");
        }
        requireNotReserved(valid);
        return valid;
    }

    /**
     * 403 RESERVED_NAME when a non-ADMIN takes the managed proxy's deployment name or volume prefix (shipr-kqbc.97): before
     * the proxy exists its volumes ({@code shipir-proxy_*}) would otherwise be created by the user's own project. Used by
     * create, Git create and adopt; templates and duplicates go through create.
     */
    void requireNotReserved(String name) {
        if (ReservedNames.isReservedDeployment(name) && !access.isAdmin()) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "RESERVED_NAME", "The names " + ReservedNames.PROXY_DEPLOYMENT
                    + " and " + ReservedNames.PROXY_PREFIX + "... belong to the managed proxy. Choose another name or ask an admin.");
        }
    }

    DockerEndpoint endpointOf(DockerHost host) {
        try {
            return endpoints.endpointOf(host);
        } catch (EncryptionKeyMissingException e) {
            throw keyMissing();
        } catch (SecretDecryptionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "DECRYPTION_FAILED",
                    "Stored connection secrets could not be decrypted");
        }
    }

    /**
     * Host id of the deployment, empty when it does not exist or the signed-in user may not see it (non-visible
     * behaves as not found). For callers that only need a visibility-checked id, e.g. the assistant's view context.
     */
    public java.util.Optional<UUID> visibleHostId(UUID id) {
        return deployments.findById(id).filter(d -> access.canView(d.getHostId(), d.getId())).map(Deployment::getHostId);
    }

    /** 404 HOST_NOT_FOUND unless the signed-in user may see the host (system callers always may). */
    public void requireHostView(UUID hostId) {
        if (!access.canView(hostId)) {
            throw new DeploymentException(HttpStatus.NOT_FOUND, "HOST_NOT_FOUND", "Environment not found");
        }
    }

    /** Host-level write (create deployment, remove unmanaged project): 404 if invisible, 403 without host OPERATE. */
    public void requireHostOperate(UUID hostId) {
        requireHostView(hostId);
        if (!access.canOperate(hostId)) {
            throw forbidden();
        }
    }

    /** 404 HOST_NOT_FOUND / DEPLOYMENT_NOT_FOUND unless the signed-in user may see the deployment. */
    public void requireView(UUID hostId, UUID id) {
        requireHostView(hostId);
        if (!access.canView(hostId, id)) {
            throw new DeploymentException(HttpStatus.NOT_FOUND, "DEPLOYMENT_NOT_FOUND", "Deployment not found");
        }
    }

    /** Like {@link #requireView}, plus 403 FORBIDDEN when the user may see but not operate the deployment. */
    public void requireOperate(UUID hostId, UUID id) {
        requireView(hostId, id);
        if (!access.canOperate(hostId, id)) {
            throw forbidden();
        }
        requireAdminIfSystemManaged(hostId, id);
    }

    /**
     * 403 FORBIDDEN for a non-ADMIN caller when the deployment is system-managed (the managed proxy). Call after the
     * view/operate checks so an invisible deployment stays a 404. Every write path goes through
     * {@link #requireOperate}, which includes this check.
     */
    public void requireAdminIfSystemManaged(UUID hostId, UUID id) {
        requireAdminIfSystemManaged(requireDeployment(hostId, id));
    }

    /** 403 FORBIDDEN for a non-ADMIN caller on a system-managed deployment (its env holds ADMIN-only secrets). */
    void requireAdminIfSystemManaged(Deployment deployment) {
        if (deployment.isSystemManaged() && !access.isAdmin()) {
            throw forbidden();
        }
    }

    private static DeploymentException forbidden() {
        return new DeploymentException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
    }

    DockerHost requireHost(UUID hostId) {
        return hosts.findById(hostId).orElseThrow(
                () -> new DeploymentException(HttpStatus.NOT_FOUND, "HOST_NOT_FOUND", "Environment not found"));
    }

    Deployment requireDeployment(UUID hostId, UUID id) {
        return deployments.findByIdAndHostId(id, hostId).orElseThrow(
                () -> new DeploymentException(HttpStatus.NOT_FOUND, "DEPLOYMENT_NOT_FOUND", "Deployment not found"));
    }

    /** Deployment by id alone (system callers: the uptime scheduler). */
    Deployment requireDeployment(UUID id) {
        return deployments.findById(id).orElseThrow(
                () -> new DeploymentException(HttpStatus.NOT_FOUND, "DEPLOYMENT_NOT_FOUND", "Deployment not found"));
    }

    DeploymentVersion currentVersion(Deployment deployment) {
        return versions.findById(deployment.getCurrentVersionId()).orElseThrow(
                () -> new DeploymentException(HttpStatus.NOT_FOUND, "DEPLOYMENT_NOT_FOUND", "Deployment not found"));
    }

    static DeploymentException keyMissing() {
        return new DeploymentException(HttpStatus.CONFLICT, "ENCRYPTION_KEY_MISSING",
                "Environment variables need shipir.encryption-key (SHIPIR_ENCRYPTION_KEY) to be stored");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw missing(field);
        }
    }

    private static DeploymentException missing(String field) {
        return new DeploymentException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Request validation failed",
                List.of(field + ": must not be blank"));
    }

    private DeploymentDetailResponse toDetail(Deployment s, String yaml, List<String> envKeys) {
        GitInfo gitInfo = s.getSourceType() == DeploymentSource.GIT
                ? new GitInfo(s.getGitRepoUrl(), s.getGitRef(), s.getGitComposePath(),
                        access.isAdmin() ? s.getGitCredentialId() : null,
                        s.getLastCommitSha(), s.isAutoUpdateEnabled(), s.getAutoUpdateIntervalSeconds(),
                        s.getLastPolledAt(), s.getLastPollError())
                : null;
        ImageAutoUpdateInfo imageInfo = s.getSourceType() == DeploymentSource.FILE
                ? new ImageAutoUpdateInfo(s.isImageAutoUpdate(), ImageUpdateWindow.format(s.getImageUpdateWindowStart()),
                        ImageUpdateWindow.format(s.getImageUpdateWindowEnd()), s.getImageUpdateLastAttemptAt(),
                        s.getImageUpdateLastResult())
                : null;
        return new DeploymentDetailResponse(s.getId(), s.getName(), s.getStatus(), s.getSourceType(),
                s.getLastDeployedAt(), s.getCreatedAt(), yaml, envKeys, gitInfo, imageInfo, s.getProfiles(),
                s.isSystemManaged(), access.canOperate(s.getHostId(), s.getId()));
    }
}
