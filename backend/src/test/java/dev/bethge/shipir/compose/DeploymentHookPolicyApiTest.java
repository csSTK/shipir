package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Privileged lifecycle hooks (shipr-miho.6): non-ADMIN get 403 ADMIN_REQUIRED, ADMIN may deploy. */
class DeploymentHookPolicyApiTest extends DeploymentTestBase {

    private static String hookYaml(String key) {
        return "services:\n  a:\n    image: alpine\n    " + key + ":\n      - command: [id]\n        user: root\n        privileged: true\n";
    }

    private static String body(String name, String yaml) {
        return JsonMapper.builder().build().writeValueAsString(Map.of("name", name, "yaml", yaml));
    }

    private UUID create(Login who, String name, String yaml) throws Exception {
        String res = mvc.perform(who.write(post(url()).contentType(APPLICATION_JSON).content(body(name, yaml))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(res, "$.id"));
    }

    @Test
    void operatorCannotCreateDeploymentWithPrivilegedPostStartHook() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(body("evil", hookYaml("post_start")))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.details[0]").value("a: post_start privileged"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class)).isZero();
    }

    @Test
    void operatorCannotCreateDeploymentWithPrivilegedPreStopHook() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(body("evil", hookYaml("pre_stop")))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.details[0]").value("a: pre_stop privileged"));
    }

    @Test
    void adminMayCreateDeploymentWithPrivilegedHook() throws Exception {
        create(login("admin"), "adminhook", hookYaml("post_start"));
    }

    @Test
    void operatorDeployOfAdminAuthoredPrivilegedHookIsDeniedAndComposeUpIsNotStarted() throws Exception {
        UUID id = create(login("admin"), "adminmade", hookYaml("pre_stop"));
        mvc.perform(login("operator").write(post(url() + "/" + id + "/deploy")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.details[0]").value("a: pre_stop privileged"));
        assertThat(commands).doesNotContain(ComposeCommand.UP);
    }

    @Test
    void adminDeployOfPrivilegedHookSucceeds() throws Exception {
        UUID id = create(login("admin"), "adminrun", hookYaml("post_start"));
        mvc.perform(login("admin").write(post(url() + "/" + id + "/deploy"))).andExpect(status().isAccepted());
    }
}
