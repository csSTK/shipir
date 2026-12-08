package dev.bethge.shipir.docker.dto;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A short-lived container to run on a host. The image must be pinned by digest ({@code name@sha256:<64 hex>}), so a
 * moving tag can never change what runs; anything else is rejected here, before any Docker call. {@code args} is an
 * argument list (no shell). {@code mountDockerSocket} adds the host's Docker socket read-only; it is a flag only,
 * the path is fixed per connection type and never caller-supplied. {@code maxStdoutBytes} caps the captured stdout.
 * {@code role} becomes the fixed label {@link #ROLE_LABEL}; caller labels cannot override it. {@code volume} is an
 * optional Docker named volume (never a host path), see {@link NamedVolume}.
 */
public record OneShotSpec(String image, List<String> args, boolean mountDockerSocket, long memoryBytes, long pidsLimit,
                          Duration timeout, long maxStdoutBytes, String role, Map<String, String> labels,
                          NamedVolume volume) {

    /**
     * A named volume mounted read-write at {@code target}. The name must be a plain Docker volume name (a path would
     * make it a host bind mount); the target an absolute path inside the container without {@code ..} segments.
     */
    public record NamedVolume(String name, String target) {

        private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,62}");
        private static final Pattern TARGET = Pattern.compile("/[A-Za-z0-9_.@+-]+(?:/[A-Za-z0-9_.@+-]+)*");

        public NamedVolume {
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("The volume name is not a valid Docker volume name.");
            }
            if (target == null || !TARGET.matcher(target).matches() || java.util.Arrays.asList(target.split("/")).contains("..")) {
                throw new IllegalArgumentException("The volume target must be an absolute path without '..' segments.");
            }
        }
    }

    public static final String ROLE_LABEL = "dev.bethge.shipir.role";

    private static final Pattern PINNED_IMAGE = Pattern.compile(
            "(?:[a-z0-9]+(?:[._-][a-z0-9]+)*(?::[0-9]+)?/)?[a-z0-9]+(?:[._-][a-z0-9]+)*(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)*"
                    + "@sha256:[0-9a-f]{64}");

    public static final long MAX_MEMORY_BYTES = 16L * 1024 * 1024 * 1024;
    public static final long MAX_PIDS = 65_536;
    public static final long MAX_STDOUT_BYTES = 64L * 1024 * 1024;
    public static final Duration MAX_TIMEOUT = Duration.ofHours(1);

    public OneShotSpec(String image, List<String> args, boolean mountDockerSocket, long memoryBytes, long pidsLimit,
                       Duration timeout, long maxStdoutBytes, String role, Map<String, String> labels) {
        this(image, args, mountDockerSocket, memoryBytes, pidsLimit, timeout, maxStdoutBytes, role, labels, null);
    }

    public OneShotSpec {
        if (image == null || !PINNED_IMAGE.matcher(image).matches()) {
            throw new IllegalArgumentException("The image must be pinned by digest (name@sha256:<64 hex>).");
        }
        if (memoryBytes <= 0 || pidsLimit <= 0 || maxStdoutBytes <= 0) {
            throw new IllegalArgumentException("Memory, pids and stdout limits must be positive.");
        }
        if (memoryBytes > MAX_MEMORY_BYTES || pidsLimit > MAX_PIDS || maxStdoutBytes > MAX_STDOUT_BYTES) {
            throw new IllegalArgumentException("Memory, pids or stdout limit is above the allowed maximum.");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("The timeout must be positive and at most one hour.");
        }
        if (role == null || role.isBlank()) {
            throw new IllegalArgumentException("A role is required.");
        }
        args = args == null ? List.of() : List.copyOf(args);
        Map<String, String> all = new LinkedHashMap<>(labels == null ? Map.of() : labels);
        all.put(ROLE_LABEL, role);
        labels = Map.copyOf(all);
    }
}
