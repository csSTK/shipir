package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Volume;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.dto.OneShotResult;
import dev.bethge.shipir.docker.dto.OneShotSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class OneShotContainerServiceImpl implements OneShotContainerService {

    private static final Logger log = LoggerFactory.getLogger(OneShotContainerServiceImpl.class);

    private static final String SOCKET_IN_CONTAINER = "/var/run/docker.sock";
    private static final String UNIX_PREFIX = "unix://";

    private final DockerCallSupport calls;
    private final ImageService images;

    public OneShotContainerServiceImpl(DockerHostConnectionManager manager, ImageService images) {
        this.calls = new DockerCallSupport(manager);
        this.images = images;
    }

    @Override
    public OneShotResult run(UUID hostId, DockerEndpoint endpoint, OneShotSpec spec) {
        ensureImage(hostId, endpoint, spec.image());
        String id = calls.call(hostId, endpoint, client -> client.createContainerCmd(spec.image())
                .withCmd(spec.args())
                .withLabels(spec.labels())
                .withHostConfig(hostConfig(endpoint, spec))
                .exec().getId());
        try {
            return runCreated(hostId, endpoint, spec, id);
        } finally {
            remove(hostId, endpoint, id);
        }
    }

    private void ensureImage(UUID hostId, DockerEndpoint endpoint, String image) {
        boolean present = calls.call(hostId, endpoint, client -> {
            try {
                client.inspectImageCmd(image).exec();
                return true;
            } catch (NotFoundException e) {
                return false;
            }
        });
        if (!present) {
            images.pull(hostId, endpoint, image, null, line -> { });
        }
    }

    private OneShotResult runCreated(UUID hostId, DockerEndpoint endpoint, OneShotSpec spec, String id) {
        Collector collector = new Collector(spec.maxStdoutBytes());
        try {
            try {
                calls.call(hostId, endpoint, client -> {
                    client.startContainerCmd(id).exec();
                    return null;
                });
            } catch (DockerConnectionException e) {
                throw new DockerConnectionException(DockerErrorCode.START_FAILED, "The container could not be started.", e);
            }
            // attached after the start: following the logs of a container that has not started ends at once
            calls.call(hostId, endpoint, client -> {
                client.logContainerCmd(id).withStdOut(true).withStdErr(true).withFollowStream(true).exec(collector);
                return null;
            });
            boolean finished = awaitEnd(collector, spec);
            boolean timedOut = !finished;
            if (timedOut) {
                kill(hostId, endpoint, id);
            }
            if (collector.failure() != null && finished) {
                throw calls.translate(collector.failure() instanceof Exception e ? e : new RuntimeException(collector.failure()));
            }
            Long exit = calls.call(hostId, endpoint, client -> client.inspectContainerCmd(id).exec().getState().getExitCodeLong());
            return new OneShotResult(exit == null ? -1 : exit.intValue(), collector.stdout(), collector.truncated(), timedOut,
                    collector.stderrTail());
        } finally {
            closeQuietly(collector, id);
        }
    }

    /** Closing the log stream is cleanup: a failure here must not discard a result that is already complete. */
    private static void closeQuietly(Collector collector, String id) {
        try {
            collector.close();
        } catch (IOException | RuntimeException e) {
            log.debug("Could not close the log stream of one-shot container {}: {}", id, e.toString());
        }
    }

    private static boolean awaitEnd(Collector collector, OneShotSpec spec) {
        try {
            return collector.awaitCompletion(spec.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DockerConnectionException(DockerErrorCode.TIMEOUT, "The container run was interrupted.", e);
        }
    }

    private void kill(UUID hostId, DockerEndpoint endpoint, String id) {
        try {
            calls.call(hostId, endpoint, client -> {
                client.killContainerCmd(id).exec();
                return null;
            });
        } catch (RuntimeException e) {
            log.debug("Could not kill one-shot container {}: {}", id, e.toString());
        }
    }

    private void remove(UUID hostId, DockerEndpoint endpoint, String id) {
        try {
            calls.call(hostId, endpoint, client -> {
                client.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Could not remove one-shot container {}: {}", id, e.toString());
        }
    }

    private static HostConfig hostConfig(DockerEndpoint endpoint, OneShotSpec spec) {
        HostConfig config = new HostConfig()
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(java.util.List.of("no-new-privileges"))
                .withMemory(spec.memoryBytes())
                .withMemorySwap(spec.memoryBytes())
                .withPidsLimit(spec.pidsLimit());
        if (spec.mountDockerSocket()) {
            config.withBinds(new Bind(socketOnHost(endpoint), new Volume(SOCKET_IN_CONTAINER), AccessMode.ro));
        }
        return config;
    }

    /** The socket path is on the daemon's machine: our configured one for the local daemon, the standard one remotely. */
    private static String socketOnHost(DockerEndpoint endpoint) {
        if (endpoint instanceof DockerEndpoint.Local local && local.socketPath().startsWith(UNIX_PREFIX)) {
            return local.socketPath().substring(UNIX_PREFIX.length());
        }
        return SOCKET_IN_CONTAINER;
    }

    /** Reads the demultiplexed log stream: stdout up to a byte cap, stderr as a bounded tail. */
    private static final class Collector extends ResultCallback.Adapter<Frame> {

        private final long maxStdout;
        private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        private boolean truncated;
        private volatile Throwable failure;

        Collector(long maxStdout) {
            this.maxStdout = maxStdout;
        }

        @Override
        public synchronized void onNext(Frame frame) {
            byte[] payload = frame.getPayload();
            if (frame.getStreamType() == StreamType.STDERR) {
                stderr.writeBytes(payload);
                if (stderr.size() > 2 * MAX_STDERR_TAIL_BYTES) {
                    trimStderr();
                }
            } else if (frame.getStreamType() == StreamType.STDOUT || frame.getStreamType() == StreamType.RAW) {
                long room = maxStdout - stdout.size();
                if (payload.length > room) {
                    truncated = true;
                }
                if (room > 0) {
                    stdout.write(payload, 0, (int) Math.min(room, payload.length));
                }
            }
        }

        private void trimStderr() {
            byte[] all = stderr.toByteArray();
            stderr.reset();
            stderr.write(all, all.length - MAX_STDERR_TAIL_BYTES, MAX_STDERR_TAIL_BYTES);
        }

        @Override
        public void onError(Throwable throwable) {
            failure = throwable;
            super.onError(throwable);
        }

        Throwable failure() {
            return failure;
        }

        synchronized String stdout() {
            return stdout.toString(StandardCharsets.UTF_8);
        }

        synchronized boolean truncated() {
            return truncated;
        }

        synchronized String stderrTail() {
            if (stderr.size() > MAX_STDERR_TAIL_BYTES) {
                trimStderr();
            }
            return stderr.toString(StandardCharsets.UTF_8);
        }
    }
}
