package dev.bethge.shipir.compose;

import java.util.UUID;

/**
 * Published after Shipir ran Compose commands for a deployment (up, pull, a single-service action), whatever the
 * outcome: containers may have been recreated either way. {@code project} is the Compose project name. The managed
 * proxy listens to rebind the routes of the deployment's recreated containers. Listeners must not block.
 */
public record DeploymentRunCompletedEvent(UUID hostId, UUID deploymentId, String project) {
}
