package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.DockerHostConnectionManager.CallClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Shared by the docker/client services: runs a Docker call with the configured read timeout as overall
 * deadline and maps every failure to a {@link DockerConnectionException}.
 */
class DockerCallSupport {

    private static final Logger log = LoggerFactory.getLogger(DockerCallSupport.class);

    /**
     * Extra deadline for removals (multi-GB image layers on a slow disk, a volume or container with much data) and for
     * container create (image content is copied into a new volume). Read timeout (default 10 s) + 35 s = 45 s stays
     * below nginx's default 60 s proxy_read_timeout, so the proxy never cuts a call off before the backend answers.
     */
    static final Duration REMOVE_EXTRA = Duration.ofSeconds(35);
    static final Duration CREATE_EXTRA = Duration.ofSeconds(35);

    private final DockerHostConnectionManager manager;

    DockerCallSupport(DockerHostConnectionManager manager) {
        this.manager = manager;
    }

    DockerHostConnectionManager manager() {
        return manager;
    }

    /**
     * Runs {@code call} on a call client of {@code hostId}, closed (alone) when the deadline expires. Anything that
     * outlives the call (a stream, an asynchronous exec) belongs in {@link #stream} or {@link #openStream}.
     */
    <T> T call(UUID hostId, DockerEndpoint endpoint, Function<DockerClient, T> call) {
        return call(hostId, endpoint, Duration.ZERO, call);
    }

    /** Like {@link #call(UUID, DockerEndpoint, Function)} but the deadline is the read timeout plus {@code extra} (e.g. a stop grace period). */
    <T> T call(UUID hostId, DockerEndpoint endpoint, Duration extra, Function<DockerClient, T> call) {
        try (CallClient lent = manager.callClient(hostId, endpoint)) {
            return callWithDeadline(extra, () -> call.apply(lent.client()), lent::discard);
        } catch (Exception e) {
            throw translate(e);
        }
    }

    /** Starts an asynchronous call (follow, exec start) on the shared client of {@code hostId}, which no timeout closes. */
    <T> T stream(UUID hostId, DockerEndpoint endpoint, Function<DockerClient, T> start) {
        try {
            return start.apply(manager.client(hostId, endpoint));
        } catch (Exception e) {
            throw translate(e);
        }
    }

    /**
     * Like {@link #call(UUID, DockerEndpoint, Duration, Function)} for a response body: the deadline covers opening it,
     * the transport read timeout each later read, and the body's own client is closed with the returned stream.
     */
    InputStream openStream(UUID hostId, DockerEndpoint endpoint, Duration extra, Function<DockerClient, InputStream> open) {
        CallClient lent = null;
        try {
            CallClient own = lent = manager.bodyClient(hostId, endpoint);
            InputStream body = callWithDeadline(extra, () -> open.apply(own.client()), own::discard);
            return new LentBody(body, own);
        } catch (Exception e) {
            if (lent != null) {
                lent.close();
            }
            throw translate(e);
        }
    }

    /**
     * A response body on a client of its own. Closing a docker-java body reads the rest of it first, which waits for as
     * long as the daemon keeps the response open. So an unfinished body loses its client before it is closed.
     */
    private static final class LentBody extends FilterInputStream {

        private final CallClient lent;
        private boolean ended;

        LentBody(InputStream body, CallClient lent) {
            super(body);
            this.lent = lent;
        }

        @Override
        public int read() throws IOException {
            int read = super.read();
            ended |= read < 0;
            return read;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            ended |= read < 0;
            return read;
        }

        @Override
        public void close() throws IOException {
            if (ended) {
                try (lent) {
                    super.close();
                }
                return;
            }
            lent.discard();
            try {
                super.close();
            } catch (IOException | RuntimeException e) {
                log.debug("Closing an unfinished response body failed: {}", e.toString()); // its connection is gone
            }
        }
    }

    /**
     * Runs {@code call} with the configured read timeout as overall deadline. The Unix-socket transport
     * ignores socket timeouts, so on expiry {@code abort} closes the connection to free the hung call.
     */
    <T> T callWithDeadline(Callable<T> call, Runnable abort) throws Exception {
        return callWithDeadline(Duration.ZERO, call, abort);
    }

    <T> T callWithDeadline(Duration extra, Callable<T> call, Runnable abort) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(call.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        try {
            return result.get(manager.readTimeout().plus(extra).toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException e) {
            abort.run(); // the call may still be running
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    DockerConnectionException translate(Exception e) {
        if (e instanceof DockerConnectionException known) {
            return known; // e.g. INVALID_TLS_MATERIAL from the client factory
        }
        DockerErrorCode code = classify(e);
        log.debug("Docker call failed ({}): {}", code, e.toString());
        String message = switch (code) {
            case TIMEOUT -> "The Docker daemon did not answer in time.";
            case TLS_ERROR -> "The TLS handshake with the Docker daemon failed.";
            case PERMISSION_DENIED -> "Permission denied accessing the Docker daemon.";
            case UNREACHABLE -> "The Docker daemon is not reachable.";
            case INVALID_TLS_MATERIAL -> "The TLS certificate or key is not valid PEM.";
            case NOT_FOUND -> "The resource does not exist.";
            case IN_USE -> "The resource is in use.";
            case BUILTIN_NETWORK -> "Built-in networks cannot be removed.";
            case INVALID_STATE -> "The container is not in a state that allows this action.";
            case PULL_FAILED -> "The image could not be pulled.";
            case NAME_TAKEN -> "A resource with this name already exists.";
            case START_FAILED -> "The container could not be started.";
            case INVALID_PATH -> "The path in the container is not valid.";
            case SIZE_LIMIT_EXCEEDED -> "The transfer exceeds the size limit.";
            case DIRECTORY_TOO_LARGE -> "The directory is too large to list.";
            case DIRECTORY_EXEC_UNAVAILABLE -> "The directory can only be listed with a running container that has find.";
            case RECREATE_FAILED -> "The container could not be recreated.";
            case RECREATE_RESTORE_FAILED -> "The container could not be recreated or restored.";
            case RECREATE_AUTO_REMOVE -> "An auto-removed container cannot be recreated.";
            case IMAGE_CHANGED -> "The image changed while the container was being created.";
            case UPDATE_REJECTED -> "The daemon refused the new resource limits.";
            case LIMIT_NOT_REMOVABLE -> "A limit cannot be removed from an existing container.";
            case INVALID_VOLUME_NAME -> "The volume name is not valid.";
            case INVALID_ARCHIVE -> "The archive is not a safe archive.";
            case BUILD_FAILED -> "The image could not be built.";
            case PUSH_FAILED -> "The image could not be pushed.";
            case VOLUME_NOT_OWNED -> "The volume exists but was not created for this purpose.";
            case INVALID_RESPONSE -> "The Docker daemon returned an unexpected response.";
        };
        return new DockerConnectionException(code, message, e);
    }

    private static DockerErrorCode classify(Throwable error) {
        DockerErrorCode result = DockerErrorCode.UNREACHABLE;
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof NotFoundException) {
                return DockerErrorCode.NOT_FOUND;
            }
            if (t instanceof NotModifiedException) {
                return DockerErrorCode.INVALID_STATE;
            }
            if (t instanceof ConflictException) {
                return DockerErrorCode.IN_USE;
            }
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException
                    || t.getClass().getSimpleName().contains("Timeout")) {
                return DockerErrorCode.TIMEOUT;
            }
            if (t instanceof SSLException) {
                return DockerErrorCode.TLS_ERROR;
            }
            if (t instanceof AccessDeniedException
                    || (t.getMessage() != null && t.getMessage().toLowerCase().contains("permission denied"))) {
                result = DockerErrorCode.PERMISSION_DENIED;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return result;
    }
}
