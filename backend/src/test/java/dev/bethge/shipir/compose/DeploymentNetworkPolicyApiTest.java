package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.dto.NetworkDto;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Networks in the compose policy (shipr-miho.5): non-ADMIN get 403 ADMIN_REQUIRED, ADMIN may deploy, stored deployments are rechecked. */
class DeploymentNetworkPolicyApiTest extends DeploymentTestBase {

    private static final String HOST_NET = "services:\n  a:\n    image: alpine\n    networks: [hostnet]\nnetworks:\n  hostnet:\n    external: true\n    name: host\n";
    private static final String MACVLAN = "services:\n  a:\n    image: alpine\n    networks: [lan]\nnetworks:\n  lan:\n    driver: macvlan\n    driver_opts: {parent: eth0}\n";
    private static final String FOREIGN = "services:\n  a:\n    image: alpine\n    networks: [n]\nnetworks:\n  n:\n    external: true\n    name: other_default\n";

    private static final String PROXY_NET = "services:\n  a:\n    image: alpine\n    networks: [p]\nnetworks:\n  p:\n    external: true\n    name: shipir-proxy\n";

    @MockitoBean
    NetworkService networkService;

    private static String body(String name, String yaml) {
        return JsonMapper.builder().build().writeValueAsString(Map.of("name", name, "yaml", yaml));
    }

    private UUID create(Login who, String name, String yaml) throws Exception {
        String res = mvc.perform(who.write(post(url()).contentType(APPLICATION_JSON).content(body(name, yaml))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(res, "$.id"));
    }

    private void foreignNetworkExists() {
        when(networkService.list(any(), any())).thenReturn(List.of(
                new NetworkDto("n1", "other_default", "bridge", "local", null, false, 1, "other")));
    }

    @Test
    void operatorCannotCreateDeploymentOnTheHostNetwork() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(body("evil", HOST_NET))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.details[0]").value("network hostnet: predefined network host not allowed"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class)).isZero();
    }

    @Test
    void operatorCannotCreateDeploymentWithMacvlanNetwork() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(body("evil", MACVLAN))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    @Test
    void operatorCannotAttachToAnotherDeploymentsNetwork() throws Exception {
        foreignNetworkExists();
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(body("evil", FOREIGN))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    @Test
    void adminMayUseHostAndForeignNetworks() throws Exception {
        foreignNetworkExists();
        create(login("admin"), "adminhost", HOST_NET);
        create(login("admin"), "adminforeign", FOREIGN);
    }

    @Test
    void operatorDeployOfAdminAuthoredHostNetworkIsDeniedAndComposeUpIsNotStarted() throws Exception {
        UUID id = create(login("admin"), "adminmade", HOST_NET);
        mvc.perform(login("operator").write(post(url() + "/" + id + "/deploy")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.details[0]").value("network hostnet: predefined network host not allowed"));
        assertThat(commands).doesNotContain(ComposeCommand.UP);
    }

    @Test
    void adminDeployOfHostNetworkSucceeds() throws Exception {
        UUID id = create(login("admin"), "adminrun", HOST_NET);
        mvc.perform(login("admin").write(post(url() + "/" + id + "/deploy"))).andExpect(status().isAccepted());
    }

    @Test
    void operatorCannotJoinTheShipirProxyNetworkAndIsToldWhatToDo() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(body("evil", PROXY_NET))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.details[0]").value(org.hamcrest.Matchers.containsString("Domains")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class)).isZero();
    }

    @Test
    void adminMayJoinTheShipirProxyNetworkAndOperatorRedeployOfItIsDenied() throws Exception {
        UUID id = create(login("admin"), "adminproxy", PROXY_NET);
        mvc.perform(login("operator").write(post(url() + "/" + id + "/deploy")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
        assertThat(commands).doesNotContain(ComposeCommand.UP);
    }
}
