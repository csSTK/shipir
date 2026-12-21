package dev.bethge.shipir.host;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Removes what Shipir keeps on disk for a deleted environment: its deployment directories and its stored volume
 * backups. Best effort, so a failure never stops the deletion; it is reported as a leftover instead.
 */
@Component
class HostFilesRemoval {

    private static final Logger log = LoggerFactory.getLogger(HostFilesRemoval.class);

    private final ObjectProvider<HostStacksRemoval> stacks;
    private final VolumeBackupStore backups;

    HostFilesRemoval(ObjectProvider<HostStacksRemoval> stacks, VolumeBackupStore backups) {
        this.stacks = stacks;
        this.backups = backups;
    }

    /** Before the host row is deleted: waits for running deployments of the host. The caller closes the result. */
    HostStacksRemoval.Pending begin(UUID hostId) {
        HostStacksRemoval removal = stacks.getIfAvailable();
        return removal == null ? HostStacksRemoval.Pending.NONE : removal.begin(hostId);
    }

    /** After the commit. Returns one readable entry per directory that could not be removed; empty when all is gone. */
    List<String> removeBestEffort(UUID hostId, HostStacksRemoval.Pending pending) {
        List<String> leftovers = new ArrayList<>();
        try {
            pending.removeAfterCommit();
        } catch (RuntimeException e) {
            log.warn("Could not remove the deployment directories of deleted host {}: {}", hostId, e.toString());
            leftovers.add("deployment directories");
        }
        markBackups(hostId); // after the commit; removed with the directory when the delete works
        try {
            backups.deleteHost(hostId);
        } catch (RuntimeException e) {
            markBackups(hostId); // the partial delete may have removed the marker already
            log.warn("Could not remove the stored volume backups of deleted host {}: {}", hostId, e.toString());
            leftovers.add("volume backups");
        }
        return leftovers;
    }

    private void markBackups(UUID hostId) {
        try {
            backups.markHostDeleted(hostId); // so OrphanedBackupsSweep removes a leftover later
        } catch (RuntimeException e) {
            log.warn("Could not mark the volume backups of host {} for the leftover sweep: {}", hostId,
                    e.getClass().getSimpleName());
        }
    }
}
