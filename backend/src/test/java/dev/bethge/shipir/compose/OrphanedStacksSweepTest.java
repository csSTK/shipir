package dev.bethge.shipir.compose;

import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.host.DockerHostRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Retention sweep of the deployment directories of deleted environments: only marked directories of absent hosts go. */
class OrphanedStacksSweepTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    @TempDir
    Path base;
    @TempDir
    Path outside;

    ComposeFileRepository files;
    DockerHostRepository hosts;
    DeploymentRepository deployments;
    DeploymentLocks locks;
    OrphanedStacksSweep sweep;
    UUID host = UUID.randomUUID();
    UUID deployment = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        files = new ComposeFileRepository(new DeploymentProperties(base));
        hosts = mock(DockerHostRepository.class);
        deployments = mock(DeploymentRepository.class);
        locks = new DeploymentLocks();
        sweep = new OrphanedStacksSweep(files, hosts, deployments, locks);
    }

    private Path hostDirWithEnv(UUID id) throws IOException {
        Path dir = Files.createDirectories(base.resolve(id + "/web"));
        Files.writeString(dir.resolve(".env"), "SECRET=1");
        return base.resolve(id.toString());
    }

    @Test
    void removesTheDirectoryOfADeletedEnvironment() throws IOException {
        Path dir = hostDirWithEnv(host);
        files.markHostDeleted(host, List.of(deployment));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(dir).doesNotExist();
    }

    @Test
    void removesTheMarkerOfAnExistingHostAndKeepsItsFilesForever() throws IOException {
        Path dir = hostDirWithEnv(host);
        files.markHostDeleted(host, List.of());
        when(hosts.existsById(host)).thenReturn(true);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(dir.resolve("web/.env")).exists();
        assertThat(dir.resolve(".shipir-deleted")).doesNotExist();

        when(hosts.existsById(host)).thenReturn(false); // later: empty or older database
        assertThat(sweep.sweep(NOW)).isZero();
        assertThat(dir.resolve("web/.env")).exists();
    }

    @Test
    void keepsUnmarkedDirectoriesWhenTheHostsTableIsEmpty() throws IOException {
        Path dir = hostDirWithEnv(host); // e.g. app started against an empty or older database: no host row at all

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(dir.resolve("web/.env")).exists();
    }

    @Test
    void keepsDirectoriesThatAreNotAHostId() throws IOException {
        Path named = Files.createDirectories(base.resolve("not-a-uuid"));
        Files.writeString(named.resolve(".shipir-deleted"), "");
        Path upper = Files.createDirectories(base.resolve(host.toString().toUpperCase()));
        Files.writeString(upper.resolve(".shipir-deleted"), "");

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(named).exists();
        assertThat(upper).exists();
    }

    @Test
    void unlinksASymlinkInsideAndKeepsItsTarget() throws IOException {
        Path dir = hostDirWithEnv(host);
        Path target = Files.writeString(outside.resolve("precious.txt"), "keep");
        Files.createSymbolicLink(dir.resolve("web/link"), target);
        Files.createSymbolicLink(dir.resolve("dirlink"), outside);
        files.markHostDeleted(host, List.of());

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(dir).doesNotExist();
        assertThat(target).exists();
        assertThat(outside).isNotEmptyDirectory();
    }

    @Test
    void doesNotFollowAHostDirectoryThatIsASymlink() throws IOException {
        Files.writeString(outside.resolve(".shipir-deleted"), "");
        Path keep = Files.writeString(outside.resolve("precious.txt"), "keep");
        Files.createSymbolicLink(base.resolve(host.toString()), outside);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(keep).exists();
        assertThat(Files.isSymbolicLink(base.resolve(host.toString()))).isTrue();
    }

    @Test
    void ignoresAMarkerThatIsASymlink() throws IOException {
        Path dir = hostDirWithEnv(host);
        Path realMarker = Files.writeString(outside.resolve("marker"), "");
        Files.createSymbolicLink(dir.resolve(".shipir-deleted"), realMarker);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(dir.resolve("web/.env")).exists();
    }

    @Test
    void deletesNothingWhenTheDatabaseFails() throws IOException {
        Path dir = hostDirWithEnv(host);
        files.markHostDeleted(host, List.of());
        when(hosts.existsById(any())).thenThrow(new IllegalStateException("db down"));

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(dir.resolve("web/.env")).exists();
    }

    @Test
    void failureOnOneDirectoryDoesNotStopTheOthers() throws IOException {
        UUID broken = UUID.randomUUID();
        hostDirWithEnv(broken);
        files.markHostDeleted(broken, List.of());
        Path dir = hostDirWithEnv(host);
        files.markHostDeleted(host, List.of());
        when(hosts.existsById(broken)).thenThrow(new IllegalStateException("db hiccup"));

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(dir).doesNotExist();
        assertThat(base.resolve(broken.toString())).exists();
    }

    @Test
    void waitsForARunningDeploymentAndRemovesTheDirectoryOnceItIsFree() throws IOException {
        Path dir = hostDirWithEnv(host);
        files.markHostDeleted(host, List.of(deployment));
        locks.acquire(deployment);

        assertThat(sweep.sweep(NOW)).isZero();
        assertThat(dir.resolve("web/.env")).exists();

        locks.release(deployment);
        assertThat(sweep.sweep(NOW)).isEqualTo(1);
        assertThat(dir).doesNotExist();
        assertThat(locks.awaitAcquire(deployment, java.time.Duration.ZERO)).as("lock released again").isTrue();
    }

    @Test
    void toleratesAMissingBaseDirectory() throws IOException {
        sweep = new OrphanedStacksSweep(
                new ComposeFileRepository(new DeploymentProperties(base.resolve("absent"))), hosts, deployments, locks);

        assertThat(sweep.sweep(NOW)).isZero();
    }

    // ---- leftovers of removed deployments (reserved directory names) ----

    private Path leftoverOf(UUID hostId) throws IOException {
        Path dir = Files.createDirectories(base.resolve(hostId + "/.leftover-web." + deployment + "." + UUID.randomUUID()));
        Files.writeString(dir.resolve(".env"), "SECRET=1");
        return dir;
    }

    @Test
    void removesTheLeftoverOfARemovedDeploymentAndKeepsTheRestOfTheEnvironment() throws IOException {
        when(hosts.existsById(host)).thenReturn(true);
        Path live = hostDirWithEnv(host);
        Path leftover = leftoverOf(host);

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(leftover).doesNotExist();
        assertThat(live.resolve("web/.env")).exists();
    }

    @Test
    void keepsWhatIsNotExactlyALeftoverName() throws IOException {
        Path other = Files.createDirectories(base.resolve(host + "/.leftover-web"));
        Path staging = Files.createDirectories(base.resolve(host + "/.staging/web"));

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(other).exists();
        assertThat(staging).exists();
    }

    @Test
    void unlinksALinkNamedLikeALeftoverAndKeepsItsTarget() throws IOException {
        Path keep = Files.writeString(outside.resolve("precious.txt"), "keep");
        Path hostDir = Files.createDirectories(base.resolve(host.toString()));
        Path link = Files.createSymbolicLink(hostDir.resolve(".leftover-web." + deployment + "." + UUID.randomUUID()), outside);

        sweep.sweep(NOW);

        assertThat(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(keep).exists();
    }

    @Test
    void doesNotLookForLeftoversThroughALinkedHostDirectory() throws IOException {
        Path target = Files.createDirectories(outside.resolve(".leftover-web." + deployment + "." + UUID.randomUUID()));
        Files.createSymbolicLink(base.resolve(host.toString()), outside);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(target).exists();
    }

    @Test
    void keepsALeftoverThatStillCannotBeDeletedAndRemovesItLater() throws IOException {
        Path leftover = leftoverOf(host);
        Path locked = Files.createDirectory(leftover.resolve("data"));
        Files.writeString(locked.resolve("db.bin"), "x");
        Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(locked),
                    "skipped: permissions have no effect for this user (root)");
            assertThat(sweep.sweep(NOW)).isZero();
            assertThat(leftover.resolve(".env")).doesNotExist();
            assertThat(locked.resolve("db.bin")).exists();
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
        assertThat(sweep.sweep(NOW)).isEqualTo(1);
        assertThat(leftover).doesNotExist();
    }

    @Test
    void keepsALeftoverWhoseDeploymentStillExists() throws IOException {
        Path leftover = leftoverOf(host); // a delete that stopped between the rename and the commit
        when(deployments.existsById(deployment)).thenReturn(true);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(leftover.resolve(".env")).exists();
    }

    @Test
    void findsTheLeftoversOfStagingAreasAndGitStoresToo() throws IOException {
        String name = ".leftover-web." + deployment + "." + UUID.randomUUID();
        List<Path> leftovers = List.of(base.resolve(host + "/.staging/" + name),
                base.resolve(".git-store/" + host + "/" + name),
                base.resolve(".git-store/" + host + "/.staging/" + name));
        for (Path leftover : leftovers) {
            Files.writeString(Files.createDirectories(leftover).resolve(".env"), "SECRET=1");
        }

        assertThat(sweep.sweep(NOW)).isEqualTo(3);

        leftovers.forEach(leftover -> assertThat(leftover).doesNotExist());
    }

    @Test
    void removesAStoreThatStayedBehindAfterTheCommit() throws IOException {
        Path store = Files.createDirectories(base.resolve(".git-store/" + host + "/web"));
        Files.writeString(store.resolve("HEAD"), "old");
        files.detach(host, "web", deployment); // the delete stops here: discard never runs
        assertThat(files.isDeploymentDirFree(host, "web")).isTrue();

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        try (var entries = Files.list(store.getParent())) {
            assertThat(entries).isEmpty();
        }
    }
}
