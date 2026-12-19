package dev.bethge.shipir.docker.dto;

/**
 * One network. {@code subnet} is the first IPAM subnet or null; {@code containerCount} counts attached containers (any state).
 * {@code composeProject} is the Compose project label and {@code role} the {@link OneShotSpec#ROLE_LABEL} label (null = none).
 */
public record NetworkDto(String id, String name, String driver, String scope, String subnet, boolean internal,
                         int containerCount, String composeProject, String role) {

    /** A network without a role label. */
    public NetworkDto(String id, String name, String driver, String scope, String subnet, boolean internal, int containerCount,
                      String composeProject) {
        this(id, name, driver, scope, subnet, internal, containerCount, composeProject, null);
    }

    /** A network without a Compose project or role label. */
    public NetworkDto(String id, String name, String driver, String scope, String subnet, boolean internal, int containerCount) {
        this(id, name, driver, scope, subnet, internal, containerCount, null, null);
    }
}
