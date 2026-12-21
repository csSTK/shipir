package dev.bethge.shipir.host;

import dev.bethge.shipir.common.util.DeletedHostMarkers;
import dev.bethge.shipir.common.util.RetentionSweep;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Retention sweep for stored volume backups of deleted environments that could not be removed at delete time. Same
 * safeguard as the deployment directories ({@code OrphanedStacksSweep}): only a direct child named like a canonical
 * UUID, a real directory, carrying the marker written after the delete committed ({@link DeletedHostMarkers}), whose host does not
 * exist (checked last, right before the delete). A failing query keeps the directory; a marker on an existing host is removed and logged.
 */
@Component
class OrphanedBackupsSweep implements RetentionSweep {

    private static final Logger log = LoggerFactory.getLogger(OrphanedBackupsSweep.class);

    private final VolumeBackupStore store;
    private final DockerHostRepository hosts;

    OrphanedBackupsSweep(VolumeBackupStore store, DockerHostRepository hosts) {
        this.store = store;
        this.hosts = hosts;
    }

    @Override
    public String name() {
        return "orphanedBackups";
    }

    @Override
    public int sweep(Instant now) {
        int removed = 0;
        for (DeletedHostMarkers.Marked marked : store.listDeletedHosts()) {
            try {
                if (hosts.existsById(marked.hostId())) {
                    store.clearDeletedMarker(marked.hostId()); // older database restored: the marker must not bite later
                    log.warn("Removed the deleted-environment marker of existing host {}", marked.hostId());
                } else if (store.deleteDeletedHost(marked.hostId())) {
                    removed++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not remove the leftover backups of deleted host {}: {}", marked.hostId(),
                        e.getClass().getSimpleName());
            }
        }
        if (removed > 0) {
            log.info("Removed {} leftover backup directories of deleted environments", removed);
        }
        return removed;
    }
}
