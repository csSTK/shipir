package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.util.RetentionSweep;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Retention sweep for Git pull staging areas ({@code <base>/<host>/.staging/<name>} and the parked
 * {@code <name>.previous}). A staging area holds the decrypted {@code .env} of a pull whose review was abandoned.
 *
 * <p><b>Age.</b> A staging area is removed once its directory mtime is more than {@link #MAX_AGE} old. The mtime of a
 * directory changes only when an entry is added, removed or renamed directly in it, not when a file inside is rewritten;
 * that is enough here because step 1 of the pull ends by writing {@code compose.yaml}/{@code .env} into the staging
 * directory (temp file + rename) and copying live files into it, so its mtime is the time step 1 finished. 24 hours is
 * a fixed, generous time for a review; a promote after that finds no staging and reads as "changed", so the user pulls
 * again (fail safe). {@code .previous} is only the replaced checkout kept while promoting; it is never needed later.
 *
 * <p><b>Lock.</b> A pull (step 1) and a promote hold the deployment lock ({@link DeploymentLocks}); an entry whose
 * deployment is locked is skipped, and its age is checked again under the lock, so a pull that started after the
 * listing and replaced the staging is never deleted. Entries of deleted deployments need no lock.
 */
@Component
class ComposeStagingSweep implements RetentionSweep {

    static final Duration MAX_AGE = Duration.ofHours(24);

    private static final Logger log = LoggerFactory.getLogger(ComposeStagingSweep.class);

    private final ComposeFileRepository files;
    private final DeploymentRepository deployments;
    private final DeploymentLocks locks;

    ComposeStagingSweep(ComposeFileRepository files, DeploymentRepository deployments, DeploymentLocks locks) {
        this.files = files;
        this.deployments = deployments;
        this.locks = locks;
    }

    @Override
    public String name() {
        return "gitStaging";
    }

    @Override
    public int sweep(Instant now) {
        Instant cutoff = now.minus(MAX_AGE);
        int removed = 0;
        for (ComposeFileRepository.StagingEntry entry : files.listStaging()) {
            if (!entry.modified().isBefore(cutoff)) {
                continue;
            }
            try {
                if (remove(entry, cutoff)) {
                    removed++;
                }
            } catch (RuntimeException e) {
                // no file contents or paths with secrets: the entry name is a deployment name
                log.warn("Could not remove stale Git staging entry {} of host {}: {}", entry.name(), entry.hostId(),
                        e.getClass().getSimpleName());
            }
        }
        if (removed > 0) {
            log.info("Removed {} stale Git staging areas", removed);
        }
        return removed;
    }

    private boolean remove(ComposeFileRepository.StagingEntry entry, Instant cutoff) {
        String deploymentName = entry.name().endsWith(ComposeFileRepository.PREVIOUS_SUFFIX)
                ? entry.name().substring(0, entry.name().length() - ComposeFileRepository.PREVIOUS_SUFFIX.length())
                : entry.name();
        UUID deploymentId = deploymentIdOf(entry.hostId(), deploymentName);
        if (deploymentId == null) {
            return files.deleteStagingEntryIfOlder(entry.hostId(), entry.name(), cutoff);
        }
        if (!locks.awaitAcquire(deploymentId, Duration.ZERO)) {
            return false; // a pull or promote is running
        }
        try {
            return files.deleteStagingEntryIfOlder(entry.hostId(), entry.name(), cutoff);
        } finally {
            locks.release(deploymentId);
        }
    }

    private UUID deploymentIdOf(UUID hostId, String name) {
        List<Deployment> all = deployments.findByHostIdOrderByNameAsc(hostId);
        return all.stream().filter(d -> name.equals(d.getName())).map(Deployment::getId).findFirst().orElse(null);
    }
}
