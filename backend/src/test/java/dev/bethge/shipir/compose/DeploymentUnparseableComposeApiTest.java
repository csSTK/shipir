package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A compose file Shipir cannot parse never reaches {@code docker compose config} for a non-ADMIN author (compose-go reads
 * multi-document files that Jackson rejects, so the raw-YAML file gate could not vouch for them): 400 INVALID_COMPOSE
 * without compose output. ADMIN files are not gated.
 */
class DeploymentUnparseableComposeApiTest extends DeploymentTestBase {

    private static final String OK = "services:\n  web:\n    image: alpine\n";
    private static final String MULTI_DOC = OK + "---\nservices:\n  a:\n    image: x\n    env_file: /etc/passwd\n";

    @Test
    void operatorCreateWithMultiDocumentFileIsBadRequestAndNeverRunsCompose() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON).content(createJson("evil", MULTI_DOC, null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COMPOSE"))
                .andExpect(jsonPath("$.details").isEmpty());
        assertThat(commands).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class)).isZero();
    }

    @Test
    void operatorUpdateWithMultiDocumentFileIsBadRequestAndNeverRunsCompose() throws Exception {
        Login operator = login("operator");
        String res = mvc.perform(operator.write(post(url()).contentType(APPLICATION_JSON).content(createJson("web", OK, null))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(res, "$.id");
        commands.clear();
        mvc.perform(operator.write(put(url() + "/" + id)).contentType(APPLICATION_JSON).content(updateJson(MULTI_DOC, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COMPOSE"))
                .andExpect(jsonPath("$.details").isEmpty());
        assertThat(commands).isEmpty();
        assertThat(files.readCompose(hostId, "web")).contains(OK);
    }

    @Test
    void operatorBrokenYamlIsBadRequestNotForbidden() throws Exception {
        mvc.perform(login("operator").write(post(url()).contentType(APPLICATION_JSON)
                        .content(createJson("broken", "services: [unclosed\n", null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_COMPOSE"));
        assertThat(commands).isEmpty();
    }
}
