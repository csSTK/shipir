package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.git.GitCheckout;
import dev.bethge.shipir.git.GitRepositoryService;
import dev.bethge.shipir.streaming.ComposeOutputStreamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Which runs build images before {@code up}, and what a failed build does. */
class DeploymentBuildStepApiTest extends DeploymentTestBase {

    @MockitoBean
    ComposeOutputStreamService streams;

    @MockitoBean
    GitRepositoryService git;

    @Autowired
    DeploymentRunService runs;

    @BeforeEach
    void stubStreams() {
        when(streams.start(any())).thenReturn((Consumer<String>) line -> { });
    }

    @Test
    void deployBuildsTheServicesWithSourcesBeforeUpWithTheActiveProfiles() throws Exception {
        Login op = login("operator");
        String id = create(op);
        jdbc.update("UPDATE deployments SET profiles = ARRAY['debug'] WHERE id = ?", UUID.fromString(id));
        composeResolves("""
                "app": {"build": {"context": "%1$s"}},
                "pasted": {"image": "busybox:1.36", "build": {"context": "%1$s/missing"}},
                "plain": {"image": "busybox:1.36"}""");

        run(op, id, "deploy", 1);

        assertThat(commands).containsExactly(ComposeCommand.BUILD, ComposeCommand.UP);
        assertThat(options.get(0).services()).containsExactly("app");
        assertThat(options.get(0).profiles()).containsExactly("debug");
        assertThat(options.get(1).services()).isEmpty();
        assertThat(statusOf(id)).isEqualTo("RUNNING");
    }

    @Test
    void nothingToBuildSkipsTheStepInsteadOfBuildingEverything() throws Exception {
        Login op = login("operator");
        String id = create(op);
        composeResolves("""
                "pasted": {"image": "busybox:1.36", "build": {"context": "%1$s/missing"}}""");

        run(op, id, "deploy", 1);

        assertThat(commands).containsExactly(ComposeCommand.UP);
        assertThat(statusOf(id)).isEqualTo("RUNNING");
    }

    @Test
    void startAndPullUpdateDoNotBuild() throws Exception {
        Login op = login("operator");
        String id = create(op);
        composeResolves("\"app\": {\"build\": {\"context\": \"%1$s\"}}");
        run(op, id, "deploy", 1);
        commands.clear();

        run(op, id, "start", 2);
        run(op, id, "pull-update", 3);

        assertThat(commands).containsExactly(ComposeCommand.UP, ComposeCommand.PULL, ComposeCommand.UP);
    }

    @Test
    void failedBuildFailsTheRunAndNeverRunsUp() throws Exception {
        Login op = login("operator");
        String id = create(op);
        composeResolves("\"app\": {\"build\": {\"context\": \"%1$s\"}}");
        buildFails = true;

        run(op, id, "deploy", 1);

        assertThat(commands).containsExactly(ComposeCommand.BUILD);
        assertThat(statusOf(id)).isEqualTo("ERROR");
        assertThat(resultDetail("DEPLOYMENT_DEPLOY_RESULT", "failedStep")).isEqualTo("BUILD");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_versions WHERE deploy_succeeded_at IS NOT NULL",
                Integer.class)).isZero();
    }

    @Test
    void policyIsAskedAgainAfterTheBuildAndARefusalTakesTheRunBack() throws Exception {
        Login op = login("operator");
        String id = create(op);
        composeResolves("\"app\": {\"build\": {\"context\": \"%1$s\"}}");
        run(op, id, "deploy", 1);
        mvc.perform(op.write(put(url() + "/" + id)).contentType(APPLICATION_JSON)
                .content(updateJson("services:\n  web:\n    image: nginx:next\n", null))).andExpect(status().isOk());
        String draft = currentVersion(id);
        int versions = versionCount();
        jdbc.update("DELETE FROM audit_log");
        commands.clear();
        mountServerFolderDuringBuild();

        run(op, id, "deploy", 1);

        assertThat(commands).containsExactly(ComposeCommand.BUILD);
        assertThat(resultDetail("DEPLOYMENT_DEPLOY_RESULT", "error")).isEqualTo("REMOTE_BIND_MOUNT_DENIED");
        assertThat(statusOf(id)).isEqualTo("RUNNING");
        assertThat(versionCount()).isEqualTo(versions);
        assertThat(currentVersion(id)).isEqualTo(draft);
    }

    @Test
    void aRefusedRollbackPutsTheDeployedFileBack() throws Exception {
        Login op = login("operator");
        String id = create(op);
        composeResolves("\"app\": {\"build\": {\"context\": \"%1$s\"}}");
        run(op, id, "deploy", 1);
        String first = currentVersion(id);
        mvc.perform(op.write(put(url() + "/" + id)).contentType(APPLICATION_JSON)
                .content(updateJson("services:\n  web:\n    image: nginx:next\n", null))).andExpect(status().isOk());
        run(op, id, "deploy", 2);
        String deployed = currentVersion(id);
        String onDisk = composeOnDisk();
        int versions = versionCount();
        jdbc.update("DELETE FROM audit_log");
        commands.clear();
        mountServerFolderDuringBuild();

        run(op, id, "versions/" + first + "/rollback", 1);

        assertThat(commands).containsExactly(ComposeCommand.BUILD);
        assertThat(resultDetail("DEPLOYMENT_ROLLBACK_RESULT", "error")).isEqualTo("REMOTE_BIND_MOUNT_DENIED");
        assertThat(composeOnDisk()).isEqualTo(onDisk).contains("nginx:next");
        assertThat(currentVersion(id)).isEqualTo(deployed);
        assertThat(versionCount()).isEqualTo(versions);
    }

    @Test
    void aRefusedGitRedeployPutsCommitCheckoutAndFilesBack() throws Exception {
        String first = "a".repeat(40);
        String second = "b".repeat(40);
        String[] head = {first};
        when(git.sync(any(), any(), any(), any(), any())).thenAnswer(inv -> checkout(inv.getArgument(0), head[0]));
        when(git.ensureCommit(any(), any(), any(), any(), any()))
                .thenAnswer(inv -> checkout(inv.getArgument(0), inv.getArgument(2)));
        composeResolves("\"app\": {\"build\": {\"context\": \"%1$s\"}}");
        Login op = login("operator");
        String id = JsonPath.read(mvc.perform(op.write(post(url())).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"built\",\"source\":\"GIT\",\"repoUrl\":\"https://example.com/r.git\","
                                + "\"ref\":\"main\",\"composePath\":\"compose.yaml\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");
        run(op, id, "git/redeploy", 1);
        String deployed = currentVersion(id);
        int versions = versionCount();
        jdbc.update("DELETE FROM audit_log");
        commands.clear();
        head[0] = second;
        mountServerFolderDuringBuild();

        run(op, id, "git/redeploy", 1);

        // CONFIG is the validation of the pulled file
        assertThat(commands).containsExactly(ComposeCommand.CONFIG, ComposeCommand.BUILD);
        assertThat(resultDetail("DEPLOYMENT_GIT_REDEPLOY_RESULT", "error")).isEqualTo("REMOTE_BIND_MOUNT_DENIED");
        assertThat(jdbc.queryForObject("SELECT last_commit_sha FROM deployments WHERE id = ?", String.class,
                UUID.fromString(id))).isEqualTo(first);
        assertThat(currentVersion(id)).isEqualTo(deployed);
        assertThat(versionCount()).isEqualTo(versions);
        assertThat(composeOnDisk()).contains("nginx:a");
        assertThat(Files.readString(files.repoDir(hostId, "built").resolve("compose.yaml"))).contains("nginx:a");
    }

    @Test
    void withNothingToLeaveOutEveryServiceIsBuiltWhateverItsName() throws Exception {
        Login op = login("operator");
        String id = create(op);
        composeResolves("\"" + "w".repeat(64) + "\": {\"build\": {\"context\": \"%1$s\"}}, "
                + "\".hidden\": {\"build\": {\"context\": \"%1$s\"}}");

        run(op, id, "deploy", 1);

        assertThat(commands).containsExactly(ComposeCommand.BUILD, ComposeCommand.UP);
        assertThat(options.get(0).services()).isEmpty();
    }

    @Test
    void aServiceThatCannotBeNamedNextToALeftOutOneFailsTheRunBeforeAnyContainer() throws Exception {
        Login op = login("operator");
        String id = create(op);
        String longName = "w".repeat(64);
        composeResolves("\"" + longName + "\": {\"build\": {\"context\": \"%1$s\"}}, "
                + "\"pasted\": {\"image\": \"busybox:1.36\", \"build\": {\"context\": \"%1$s/missing\"}}");
        List<String> output = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(streams.start(any())).thenReturn((Consumer<String>) output::add);

        run(op, id, "deploy", 1);

        assertThat(commands).isEmpty();
        assertThat(statusOf(id)).isEqualTo("ERROR");
        assertThat(resultDetail("DEPLOYMENT_DEPLOY_RESULT", "failedStep")).isEqualTo("BUILD");
        assertThat(output).anyMatch(line -> line.contains(longName) && line.contains("Rename"));
    }

    @Test
    void aRunThatBuildsBeforeUpCannotBeSetUpWithoutTheSecondPolicyCheck() {
        assertThatThrownBy(() -> new DeploymentRunService.RunPlan(
                List.of(ComposeCommand.BUILD, ComposeCommand.UP), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new DeploymentRunService.RunPlan(List.of(ComposeCommand.PULL, ComposeCommand.UP), null).gate())
                .isNull();
    }

    @Test
    void imageRollbackNeitherBuildsNorKeepsTheBuildSectionOfPinnedServices() throws Exception {
        Login op = login("operator");
        String id = create(op);
        run(op, id, "deploy", 1);
        commands.clear();
        overrideYamls.clear();

        boolean ok = runs.rollbackImages(UUID.fromString(id), Map.of("web", "nginx@sha256:" + "a".repeat(64)));

        assertThat(ok).isTrue();
        assertThat(commands).containsExactly(ComposeCommand.UP);
        assertThat(overrideYamls).singleElement().satisfies(y -> assertThat(y).contains("build: !reset null"));
    }

    /** What {@code config --format json} answers: the given services, {@code %1$s} is the deployment directory. */
    private void composeResolves(String services) {
        org.mockito.stubbing.Answer<ComposeProcessResult> config = inv -> new ComposeProcessResult(0, false,
                List.of("{\"name\": \"built\", \"services\": {"
                        + services.formatted(files.deploymentDir(inv.getArgument(0), inv.getArgument(1))) + "}}"));
        doAnswer(config).when(execution).execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any());
        doAnswer(config).when(execution).execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any(), any(),
                any());
    }

    private String resultDetail(String action, String key) {
        return jdbc.queryForObject("SELECT details->>? FROM audit_log WHERE action = ?", String.class, key, action);
    }

    /** While the image is built, a container of this project gets a folder of the server mounted. */
    private void mountServerFolderDuringBuild() {
        duringBuild = () -> {
            when(containers.listContainers(any(), any())).thenReturn(List.of(new ContainerDto("c1", "c1", "nginx",
                    "running", "up", null, null, List.of(), "built", "web", null, null)));
            when(containers.bindSources(any(), any(), any())).thenReturn(List.of("/srv"));
            when(containers.inspect(any(), any(), any())).thenReturn(mock(ContainerDetailsDto.class));
        };
    }

    private String composeOnDisk() {
        return files.readCompose(hostId, "built").orElseThrow();
    }

    /** The fake remote: both commits differ in the image they name. */
    private GitCheckout checkout(Path repoDir, String commit) throws IOException {
        String yaml = "services:\n  web:\n    image: nginx:" + commit.charAt(0) + "\n";
        Files.createDirectories(repoDir);
        Files.writeString(repoDir.resolve("compose.yaml"), yaml);
        return new GitCheckout(commit, yaml);
    }

    private String currentVersion(String id) {
        return jdbc.queryForObject("SELECT current_version_id::text FROM deployments WHERE id = ?", String.class,
                UUID.fromString(id));
    }

    private int versionCount() {
        return jdbc.queryForObject("SELECT count(*) FROM deployment_versions", Integer.class);
    }

    private String create(Login op) throws Exception {
        String body = mvc.perform(op.write(post(url())).contentType(APPLICATION_JSON)
                        .content(createJson("built", YAML, null)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        commands.clear();
        options.clear();
        return JsonPath.read(body, "$.id");
    }

    private void run(Login op, String id, String action, int expectedResults) throws Exception {
        mvc.perform(op.write(post(url() + "/" + id + "/" + action))).andExpect(status().isAccepted());
        await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action LIKE '%\\_RESULT'", Integer.class) == expectedResults);
    }

    private String statusOf(String id) {
        return jdbc.queryForObject("SELECT status FROM deployments WHERE id = ?", String.class, UUID.fromString(id));
    }
}
