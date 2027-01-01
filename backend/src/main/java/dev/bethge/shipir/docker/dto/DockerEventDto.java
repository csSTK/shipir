package dev.bethge.shipir.docker.dto;

import java.time.Instant;

/**
 * One Docker daemon event about a container, image, network or volume. {@code action} is Docker's action
 * (start, die, create, destroy, pull, ...), {@code id} the object id, {@code name} its name attribute when
 * Docker sends one, {@code time} the daemon time of the event (null when the daemon sends no time), {@code composeProject} the {@code com.docker.compose.project} label (containers,
 * networks, volumes created by Compose), both null when absent. {@code exitCode} is the process exit code of a container {@code die} event, else null. {@code signal} is the signal number of a container {@code kill} event (as Docker sends it, e.g. "15"), else null. {@code role} is the value of the {@link OneShotSpec#ROLE_LABEL}
 * label: set on Shipir's own one-shot helper containers (e.g. the vulnerability scanner), null on everything else; it is a label an image can set, so check {@code image} (the
 * attribute Docker sends for container events) before trusting it.
 */
public record DockerEventDto(Type type, String action, String id, String name, String composeProject, Instant time,
                             Integer exitCode, String signal, String role, String image) {

    public DockerEventDto(Type type, String action, String id, String name, String composeProject, Instant time,
                          Integer exitCode, String signal, String role) {
        this(type, action, id, name, composeProject, time, exitCode, signal, role, null);
    }

    public DockerEventDto(Type type, String action, String id, String name, String composeProject, Instant time,
                          Integer exitCode, String signal) {
        this(type, action, id, name, composeProject, time, exitCode, signal, null, null);
    }

    public DockerEventDto(Type type, String action, String id, String name, String composeProject, Instant time,
                          Integer exitCode) {
        this(type, action, id, name, composeProject, time, exitCode, null);
    }

    public DockerEventDto(Type type, String action, String id, String name, String composeProject, Instant time) {
        this(type, action, id, name, composeProject, time, null, null);
    }

    public enum Type { CONTAINER, IMAGE, NETWORK, VOLUME }
}
