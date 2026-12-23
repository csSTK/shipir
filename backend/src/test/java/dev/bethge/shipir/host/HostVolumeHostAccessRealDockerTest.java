package dev.bethge.shipir.host;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.SetupGateFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.DockerClientFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A named volume whose driver options bind a host directory, against the real local daemon. Containers are never started. */
class HostVolumeHostAccessRealDockerTest extends HostApiTestBase {

    private static final String IMAGE = "busybox:1.36";

    private final DockerClient docker = DockerClientFactory.lazyClient();
    private final String prefix = "shipir-volaccess-" + UUID.randomUUID().toString().substring(0, 8);
    private String host;

    @BeforeEach
    void setUp() throws Exception {
        DockerSupport.assumeAvailable();
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        host = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class).toString();
        try {
            docker.inspectImageCmd(IMAGE).exec();
        } catch (NotFoundException notPulled) {
            docker.pullImageCmd(IMAGE).start().awaitCompletion();
        }
        docker.createVolumeCmd().withName(prefix + "-bind")
                .withDriverOpts(Map.of("type", "none", "o", "bind", "device", "/tmp")).exec();
        docker.createVolumeCmd().withName(prefix + "-plain").exec();
    }

    @AfterEach
    void tearDown() {
        if (host == null) return;
        for (Container c : containers()) {
            docker.removeContainerCmd(c.getId()).withForce(true).exec();
        }
        for (String suffix : List.of("-bind", "-plain", "-new")) {
            try {
                docker.removeVolumeCmd(prefix + suffix).exec();
            } catch (NotFoundException neverCreated) {
                // nothing to remove
            }
        }
    }

    private List<Container> containers() {
        return docker.listContainersCmd().withShowAll(true).exec().stream()
                .filter(c -> Arrays.stream(c.getNames()).anyMatch(n -> n.startsWith("/" + prefix)))
                .toList();
    }

    private String spec(String name, String volume) {
        return "{'name':'" + prefix + "-" + name + "','image':'" + IMAGE + "','command':['true'],'start':false,"
                + "'mounts':[{'type':'VOLUME','source':'" + prefix + "-" + volume + "','target':'/data','readOnly':true}]}";
    }

    private ResultActions send(Login l, String path, String body) throws Exception {
        return mvc.perform(l.write(post("/api/hosts/" + host + path))
                .contentType(MediaType.APPLICATION_JSON).content(json(body)));
    }

    private String createPlainContainer(Login l, String name, String volume) throws Exception {
        String response = send(l, "/containers", spec(name, volume)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(response, "$.id");
    }

    @Test
    void operatorCannotReachTheHostDirectoryThroughCreateDuplicateRecreateOrBackup() throws Exception {
        Login op = login("operator");
        String id = createPlainContainer(op, "base", "plain");

        for (String path : List.of("/containers", "/containers/" + id + "/duplicate", "/containers/" + id + "/recreate")) {
            send(op, path, spec("refused", "bind")).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        }
        mvc.perform(get("/api/hosts/{h}/volumes/{v}/backup", host, prefix + "-bind").session(op.session()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));

        assertThat(containers()).extracting(Container::getId).containsExactly(id);
    }

    @Test
    void operatorCanNeitherDeleteNorPruneTheBindVolume() throws Exception {
        Login op = login("operator");

        mvc.perform(op.write(delete("/api/hosts/{h}/volumes/{v}", host, prefix + "-bind")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        // preview only: a real prune would remove other volumes of this daemon
        String preview = mvc.perform(get("/api/hosts/{h}/prune/preview", host).session(op.session()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(preview).contains(prefix + "-plain").doesNotContain(prefix + "-bind");
        assertThat(docker.inspectVolumeCmd(prefix + "-bind").exec().getName()).isEqualTo(prefix + "-bind");
    }

    @Test
    void adminMayUseTheBindVolume() throws Exception {
        Login admin = login("admin");
        String id = createPlainContainer(admin, "base", "bind");

        send(admin, "/containers/" + id + "/duplicate", spec("copy", "bind")).andExpect(status().isCreated());
        send(admin, "/containers/" + id + "/recreate", spec("base", "bind")).andExpect(status().isOk());

        assertThat(containers()).hasSize(2);
    }

    @Test
    void operatorStillUsesPlainAndNotYetExistingVolumes() throws Exception {
        Login op = login("operator");
        String id = createPlainContainer(op, "base", "plain");

        createPlainContainer(op, "fresh", "new");
        send(op, "/containers/" + id + "/duplicate", spec("copy", "plain")).andExpect(status().isCreated());
        send(op, "/containers/" + id + "/recreate", spec("base", "plain")).andExpect(status().isOk());

        assertThat(containers()).hasSize(3);
    }
}
