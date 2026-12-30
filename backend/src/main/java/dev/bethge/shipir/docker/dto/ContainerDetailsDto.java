package dev.bethge.shipir.docker.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Inspect view of one container. {@code env} values are filled by the docker/ layer; callers that must not
 * expose them replace them via {@link #withoutEnvValues()}. {@code health} is null without a healthcheck,
 * {@code command} is entrypoint plus cmd as the daemon reports it; {@code cmd} is the configured Cmd only (what create
 * takes), {@code imageEnv} the environment baked into the image (what the container inherits unless overridden; empty if
 * the image cannot be inspected), {@code hostNetwork} means network mode host. {@code startedAt} null if the container never ran, compose fields null for non-Compose containers.
 * {@code memoryBytes} and {@code cpus} are the configured limits (memory in bytes, CPUs as fractions like the limits API
 * takes), null when unset or unlimited.
 */
public record ContainerDetailsDto(
        String id,
        String name,
        String image,
        String state,
        Instant created,
        Instant startedAt,
        int restartCount,
        RestartPolicy restartPolicy,
        List<String> command,
        List<String> cmd,
        boolean privileged,
        boolean hostNetwork,
        List<EnvVar> env,
        List<EnvVar> imageEnv,
        List<Mount> mounts,
        Map<String, String> labels,
        List<Network> networks,
        List<Port> ports,
        Health health,
        String composeProject,
        String composeService,
        Long memoryBytes,
        Double cpus) {

    /** Without image env and resource limits (not known to the caller). */
    public ContainerDetailsDto(String id, String name, String image, String state, Instant created, Instant startedAt,
                               int restartCount, RestartPolicy restartPolicy, List<String> command, List<String> cmd,
                               boolean privileged, boolean hostNetwork, List<EnvVar> env, List<Mount> mounts,
                               Map<String, String> labels, List<Network> networks, List<Port> ports, Health health,
                               String composeProject, String composeService) {
        this(id, name, image, state, created, startedAt, restartCount, restartPolicy, command, cmd, privileged,
                hostNetwork, env, List.of(), mounts, labels, networks, ports, health, composeProject, composeService,
                null, null);
    }

    /** {@code name} is Docker's policy name ({@code no}, {@code always}, {@code on-failure}, {@code unless-stopped}). */
    public record RestartPolicy(String name, int maxRetries) {
    }

    /** {@code value} is null when withheld. */
    public record EnvVar(String key, String value) {
    }

    /** {@code type} is {@code volume} or {@code bind}; {@code name} only for volumes. */
    public record Mount(String type, String name, String source, String destination, boolean readOnly) {
    }

    public record Network(String name, String ipAddress, String gateway, String macAddress, List<String> aliases) {
    }

    /**
     * {@code hostPort}/{@code hostIp} null for ports that are exposed but not published. {@code dynamic} marks a
     * published port without a fixed host port: Docker picks one at each start, so {@code hostPort} is the current one
     * while the container runs and null otherwise. {@code hostIp} is also null for a stopped binding on every address.
     */
    public record Port(int containerPort, String protocol, String hostIp, Integer hostPort, boolean dynamic) {

        public Port(int containerPort, String protocol, String hostIp, Integer hostPort) {
            this(containerPort, protocol, hostIp, hostPort, false);
        }
    }

    /** {@code recentLogs}: newest last, at most five. */
    public record Health(String status, int failingStreak, List<HealthLog> recentLogs) {
    }

    public record HealthLog(Instant start, Instant end, int exitCode, String output) {
    }

    public ContainerDetailsDto withoutEnvValues() {
        return new ContainerDetailsDto(id, name, image, state, created, startedAt, restartCount, restartPolicy,
                command, cmd, privileged, hostNetwork, env.stream().map(e -> new EnvVar(e.key(), null)).toList(),
                imageEnv.stream().map(e -> new EnvVar(e.key(), null)).toList(), mounts, labels, networks, ports,
                health, composeProject, composeService, memoryBytes, cpus);
    }
}
