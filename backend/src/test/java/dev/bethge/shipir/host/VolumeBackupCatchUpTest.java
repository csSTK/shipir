package dev.bethge.shipir.host;

import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.client.VolumeArchiveService;
import dev.bethge.shipir.permission.CurrentAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Marking older archives costs one successful volume listing per host and application start, and never delays backups. */
class VolumeBackupCatchUpTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path base;

    private final SystemManagedGuard guard = mock(SystemManagedGuard.class);
    private final Clock clock = mock(Clock.class);
    private final UUID host = UUID.randomUUID();
    private VolumeBackupService service;

    @BeforeEach
    void setUp() throws IOException {
        VolumeBackupProperties properties = new VolumeBackupProperties(DataSize.ofMegabytes(1), "alpine:3", base, false,
                Duration.ofMinutes(1));
        service = new VolumeBackupService(mock(DockerHostRepository.class), mock(HostEndpointResolver.class),
                mock(VolumeArchiveService.class), new VolumeBackupStore(properties, clock), mock(CurrentAccess.class),
                properties, clock, guard, mock(UserRepository.class));
        at(Duration.ZERO);
        store(host, "data", "data-20260101T000000Z.tar");
    }

    private void at(Duration sinceStart) {
        when(clock.instant()).thenReturn(START.plus(sinceStart));
    }

    private Path store(UUID hostId, String volume, String name) throws IOException {
        Path dir = Files.createDirectories(base.resolve(hostId.toString()).resolve(volume));
        return Files.writeString(dir.resolve(name), "x");
    }

    @Test
    void aHostIsAskedOnlyUntilItAnsweredOnce() throws IOException {
        when(guard.hostAccessVolumes(host)).thenReturn(Set.of());

        service.markHostAccessArchives();
        at(Duration.ofHours(1));
        service.markHostAccessArchives();

        verify(guard, times(1)).hostAccessVolumes(host);
    }

    @Test
    void aFailedHostIsRetriedOnlyAfterThePause() throws IOException {
        when(guard.hostAccessVolumes(host))
                .thenThrow(new HostException(HttpStatus.BAD_GATEWAY, "UNREACHABLE", "x"))
                .thenReturn(Set.of("data"));

        service.markHostAccessArchives();
        at(Duration.ofMinutes(9));
        service.markHostAccessArchives();
        verify(guard, times(1)).hostAccessVolumes(host);

        at(Duration.ofMinutes(10));
        service.markHostAccessArchives();
        verify(guard, times(2)).hostAccessVolumes(host);
        assertThat(base.resolve(host.toString()).resolve("data").resolve("data-20260101T000000Z.admin.tar")).exists();
    }

    @Test
    void dueBackupsRunBeforeTheCatchUpAndAlthoughItFails() {
        VolumeBackupSchedule schedule = new VolumeBackupSchedule(host, "data", 1, 1, UUID.randomUUID(), START);
        VolumeBackupScheduleRepository repo = mock(VolumeBackupScheduleRepository.class);
        when(repo.findByNextRunAtLessThanEqualOrderByNextRunAt(any())).thenReturn(List.of(schedule));
        VolumeBackupScheduleService schedules = mock(VolumeBackupScheduleService.class);
        VolumeBackupService backups = mock(VolumeBackupService.class);
        doThrow(new IllegalStateException("unreachable")).when(backups).markHostAccessArchives();

        new VolumeBackupScheduler(repo, schedules, backups, mock(VolumeBackupStore.class),
                Clock.fixed(START, ZoneOffset.UTC)).runDue();

        InOrder order = inOrder(backups, schedules);
        order.verify(backups).storeScheduledBackup(eq(host), eq("data"), anyInt(), any());
        order.verify(schedules).recordRun(any(), anyBoolean());
        order.verify(backups).markHostAccessArchives();
    }
}
