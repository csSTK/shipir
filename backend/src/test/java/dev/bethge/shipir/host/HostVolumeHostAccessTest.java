package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeArchiveService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.CreatedResourceDto;
import dev.bethge.shipir.docker.dto.PruneCandidateDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A non-ADMIN may not get a volume that reaches the host mounted by Shipir: container create paths and volume backups. */
class HostVolumeHostAccessTest extends HostApiTestBase {

    private static final String SPEC = "{'image':'nginx','mounts':[{'type':'VOLUME','source':'plain','target':'/a'},"
            + "{'type':'VOLUME','source':'hostdir','target':'/b'}]}";

    @MockitoBean
    ContainerService containers;
    @MockitoBean
    VolumeService volumes;
    @MockitoBean
    VolumeArchiveService archives;
    @MockitoBean
    ImageService images;
    @MockitoBean
    NetworkService networks;

    private String host;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM audit_log");
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        host = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class).toString();
        when(volumes.grantsHostAccess(any(), any(), eq("hostdir"))).thenReturn(true);
        when(containers.inspect(any(), any(), eq("web1"))).thenReturn(new ContainerDetailsDto("id1", "web", "nginx:1",
                "running", null, null, 0, new ContainerDetailsDto.RestartPolicy("no", 0), List.of("nginx"), List.of(),
                false, false, List.of(), List.of(), Map.of(), List.of(), List.of(), null, null, null));
        when(containers.createContainer(any(), any(), any())).thenReturn(new CreatedResourceDto("new1", "web"));
        when(containers.recreateContainer(any(), any(), any(), any())).thenReturn(new CreatedResourceDto("new1", "web"));
    }

    private ResultActions postJson(Login l, String path, String body) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/hosts/" + host + path)
                .contentType("application/json").content(json(body));
        return mvc.perform(l.write(request));
    }

    private static void refused(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/containers", "/containers/web1/duplicate", "/containers/web1/recreate"})
    void operatorCannotMountAHostAccessVolume(String path) throws Exception {
        refused(postJson(login("operator"), path, SPEC));

        verify(containers, never()).createContainer(any(), any(), any());
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        assertThat(jdbc.queryForList("SELECT outcome FROM audit_log WHERE action LIKE 'CONTAINER_%'", String.class))
                .containsExactly("FAILURE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/containers", "/containers/web1/duplicate", "/containers/web1/recreate"})
    void adminMayMountIt(String path) throws Exception {
        postJson(login("admin"), path, SPEC).andExpect(status().is2xxSuccessful());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/containers", "/containers/web1/duplicate", "/containers/web1/recreate"})
    void nothingIsCreatedWhenAVolumeCannotBeInspected(String path) throws Exception {
        when(volumes.grantsHostAccess(any(), any(), eq("hostdir")))
                .thenThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null));

        postJson(login("operator"), path, SPEC).andExpect(status().isBadGateway());

        verify(containers, never()).createContainer(any(), any(), any());
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
    }

    @Test
    void aHostPathWrittenAsAVolumeSourceIsRejected() throws Exception {
        postJson(login("operator"), "/containers",
                "{'image':'nginx','mounts':[{'type':'VOLUME','source':'/etc','target':'/a'}]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"));
        verify(containers, never()).createContainer(any(), any(), any());
    }

    @Test
    void operatorCannotBackUpOrRestoreAHostAccessVolume() throws Exception {
        Login l = login("operator");
        refused(mvc.perform(get("/api/hosts/{h}/volumes/hostdir/backup", host).session(l.session())));
        refused(mvc.perform(l.write(multipart("/api/hosts/{h}/volumes/hostdir/restore", host)
                .file(new MockMultipartFile("file", "d.tar", "application/x-tar", new byte[]{1})))));
        verifyNoInteractions(archives);
    }

    @Test
    void operatorCannotScheduleBackupsOfItOrReachStoredOnes() throws Exception {
        Login l = login("operator");
        String stored = "/volumes/hostdir/stored-backups/hostdir-20260102T030405Z.tar";
        refused(postJson(l, "/volume-backup-schedules", "{'volumeName':'hostdir','intervalHours':1,'keepCount':1}"));
        refused(mvc.perform(get("/api/hosts/" + host + stored).session(l.session())));
        refused(mvc.perform(l.write(post("/api/hosts/" + host + stored + "/restore"))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM volume_backup_schedules", Integer.class)).isZero();
        verifyNoInteractions(archives);
    }

    private void prunableVolumes() {
        when(volumes.listPrunable(any(), any())).thenReturn(List.of(
                new PruneCandidateDto("plain", "plain", null, null), new PruneCandidateDto("hostdir", "hostdir", null, null)));
        when(volumes.listHostAccessVolumes(any(), any())).thenReturn(Set.of("hostdir"));
    }

    @Test
    void operatorCannotDeleteAHostAccessVolume() throws Exception {
        Login l = login("operator");

        refused(mvc.perform(l.write(delete("/api/hosts/{h}/volumes/hostdir", host))));
        verify(volumes, never()).removeVolume(any(), any(), any());

        mvc.perform(l.write(delete("/api/hosts/{h}/volumes/plain", host))).andExpect(status().isNoContent());
        verify(volumes).removeVolume(any(), any(), eq("plain"));
    }

    @Test
    void adminMayDeleteIt() throws Exception {
        mvc.perform(login("admin").write(delete("/api/hosts/{h}/volumes/hostdir", host))).andExpect(status().isNoContent());
        verify(volumes).removeVolume(any(), any(), eq("hostdir"));
    }

    @Test
    void operatorsPruneLeavesHostAccessVolumesOutInPreviewAndRun() throws Exception {
        prunableVolumes();
        Login l = login("operator");

        mvc.perform(get("/api/hosts/{h}/prune/preview", host).session(l.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.volumes.count").value(1))
                .andExpect(jsonPath("$.volumes.items[0].id").value("plain"))
                .andExpect(jsonPath("$.managedVolumesExcluded").value(0));
        postJson(l, "/prune", "{'volumes':true}").andExpect(status().isOk())
                .andExpect(jsonPath("$.volumes.removed").value(1));

        verify(volumes).removeVolume(any(), any(), eq("plain"));
        verify(volumes, never()).removeVolume(any(), any(), eq("hostdir"));
    }

    @Test
    void adminsPruneIncludesThem() throws Exception {
        prunableVolumes();
        Login l = login("admin");

        mvc.perform(get("/api/hosts/{h}/prune/preview", host).session(l.session()))
                .andExpect(jsonPath("$.volumes.count").value(2));
        postJson(l, "/prune", "{'volumes':true}").andExpect(jsonPath("$.volumes.removed").value(2));
    }

    @Test
    void operatorsPruneRemovesNoVolumeWhenTheyCannotBeChecked() throws Exception {
        prunableVolumes();
        when(volumes.listHostAccessVolumes(any(), any()))
                .thenThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null));

        postJson(login("operator"), "/prune", "{'volumes':true}").andExpect(status().isBadGateway());

        verify(volumes, never()).removeVolume(any(), any(), any());
    }
}
