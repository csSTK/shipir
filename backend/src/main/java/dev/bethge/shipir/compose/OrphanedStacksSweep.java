package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.util.DeletedHostMarkers;
import dev.bethge.shipir.common.util.RetentionSweep;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.host.DockerHostRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Retention sweep for deployment directories (plaintext {@code .env}, Git checkouts) that a deleted environment left on
 * disk, for example because a run still held its lock when the environment was deleted (see {@link HostStacksCleaner}).
 *
 * <p><b>Safeguard.</b> A directory is removed only if (1) it is a direct child named like a canonical UUID and a real
 * directory, (2) it carries the marker Shipir wrote after the delete of the environment committed
 * ({@link DeletedHostMarkers}), and (3) no host row with that id exists, checked last, right before the delete. So a
 * database restored from an older backup, an empty or wrong database, or a directory somebody put there never makes
 * a live deployment look orphaned. If the database query fails, that directory is kept. A marker on a directory whose host exists is removed and logged.
 *
 * <p><b>Lock.</b> The marker records the deployment ids; every one must be lockable at once ({@link DeploymentLocks}),
 * else a run is still going and the directory waits for the next sweep. The locks are held across the check and delete.
 */
@Component
class OrphanedStacksSweep implements RetentionSweep {

    private static final Logger log = LoggerFactory.getLogger(OrphanedStacksSweep.class);

    private final ComposeFileRepository files;
    private final DockerHostRepository hosts;
    private final DeploymentLocks locks;

    OrphanedStacksSweep(ComposeFileRepository files, DockerHostRepository hosts, DeploymentLocks locks) {
        this.files = files;
        this.hosts = hosts;
        this.locks = locks;
    }

    @Override
    public String name() {
        return "orphanedStacks";
    }

    @Override
    public int sweep(Instant now) {
        int removed = 0;
        for (DeletedHostMarkers.Marked marked : files.listDeletedHosts()) {
            try {
                if (remove(marked)) {
                    removed++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not remove the leftover directory of deleted host {}: {}", marked.hostId(),
                        e.getClass().getSimpleName());
            }
        }
        if (removed > 0) {
            log.info("Removed {} leftover deployment directories of deleted environments", removed);
        }
        return removed;
    }

    private boolean remove(DeletedHostMarkers.Marked marked) {
        if (hosts.existsById(marked.hostId())) {
            // an older database was restored (or the marker is stale): the host lives, the marker must not bite later
            files.clearDeletedMarker(marked.hostId());
            log.warn("Removed the deleted-environment marker of existing host {}", marked.hostId());
            return false;
        }
        List<java.util.UUID> held = new ArrayList<>();
        try {
            for (java.util.UUID id : marked.deploymentIds()) {
                if (!locks.awaitAcquire(id, Duration.ZERO)) {
                    return false; // a run is still going
                }
                held.add(id);
            }
            if (hosts.existsById(marked.hostId())) {
                return false; // checked last; a failing query throws and keeps the directory
            }
            return files.deleteDeletedHost(marked.hostId());
        } finally {
            held.forEach(locks::release);
        }
    }
}
