package dev.bethge.shipir.host;

import java.util.UUID;

/** Which image references the managed proxy runs, for other modules that let a user put an image on a host. */
public interface ProxyImageGuard {

    /**
     * Whether {@code reference} names an image of the bundled proxy templates or of a stored proxy compose file, also
     * before a proxy exists and whatever the caller's role. A reference that cannot be parsed counts as protected.
     * Fails with an exception when a stored reference cannot be resolved, so callers refuse.
     */
    boolean isProxyImageReference(UUID hostId, String reference);
}
