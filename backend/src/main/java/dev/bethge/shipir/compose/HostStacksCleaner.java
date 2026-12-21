package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.security.DeploymentRemovedEvent;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.host.HostStacksRemoval;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Cleans up after a deleted environment (its database rows are gone by cascade): waits for running deployments of the
 * host before anything is removed, publishes {@link DeploymentRemovedEvent} for each cascaded deployment and removes
 * the host's deployment directories.
 */
@Component
class HostStacksCleaner implements HostStacksRemoval {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HostStacksCleaner.class);

    private static final Duration RUN_WAIT = Duration.ofSeconds(30);

    private final ComposeFileRepository files;
    private final DeploymentRepository deployments;
    private final DeploymentLocks locks;
    private final ApplicationEventPublisher events;
    private final Duration runWait;

    @Autowired
    HostStacksCleaner(ComposeFileRepository files, DeploymentRepository deployments, DeploymentLocks locks,
                      ApplicationEventPublisher events) {
        this(files, deployments, locks, events, RUN_WAIT);
    }

    HostStacksCleaner(ComposeFileRepository files, DeploymentRepository deployments, DeploymentLocks locks,
                      ApplicationEventPublisher events, Duration runWait) {
        this.files = files;
        this.deployments = deployments;
        this.locks = locks;
        this.events = events;
        this.runWait = runWait;
    }

    @Override
    public Pending begin(UUID hostId) {
        List<UUID> ids = deployments.findByHostIdOrderByNameAsc(hostId).stream().map(Deployment::getId).toList();
        List<UUID> held = new ArrayList<>();
        boolean busy = false;
        long deadline = System.nanoTime() + runWait.toNanos(); // one shared budget, not one per deployment
        for (UUID id : ids) {
            if (locks.awaitAcquire(id, Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
                held.add(id);
            } else {
                busy = true;
            }
        }
        return new Removal(hostId, ids, held, busy);
    }

    /**
     * Marks the host directory as belonging to a deleted environment, so {@link OrphanedStacksSweep} removes what is left
     * of it later. Only called after the delete committed (a marker on a live host would be dangerous). A failure is
     * logged only.
     */
    private void markForSweep(UUID hostId, List<UUID> ids) {
        try {
            files.markHostDeleted(hostId, ids);
        } catch (RuntimeException e) {
            log.warn("Could not mark the directory of host {} for the leftover sweep: {}", hostId,
                    e.getClass().getSimpleName());
        }
    }

    private final class Removal implements Pending {

        private final UUID hostId;
        private final List<UUID> ids;
        private final List<UUID> held;
        private final boolean busy;

        Removal(UUID hostId, List<UUID> ids, List<UUID> held, boolean busy) {
            this.hostId = hostId;
            this.ids = ids;
            this.held = held;
            this.busy = busy;
        }

        @Override
        public void removeAfterCommit() {
            ids.forEach(id -> events.publishEvent(new DeploymentRemovedEvent(id)));
            markForSweep(hostId, ids); // first step after the commit; a crash before it leaks, never loses data
            if (busy) {
                throw new IllegalStateException("A run of a deployment of the host was still in progress");
            }
            try {
                files.deleteHost(hostId);
            } catch (RuntimeException e) {
                markForSweep(hostId, ids); // the partial delete may have removed the marker already
                throw e;
            }
        }

        @Override
        public void close() {
            held.forEach(locks::release);
        }
    }
}
