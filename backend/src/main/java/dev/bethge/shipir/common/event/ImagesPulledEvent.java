package dev.bethge.shipir.common.event;

import java.util.Collection;
import java.util.UUID;

/** These image references were just pulled on the host. */
public record ImagesPulledEvent(UUID hostId, Collection<String> references) {
}
