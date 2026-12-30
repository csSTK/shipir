package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.ContainerCreateSpec;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerResourcesSpec;
import dev.bethge.shipir.docker.dto.CreatedResourceDto;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Recreate, duplicate and resource update endpoints with stubbed Docker services: validation, roles, compose guard, audit. */
@org.springframework.test.context.event.RecordApplicationEvents
class HostContainerEditTest extends HostApiTestBase {

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.test.context.event.ApplicationEvents appEvents;

    @MockitoBean
    ContainerService containers;
    @MockitoBean
    ImageService images;
    @MockitoBean
    NetworkService networks;
    @MockitoBean
    VolumeService volumes;

    private String host;

    @BeforeEach
    void setUpHost() {
        jdbc.update("DELETE FROM audit_log");
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        host = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class).toString();
        when(containers.inspect(any(), any(), eq("web1"))).thenReturn(details(null));
        when(containers.inspect(any(), any(), eq("composed"))).thenReturn(details("shop"));
    }

    private static ContainerDetailsDto details(String project) {
        return new ContainerDetailsDto("id1", "web", "nginx:1", "running", null, null, 0,
                new ContainerDetailsDto.RestartPolicy("no", 0), List.of("nginx"), List.of(), false, false, List.of(), List.of(), Map.of(),
                List.of(), List.of(), null, project, project == null ? null : "web");
    }

    private List<String> audit(String action) {
        return jdbc.queryForList("SELECT outcome || ':' || coalesce(target_id, '') FROM audit_log WHERE action = ?",
                String.class, action);
    }

    private MockHttpServletRequestBuilder recreate(Login l, String cid, String action, String body) {
        return l.write(post("/api/hosts/{h}/containers/{c}/{a}", host, cid, action))
                .contentType(MediaType.APPLICATION_JSON).content(json(body));
    }

    private MockHttpServletRequestBuilder resources(Login l, String cid, String body) {
        return l.write(patch("/api/hosts/{h}/containers/{c}/resources", host, cid))
                .contentType(MediaType.APPLICATION_JSON).content(json(body));
    }

    @Test
    void operatorRecreatesAndTheOldNameIsKept() throws Exception {
        when(containers.recreateContainer(any(), any(), eq("id1"), any())).thenReturn(new CreatedResourceDto("new1", "web"));
        mvc.perform(recreate(login("operator"), "web1", "recreate",
                        "{'name':'other','image':'nginx:1.27','env':{'A':'2'},"
                                + "'ports':[{'hostPort':8080,'containerPort':80}],"
                                + "'mounts':[{'type':'VOLUME','source':'data','target':'/data'}],'restartPolicy':'always'}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("new1"))
                .andExpect(jsonPath("$.name").value("web"));
        ArgumentCaptor<ContainerCreateSpec> spec = ArgumentCaptor.forClass(ContainerCreateSpec.class);
        verify(containers).recreateContainer(any(), any(), eq("id1"), spec.capture());
        assertThat(spec.getValue().name()).isEqualTo("web");
        assertThat(spec.getValue().image()).isEqualTo("nginx:1.27");
        assertThat(spec.getValue().env()).containsEntry("A", "2");
        assertThat(audit("CONTAINER_RECREATE")).containsExactly("SUCCESS:web1");
    }


    @Test
    void aSuccessfulRecreatePublishesTheOldAndNewContainerIdForTheProxyRoutes() throws Exception {
        when(containers.recreateContainer(any(), any(), eq("id1"), any())).thenReturn(new CreatedResourceDto("new1", "web"));
        mvc.perform(recreate(login("operator"), "web1", "recreate",
                        "{'name':'other','image':'nginx:1.27','env':{},'ports':[],'mounts':[],'restartPolicy':'no'}"))
                .andExpect(status().isOk());

        assertThat(appEvents.stream(ContainerRecreatedEvent.class)).singleElement().satisfies(e -> {
            assertThat(e.oldContainerId()).isEqualTo("web1");
            assertThat(e.newContainerId()).isEqualTo("new1");
            assertThat(e.hostId().toString()).isEqualTo(host);
        });
    }
    @ParameterizedTest
    @CsvSource({
            "RECREATE_FAILED, CONTAINER_RECREATE_FAILED, the previous container was kept",
            "RECREATE_RESTORE_FAILED, CONTAINER_RECREATE_RESTORE_FAILED, restoring the previous one failed",
            "RECREATE_AUTO_REMOVE, CONTAINER_AUTO_REMOVE, nothing was changed"})
    void eachRecreateFailureHasItsOwnCodeAndMessage(DockerErrorCode docker, String code, String text) throws Exception {
        when(containers.recreateContainer(any(), any(), eq("id1"), any()))
                .thenThrow(new DockerConnectionException(docker, "x", null));

        mvc.perform(recreate(login("operator"), "web1", "recreate", "{'image':'nginx'}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(text)));

        assertThat(audit("CONTAINER_RECREATE")).containsExactly("FAILURE:web1");
    }

    @Test
    void recreateKeepsEveryNetworkWithItsAliases() throws Exception {
        when(containers.recreateContainer(any(), any(), eq("id1"), any())).thenReturn(new CreatedResourceDto("new1", "web"));
        mvc.perform(recreate(login("operator"), "web1", "recreate",
                        "{'image':'nginx','networks':[{'name':'front','aliases':['www']},{'name':'back'}]}"))
                .andExpect(status().isOk());
        ArgumentCaptor<ContainerCreateSpec> spec = ArgumentCaptor.forClass(ContainerCreateSpec.class);
        verify(containers).recreateContainer(any(), any(), eq("id1"), spec.capture());
        assertThat(spec.getValue().networks()).containsExactly(
                new ContainerCreateSpec.Network("front", List.of("www")), new ContainerCreateSpec.Network("back", List.of()));
    }

    @Test
    void invalidDuplicateOrHostCombinedNetworksAreRejected() throws Exception {
        for (String networks : List.of("[{'name':'a'},{'name':'a'}]", "[{'name':'-x'}]", "[{'name':'a','aliases':['--bad']}]",
                "[{'name':''}]")) {
            mvc.perform(recreate(login("operator"), "web1", "recreate", "{'image':'nginx','networks':" + networks + "}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"));
        }
        mvc.perform(recreate(login("admin"), "web1", "recreate",
                        "{'image':'nginx','networks':[{'name':'host'},{'name':'a'}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"));
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
    }

    @Test
    void aliasesPerNetworkAreCappedAt100() throws Exception {
        when(containers.recreateContainer(any(), any(), eq("id1"), any())).thenReturn(new CreatedResourceDto("new1", "web"));
        String aliases = java.util.stream.IntStream.range(0, 101).mapToObj(i -> "'a" + i + "'")
                .collect(java.util.stream.Collectors.joining(","));
        mvc.perform(recreate(login("operator"), "web1", "recreate",
                        "{'image':'nginx','networks':[{'name':'front','aliases':[" + aliases + "]}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"))
                .andExpect(jsonPath("$.details[0]").value("networks: at most 100 aliases on front"));
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        mvc.perform(recreate(login("operator"), "web1", "recreate",
                        "{'image':'nginx','networks':[{'name':'front','aliases':[" + aliases.substring(0, aliases.lastIndexOf(",")) + "]}]}"))
                .andExpect(status().isOk());
    }

    @Test
    void recreateValidatesLikeCreateAndListsEveryViolation() throws Exception {
        mvc.perform(recreate(login("operator"), "web1", "recreate",
                        "{'name':'-bad','image':'--evil','env':{'1x':'v'},'ports':[{'containerPort':70000}],"
                                + "'mounts':[{'type':'VOLUME','source':'d','target':'relative'}],'restartPolicy':'sometimes'}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"))
                .andExpect(jsonPath("$.details.length()").value(6));
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        assertThat(audit("CONTAINER_RECREATE")).containsExactly("FAILURE:web1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"recreate", "duplicate"})
    void operatorCannotUseAdminOnlyOptionsButAdminCan(String action) throws Exception {
        when(containers.recreateContainer(any(), any(), any(), any())).thenReturn(new CreatedResourceDto("n", "web"));
        when(containers.createContainer(any(), any(), any())).thenReturn(new CreatedResourceDto("n", "copy"));
        for (String option : List.of("'privileged':true", "'hostNetwork':true", "'networks':[{'name':'host'}]",
                "'mounts':[{'type':'BIND','source':'/etc','target':'/host'}]")) {
            String body = "{'image':'busybox'," + option + "}";
            mvc.perform(recreate(login("operator"), "web1", action, body))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
            mvc.perform(recreate(login("admin"), "web1", action, body)).andExpect(status().is2xxSuccessful());
        }
    }

    @Test
    void recreatePassesTheHostIpOnAndTellsAMissingOneFromAnEmptyOne() throws Exception {
        when(containers.recreateContainer(any(), any(), eq("id1"), any())).thenReturn(new CreatedResourceDto("new1", "web"));
        mvc.perform(recreate(login("operator"), "web1", "recreate", "{'image':'nginx','ports':["
                        + "{'hostPort':5432,'containerPort':5432,'hostIp':'127.0.0.1'},"
                        + "{'hostPort':5432,'containerPort':5432,'hostIp':'[::1]'},"
                        + "{'containerPort':81,'hostIp':'fd00::5'},"
                        + "{'containerPort':84,'hostIp':'0000:0000:0000:0000:0000:ffff:127.100.100.100'},"
                        + "{'containerPort':82,'hostIp':''},"
                        + "{'containerPort':83,'protocol':'SCTP'}]}"))
                .andExpect(status().isOk());

        ArgumentCaptor<ContainerCreateSpec> spec = ArgumentCaptor.forClass(ContainerCreateSpec.class);
        verify(containers).recreateContainer(any(), any(), eq("id1"), spec.capture());
        assertThat(spec.getValue().ports()).containsExactly(
                new ContainerCreateSpec.Port(5432, 5432, "tcp", "127.0.0.1"),
                new ContainerCreateSpec.Port(5432, 5432, "tcp", "::1"),
                new ContainerCreateSpec.Port(null, 81, "tcp", "fd00::5"),
                new ContainerCreateSpec.Port(null, 84, "tcp", "0000:0000:0000:0000:0000:ffff:127.100.100.100"),
                new ContainerCreateSpec.Port(null, 82, "tcp", ""),
                new ContainerCreateSpec.Port(null, 83, "sctp", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "example.com", "127.1", "2130706433", "999.0.0.1", "010.0.0.1", "::1%eth0",
            "10.0.0.0/8", "127.0.0.1:80", ":::", "[127.0.0.1]", "[::1", "fe80::g", "0x7f.0.0.1",
            // Java reads these as addresses, Go's net.ParseIP (the daemon) does not
            "::ffff:127.000.000.001", "::ffff:010.0.0.1", "::ffff:127.1", "[::ffff:127.0.0.01]", "00000::1", "::000001",
            "0000000000:0000000000:0000000000:0000000000:0000000000::1"})
    void aHostIpThatIsNoPlainIpLiteralIsRejected(String hostIp) throws Exception {
        String body = "{'image':'busybox','ports':[{'containerPort':80,'hostIp':'" + hostIp + "'}]}";
        for (String action : List.of("recreate", "duplicate")) {
            mvc.perform(recreate(login("admin"), "web1", action, body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"))
                    .andExpect(jsonPath("$.details[0]").value("ports: hostIp must be an IPv4 or IPv6 address"));
        }
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        verify(containers, never()).createContainer(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/a/../b", "/a//b", "/a/./b", "/a\\\\b", "/a%2fb", "rel"})
    void maliciousBindPathsAreRejectedEvenForAdmin(String path) throws Exception {
        String body = "{'image':'busybox','mounts':[{'type':'BIND','source':'" + path + "','target':'/t'}]}";
        for (String action : List.of("recreate", "duplicate")) {
            mvc.perform(recreate(login("admin"), "web1", action, body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONTAINER_SPEC"));
        }
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        verify(containers, never()).createContainer(any(), any(), any());
    }

    @Test
    void composeManagedContainerIsRefusedForAllThreeEdits() throws Exception {
        Login op = login("operator");
        mvc.perform(recreate(op, "composed", "recreate", "{'image':'busybox'}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANAGED_BY_COMPOSE"));
        mvc.perform(recreate(op, "composed", "duplicate", "{'image':'busybox','name':'copy'}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANAGED_BY_COMPOSE"));
        mvc.perform(resources(op, "composed", "{'memoryBytes':67108864}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANAGED_BY_COMPOSE"));
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        verify(containers, never()).createContainer(any(), any(), any());
        verify(containers, never()).updateResources(any(), any(), any(), any());
    }

    @Test
    void composeManagedContainerCannotBeRemovedButAPlainOneCan() throws Exception {
        Login op = login("operator");
        mvc.perform(op.write(delete("/api/hosts/{h}/containers/{c}", host, "composed")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANAGED_BY_COMPOSE"));
        mvc.perform(login("admin").write(delete("/api/hosts/{h}/containers/{c}?force=true", host, "composed")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MANAGED_BY_COMPOSE"));
        verify(containers, never()).removeContainer(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        assertThat(audit("CONTAINER_DELETE")).containsExactly("FAILURE:composed", "FAILURE:composed");

        mvc.perform(op.write(delete("/api/hosts/{h}/containers/{c}", host, "web1"))).andExpect(status().isNoContent());
        verify(containers).removeContainer(any(), any(), eq("web1"), eq(false));
    }

    @Test
    void operatorCannotRecreateAContainerWithHostLevelSettingsButAdminCan() throws Exception {
        when(containers.hostLevelSettings(any(), any(), eq("id1"))).thenReturn(List.of("CapAdd", "PidMode"));
        when(containers.recreateContainer(any(), any(), eq("id1"), any())).thenReturn(new CreatedResourceDto("new1", "web"));

        mvc.perform(recreate(login("operator"), "web1", "recreate", "{'image':'busybox','command':['sh']}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("CapAdd, PidMode")));

        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        assertThat(appEvents.stream(ContainerRecreatedEvent.class)).isEmpty();
        assertThat(audit("CONTAINER_RECREATE")).containsExactly("FAILURE:web1");

        mvc.perform(recreate(login("admin"), "web1", "recreate", "{'image':'busybox'}")).andExpect(status().isOk());
        verify(containers).recreateContainer(any(), any(), eq("id1"), any());
    }

    @Test
    void recreateFailureIs409AndAuditedAsFailure() throws Exception {
        when(containers.recreateContainer(any(), any(), any(), any()))
                .thenThrow(new DockerConnectionException(DockerErrorCode.RECREATE_FAILED, "x", null));
        mvc.perform(recreate(login("operator"), "web1", "recreate", "{'image':'busybox'}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONTAINER_RECREATE_FAILED"));
        assertThat(audit("CONTAINER_RECREATE")).containsExactly("FAILURE:web1");
    }

    @Test
    void unknownContainerIs404AndBadIdIs400() throws Exception {
        when(containers.inspect(any(), any(), eq("nope")))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "x", null));
        mvc.perform(recreate(login("operator"), "nope", "recreate", "{'image':'busybox'}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mvc.perform(recreate(login("operator"), "-rf", "recreate", "{'image':'busybox'}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RESOURCE_ID"));
    }

    @Test
    void duplicateCreatesANewContainerAndLeavesTheOriginalAlone() throws Exception {
        when(containers.createContainer(any(), any(), any())).thenReturn(new CreatedResourceDto("copy1", "web-copy"));
        mvc.perform(recreate(login("operator"), "web1", "duplicate", "{'name':'web-copy','image':'nginx:1','start':true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("copy1"))
                .andExpect(jsonPath("$.name").value("web-copy"));
        ArgumentCaptor<ContainerCreateSpec> spec = ArgumentCaptor.forClass(ContainerCreateSpec.class);
        verify(containers).createContainer(any(), any(), spec.capture());
        assertThat(spec.getValue().name()).isEqualTo("web-copy");
        assertThat(spec.getValue().start()).isTrue();
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        verify(containers, never()).removeContainer(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        assertThat(audit("CONTAINER_DUPLICATE")).containsExactly("SUCCESS:web1");
    }

    @Test
    void duplicateNameTakenIs409() throws Exception {
        when(containers.createContainer(any(), any(), any()))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NAME_TAKEN, "x", null));
        mvc.perform(recreate(login("operator"), "web1", "duplicate", "{'name':'web','image':'nginx:1'}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NAME_TAKEN"));
        assertThat(audit("CONTAINER_DUPLICATE")).containsExactly("FAILURE:web1");
    }

    @Test
    void operatorUpdatesResourcesWithAuditDetails() throws Exception {
        mvc.perform(resources(login("operator"), "web1", "{'memoryBytes':134217728,'cpus':1.5,'restartPolicy':'unless-stopped'}"))
                .andExpect(status().isNoContent());
        ArgumentCaptor<ContainerResourcesSpec> spec = ArgumentCaptor.forClass(ContainerResourcesSpec.class);
        verify(containers).updateResources(any(), any(), eq("web1"), spec.capture());
        assertThat(spec.getValue()).isEqualTo(new ContainerResourcesSpec(134217728L, 1_500_000_000L, "unless-stopped"));
        assertThat(audit("CONTAINER_UPDATE")).containsExactly("SUCCESS:web1");
        assertThat(jdbc.queryForObject("SELECT details::text FROM audit_log WHERE action = 'CONTAINER_UPDATE'", String.class))
                .contains("134217728");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{'memoryBytes':-1}", "{'memoryBytes':1024}", "{'cpus':-0.5}", "{'cpus':5000}",
            "{'restartPolicy':'sometimes'}"})
    void invalidResourcesAre400(String body) throws Exception {
        mvc.perform(resources(login("operator"), "web1", body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RESOURCES"));
        verify(containers, never()).updateResources(any(), any(), any(), any());
    }

    @Test
    void daemonRefusingLimitsIs409() throws Exception {
        org.mockito.Mockito.doThrow(new DockerConnectionException(DockerErrorCode.UPDATE_REJECTED, "x", null))
                .when(containers).updateResources(any(), any(), any(), any());
        mvc.perform(resources(login("operator"), "web1", "{'memoryBytes':67108864}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESOURCES_REJECTED"));
        assertThat(audit("CONTAINER_UPDATE")).containsExactly("FAILURE:web1");
    }

    @Test
    void removingASetLimitIs409AndAuditedAsFailure() throws Exception {
        org.mockito.Mockito.doThrow(new DockerConnectionException(DockerErrorCode.LIMIT_NOT_REMOVABLE, "x", null))
                .when(containers).updateResources(any(), any(), any(), any());
        mvc.perform(resources(login("operator"), "web1", "{'memoryBytes':0}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESOURCE_LIMIT_NOT_REMOVABLE"));
        assertThat(audit("CONTAINER_UPDATE")).containsExactly("FAILURE:web1");
    }

    @Test
    void viewerForbiddenCsrfRequiredAndHostGrantEnforced() throws Exception {
        Login viewer = login("viewer");
        mvc.perform(recreate(viewer, "web1", "recreate", "{'image':'busybox'}")).andExpect(status().isForbidden());
        mvc.perform(recreate(viewer, "web1", "duplicate", "{'image':'busybox'}")).andExpect(status().isForbidden());
        mvc.perform(resources(viewer, "web1", "{'memoryBytes':0}")).andExpect(status().isForbidden());
        Login op = login("operator");
        mvc.perform(post("/api/hosts/{h}/containers/web1/recreate", host).session(op.session())
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(patch("/api/hosts/{h}/containers/web1/resources", host).session(op.session())
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        verify(containers, never()).recreateContainer(any(), any(), any(), any());
        verify(containers, never()).updateResources(any(), any(), any(), any());

        jdbc.update("DELETE FROM permissions");
        mvc.perform(recreate(op, "web1", "recreate", "{'image':'busybox'}")).andExpect(status().isNotFound());
        mvc.perform(resources(op, "web1", "{'memoryBytes':0}")).andExpect(status().isNotFound());
    }
}
