package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeOptions;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * shipr-miho.4: {@code compose.rollback.yaml} is skipped by the graph hash and used to count as a Shipir-written (approved)
 * file, while the config editor could rewrite it. A compose file that references it must therefore store no hash and stay
 * restricted for system runs, and a pre-existing file there never counts as approved.
 */
class DeploymentRollbackFilePolicyApiTest extends DeploymentTestBase {

    private static final String HARMLESS = "services:\n  extra:\n    image: alpine\n";
    private static final String PRIVILEGED = "services:\n  extra:\n    image: alpine\n    privileged: true\n";
    private static final String ROLLBACK = ComposeFileRepository.ROLLBACK_OVERRIDE_FILE;

    @Autowired
    DeploymentRunService runs;

    /** The fake compose config only echoes compose.yaml; real compose also merges the {@code include}d file. */
    @BeforeEach
    void composeMergesTheRollbackFile() {
        doAnswer(inv -> {
            UUID h = inv.getArgument(0);
            String name = inv.getArgument(1);
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("name", name);
            YAMLMapper yaml = YAMLMapper.builder().build();
            Map<String, Object> services = new LinkedHashMap<>();
            Map<?, ?> main = yaml.readValue(files.readCompose(h, name).orElse(""), Map.class);
            if (main.get("services") instanceof Map<?, ?> s) {
                s.forEach((k, v) -> services.put((String) k, v));
            }
            Path rollback = files.deploymentDir(h, name).resolve(ROLLBACK);
            if (Files.isRegularFile(rollback)) {
                Map<?, ?> extra = yaml.readValue(Files.readString(rollback), Map.class);
                if (extra.get("services") instanceof Map<?, ?> s) {
                    s.forEach((k, v) -> services.put((String) k, v));
                }
            }
            config.put("services", services);
            return new ComposeProcessResult(0, false, List.of(JsonMapper.builder().build().writeValueAsString(config)));
        }).when(execution).execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any(), any(), any(ComposeOptions.class));
    }

    private UUID adminDeployed(String name, String yaml) throws Exception {
        Login admin = login("admin");
        String res = mvc.perform(admin.write(post(url()).contentType(APPLICATION_JSON)
                        .content(JsonMapper.builder().build().writeValueAsString(Map.of("name", name, "yaml", yaml)))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(JsonPath.read(res, "$.id"));
        Files.writeString(files.deploymentDir(hostId, name).resolve(ROLLBACK), HARMLESS);
        mvc.perform(admin.write(post(url() + "/" + id + "/deploy"))).andExpect(status().isAccepted());
        await().atMost(10, java.util.concurrent.TimeUnit.SECONDS).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'DEPLOYMENT_DEPLOY_RESULT' AND target_id = ?",
                Integer.class, id.toString())).isEqualTo(1));
        commands.clear();
        return id;
    }

    @Test
    void systemRunIsRefusedWhenTheIncludedRollbackFileIsReplacedWithAPrivilegedService() throws Exception {
        UUID id = adminDeployed("incl", "include:\n  - compose.rollback.yaml\nservices:\n  web:\n    image: nginx\n");
        // the version stores no hash: the graph references a file the hash does not cover
        assertThat(jdbc.queryForObject("SELECT graph_hash FROM deployment_versions WHERE deployment_id = ? AND deployed_at IS NOT NULL",
                String.class, id)).isNull();
        // what the config editor allowed an OPERATOR to do before the fix
        Files.writeString(files.deploymentDir(hostId, "incl").resolve(ROLLBACK), PRIVILEGED);

        assertThatThrownBy(() -> runs.webhookTrigger(id))
                .isInstanceOfSatisfying(DeploymentException.class, e -> assertThat(e.code()).isEqualTo("ADMIN_REQUIRED"));
        assertThat(commands).doesNotContain(ComposeCommand.PULL, ComposeCommand.UP);
    }

    @Test
    void aPreExistingRollbackFileIsNotApprovedWhenTheVersionHasNoHash() throws Exception {
        UUID id = adminDeployed("noinc", "services:\n  web:\n    image: nginx\n");
        jdbc.update("UPDATE deployment_versions SET graph_hash = NULL WHERE deployment_id = ?", id);
        Files.writeString(files.deploymentDir(hostId, "noinc").resolve(ROLLBACK), PRIVILEGED);

        assertThatThrownBy(() -> runs.webhookTrigger(id))
                .isInstanceOfSatisfying(DeploymentException.class, e -> assertThat(e.code()).isEqualTo("ADMIN_REQUIRED"));
        assertThat(commands).doesNotContain(ComposeCommand.PULL, ComposeCommand.UP);
    }
}
