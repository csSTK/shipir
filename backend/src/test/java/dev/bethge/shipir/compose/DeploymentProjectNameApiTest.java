package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A deployment never takes the name of a Compose project that runs on the host without Shipir managing it. */
class DeploymentProjectNameApiTest extends DeploymentTestBase {

    @Autowired
    DeploymentRunService runs;

    @BeforeEach
    void noProjects() {
        doReturn(List.of()).when(containers).listContainers(any(), any());
    }

    private void project(String name, String state) {
        doReturn(List.of(new ContainerDto("c1", "secret-web-1", "nginx", state, state, null, Instant.now(), List.of(),
                name, "web"))).when(containers).listContainers(eq(hostId), any());
    }

    private void unreachable() {
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null))
                .when(containers).listContainers(any(), any());
    }

    private ResultActions create(String json) throws Exception {
        return create("operator", json);
    }

    private ResultActions create(String username, String json) throws Exception {
        return mvc.perform(login(username).write(post(url()).contentType(APPLICATION_JSON).content(json)));
    }

    private UUID created(String name) throws Exception {
        return created("operator", name);
    }

    private UUID created(String username, String name) throws Exception {
        String body = create(username, createJson(name, YAML, null)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        commands.clear();
        return UUID.fromString(JsonPath.read(body, "$.id"));
    }

    private void refused(ResultActions result, String name) throws Exception {
        result.andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROJECT_NAME_IN_USE"))
                .andExpect(jsonPath("$.message").value(containsString("Adopt")))
                .andExpect(jsonPath("$.message").value(not(containsString("secret-web"))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class)).isZero();
        assertThat(files.deploymentDir(hostId, name)).doesNotExist();
        assertThat(commands).isEmpty();
    }

    private int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM deployments", Integer.class);
    }

    @Test
    void fileCreateRefusesTheNameOfARunningUnmanagedProject() throws Exception {
        project("legacy", "running");

        refused(create(createJson("legacy", YAML, null)), "legacy");
    }

    @Test
    void fileCreateRefusesTheNameOfAStoppedUnmanagedProject() throws Exception {
        project("legacy", "exited");

        refused(create(createJson("legacy", YAML, null)), "legacy");
    }

    @Test
    void gitCreateRefusesTheNameOfAnUnmanagedProject() throws Exception {
        project("legacy", "running");

        refused(create("{\"name\":\"legacy\",\"source\":\"GIT\",\"repoUrl\":\"https://127.0.0.1:1/repo.git\","
                + "\"ref\":\"main\",\"composePath\":\"compose.yaml\"}"), "legacy");
    }

    @Test
    void aManagedNameIsStillReportedAsTaken() throws Exception {
        created("mine");
        project("mine", "running");

        create(createJson("mine", YAML, null)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEPLOYMENT_NAME_TAKEN"));
    }

    @Test
    void projectsOfOtherHostsAreIgnored() throws Exception {
        var foreign = List.of(new ContainerDto("c1", "web-1", "nginx", "running", "Up", null, Instant.now(), List.of(),
                "legacy", "web"));
        doAnswer(call -> hostId.equals(call.getArgument(0)) ? List.of() : foreign)
                .when(containers).listContainers(any(), any());

        created("legacy");
    }

    /** Only an ADMIN creates without the daemon: the run policy of the other roles asks it for the host's containers. */
    @Test
    void createStaysPossibleWhenTheHostCannotBeAsked() throws Exception {
        unreachable();

        created("admin", "offline");
    }

    @Test
    void anOfflineDraftCannotStopAForeignProjectAndDeletingItLeavesTheContainers() throws Exception {
        unreachable();
        UUID id = created("admin", "legacy");

        mvc.perform(login("admin").write(post(url() + "/" + id + "/stop"))).andExpect(status().isBadGateway());
        project("legacy", "running");
        mvc.perform(login("operator").write(post(url() + "/" + id + "/stop"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROJECT_NAME_IN_USE_BY_DRAFT"))
                .andExpect(jsonPath("$.message").value(not(containsString("secret-web"))));
        mvc.perform(login("operator").write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(commands).isEmpty();
        assertThat(rows()).isZero();
        assertThat(files.deploymentDir(hostId, "legacy")).doesNotExist();
    }

    private int deployedVersions() {
        return jdbc.queryForObject("SELECT count(*) FROM deployment_versions WHERE deployed_at IS NOT NULL", Integer.class);
    }

    @Test
    void theFirstDeployOfADraftDoesNotTakeOverAForeignProject() throws Exception {
        UUID id = created("legacy");
        project("legacy", "running");

        mvc.perform(login("operator").write(post(url() + "/" + id + "/deploy"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROJECT_NAME_IN_USE_BY_DRAFT"))
                .andExpect(jsonPath("$.message").value(containsString("Delete this deployment")));

        assertThat(commands).isEmpty();
        assertThat(deployedVersions()).isZero();
        doReturn(List.of()).when(containers).listContainers(any(), any());
        deploy(id);
    }

    @Test
    void theFirstDeployIsNotStartedWhenTheHostCannotBeAsked() throws Exception {
        UUID id = created("web");
        unreachable();

        mvc.perform(login("admin").write(post(url() + "/" + id + "/deploy"))).andExpect(status().isBadGateway());

        assertThat(commands).isEmpty();
        assertThat(deployedVersions()).isZero();
    }

    @Test
    void anAutomaticGitRunDoesNotTakeOverAForeignProject() throws Exception {
        UUID id = created("legacy");
        jdbc.update("UPDATE deployments SET source_type = 'GIT', git_repo_url = 'https://127.0.0.1:1/repo.git', "
                + "git_ref = 'main', git_compose_path = 'compose.yaml' WHERE id = ?", id);
        project("legacy", "running");

        assertThatThrownBy(() -> runs.webhookTrigger(id)).isInstanceOfSatisfying(DeploymentException.class,
                e -> assertThat(e.code()).isEqualTo("PROJECT_NAME_IN_USE_BY_DRAFT"));

        assertThat(commands).isEmpty();
        assertThat(deployedVersions()).isZero();
    }

    @Test
    void aDeploymentWhoseFirstUpFailedCanBeDeployedAgain() throws Exception {
        UUID id = created("web");
        upFails = true;
        deploy(id);
        project("web", "exited");
        doReturn(mock(ContainerDetailsDto.class)).when(containers).inspect(any(), any(), any());
        upFails = false;

        deploy(id);
    }

    private void deploy(UUID id) throws Exception {
        mvc.perform(login("admin").write(post(url() + "/" + id + "/deploy"))).andExpect(status().isAccepted());
        await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action LIKE '%\\_RESULT'", Integer.class) > 0);
        jdbc.update("DELETE FROM audit_log");
    }

    @Test
    void aDraftIsDeletedWithoutComposeDownWhenTheHostCannotBeAsked() throws Exception {
        unreachable();
        UUID id = created("admin", "offline");

        mvc.perform(login("operator").write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(commands).isEmpty();
        assertThat(rows()).isZero();
    }

    /** A first deploy that failed or was interrupted leaves a version marked deployed but never succeeded. */
    @Test
    void aStartedButNeverSuccessfulDeploymentStillCleansUpItsContainers() throws Exception {
        UUID id = created("broken");
        jdbc.update("UPDATE deployment_versions SET deployed_at = now() WHERE deployment_id = ?", id);
        project("broken", "exited");

        mvc.perform(login("operator").write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        mvc.perform(login("operator").write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(commands).containsExactly(ComposeCommand.DOWN, ComposeCommand.DOWN);
    }

    @Test
    void anAdoptedProjectIsTakenDownByStopAndDelete() throws Exception {
        project("legacy", "running");
        doReturn(mock(ContainerDetailsDto.class)).when(containers).inspect(any(), any(), any());
        String body = mvc.perform(login("operator")
                        .write(post("/api/hosts/" + hostId + "/deployments/legacy/adopt").contentType(APPLICATION_JSON))
                        .content("{\"yaml\":\"services:\\n  web:\\n    image: nginx\\n\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(JsonPath.read(body, "$.id"));
        commands.clear();

        mvc.perform(login("operator").write(post(url() + "/" + id + "/stop"))).andExpect(status().isOk());
        mvc.perform(login("operator").write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(commands).containsExactly(ComposeCommand.DOWN, ComposeCommand.DOWN);
    }
}
