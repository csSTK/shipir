package dev.bethge.shipir.proxy.dto;

import dev.bethge.shipir.proxy.BackendScheme;
import dev.bethge.shipir.proxy.CertMode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One published route. {@code basicAuthUsers} holds user names only, never hashes. {@code advancedActive} is true when
 * any setting beyond hostname, container and port differs from the simple default. {@code containerState} is null
 * when the route has no container. {@code detached} is true when the container the route was bound to is gone or another
 * container holds its name now: the route is not rendered and nothing is attached for it until it is published again.
 */
public record ProxyRouteView(UUID id, String hostname, List<String> aliases, String containerName, int targetPort,
                             BackendScheme backendScheme, String pathPrefix, String entrypoint, CertMode certMode,
                             UUID certificateId, boolean redirectHttps, List<String> basicAuthUsers,
                             Map<String, String> responseHeaders, boolean advancedActive, String containerState,
                             boolean detached, Instant createdAt, Instant updatedAt) {
}
