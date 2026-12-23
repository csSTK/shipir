package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.docker.client.VolumeArchiveService;
import dev.bethge.shipir.docker.client.VolumeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Archives of a volume that reaches the host stay ADMIN-only, whatever happens to the volume later. */
@TestPropertySource(properties = {"shipir.volume-backup.scheduler-enabled=true", "shipir.volume-backup.tick=1h"})
class VolumeBackupAdminOnlyArchiveTest extends HostApiTestBase {

    private static final Path DIR = tempDir();
    private static final String OLD = "hostdir-20260101T000000Z.tar";

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("shipir-admin-only-backups");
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

    @Autowired
    VolumeBackupScheduler scheduler;
    @Autowired
    VolumeBackupStore store;

    private UUID hostId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM audit_log");
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class);
        when(archives.backup(any(), any(), any(), any(), anyLong()))
                .thenAnswer(inv -> new ByteArrayInputStream("host-files".getBytes()));
    }

    @AfterEach
    void cleanUp() {
        store.seam = null;
        jdbc.update("DELETE FROM volume_backup_schedules");
        jdbc.update("DELETE FROM users WHERE username = 'sched-creator'");
    }

    private void volumeReachesHost() {
        when(volumes.grantsHostAccess(any(), any(), eq("hostdir"))).thenReturn(true);
        when(volumes.listHostAccessVolumes(any(), any())).thenReturn(Set.of("hostdir"));
    }

    /** The volume is removed, or a plain volume takes its name. */
    private void volumeIsPlainOrGone() {
        when(volumes.grantsHostAccess(any(), any(), eq("hostdir"))).thenReturn(false);
        when(volumes.listHostAccessVolumes(any(), any())).thenReturn(Set.of());
    }

    private UUID dueSchedule(Role creator, int keep) {
        users.save(new User("sched-creator", "x", creator));
        return jdbc.queryForObject("INSERT INTO volume_backup_schedules (host_id, volume_name, interval_hours, keep_count, "
                + "created_by, next_run_at) SELECT ?, 'hostdir', 6, ?, id, now() - interval '1 minute' FROM users "
                + "WHERE username = 'sched-creator' RETURNING id", UUID.class, hostId, keep);
    }

    private Path volumeDir() {
        return DIR.resolve(hostId.toString()).resolve("hostdir");
    }

    private void storedBefore(String name) throws IOException {
        Files.createDirectories(volumeDir());
        Files.writeString(volumeDir().resolve(name), "old-files");
    }

    private List<String> files() throws IOException {
        if (!Files.exists(volumeDir())) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(volumeDir())) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private String url(String suffix) {
        return "/api/hosts/" + hostId + "/volumes/hostdir/stored-backups" + suffix;
    }

    private ResultActions list(String role) throws Exception {
        return mvc.perform(get(url("")).session(login(role).session()));
    }

    private void operatorIsKeptAwayFrom(String name) throws Exception {
        Login op = login("operator");
        list("operator").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get(url("/" + name)).session(op.session()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        mvc.perform(op.write(post(url("/" + name + "/restore"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    private ResultActions deleteSchedule(String role, UUID id) throws Exception {
        return mvc.perform(login(role).write(delete("/api/hosts/{h}/volume-backup-schedules/{s}", hostId, id)));
    }

    @Test
    void anArchiveOfAHostAccessVolumeStaysAdminOnlyAfterTheVolumeIsGoneOrReplaced() throws Exception {
        volumeReachesHost();
        UUID id = dueSchedule(Role.ADMIN, 3);
        scheduler.runDue();
        String name = files().getFirst();
        volumeIsPlainOrGone();

        operatorIsKeptAwayFrom(name);
        deleteSchedule("operator", id).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        assertThat(files()).containsExactly(name);

        list("admin").andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].name").value(name));
        mvc.perform(get(url("/" + name)).session(login("admin").session())).andExpect(status().isOk());
        deleteSchedule("admin", id).andExpect(status().isNoContent());
        assertThat(files()).isEmpty();
    }

    /** The mark is part of the name the archive is moved into place with: there is no moment without it. */
    @Test
    void theArchiveNeverExistsWithoutItsMark() throws Exception {
        volumeReachesHost();
        dueSchedule(Role.ADMIN, 3);
        List<String> targets = new ArrayList<>();
        store.seam = stage -> {
            if (stage.startsWith("move:")) {
                targets.add(stage.substring("move:".length()));
            }
        };

        scheduler.runDue();

        assertThat(targets).singleElement().asString().endsWith(".admin.tar");
        assertThat(files()).containsExactlyElementsOf(targets);
    }

    @Test
    void anOlderArchiveIsMarkedByTheSchedulerWhileItsVolumeStillReachesTheHost() throws Exception {
        storedBefore(OLD);
        volumeReachesHost();

        scheduler.runDue();
        volumeIsPlainOrGone();

        assertThat(files()).containsExactly("hostdir-20260101T000000Z.admin.tar");
        operatorIsKeptAwayFrom(files().getFirst());
        verifyNoInteractions(archives);
    }

    @Test
    void anOlderArchiveIsMarkedWhenTheArchivesAreListed() throws Exception {
        storedBefore(OLD);
        volumeReachesHost();

        list("operator").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        assertThat(files()).containsExactly("hostdir-20260101T000000Z.admin.tar");
    }

    @Test
    void anOperatorCannotDeleteOlderArchivesWithTheScheduleWhileTheVolumeReachesTheHost() throws Exception {
        storedBefore(OLD);
        volumeReachesHost();
        UUID id = dueSchedule(Role.ADMIN, 3);

        deleteSchedule("operator", id).andExpect(status().isForbidden());

        assertThat(files()).containsExactly("hostdir-20260101T000000Z.admin.tar");
    }

    @Test
    void theRetentionOfAnOperatorsScheduleLeavesMarkedArchivesAlone() throws Exception {
        storedBefore("hostdir-20260101T000000Z.admin.tar");
        storedBefore("hostdir-20260102T000000Z.tar");
        volumeIsPlainOrGone();
        dueSchedule(Role.OPERATOR, 1);

        scheduler.runDue();

        assertThat(files()).hasSize(2).contains("hostdir-20260101T000000Z.admin.tar")
                .doesNotContain("hostdir-20260102T000000Z.tar");
    }

    @Test
    void theRetentionOfAnAdminsScheduleRemovesOldMarkedArchives() throws Exception {
        storedBefore("hostdir-20260101T000000Z.admin.tar");
        volumeReachesHost();
        dueSchedule(Role.ADMIN, 1);

        scheduler.runDue();

        assertThat(files()).singleElement().asString().endsWith(".admin.tar").doesNotContain("20260101");
    }

    @Test
    void anOperatorsRunStoresNothingWhenTheVolumeReachesTheHostOnceItIsMounted() throws Exception {
        when(volumes.grantsHostAccess(any(), any(), eq("hostdir"))).thenReturn(false, true);
        dueSchedule(Role.OPERATOR, 3);

        scheduler.runDue();

        assertThat(files()).isEmpty();
    }

    @Test
    void anOrdinaryVolumesArchivesStayUnmarkedAndOpenToTheOperator() throws Exception {
        storedBefore(OLD);
        volumeIsPlainOrGone();
        UUID id = dueSchedule(Role.OPERATOR, 3);

        scheduler.runDue();

        assertThat(files()).hasSize(2).noneMatch(n -> n.endsWith(".admin.tar"));
        list("operator").andExpect(jsonPath("$.length()").value(2));
        mvc.perform(get(url("/" + OLD)).session(login("operator").session())).andExpect(status().isOk());
        deleteSchedule("operator", id).andExpect(status().isNoContent());
        assertThat(files()).isEmpty();
    }

    @Test
    void markedArchivesAreRemovedWithTheEnvironmentsFiles() throws Exception {
        storedBefore("hostdir-20260101T000000Z.admin.tar");

        store.deleteHost(hostId);

        assertThat(volumeDir()).doesNotExist();
    }
}
