package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.security.DeploymentRemovedEvent;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.host.HostStacksRemoval.Pending;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Host deletion cleanup of compose/: runs are awaited before files go, every cascaded deployment is announced. */
class HostStacksCleanerTest {

    @TempDir
    Path stacks;

    private final DeploymentRepository deployments = mock(DeploymentRepository.class);
    private final DeploymentLocks locks = new DeploymentLocks();
    private final List<Object> published = new ArrayList<>();
    private final UUID host = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private ComposeFileRepository files;

    @BeforeEach
    void setUp() throws Exception {
        files = new ComposeFileRepository(new DeploymentProperties(stacks));
        Files.createDirectories(stacks.resolve(host + "/one"));
        Files.writeString(stacks.resolve(host + "/one/.env"), "SECRET=1");
        List<Deployment> rows = List.of(deployment(first), deployment(second));
        when(deployments.findByHostIdOrderByNameAsc(host)).thenReturn(rows);
    }

    private static Deployment deployment(UUID id) {
        Deployment d = mock(Deployment.class);
        when(d.getId()).thenReturn(id);
        return d;
    }

    private HostStacksCleaner cleaner(Duration wait) {
        return new HostStacksCleaner(files, deployments, locks, published::add, wait);
    }

    @Test
    void publishesDeploymentRemovedEventForEachCascadedDeploymentAndRemovesTheDirectory() {
        try (Pending pending = cleaner(Duration.ofSeconds(1)).begin(host)) {
            pending.removeAfterCommit();
        }

        assertThat(published).containsExactlyInAnyOrder(new DeploymentRemovedEvent(first),
                new DeploymentRemovedEvent(second));
        assertThat(stacks.resolve(host.toString())).doesNotExist();
    }

    @Test
    void releasesTheLocksItTookWhenClosed() {
        cleaner(Duration.ofSeconds(1)).begin(host).close();

        assertThat(locks.awaitAcquire(first, Duration.ZERO)).isTrue();
        assertThat(locks.awaitAcquire(second, Duration.ZERO)).isTrue();
    }

    @Test
    void waitsForARunningDeploymentBeforeRemovingFiles() throws Exception {
        locks.acquire(first);
        AtomicBoolean runFinished = new AtomicBoolean();
        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            runFinished.set(true);
            locks.release(first);
        });

        try (Pending pending = cleaner(Duration.ofSeconds(10)).begin(host)) {
            assertThat(runFinished).as("begin() returned only after the run released its lock").isTrue();
            assertThat(stacks.resolve(host + "/one/.env")).exists();
            pending.removeAfterCommit();
        }
        run.get();

        assertThat(stacks.resolve(host.toString())).doesNotExist();
    }

    @Test
    void leavesFilesAloneAndFailsWhenARunNeverFinishes() {
        locks.acquire(first);

        try (Pending pending = cleaner(Duration.ofMillis(100)).begin(host)) {
            assertThatThrownBy(pending::removeAfterCommit).isInstanceOf(IllegalStateException.class);
        }

        assertThat(stacks.resolve(host + "/one/.env")).exists();
        assertThat(published).hasSize(2);
        assertThat(locks.awaitAcquire(first, Duration.ZERO)).as("the foreign run still owns its lock").isFalse();
        assertThat(locks.awaitAcquire(second, Duration.ZERO)).as("the free one was released").isTrue();
    }

    @Test
    void waitsAtMostOneBudgetForSeveralBusyDeployments() {
        locks.acquire(first);
        locks.acquire(second);
        long start = System.nanoTime();

        try (Pending pending = cleaner(Duration.ofMillis(400)).begin(host)) {
            long waitedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertThat(waitedMs).as("one shared wait budget, not one per deployment").isLessThan(700);
            assertThatThrownBy(pending::removeAfterCommit).isInstanceOf(IllegalStateException.class);
        }

        assertThat(stacks.resolve(host + "/one/.env")).exists();
        assertThat(published).hasSize(2);
        assertThat(locks.awaitAcquire(first, Duration.ZERO)).isFalse();
        assertThat(locks.awaitAcquire(second, Duration.ZERO)).isFalse();
    }

    @Test
    void marksTheHostDirectoryWithTheDeploymentIdsSoALeftoverIsSweptLater() {
        locks.acquire(first);
        try (Pending pending = cleaner(Duration.ofMillis(50)).begin(host)) {
            assertThatThrownBy(pending::removeAfterCommit).isInstanceOf(IllegalStateException.class);
        }
        assertThat(stacks.resolve(host + "/one/.env")).exists();

        dev.bethge.shipir.host.DockerHostRepository hosts = mock(dev.bethge.shipir.host.DockerHostRepository.class);
        OrphanedStacksSweep sweep = new OrphanedStacksSweep(files, hosts, deployments, locks);
        assertThat(sweep.sweep(java.time.Instant.now())).as("run still busy").isZero();

        locks.release(first);
        assertThat(sweep.sweep(java.time.Instant.now())).isEqualTo(1);
        assertThat(stacks.resolve(host.toString())).doesNotExist();
    }

    @Test
    void writesNoMarkerBeforeTheDeleteCommitted() {
        try (Pending pending = cleaner(Duration.ofSeconds(1)).begin(host)) {
            assertThat(stacks.resolve(host + "/.shipir-deleted")).doesNotExist();
        }
        assertThat(stacks.resolve(host + "/.shipir-deleted")).doesNotExist();
    }

    @Test
    void leavesAMarkerOnlyWhenARunKeepsTheDirectoryAlive() {
        locks.acquire(first);
        try (Pending pending = cleaner(Duration.ofMillis(50)).begin(host)) {
            pending.removeAfterCommit();
        } catch (IllegalStateException expected) {
            // run still busy
        }

        assertThat(stacks.resolve(host + "/.shipir-deleted")).exists();
    }
}
