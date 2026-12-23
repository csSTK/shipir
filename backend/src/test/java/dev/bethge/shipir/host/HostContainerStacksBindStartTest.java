package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Start and restart make Docker resolve a bind source again, so a non-ADMIN may not start a container that mounts from
 * Shipir's stacks directory, where deployments write.
 */
class HostContainerStacksBindStartTest extends HostApiTestBase {

    @MockitoBean ContainerService containers;
    @MockitoBean ImageService images;
    @MockitoBean NetworkService networks;
    @MockitoBean VolumeService volumes;

    @Value("${shipir.stacks.base-dir:./data/stacks}")
    Path stacks;

    private UUID host;

    @BeforeEach
    void setUp() {
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        host = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class);
    }

    /** {@code S} stands for the stacks directory; sources are separated by {@code ;}. */
    private void sources(String sources) {
        String base = stacks.toAbsolutePath().normalize().toString();
        when(containers.bindSources(any(), any(), eq("c1")))
                .thenReturn(Arrays.stream(sources.split(";", -1)).map(s -> s.replaceFirst("^S", base)).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"start|S/h/web/x", "restart|S/h/web/x", "start|S", "restart|/etc;S/h/web",
            "start|S/h/../h/web", "start|/srv/../x", "start|relative/path", "restart|''"})
    void operatorCannotStartAContainerThatMountsFromTheStacksDirectoryOrAnUnknownPlace(String action, String source)
            throws Exception {
        sources(source);
        mvc.perform(login("operator").write(post("/api/hosts/{h}/containers/c1/{a}", host, action)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        verify(containers, never()).startContainer(any(), any(), any());
        verify(containers, never()).restartContainer(any(), any(), any(), anyInt());
    }

    @ParameterizedTest
    @CsvSource({"start,S/h/web/x", "restart,S/h/web/x"})
    void adminMayStartIt(String action, String source) throws Exception {
        sources(source);
        mvc.perform(login("admin").write(post("/api/hosts/{h}/containers/c1/{a}", host, action)))
                .andExpect(status().isNoContent());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"start|/srv/data", "restart|/var/run/docker.sock", "start|/srv/data;/etc/localtime"})
    void operatorStillStartsContainersThatMountOtherFolders(String action, String source) throws Exception {
        sources(source);
        mvc.perform(login("operator").write(post("/api/hosts/{h}/containers/c1/{a}", host, action)))
                .andExpect(status().isNoContent());
    }

    @ParameterizedTest
    @CsvSource({"stop", "kill"})
    void operatorMayStillStopIt(String action) throws Exception {
        sources("S/h/web/x");
        mvc.perform(login("operator").write(post("/api/hosts/{h}/containers/c1/{a}", host, action)))
                .andExpect(status().isNoContent());
    }
}
