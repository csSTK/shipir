package dev.bethge.shipir.host;

import java.util.List;
import java.util.UUID;

/**
 * Port implemented by proxy/: removes the managed reverse proxy of a host from the Docker host when the environment is
 * deleted. {@code host/} must not import {@code proxy/}, so the call goes through this interface.
 */
public interface ManagedProxyRemoval {

    /**
     * Best effort and never throws for a Docker or Compose failure: stops the proxy project, deletes its volumes and
     * the proxy network if no container uses it. Returns what is still left on the Docker host, one readable entry per
     * item ({@code project shipir-proxy}, {@code volume <name>}, {@code network shipir-proxy}); empty when the host has
     * nothing of the proxy or everything was removed. Without a proxy
     * instance it deletes the volumes a removed proxy kept, or answers {@code proxy volumes not checked} if it cannot look.
     */
    List<String> removeBestEffort(UUID hostId);

    /**
     * For a deletion that did not ask for the proxy's removal: the certificate volumes a removed proxy left behind
     * ({@code volume <name>}). Empty while the host has a managed proxy, when it cannot be reached and for non-ADMINs.
     */
    List<String> keptVolumes(UUID hostId);
}
