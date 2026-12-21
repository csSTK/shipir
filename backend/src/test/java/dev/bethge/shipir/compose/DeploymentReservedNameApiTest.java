package dev.bethge.shipir.compose;

import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.dto.ContainerDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The name of the managed proxy's deployment, and so its volumes {@code shipir-proxy_*}, is reserved for ADMIN
 * (shipr-kqbc.97): a non-ADMIN cannot create, Git-create or adopt a deployment that would own them before the proxy exists.
 */
class DeploymentReservedNameApiTest extends DeploymentTestBase {

    @MockitoBean
    ContainerService containers;

    private static final String ADOPT_BODY = "{\"yaml\":\"services:\\n  web:\\n    image: nginx\\n\"}";

    private String adoptUrl(String project) {
        return "/api/hosts/" + hostId + "/deployments/" + project + "/adopt";
    }

    private static String gitBody(String name) {
        return "{\"name\":\"%s\",\"source\":\"GIT\",\"repoUrl\":\"https://example.invalid/r.git\",\"ref\":\"main\",\"composePath\":\"compose.yaml\"}"
                .formatted(name);
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"shipir-proxy", "shipir-proxy_x"})
    void operatorCannotCreateAReservedName(String name) throws Exception {
        mvc.perform(login("operator").write(post(url())).contentType(APPLICATION_JSON).content(createJson(name, YAML, null)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("RESERVED_NAME"));
        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"shipir-proxy", "shipir-proxy_x"})
    void operatorCannotGitCreateAReservedName(String name) throws Exception {
        mvc.perform(login("operator").write(post(url())).contentType(APPLICATION_JSON).content(gitBody(name)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("RESERVED_NAME"));
        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"shipir-proxy", "shipir-proxy_x"})
    void operatorCannotAdoptAReservedName(String name) throws Exception {
        when(containers.listContainers(any(), any())).thenReturn(List.of(new ContainerDto("c1", "web-1", "nginx", "running",
                "Up", null, Instant.now(), List.of(), name, "web")));
        mvc.perform(login("operator").write(post(adoptUrl(name))).contentType(APPLICATION_JSON).content(ADOPT_BODY))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("RESERVED_NAME"));
        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"shipir-proxy2", "shipir-proxyx", "shipir", "my-shipir-proxy", "proxy"})
    void operatorMayCreateNamesThatOnlyLookSimilar(String name) throws Exception {
        mvc.perform(login("operator").write(post(url())).contentType(APPLICATION_JSON).content(createJson(name, YAML, null)))
                .andExpect(status().isCreated());
    }

    @Test
    void adminMayCreateTheReservedName() throws Exception {
        mvc.perform(login("admin").write(post(url())).contentType(APPLICATION_JSON).content(createJson("shipir-proxy", YAML, null)))
                .andExpect(status().isCreated());
    }
}
