package dev.bethge.shipir.docker.dto;

/**
 * {@code driver} and {@code subnet} (CIDR) may be null for the daemon defaults. {@code role} (null = none) becomes the
 * {@link OneShotSpec#ROLE_LABEL} label of the network; the caller decides who may get one, {@code docker/} only sets it.
 */
public record NetworkCreateSpec(String name, String driver, boolean internal, String subnet, String role) {

    /** Role value of a network an ADMIN created through Shipir; Compose policy lets non-ADMIN deployments attach to it. */
    public static final String ADMIN_CREATED_ROLE = "admin-created";

    /** A network without a role label. */
    public NetworkCreateSpec(String name, String driver, boolean internal, String subnet) {
        this(name, driver, internal, subnet, null);
    }
}
