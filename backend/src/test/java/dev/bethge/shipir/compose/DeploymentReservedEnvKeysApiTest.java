package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.streaming.ComposeOutputStreamService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * shipr-miho.8: COMPOSE_* and DOCKER_* keys are refused in .env for every role (save, adopt, Git), and a run whose stored
 * .env still has one fails with INVALID_ENV naming the keys, before compose is invoked.
 */
class DeploymentReservedEnvKeysApiTest extends DeploymentTestBase {

    private static final String SECRET_VALUE = "super-secret-value-123";

    @MockitoBean
    ComposeOutputStreamService streams;
    @Autowired
    SecretCipher cipher;
    @MockitoBean
    ContainerService containers;

    private String create(Login l) throws Exception {
        when(streams.start(any())).thenReturn((Consumer<String>) line -> { });
        String body = mvc.perform(l.write(post(url())).contentType(APPLICATION_JSON)
                        .content(createJson("web", YAML, "[{\"key\":\"A\",\"value\":\"1\"}]")))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    @Test
    void adminCreateWithComposeKeyIsRefusedNamingTheKeyNotTheValue() throws Exception {
        String res = mvc.perform(login("admin").write(post(url())).contentType(APPLICATION_JSON)
                        .content(createJson("web", YAML, "[{\"key\":\"COMPOSE_ENV_FILES\",\"value\":\"" + SECRET_VALUE + "\"}]")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ENV"))
                .andReturn().getResponse().getContentAsString();
        assertThat(res).contains("COMPOSE_ENV_FILES").doesNotContain(SECRET_VALUE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class)).isZero();
    }

    @Test
    void updateWithLowerCaseDockerKeyIsRefused() throws Exception {
        Login admin = login("admin");
        String id = create(admin);
        mvc.perform(admin.write(put(url() + "/" + id)).contentType(APPLICATION_JSON)
                        .content(updateJson(YAML, "[{\"key\":\"docker_host\",\"value\":\"tcp://evil:2375\"}]")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ENV"));
    }

    @Test
    void adoptWithComposeKeyInEnvIsRefused() throws Exception {
        when(containers.listContainers(any(), any())).thenReturn(List.of(new ContainerDto("c1", "web-1", "nginx", "running",
                "Up", null, Instant.now(), List.of(), "adopted", "web")));
        mvc.perform(login("admin").write(post("/api/hosts/" + hostId + "/deployments/adopted/adopt"))
                        .contentType(APPLICATION_JSON)
                        .content("{\"yaml\":\"services:\\n  web:\\n    image: nginx\\n\",\"env\":[{\"key\":\"COMPOSE_PROFILES\",\"value\":\"x\"}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ENV"));
    }

    @Test
    void gitCreateWithComposeKeyInEnvIsRefused() throws Exception {
        mvc.perform(login("admin").write(post(url())).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"gitdep\",\"source\":\"GIT\",\"repoUrl\":\"https://example.com/r.git\","
                                + "\"ref\":\"main\",\"composePath\":\"compose.yaml\","
                                + "\"env\":[{\"key\":\"COMPOSE_BAKE\",\"value\":\"1\"}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ENV"));
    }

    @Test
    void runWithStoredReservedKeyFailsWithInvalidEnvAndNeverStartsCompose() throws Exception {
        Login admin = login("admin");
        String id = create(admin);
        jdbc.update("UPDATE deployment_versions SET env_ciphertext = ?",
                (Object) cipher.encrypt("A=1\nCOMPOSE_ENV_FILES=/data/other/.env\nDOCKER_HOST=" + SECRET_VALUE + "\n"));

        String res = mvc.perform(admin.write(post(url() + "/" + id + "/deploy")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ENV"))
                .andReturn().getResponse().getContentAsString();

        assertThat(res).contains("COMPOSE_ENV_FILES", "DOCKER_HOST").doesNotContain(SECRET_VALUE);
        assertThat(commands).doesNotContain(ComposeCommand.UP, ComposeCommand.PULL);
    }
}
