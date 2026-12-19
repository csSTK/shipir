package dev.bethge.shipir.host;

import java.util.UUID;

/**
 * Published after Shipir itself recreated a standalone container (the new one has a new id, the old name). The managed
 * proxy listens to rebind the routes that were bound to the old id. Listeners must not block.
 */
public record ContainerRecreatedEvent(UUID hostId, String oldContainerId, String newContainerId) {
}
