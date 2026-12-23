package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeArchiveService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.PruneCandidateDto;
import dev.bethge.shipir.docker.dto.VolumeDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * After "Remove proxy" no system-managed deployment exists, but the certificate volumes stay. Reserved names and volumes
 * labelled with the reserved project stay ADMIN-only on every volume path.
 */
@TestPropertySource(properties = {"shipir.volume-backup.scheduler-enabled=false",
        "shipir.volume-backup.helper-image=test/helper:1"})
class HostRemovedProxyVolumeTest extends HostApiTestBase {

    private static final Path DIR = tempDir();
    private static final String ACME = "shipir-proxy_shipir-proxy-acme";
    private static final String CADDY_DATA = "shipir-proxy_shipir-proxy-data";
    private static final String LABELLED = "certs-custom";
    private static final String STAMP = "-20260102T030405Z.tar";

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("shipir-removed-proxy");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void backupDir(DynamicPropertyRegistry registry) {
        registry.add("shipir.volume-backup.dir", DIR::toString);
    }

    @MockitoBean VolumeArchiveService archives;
    @MockitoBean ContainerService containers;
    @MockitoBean ImageService images;
    @MockitoBean NetworkService networks;
    @MockitoBean VolumeService volumes;
    @Autowired VolumeBackupService backups;

    private UUID hostId;
    private String host;

    @BeforeEach
    void setUp() throws Exception {
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class);
        host = hostId.toString();
        when(volumes.list(any(), any())).thenReturn(List.of(
                new VolumeDto(ACME, "local", "/v/acme", null, false, "shipir-proxy"),
                new VolumeDto(LABELLED, "local", "/v/custom", null, false, "shipir-proxy"),
                new VolumeDto("plain", "local", "/v/plain", null, false, null)));
        when(volumes.listPrunable(any(), any())).thenReturn(List.of(
                new PruneCandidateDto(ACME, ACME, null, "shipir-proxy"),
                new PruneCandidateDto(CADDY_DATA, CADDY_DATA, null, null),
                new PruneCandidateDto(LABELLED, LABELLED, null, "shipir-proxy"),
                new PruneCandidateDto("plain", "plain", null, null)));
        when(containers.listContainers(any(), any())).thenReturn(List.of());
        when(containers.listPrunable(any(), any())).thenReturn(List.of());
        when(images.listPrunable(any(), any(), eq(false))).thenReturn(List.of());
        when(networks.listPrunable(any(), any())).thenReturn(List.of());
        when(archives.backup(any(), any(), any(), any(), anyLong())).thenAnswer(i -> new ByteArrayInputStream(new byte[]{1}));
        for (String volume : List.of(ACME, CADDY_DATA, LABELLED, "plain")) {
            Path dir = Files.createDirectories(DIR.resolve(host).resolve(volume));
            Files.writeString(dir.resolve(volume + STAMP), "tar");
        }
    }

    private String schedule(String volume) {
        return "{\"volumeName\":\"" + volume + "\",\"intervalHours\":24,\"keepCount\":3}";
    }

    @ParameterizedTest
    @ValueSource(strings = {ACME, CADDY_DATA, LABELLED})
    void operatorIsRefusedOnEveryVolumePath(String volume) throws Exception {
        Login op = login("operator");
        String base = "/api/hosts/{h}/volumes/{v}";
        mvc.perform(get(base + "/backup", host, volume).session(op.session()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get(base + "/stored-backups", host, volume).session(op.session())).andExpect(status().isForbidden());
        mvc.perform(get(base + "/stored-backups/" + volume + STAMP, host, volume).session(op.session())).andExpect(status().isForbidden());
        mvc.perform(op.write(post(base + "/stored-backups/" + volume + STAMP + "/restore", host, volume))).andExpect(status().isForbidden());
        mvc.perform(op.write(multipart(base + "/restore", host, volume)
                        .file(new MockMultipartFile("file", "d.tar", "application/x-tar", new byte[]{1}))))
                .andExpect(status().isForbidden());
        mvc.perform(op.write(post("/api/hosts/{h}/volume-backup-schedules", host).contentType(APPLICATION_JSON)
                .content(schedule(volume)))).andExpect(status().isForbidden());
        mvc.perform(op.write(delete(base, host, volume))).andExpect(status().isForbidden());
        verifyNoInteractions(archives);
        verify(volumes, never()).removeVolume(any(), any(), any());
    }

    @Test
    void operatorCanNeitherSeeNorDeleteAnAdminsScheduleOfTheCertificateVolume() throws Exception {
        UUID sid = jdbc.queryForObject("INSERT INTO volume_backup_schedules (host_id, volume_name, interval_hours, keep_count, "
                + "created_by, next_run_at) SELECT ?, ?, 24, 3, id, now() FROM users WHERE username = 'admin' RETURNING id",
                UUID.class, hostId, CADDY_DATA);
        Login op = login("operator");
        mvc.perform(get("/api/hosts/{h}/volume-backup-schedules", host).session(op.session()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(op.write(delete("/api/hosts/{h}/volume-backup-schedules/{s}", host, sid)))
                .andExpect(status().isForbidden());
        assertThat(Files.exists(DIR.resolve(host).resolve(CADDY_DATA).resolve(CADDY_DATA + STAMP))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {ACME, CADDY_DATA, LABELLED})
    void scheduledRunOfANonAdminsExistingScheduleIsRefused(String volume) throws Exception {
        login("operator");
        UUID operator = jdbc.queryForObject("SELECT id FROM users WHERE username = 'operator'", UUID.class);
        assertThatThrownBy(() -> backups.storeScheduledBackup(hostId, volume, 3, operator))
                .isInstanceOfSatisfying(HostException.class, e -> assertThat(e.code()).isEqualTo("ADMIN_REQUIRED"));
        verifyNoInteractions(archives);
    }

    @Test
    void scheduledRunOfAnAdminsScheduleStillBacksUpTheVolume() {
        UUID admin = jdbc.queryForObject("SELECT id FROM users WHERE username = 'admin'", UUID.class);
        backups.storeScheduledBackup(hostId, ACME, 3, admin);
        verify(archives).backup(any(), any(), eq(ACME), any(), anyLong());
    }

    @Test
    void pruneAndItsPreviewLeaveTheVolumesOutForAnOperatorOnly() throws Exception {
        Login op = login("operator");
        mvc.perform(get("/api/hosts/{h}/prune/preview?includeManagedVolumes=true", host).session(op.session()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.volumes.items.length()").value(1));
        mvc.perform(op.write(post("/api/hosts/{h}/prune", host).contentType(APPLICATION_JSON)
                .content("{\"volumes\":true,\"includeManagedVolumes\":true}"))).andExpect(status().isOk());
        verify(volumes).removeVolume(any(), any(), eq("plain"));
        for (String volume : List.of(ACME, CADDY_DATA, LABELLED)) {
            verify(volumes, never()).removeVolume(any(), any(), eq(volume));
        }
        mvc.perform(get("/api/hosts/{h}/prune/preview?includeManagedVolumes=true", host).session(login("admin").session()))
                .andExpect(jsonPath("$.volumes.items.length()").value(4));
    }

    @ParameterizedTest
    @ValueSource(strings = {ACME, CADDY_DATA, LABELLED})
    void adminMayDoAllOfIt(String volume) throws Exception {
        Login admin = login("admin");
        String base = "/api/hosts/{h}/volumes/{v}";
        mvc.perform(get(base + "/backup", host, volume).session(admin.session())).andExpect(status().isOk());
        mvc.perform(get(base + "/stored-backups", host, volume).session(admin.session())).andExpect(status().isOk());
        mvc.perform(get(base + "/stored-backups/" + volume + STAMP, host, volume).session(admin.session())).andExpect(status().isOk());
        mvc.perform(admin.write(post(base + "/stored-backups/" + volume + STAMP + "/restore", host, volume)))
                .andExpect(status().isNoContent());
        mvc.perform(admin.write(multipart(base + "/restore", host, volume)
                        .file(new MockMultipartFile("file", "d.tar", "application/x-tar", new byte[]{1}))))
                .andExpect(status().isNoContent());
        mvc.perform(admin.write(post("/api/hosts/{h}/volume-backup-schedules", host).contentType(APPLICATION_JSON)
                .content(schedule(volume)))).andExpect(status().isCreated());
        mvc.perform(admin.write(delete(base, host, volume))).andExpect(status().isNoContent());
    }

    @Test
    void ordinaryVolumesStayOpenToOperators() throws Exception {
        Login op = login("operator");
        mvc.perform(get("/api/hosts/{h}/volumes/plain/backup", host).session(op.session())).andExpect(status().isOk());
        mvc.perform(get("/api/hosts/{h}/volumes/plain/stored-backups", host).session(op.session())).andExpect(status().isOk());
        mvc.perform(op.write(post("/api/hosts/{h}/volume-backup-schedules", host).contentType(APPLICATION_JSON)
                .content(schedule("plain")))).andExpect(status().isCreated());
        mvc.perform(op.write(delete("/api/hosts/{h}/volumes/plain", host))).andExpect(status().isNoContent());
    }
}
