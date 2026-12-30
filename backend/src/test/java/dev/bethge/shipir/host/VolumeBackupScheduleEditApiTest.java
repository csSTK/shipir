package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.VolumeArchiveService;
import dev.bethge.shipir.docker.client.VolumeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** PUT of a volume backup schedule: keeps id and archives, same guards as create and delete, next run, concurrency. */
@TestPropertySource(properties = {"shipir.volume-backup.scheduler-enabled=true", "shipir.volume-backup.tick=1h"})
class VolumeBackupScheduleEditApiTest extends HostApiTestBase {

    private static final Path DIR = tempDir();

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("shipir-schedule-edit-backups");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void backupDir(DynamicPropertyRegistry registry) {
        registry.add("shipir.volume-backup.dir", DIR::toString);
    }

    @MockitoBean
    VolumeArchiveService archives;
    @MockitoBean
    VolumeService volumes;
    @MockitoBean
    ContainerService containers;

    @Autowired
    VolumeBackupScheduler scheduler;
    @Autowired
    VolumeBackupScheduleService service;

    private UUID hostId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM audit_log");
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM volume_backup_schedules");
    }

    private UUID schedule(String volume, Instant lastRun, Instant nextRun) {
        return jdbc.queryForObject("INSERT INTO volume_backup_schedules (host_id, volume_name, interval_hours, keep_count, "
                        + "created_by, next_run_at, last_run_at, last_status) SELECT ?, ?, 24, 7, id, ?, ?, ? FROM users "
                        + "WHERE username = 'admin' RETURNING id", UUID.class, hostId, volume, Timestamp.from(nextRun),
                lastRun == null ? null : Timestamp.from(lastRun), lastRun == null ? null : "SUCCESS");
    }

    private UUID schedule(String volume) {
        return schedule(volume, null, Instant.now().plus(Duration.ofHours(1)));
    }

    private String url(UUID host, UUID id) {
        return "/api/hosts/" + host + "/volume-backup-schedules/" + id;
    }

    private static String body(Integer interval, Integer keep) {
        return "{\"intervalHours\":" + interval + ",\"keepCount\":" + keep + "}";
    }

    private ResultActions edit(String user, UUID id, String body) throws Exception {
        return mvc.perform(login(user).write(put(url(hostId, id)).contentType(APPLICATION_JSON).content(body)));
    }

    private int interval(UUID id) {
        return jdbc.queryForObject("SELECT interval_hours FROM volume_backup_schedules WHERE id = ?", Integer.class, id);
    }

    private int keep(UUID id) {
        return jdbc.queryForObject("SELECT keep_count FROM volume_backup_schedules WHERE id = ?", Integer.class, id);
    }

    private Instant instant(UUID id, String column) {
        Timestamp t = jdbc.queryForObject("SELECT " + column + " FROM volume_backup_schedules WHERE id = ?",
                Timestamp.class, id);
        return t == null ? null : t.toInstant();
    }

    private Path archive(String volume, String name) throws IOException {
        Path dir = Files.createDirectories(DIR.resolve(hostId.toString()).resolve(volume));
        return Files.writeString(dir.resolve(name), "old");
    }

    @Test
    void editKeepsIdVolumeAndStoredArchivesAndIsAudited() throws Exception {
        UUID id = schedule("data");
        Path first = archive("data", "data-20260101T000000Z.tar");
        Path second = archive("data", "data-20260102T000000Z.tar");

        edit("operator", id, "{\"volumeName\":\"other\",\"intervalHours\":12,\"keepCount\":1}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.volumeName").value("data"))
                .andExpect(jsonPath("$.intervalHours").value(12))
                .andExpect(jsonPath("$.keepCount").value(1));

        assertThat(interval(id)).isEqualTo(12);
        assertThat(keep(id)).isEqualTo(1);
        assertThat(first).exists(); // a lower keep count prunes at the next run only
        assertThat(second).exists();
        assertThat(jdbc.queryForList("SELECT outcome || ':' || target_id FROM audit_log "
                + "WHERE action = 'VOLUME_BACKUP_SCHEDULE_UPDATE'", String.class)).containsExactly("SUCCESS:" + id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"intervalHours\":0,\"keepCount\":7}", "{\"intervalHours\":8761,\"keepCount\":7}",
            "{\"intervalHours\":24,\"keepCount\":0}", "{\"intervalHours\":24,\"keepCount\":101}",
            "{\"keepCount\":7}", "{\"intervalHours\":24}"})
    void invalidValuesAre400AndChangeNothing(String body) throws Exception {
        UUID id = schedule("data");

        edit("admin", id, body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SCHEDULE"));

        assertThat(interval(id)).isEqualTo(24);
        assertThat(keep(id)).isEqualTo(7);
    }

    @Test
    void viewerAndOperatorWithoutOperateOnTheHostAreForbidden() throws Exception {
        UUID id = schedule("data");
        edit("viewer", id, body(12, 3)).andExpect(status().isForbidden());

        Login op = login("operator");
        grantHost("operator", hostId, "VIEW");
        mvc.perform(put(url(hostId, id)).session(op.session()).cookie(op.csrf()).header("X-XSRF-TOKEN", op.csrf().getValue())
                        .contentType(APPLICATION_JSON).content(body(12, 3)))
                .andExpect(status().isForbidden());
        assertThat(interval(id)).isEqualTo(24);
    }

    @Test
    void editRequiresCsrf() throws Exception {
        UUID id = schedule("data");
        mvc.perform(put(url(hostId, id)).session(login("admin").session()).contentType(APPLICATION_JSON).content(body(12, 3)))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownScheduleOrScheduleOfAnotherHostIs404() throws Exception {
        UUID id = schedule("data");
        edit("admin", UUID.randomUUID(), body(12, 3))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCHEDULE_NOT_FOUND"));
        UUID other = jdbc.queryForObject("INSERT INTO docker_hosts (name, connection_type, host, port, "
                + "owner_user_id) SELECT 'other', 'TCP', 'other.invalid', 2376, owner_user_id FROM docker_hosts WHERE id = ? RETURNING id", UUID.class, hostId);

        mvc.perform(login("admin").write(put(url(other, id)).contentType(APPLICATION_JSON).content(body(12, 3))))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCHEDULE_NOT_FOUND"));
        assertThat(interval(id)).isEqualTo(24);
    }

    @Test
    void proxyVolumeIsEditableByAdminOnly() throws Exception {
        UUID id = schedule("shipir-proxy_certs");

        edit("operator", id, body(12, 3)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        assertThat(interval(id)).isEqualTo(24);
        edit("admin", id, body(12, 3)).andExpect(status().isOk());
    }

    @Test
    void volumeThatReachesTheHostIsEditableByAdminOnly() throws Exception {
        UUID id = schedule("hostdir");
        when(volumes.grantsHostAccess(any(), any(), eq("hostdir"))).thenReturn(true);

        edit("operator", id, body(12, 3)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        assertThat(interval(id)).isEqualTo(24);
        edit("admin", id, body(12, 3)).andExpect(status().isOk());
    }

    @Test
    void scheduleWithAdminOnlyArchivesIsEditableByAdminOnly() throws Exception {
        UUID id = schedule("wasreaching");
        archive("wasreaching", "wasreaching-20260101T000000Z.admin.tar");

        edit("operator", id, body(24, 1)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        assertThat(keep(id)).isEqualTo(7);
        edit("admin", id, body(24, 1)).andExpect(status().isOk());
    }

    @Test
    void nextRunIsOneNewIntervalAfterTheLastRun() throws Exception {
        Instant lastRun = Instant.parse("2099-01-01T00:00:00Z");
        UUID id = schedule("data", lastRun, lastRun.plus(Duration.ofHours(24)));

        edit("admin", id, body(48, 7)).andExpect(status().isOk());

        assertThat(instant(id, "next_run_at")).isEqualTo(lastRun.plus(Duration.ofHours(48)));
    }

    @Test
    void nextRunThatWouldBeInThePastIsDueNow() throws Exception {
        Instant lastRun = Instant.now().minus(Duration.ofHours(10));
        UUID id = schedule("data", lastRun, lastRun.plus(Duration.ofHours(24)));
        Instant before = Instant.now().minusSeconds(1);

        edit("admin", id, body(2, 7)).andExpect(status().isOk());

        assertThat(instant(id, "next_run_at")).isBetween(before, Instant.now().plusSeconds(1));
    }

    @Test
    void scheduleThatNeverRanKeepsItsNextRun() throws Exception {
        Instant next = Instant.parse("2099-01-01T00:00:00Z");
        UUID id = schedule("data", null, next);

        edit("admin", id, body(2, 7)).andExpect(status().isOk());

        assertThat(instant(id, "next_run_at")).isEqualTo(next);
    }

    @Test
    void editDuringARunningBackupSurvivesTheRunAndItsResultIsRecorded() throws Exception {
        UUID id = schedule("data", null, Instant.now().minusSeconds(60));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(archives.backup(any(), any(), any(), any(), anyLong())).thenAnswer(invocation -> {
            running.countDown();
            release.await(30, TimeUnit.SECONDS);
            return new ByteArrayInputStream(new byte[]{1});
        });
        CompletableFuture<Void> run = CompletableFuture.runAsync(scheduler::runDue);
        try {
            assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();

            edit("admin", id, body(2, 3)).andExpect(status().isOk());
        } finally {
            release.countDown();
        }
        run.get(30, TimeUnit.SECONDS);

        assertThat(interval(id)).isEqualTo(2);
        assertThat(keep(id)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT last_status FROM volume_backup_schedules WHERE id = ?", String.class, id))
                .isEqualTo("SUCCESS");
        assertThat(instant(id, "next_run_at")).isEqualTo(instant(id, "last_run_at").plus(Duration.ofHours(2)));
    }

    @Test
    void recordingARunDoesNotOverwriteAnEditCommittingAtTheSameTime() throws Exception {
        UUID id = schedule("data");

        whileRowIsBeingUpdated("UPDATE volume_backup_schedules SET interval_hours = 2, keep_count = 3 WHERE id = ?", id,
                () -> service.recordRun(id, true));

        assertThat(interval(id)).isEqualTo(2);
        assertThat(keep(id)).isEqualTo(3);
        assertThat(instant(id, "next_run_at")).isEqualTo(instant(id, "last_run_at").plus(Duration.ofHours(2)));
    }

    @Test
    void editingDoesNotOverwriteARunResultCommittingAtTheSameTime() throws Exception {
        UUID id = schedule("data");
        Login admin = login("admin");

        whileRowIsBeingUpdated("UPDATE volume_backup_schedules SET last_status = 'FAILED', "
                + "last_run_at = '2099-01-01T00:00:00Z' WHERE id = ?", id, () -> {
            try {
                mvc.perform(admin.write(put(url(hostId, id)).contentType(APPLICATION_JSON).content(body(2, 3))))
                        .andExpect(status().isOk());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(jdbc.queryForObject("SELECT last_status FROM volume_backup_schedules WHERE id = ?", String.class, id))
                .isEqualTo("FAILED");
        assertThat(instant(id, "next_run_at")).isEqualTo(Instant.parse("2099-01-01T02:00:00Z"));
    }

    /** Runs {@code action} while another transaction holds an uncommitted update of the row, then commits that one. */
    private void whileRowIsBeingUpdated(String sql, UUID id, Runnable action) throws Exception {
        try (Connection other = jdbc.getDataSource().getConnection()) {
            other.setAutoCommit(false);
            CompletableFuture<Void> running;
            try {
                try (PreparedStatement update = other.prepareStatement(sql)) {
                    update.setObject(1, id);
                    update.executeUpdate();
                }
                running = CompletableFuture.runAsync(action);
                awaitBlockedOrDone(running);
                other.commit();
            } catch (SQLException e) {
                other.rollback();
                throw e;
            } finally {
                other.setAutoCommit(true); // also ends a transaction left open by a failure
            }
            running.get(30, TimeUnit.SECONDS);
        }
    }

    private void awaitBlockedOrDone(CompletableFuture<Void> running) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(20);
        while (!running.isDone() && Instant.now().isBefore(deadline)) {
            List<Integer> blocked = jdbc.queryForList("SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                    + "AND query ILIKE '%volume_backup_schedules%'", Integer.class);
            if (!blocked.isEmpty()) {
                return;
            }
            Thread.sleep(20);
        }
    }
}
