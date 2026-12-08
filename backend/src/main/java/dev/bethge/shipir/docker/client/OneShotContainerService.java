package dev.bethge.shipir.docker.client;

import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.dto.OneShotResult;
import dev.bethge.shipir.docker.dto.OneShotSpec;

import java.util.UUID;

public interface OneShotContainerService {

    /** Upper bound on {@link OneShotResult#stderrTail()} in bytes; older stderr is dropped. */
    int MAX_STDERR_TAIL_BYTES = 8 * 1024;

    /**
     * Runs a container to completion on the host and returns its demultiplexed output. The image is pulled if
     * missing. The container has all capabilities dropped, no-new-privileges and the label
     * {@link OneShotSpec#ROLE_LABEL}, and is removed in every outcome. A container that outlives
     * {@code spec.timeout()} is killed and reported with {@code timedOut}. Throws {@code DockerConnectionException}:
     * PULL_FAILED/NOT_FOUND for the image, START_FAILED when it cannot start, otherwise the connection codes.
     */
    OneShotResult run(UUID hostId, DockerEndpoint endpoint, OneShotSpec spec);
}
