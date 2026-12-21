package dev.bethge.shipir.host;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Retention sweep of stored volume backups of deleted environments: only marked directories of absent hosts go. */
class OrphanedBackupsSweepTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    @TempDir
    Path base;
    @TempDir
    Path outside;

    VolumeBackupStore store;
    DockerHostRepository hosts;
    OrphanedBackupsSweep sweep;
    UUID host = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        store = new VolumeBackupStore(new VolumeBackupProperties(DataSize.ofMegabytes(1), "alpine:3", base, false,
                Duration.ofMinutes(1)), Clock.systemUTC());
        hosts = mock(DockerHostRepository.class);
        sweep = new OrphanedBackupsSweep(store, hosts);
    }

    private Path archive(UUID id) throws IOException {
        Path dir = Files.createDirectories(base.resolve(id + "/data"));
        return Files.writeString(dir.resolve("data-20260101T000000Z.tar"), "x");
    }

    @Test
    void removesBackupsOfADeletedEnvironment() throws IOException {
        archive(host);
        store.markHostDeleted(host);

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(base.resolve(host.toString())).doesNotExist();
    }

    @Test
    void removesTheMarkerOfAnExistingHostAndKeepsItsBackupsForever() throws IOException {
        Path file = archive(host);
        store.markHostDeleted(host);
        when(hosts.existsById(host)).thenReturn(true);

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(file).exists();
        assertThat(base.resolve(host + "/.shipir-deleted")).doesNotExist();

        when(hosts.existsById(host)).thenReturn(false);
        assertThat(sweep.sweep(NOW)).isZero();
        assertThat(file).exists();
    }

    @Test
    void keepsUnmarkedAndNonUuidDirectoriesWhenNoHostExists() throws IOException {
        Path file = archive(host);
        Path named = Files.createDirectories(base.resolve("misc"));
        Files.writeString(named.resolve(".shipir-deleted"), "");

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(file).exists();
        assertThat(named).exists();
    }

    @Test
    void unlinksSymlinksAndKeepsTargetsAndDoesNotFollowALinkedHostDirectory() throws IOException {
        archive(host);
        Path target = Files.writeString(outside.resolve("precious"), "keep");
        Files.createSymbolicLink(base.resolve(host + "/data/link"), target);
        store.markHostDeleted(host);
        UUID linked = UUID.randomUUID();
        Files.writeString(outside.resolve(".shipir-deleted"), "");
        Files.createSymbolicLink(base.resolve(linked.toString()), outside);

        assertThat(sweep.sweep(NOW)).isEqualTo(1);

        assertThat(base.resolve(host.toString())).doesNotExist();
        assertThat(target).exists();
        assertThat(Files.isSymbolicLink(base.resolve(linked.toString()))).isTrue();
    }

    @Test
    void deletesNothingWhenTheDatabaseFails() throws IOException {
        Path file = archive(host);
        store.markHostDeleted(host);
        when(hosts.existsById(any())).thenThrow(new IllegalStateException("db down"));

        assertThat(sweep.sweep(NOW)).isZero();

        assertThat(file).exists();
    }

    @Test
    void markingDoesNothingWithoutAnExistingDirectory() {
        store.markHostDeleted(host);

        assertThat(base.resolve(host.toString())).doesNotExist();
        assertThat(List.of(base.toFile().list())).isEmpty();
    }
}
