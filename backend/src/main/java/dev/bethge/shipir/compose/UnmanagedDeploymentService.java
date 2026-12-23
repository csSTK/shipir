package dev.bethge.shipir.compose;

import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionException;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.permission.CurrentAccess;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Removes a live Compose project Shipir does not manage with {@code docker compose -p <name> down} (no files needed).
 * Managed projects are refused: they are removed through the managed delete, which also cleans up files and history.
 * The managed proxy's project name stays ADMIN only after the proxy is removed: its volumes hold the certificate keys.
 * Removing the volumes of a project that has one reaching the host is ADMIN only too.
 */
@Service
public class UnmanagedDeploymentService {

    private static final int MAX_ERROR_LINES = 20;

    private final DeploymentService deploymentService;
    private final DeploymentRepository deployments;
    private final ComposeExecutionService execution;

    private final VolumeService volumes;
    private final CurrentAccess access;

    UnmanagedDeploymentService(DeploymentService deploymentService, DeploymentRepository deployments,
                               ComposeExecutionService execution, VolumeService volumes, CurrentAccess access) {
        this.volumes = volumes;
        this.access = access;
        this.deploymentService = deploymentService;
        this.deployments = deployments;
        this.execution = execution;
    }

    @Auditable(action = "DEPLOYMENT_REMOVE_UNMANAGED", targetType = "DEPLOYMENT", targetId = "#projectName")
    public void remove(UUID hostId, String projectName, boolean removeVolumes) {
        deploymentService.requireHostOperate(hostId);
        var host = deploymentService.requireHost(hostId);
        try {
            PathValidationUtil.validateDeploymentName(projectName);
        } catch (PathValidationException e) {
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_DEPLOYMENT_NAME",
                    "The name must be 1-63 characters: lowercase letters, digits, - and _, starting with a letter or digit");
        }
        if (deployments.findByHostIdOrderByNameAsc(hostId).stream().anyMatch(d -> d.getName().equals(projectName))) {
            throw new DeploymentException(HttpStatus.CONFLICT, "MANAGED_DEPLOYMENT",
                    "This deployment is managed by Shipir; delete it as a managed deployment");
        }
        deploymentService.requireNotReserved(projectName);
        DockerEndpoint endpoint = deploymentService.endpointOf(host);
        if (removeVolumes && !access.isAdmin()) {
            requireNoHostAccessVolume(host.getId(), endpoint, projectName);
        }
        ComposeProcessResult result;
        try {
            result = execution.executeProject(projectName, removeVolumes ? ComposeCommand.DOWN_VOLUMES : ComposeCommand.DOWN,
                    endpoint, line -> { });
        } catch (ComposeExecutionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_DOWN_FAILED", "docker compose down could not run");
        }
        if (!result.success()) {
            List<String> output = result.output().stream().filter(l -> !l.isBlank()).toList();
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, "COMPOSE_DOWN_FAILED",
                    result.timedOut() ? "docker compose down timed out" : "docker compose down failed",
                    output.subList(Math.max(0, output.size() - MAX_ERROR_LINES), output.size()));
        }
    }

    /**
     * {@code down -v} removes the volumes labelled with the project. Deleting one that reaches the host would free its
     * name and the guard on it, so only ADMIN may. Fails closed when the volumes cannot be checked.
     */
    private void requireNoHostAccessVolume(UUID hostId, DockerEndpoint endpoint, String projectName) {
        boolean found;
        try {
            Set<String> reaching = volumes.listHostAccessVolumes(hostId, endpoint);
            found = !reaching.isEmpty() && volumes.list(hostId, endpoint).stream()
                    .anyMatch(v -> projectName.equals(v.composeProject()) && reaching.contains(v.name()));
        } catch (DockerConnectionException e) {
            throw new DeploymentException(HttpStatus.BAD_GATEWAY, ViewerErrorCodes.forViewer(e.getCode(), false),
                    "The project's volumes could not be checked");
        }
        if (found) {
            throw new DeploymentException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "The project has a volume that reaches the host; only the ADMIN role may remove it with its volumes");
        }
    }
}
