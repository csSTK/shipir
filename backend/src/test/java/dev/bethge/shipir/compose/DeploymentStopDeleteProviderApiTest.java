package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * shipr-kqbc.100: even {@code docker compose down} starts a provider service's executable on the Shipir host (it asks it for its
 * metadata when it loads the file), and stop/delete never re-checked a stored file. A non-ADMIN may therefore stop and delete
 * a deployment only when its file has no provider; ADMIN always may. Nothing else is refused (older files that break newer
 * rules stay stoppable and deletable).
 */
class DeploymentStopDeleteProviderApiTest extends DeploymentTestBase {

    private static final String PROVIDER = "services:\n  p:\n    provider:\n      type: /bin/echo\n";
    private static final String ALIASED_PROVIDER = "x-p: &p\n  provider:\n    type: /bin/echo\nservices:\n  p: *p\n";
    private static final String PRIVILEGED = "services:\n  web:\n    image: nginx\n    privileged: true\n"
            + "networks:\n  n:\n    driver: macvlan\n";

    /** An ADMIN creates it; the stored file is then replaced like a file stored before the provider check existed. */
    private UUID stored(String name, String yaml) throws Exception {
        String res = mvc.perform(login("admin").write(post(url()).contentType(APPLICATION_JSON)
                        .content(JsonMapper.builder().build().writeValueAsString(Map.of("name", name, "yaml", YAML)))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(JsonPath.read(res, "$.id"));
        files.write(hostId, name, yaml, null);
        commands.clear();
        return id;
    }

    private void expectAdminRequired(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req) throws Exception {
        mvc.perform(req).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ADMIN")));
        assertThat(commands).as("no compose process started").isEmpty();
    }

    @Test
    void operatorStopIsRefusedForAStoredProviderFile() throws Exception {
        UUID id = stored("prov-stop", PROVIDER);
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
    }

    @Test
    void operatorStopIsRefusedForAProviderBehindAnAlias() throws Exception {
        UUID id = stored("prov-alias", ALIASED_PROVIDER);
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
    }

    @Test
    void operatorDeleteIsRefusedForAStoredProviderFileAndKeepsTheDeployment() throws Exception {
        UUID id = stored("prov-del", PROVIDER);
        expectAdminRequired(login("operator").write(delete(url() + "/" + id)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments WHERE id = ?", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void operatorStopAndDeleteAreRefusedForAProviderServiceBehindAnInactiveProfile() throws Exception {
        UUID id = stored("prov-profile",
                "services:\n  p:\n    profiles: [extra]\n    provider:\n      type: /bin/echo\n");
        assertThat(jdbc.queryForObject("SELECT cardinality(profiles) FROM deployments WHERE id = ?", Integer.class, id)).isZero();
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
        expectAdminRequired(login("operator").write(delete(url() + "/" + id)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments WHERE id = ?", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void operatorStopIsRefusedForAFileShipirCannotParse() throws Exception {
        UUID id = stored("prov-bad", "services:\n  a:\n    image: x\n---\nservices:\n  p:\n    provider:\n      type: /bin/echo\n");
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
    }

    @Test
    void adminCanStopAndDeleteAStoredProviderFile() throws Exception {
        UUID id = stored("prov-admin", PROVIDER);
        Login admin = login("admin");
        mvc.perform(admin.write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        mvc.perform(admin.write(delete(url() + "/" + id))).andExpect(status().isNoContent());
        assertThat(commands).containsExactly(ComposeCommand.DOWN, ComposeCommand.DOWN);
    }

    @Test
    void operatorCanStopAndDeleteOrdinaryFilesThatBreakOtherRules() throws Exception {
        UUID id = stored("old-rules", PRIVILEGED);
        Login operator = login("operator");
        mvc.perform(operator.write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        mvc.perform(operator.write(delete(url() + "/" + id))).andExpect(status().isNoContent());
        assertThat(commands).containsExactly(ComposeCommand.DOWN, ComposeCommand.DOWN);
    }

    // ---- findings of the raw file policy other than the provider text (review round 1) ----

    private static final String ALIAS_PLAIN_ANCHOR = "x-p: &p\n  type: /bin/echo\nservices:\n  p:\n    provider: *p\n";
    private static final String TAGGED_KEY = "services:\n  p:\n    !!binary cHJvdmlkZXI=:\n      type: /bin/echo\n";
    private static final String INCLUDE_OUTSIDE = "include:\n  - ../outside.yaml\nservices:\n  web:\n    image: nginx\n";
    private static final String INCLUDE_REMOTE = "include:\n  - oci://example.com/x:1\nservices:\n  web:\n    image: nginx\n";
    private static final String EXTENDS_OUTSIDE = "services:\n  web:\n    extends:\n      file: ../outside.yaml\n      service: b\n";

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {ALIAS_PLAIN_ANCHOR, TAGGED_KEY, INCLUDE_OUTSIDE, INCLUDE_REMOTE,
            EXTENDS_OUTSIDE})
    void operatorStopIsRefusedForFilesTheGuardCannotVerify(String yaml) throws Exception {
        UUID id = stored("unverified", yaml);
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {ALIAS_PLAIN_ANCHOR, INCLUDE_OUTSIDE, EXTENDS_OUTSIDE})
    void operatorDeleteIsRefusedForFilesTheGuardCannotVerify(String yaml) throws Exception {
        UUID id = stored("unverified-del", yaml);
        expectAdminRequired(login("operator").write(delete(url() + "/" + id)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments WHERE id = ?", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void operatorStopAndDeleteAreRefusedForAnOversizedFile() throws Exception {
        UUID id = stored("big", YAML);
        java.nio.file.Files.writeString(files.deploymentDir(hostId, "big").resolve("compose.yaml"),
                YAML + "# " + "x".repeat((int) dev.bethge.shipir.compose.file.ComposeFileRepository.MAX_FILE_BYTES) + "\n");
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
        expectAdminRequired(login("operator").write(delete(url() + "/" + id)));
    }

    @Test
    void operatorStopIsRefusedForASymlinkedComposeFile() throws Exception {
        UUID id = stored("linked", YAML);
        java.nio.file.Path dir = files.deploymentDir(hostId, "linked");
        java.nio.file.Path outside = java.nio.file.Files.createTempFile("outside", ".yaml"); // a link out of the directory
        java.nio.file.Files.writeString(outside, YAML);
        java.nio.file.Files.delete(dir.resolve("compose.yaml"));
        java.nio.file.Files.createSymbolicLink(dir.resolve("compose.yaml"), outside);
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
    }

    @Test
    void operatorCanStopAndDeleteWhenOnlyDataFilesPointOutsideTheDirectory() throws Exception {
        UUID id = stored("envout", "services:\n  web:\n    image: nginx\n    env_file: /etc/hostname\n"
                + "secrets:\n  s:\n    file: ../x\n");
        Login operator = login("operator");
        mvc.perform(operator.write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        mvc.perform(operator.write(delete(url() + "/" + id))).andExpect(status().isNoContent());
    }

    private static final String WITH_INSIDE_FILES = "include:\n  - inc.yaml\nservices:\n  web:\n    image: nginx\n"
            + "    extends:\n      file: base.yaml\n      service: b\n";

    private UUID storedWithInsideFiles(String name, String includedYaml) throws Exception {
        UUID id = stored(name, WITH_INSIDE_FILES);
        java.nio.file.Path dir = files.deploymentDir(hostId, name);
        java.nio.file.Files.writeString(dir.resolve("inc.yaml"), includedYaml);
        java.nio.file.Files.writeString(dir.resolve("base.yaml"), "services:\n  b:\n    image: nginx\n");
        return id;
    }

    @Test
    void operatorCanStopAndDeleteWhenIncludeAndExtendsStayInsideTheDirectory() throws Exception {
        UUID id = storedWithInsideFiles("inside", "services:\n  inc:\n    image: nginx\n");
        Login operator = login("operator");
        mvc.perform(operator.write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        mvc.perform(operator.write(delete(url() + "/" + id))).andExpect(status().isNoContent());
        assertThat(commands).containsExactly(ComposeCommand.DOWN, ComposeCommand.DOWN);
    }

    @Test
    void operatorIsRefusedWhenTheIncludedFileInsideTheDirectoryHasAProvider() throws Exception {
        UUID id = storedWithInsideFiles("inside-prov", PROVIDER);
        expectAdminRequired(login("operator").write(post(url() + "/" + id + "/stop")));
        expectAdminRequired(login("operator").write(delete(url() + "/" + id)));
    }

    /** The guard has nothing to read: it must not turn this into ADMIN_REQUIRED; what follows is the unchanged compose handling. */
    @Test
    void aMissingComposeFileIsNotRefusedByTheGuard() throws Exception {
        UUID id = stored("missing", YAML);
        java.nio.file.Files.delete(files.deploymentDir(hostId, "missing").resolve("compose.yaml"));
        Login operator = login("operator");
        mvc.perform(operator.write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        // delete removes the project by its name when the file is gone
        org.mockito.Mockito.when(execution.executeProject(org.mockito.ArgumentMatchers.eq("missing"),
                        org.mockito.ArgumentMatchers.eq(ComposeCommand.DOWN), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(new dev.bethge.shipir.compose.execution.ComposeProcessResult(0, false, java.util.List.of()));
        mvc.perform(operator.write(delete(url() + "/" + id))).andExpect(status().isNoContent());
        assertThat(commands).containsExactly(ComposeCommand.DOWN);
    }
}
