package dev.bethge.shipir.compose;

import dev.bethge.shipir.compose.file.ComposeFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ComposeStagingSweepTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");
    private static final UUID HOST = UUID.randomUUID();

    @TempDir
    Path base;

    ComposeFileRepository files;
    DeploymentRepository deployments;
    DeploymentLocks locks;
    ComposeStagingSweep sweep;
    UUID webId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        files = new ComposeFileRepository(new DeploymentProperties(base));
        deployments = mock(DeploymentRepository.class);
        locks = new DeploymentLocks();
        Deployment web = mock(Deployment.class);
        when(web.getId()).thenReturn(webId);
        when(web.getName()).thenReturn("web");
        when(deployments.findByHostIdOrderByNameAsc(HOST)).thenReturn(List.of(web));
        sweep = new ComposeStagingSweep(files, deployments, locks);
    }

    private Path stage(String name, Duration age) throws IOException {
        files.writeStaged(HOST, name, "services: {}\n", "SECRET=1\n");
        Path dir = files.stagingDir(HOST, name);
        Files.setLastModifiedTime(dir, FileTime.from(NOW.minus(age)));
        return dir;
    }

    @Test
    void removesStaleStagingWithItsDecryptedEnv() throws IOException {
        Path dir = stage("web", ComposeStagingSweep.MAX_AGE.plusMinutes(1));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(dir).doesNotExist();
        assertThat(files.stagingDir(HOST, "web").getParent()).exists();
    }

    @Test
    void keepsFreshStaging() throws IOException {
        Path dir = stage("web", ComposeStagingSweep.MAX_AGE.minusMinutes(1));

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(dir.resolve(".env")).exists();
    }

    @Test
    void removesStaleParkedPreviousCheckout() throws IOException {
        Path previous = files.stagingDir(HOST, "web").resolveSibling("web.previous");
        Files.createDirectories(previous.resolve("sub"));
        Files.writeString(previous.resolve("sub/x"), "x");
        Files.setLastModifiedTime(previous, FileTime.from(NOW.minus(ComposeStagingSweep.MAX_AGE).minusSeconds(1)));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(previous).doesNotExist();
    }

    @Test
    void keepsStagingOfADeploymentWithARunningPull() throws IOException {
        Path dir = stage("web", ComposeStagingSweep.MAX_AGE.plusDays(3));
        locks.acquire(webId);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(dir).exists();
        locks.release(webId);
        assertThat(sweep.sweep(NOW)).isEqualTo(1);
        assertThat(dir).doesNotExist();
    }

    @Test
    void removesStagingOfADeletedDeploymentAndReleasesNothingItNeverHeld() throws IOException {
        Path dir = stage("gone", ComposeStagingSweep.MAX_AGE.plusHours(1));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(dir).doesNotExist();
    }

    @Test
    void releasesTheLockAfterwards() throws IOException {
        stage("web", ComposeStagingSweep.MAX_AGE.plusHours(1));
        sweep.sweep(NOW);
        assertThat(locks.awaitAcquire(webId, Duration.ZERO)).isTrue();
    }

    @Test
    void leavesLiveDeploymentsAndOtherHostFilesAlone() throws IOException {
        files.write(HOST, "web", "services: {}\n", "A=1\n");
        Files.setLastModifiedTime(files.deploymentDir(HOST, "web"), FileTime.from(NOW.minus(Duration.ofDays(400))));
        Path stray = Files.createDirectories(base.resolve("not-a-host/.staging/web"));
        Path hostFile = Files.writeString(base.resolve(HOST.toString()).resolve("stray.txt"), "x");
        Files.setLastModifiedTime(stray, FileTime.from(NOW.minus(Duration.ofDays(400))));
        stage("web", ComposeStagingSweep.MAX_AGE.plusHours(1));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(files.readEnv(HOST, "web")).contains("A=1\n");
        assertThat(stray).exists();
        assertThat(hostFile).exists();
    }

    @Test
    void unlinksASymlinkInsideStagingWithoutFollowingIt() throws IOException {
        Path outside = Files.createDirectories(base.resolveSibling(base.getFileName() + "-outside"));
        Path secret = Files.writeString(outside.resolve("keep.txt"), "keep");
        Path dir = stage("web", ComposeStagingSweep.MAX_AGE.plusHours(1));
        Files.createSymbolicLink(dir.resolve("repo"), outside);
        Files.setLastModifiedTime(dir, FileTime.from(NOW.minus(ComposeStagingSweep.MAX_AGE).minusSeconds(3600)));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(dir).doesNotExist();
        assertThat(secret).hasContent("keep");
    }

    @Test
    void unlinksAStagingEntryThatIsASymlinkWithoutFollowingIt() throws IOException {
        Path outside = Files.createDirectories(base.resolveSibling(base.getFileName() + "-outside2"));
        Path secret = Files.writeString(outside.resolve("keep.txt"), "keep");
        Path link = files.stagingDir(HOST, "web");
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, outside);
        Files.getFileAttributeView(link, java.nio.file.attribute.BasicFileAttributeView.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS).setTimes(FileTime.from(NOW.minus(Duration.ofDays(5))), null, null);

        sweep.sweep(NOW);

        assertThat(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(secret).hasContent("keep");
    }

    @Test
    void leavesEverythingWhenTheStagingDirIsASymlinkAndKeepsGoingWithOtherHosts() throws IOException {
        UUID other = UUID.randomUUID();
        Path outside = Files.createDirectories(base.resolveSibling(base.getFileName() + "-outside3"));
        Path victim = Files.createDirectories(outside.resolve("web"));
        Files.writeString(victim.resolve(".env"), "SECRET=1");
        Files.setLastModifiedTime(victim, FileTime.from(NOW.minus(Duration.ofDays(50))));
        Files.createDirectories(base.resolve(other.toString()));
        Files.createSymbolicLink(base.resolve(other.toString()).resolve(ComposeFileRepository.STAGING_DIR), outside);
        Path stale = stage("web", ComposeStagingSweep.MAX_AGE.plusHours(1));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(victim.resolve(".env")).exists();
        assertThat(stale).doesNotExist();
    }

    @Test
    void aFailingEntryIsSkippedAndTheRestIsStillPurged() throws IOException {
        Path locked = stage("web", ComposeStagingSweep.MAX_AGE.plusHours(1));
        Path other = stage("api", ComposeStagingSweep.MAX_AGE.plusHours(1));
        Files.setPosixFilePermissions(locked, java.util.Set.of()); // unreadable: listing/deleting it fails
        try {
            sweep.sweep(NOW);
            assertThat(other).doesNotExist();
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }
}
