package dev.bethge.shipir.docker;

/** Stable reasons a Docker connection can fail. */
public enum DockerErrorCode {
    UNREACHABLE,
    TIMEOUT,
    TLS_ERROR,
    PERMISSION_DENIED,
    /** The supplied CA, client certificate or key is not usable PEM: a validation problem, not a connection one. */
    INVALID_TLS_MATERIAL,
    /** The daemon answered 404: the container, image, volume or network does not exist (any more). */
    NOT_FOUND,
    /** The daemon answered 409: the resource is running or still used by a container. */
    IN_USE,
    /** Refused before calling Docker: bridge, host and none cannot be removed. */
    BUILTIN_NETWORK,
    /** Container lifecycle action does not fit the current state (daemon 304 or 409): already started/stopped, not running, (not) paused. */
    INVALID_STATE,
    /** The registry rejected a pull (denied, unauthorized, no such tag) or could not be reached; the daemon's text is never passed on. */
    PULL_FAILED,
    /** Create: a resource with that name already exists. */
    NAME_TAKEN,
    /** Create + start: the container was created but could not start (e.g. port taken); it has been removed again. */
    START_FAILED,
    /** The container path is not an absolute path, contains NUL, or is not a directory where one is needed. */
    INVALID_PATH,
    /** A file transfer or directory scan exceeded the allowed number of bytes; aborted while streaming. */
    SIZE_LIMIT_EXCEEDED,
    /** Listing a directory is too large: the archive scan exceeded the byte limit and the exec fallback hit its entry/output cap (or exited non-zero); distinct from a transfer limit. Opening a subdirectory helps. */
    DIRECTORY_TOO_LARGE,
    /** Listing a large directory needs exec, which is not possible now: container not running, exec refused, no {@code find} in the image. Only a running container with find helps. */
    DIRECTORY_EXEC_UNAVAILABLE,
    /** Recreate failed after the new container was created; it has been removed and the old one restored. */
    RECREATE_FAILED,
    /** Recreate failed and restoring the previous container failed too (see log); it may be stopped, renamed or gone. */
    RECREATE_RESTORE_FAILED,
    /** Recreate refused before changing anything: the daemon removes the container as soon as it stops (--rm). */
    RECREATE_AUTO_REMOVE,
    /** Create: the image tag moved between inspecting the image and creating the container; the new container was removed. */
    IMAGE_CHANGED,
    /** The daemon refused new resource limits (e.g. memory below current usage or below the minimum). */
    UPDATE_REJECTED,
    /** Refused before changing anything: Docker ignores 0 on update, so a limit that is set cannot be removed. */
    LIMIT_NOT_REMOVABLE,
    /** The volume name is not a plain Docker volume name (could otherwise be read as a host path by the daemon). */
    INVALID_VOLUME_NAME,
    /** A volume archive was refused: not a tar, unsafe entry (traversal, absolute, escaping link, device) or empty. */
    INVALID_ARCHIVE,
    /** The daemon answered with an unexpected status, an oversized or unparsable body, or the client has no HTTP transport to call it. */
    INVALID_RESPONSE,
    /** The daemon rejected an image build (bad Dockerfile, failing step, unknown base image); its text is never passed on. */
    BUILD_FAILED,
    /** The registry rejected an image push (denied, unauthorized, unknown image) or could not be reached; the daemon's text is never passed on. */
    PUSH_FAILED,
    /** A named volume a one-shot container needs already exists but was not created by Shipir for that role (no matching role label); it is not used. */
    VOLUME_NOT_OWNED
}
