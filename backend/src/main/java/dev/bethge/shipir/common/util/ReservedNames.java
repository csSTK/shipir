package dev.bethge.shipir.common.util;

/**
 * Names that belong to the managed proxy and that only an ADMIN may take (shipr-kqbc.97). The proxy is a Compose
 * deployment called {@value #PROXY_DEPLOYMENT}, so Compose names its volumes {@code shipir-proxy_<volume>}. Before it is set up
 * on a host nothing owns these names yet; if a non-ADMIN took one first (a volume, or a deployment whose project
 * name makes Compose create it), the proxy would later write its certificate keys into storage that user can read.
 * Docker compares names exactly and case-sensitively, so does this.
 */
public final class ReservedNames {

    /** Name of the managed proxy's deployment and so of its Compose project. */
    public static final String PROXY_DEPLOYMENT = "shipir-proxy";

    /** Prefix Compose gives the proxy's volumes (and every other resource of the project). */
    public static final String PROXY_PREFIX = PROXY_DEPLOYMENT + "_";

    /** The vulnerability scanner's trivy cache volume (shipr-kqbc.92). */
    public static final String TRIVY_CACHE_VOLUME = "shipir-trivy-cache";

    private ReservedNames() {
    }

    /**
     * True for a volume name Shipir owns or would own: the scanner's cache volume (exact name) or {@code shipir-proxy_...}.
     * Deliberately no blanket {@code shipir-} prefix: users' existing volumes with such names must keep working.
     */
    public static boolean isReservedVolume(String name) {
        return name != null && (name.equals(TRIVY_CACHE_VOLUME) || name.startsWith(PROXY_PREFIX));
    }

    /**
     * True for a deployment name that would take the proxy's name or its volume prefix: {@code shipir-proxy} itself, or
     * {@code shipir-proxy_...} (its volumes would carry the reserved prefix).
     */
    public static boolean isReservedDeployment(String name) {
        return name != null && (name.equals(PROXY_DEPLOYMENT) || name.startsWith(PROXY_PREFIX));
    }
}
