package dev.bethge.shipir.notification;

import dev.bethge.shipir.compose.DeploymentRunFailedEvent;
import dev.bethge.shipir.compose.GitAutoUpdateFailedEvent;
import dev.bethge.shipir.compose.ImageAutoUpdateEvent;
import dev.bethge.shipir.compose.UptimeStateChangedEvent;
import dev.bethge.shipir.host.ContainerProblemEvent;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What an event of the new notification types means for notifications and webhooks: type, target (host, deployment,
 * container) and a message that contains no secrets (only names, step and exit/error codes). {@code deploymentId} and
 * the container fields are null where not applicable. {@code adminOnly}: only ADMINs may receive the in-app notification
 * (set when the target is unsure to be a normal deployment, e.g. the system-managed proxy's image); notifications of a
 * system-managed deployment are restricted in {@link NotificationService} whatever this flag says.
 */
record NotificationDraft(NotificationType type, UUID hostId, String hostName, UUID deploymentId, String deploymentName,
                         String containerId, String containerName, String message, Integer exitCode, String errorCode,
                         Instant occurredAt, Vulnerabilities vulnerabilities, boolean adminOnly) {

    /** The extra fields of {@code VULNERABILITIES_FOUND}: the scanned image ID and the new CVE IDs only (webhook). */
    record Vulnerabilities(String imageId, List<String> cveIds) {
    }

    NotificationDraft(NotificationType type, UUID hostId, String hostName, UUID deploymentId, String deploymentName,
                      String containerId, String containerName, String message, Integer exitCode, String errorCode,
                      Instant occurredAt) {
        this(type, hostId, hostName, deploymentId, deploymentName, containerId, containerName, message, exitCode,
                errorCode, occurredAt, null, false);
    }

    private static final int MAX_MESSAGE = 500;

    static NotificationDraft of(DeploymentRunFailedEvent e) {
        String reason = e.timedOut() ? "timed out"
                : e.error() != null ? e.error()
                : e.failedStep() == null ? "failed"
                : "step " + e.failedStep() + (e.exitCode() == null ? "" : ", exit code " + e.exitCode());
        return new NotificationDraft(NotificationType.DEPLOYMENT_FAILED, e.hostId(), e.hostName(), e.deploymentId(),
                e.deploymentName(), null, null,
                cap("Deployment \"%s\" on \"%s\" failed (%s)".formatted(e.deploymentName(), e.hostName(), reason)),
                e.exitCode(), e.error(), e.occurredAt());
    }

    static NotificationDraft of(GitAutoUpdateFailedEvent e) {
        return new NotificationDraft(NotificationType.GIT_AUTO_UPDATE_FAILED, e.hostId(), e.hostName(),
                e.deploymentId(), e.deploymentName(), null, null,
                cap("Auto-update of deployment \"%s\" on \"%s\" failed (%s)".formatted(e.deploymentName(),
                        e.hostName(), e.errorCode())),
                null, e.errorCode(), e.occurredAt());
    }

    static NotificationDraft of(ImageAutoUpdateEvent e) {
        String message = e.applied()
                ? "Images of deployment \"%s\" on \"%s\" were updated".formatted(e.deploymentName(), e.hostName())
                : "Image update of deployment \"%s\" on \"%s\" failed: %s".formatted(e.deploymentName(),
                        e.hostName(), imageUpdateFailure(e.errorCode()));
        return new NotificationDraft(e.applied() ? NotificationType.IMAGE_UPDATE_APPLIED
                : NotificationType.IMAGE_UPDATE_FAILED, e.hostId(), e.hostName(), e.deploymentId(), e.deploymentName(),
                null, null, cap(message), null, e.errorCode(), e.occurredAt());
    }

    /**
     * Readable text for the scheduler's failure code ({@code PULL_FAILED}, or {@code <reason>_ROLLED_BACK} /
     * {@code <reason>_NOT_ROLLED_BACK}); the raw code stays in {@code errorCode} for webhook consumers.
     */
    private static String imageUpdateFailure(String code) {
        if (code == null) {
            return "the update did not succeed.";
        }
        if ("PULL_FAILED".equals(code)) {
            return "the new images could not be pulled. Nothing was changed.";
        }
        boolean notRolledBack = code.endsWith("_NOT_ROLLED_BACK");
        boolean rolledBack = !notRolledBack && code.endsWith("_ROLLED_BACK");
        String reason = switch (code.replaceFirst("_(NOT_)?ROLLED_BACK$", "")) {
            case "UNHEALTHY" -> "the updated containers did not become healthy";
            case "UP_FAILED" -> "the updated containers could not be started";
            case "TIMEOUT" -> "the update took too long";
            case "ERROR" -> "an unexpected error occurred";
            default -> "the update could not be completed";
        };
        return reason + (rolledBack ? ". The previous images were restored."
                : notRolledBack ? ". The previous images could not be restored." : ".");
    }

    static NotificationDraft of(UptimeStateChangedEvent e) {
        String message = e.down()
                ? "Uptime check \"%s\" of deployment \"%s\" on \"%s\" is down (%s)".formatted(e.checkName(),
                        e.deploymentName(), e.hostName(), e.errorCode())
                : "Uptime check \"%s\" of deployment \"%s\" on \"%s\" is back up".formatted(e.checkName(),
                        e.deploymentName(), e.hostName());
        return new NotificationDraft(e.down() ? NotificationType.UPTIME_DOWN : NotificationType.UPTIME_UP, e.hostId(),
                e.hostName(), e.deploymentId(), e.deploymentName(), null, null, cap(message), null, e.errorCode(),
                e.occurredAt());
    }

    static NotificationDraft of(ContainerProblemEvent e) {
        boolean crashed = e.kind() == ContainerProblemEvent.Kind.CRASHED;
        String message = crashed && e.restartCount() != null
                ? "Container \"%s\" on \"%s\" is in a restart loop (%d crashes within %d minutes, last exit code %s)"
                        .formatted(e.containerName(), e.hostName(), e.restartCount(), e.restartWindow().toMinutes(),
                                e.exitCode())
                : crashed
                ? "Container \"%s\" on \"%s\" crashed (exit code %s)".formatted(e.containerName(), e.hostName(),
                        e.exitCode())
                : "Container \"%s\" on \"%s\" is unhealthy".formatted(e.containerName(), e.hostName());
        return new NotificationDraft(crashed ? NotificationType.CONTAINER_CRASHED : NotificationType.CONTAINER_UNHEALTHY,
                e.hostId(), e.hostName(), e.deploymentId(), e.deploymentName(), e.containerId(), e.containerName(),
                cap(message), e.exitCode(), null, e.occurredAt());
    }

    /** A target (a deployment, or the whole host when {@code deploymentId} is null) with new Critical/High CVEs. */
    static NotificationDraft ofVulnerabilities(UUID hostId, String hostName, UUID deploymentId, String deploymentName,
                                               String image, String imageId, List<String> cveIds, boolean adminOnly,
                                               Instant occurredAt) {
        String count = cveIds.size() == 1 ? "1 new Critical/High vulnerability"
                : cveIds.size() + " new Critical/High vulnerabilities";
        String where = deploymentName == null ? "on \"%s\"".formatted(hostName)
                : "of deployment \"%s\" on \"%s\"".formatted(deploymentName, hostName);
        return new NotificationDraft(NotificationType.VULNERABILITIES_FOUND, hostId, hostName, deploymentId,
                deploymentName, null, null, cap("Image \"%s\" %s has %s".formatted(image, where, count)), null, null,
                occurredAt, new Vulnerabilities(imageId, List.copyOf(cveIds)), adminOnly);
    }

    private static String cap(String message) {
        return message.length() <= MAX_MESSAGE ? message : message.substring(0, MAX_MESSAGE);
    }
}
