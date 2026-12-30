package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.security.DeploymentRemovedEvent;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Deleting a deployment with files Shipir cannot remove, and creating over a directory that already holds files. */
class DeploymentRemovalApiTest extends DeploymentTestBase {

    private static final String ENV = "[{\"key\":\"A\",\"value\":\"1\"}]";

    private final List<Path> locked = new ArrayList<>();

    @Autowired
    @Qualifier("applicationEventMulticaster")
    private ApplicationEventMulticaster multicaster;

    /** One entry per published removal event: whether the directory had still not been deleted then. */
    private final List<Boolean> removalEvents = new ArrayList<>();
    private final ApplicationListener<ApplicationEvent> removalListener = event -> {
        if (event instanceof PayloadApplicationEvent<?> payload && payload.getPayload() instanceof DeploymentRemovedEvent) {
            if (!Files.isDirectory(hostDir())) {
                removalEvents.add(false);
                return;
            }
            try (Stream<Path> entries = Files.list(hostDir())) {
                removalEvents.add(entries.anyMatch(p -> p.getFileName().toString().startsWith(".leftover-")));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    };

    @BeforeEach
    void listenForRemovals() {
        multicaster.addApplicationListener(removalListener);
    }

    @AfterEach
    void stopListening() {
        multicaster.removeApplicationListener(removalListener);
    }

    @AfterEach
    void unlock() throws IOException {
        for (Path dir : locked) {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    private void lock(Path dir) throws IOException {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        locked.add(dir);
        Assumptions.assumeFalse(Files.isWritable(dir), "skipped: permissions have no effect for this user (root)");
    }

    private ResultActions create(Login user, String name) throws Exception {
        return mvc.perform(user.write(post(url())).contentType(APPLICATION_JSON).content(createJson(name, YAML, ENV)));
    }

    private String createdId(Login user, String name) throws Exception {
        String body = create(user, name).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(body, "$.id");
    }

    private Path hostDir() {
        return BASE_DIR.resolve(hostId.toString());
    }

    private Path lockedData() throws IOException {
        Path data = Files.createDirectory(hostDir().resolve("web/data"));
        Files.writeString(data.resolve("db.bin"), "data");
        lock(data);
        return data;
    }

    private long deploymentRows() {
        return jdbc.queryForObject("SELECT count(*) FROM deployments", Long.class);
    }

    @Test
    void deleteSucceedsAndANewDeploymentOfThatNameDoesNotSeeTheOldFiles() throws Exception {
        Login admin = login("admin");
        String id = createdId(admin, "web");
        lockedData();

        mvc.perform(admin.write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(deploymentRows()).isZero();
        assertThat(hostDir().resolve("web")).doesNotExist();
        try (Stream<Path> entries = Files.list(hostDir())) {
            List<Path> left = entries.filter(p -> p.getFileName().toString().startsWith(".leftover-web.")).toList();
            assertThat(left).hasSize(1);
            assertThat(left.getFirst().resolve(".env")).doesNotExist();
            locked.add(left.getFirst().resolve("data"));
        }
        createdId(admin, "web");
        assertThat(hostDir().resolve("web/data")).doesNotExist();
    }

    @Test
    void createRefusesADirectoryThatStillHoldsFiles() throws Exception {
        Login admin = login("admin");
        Path old = Files.createDirectories(hostDir().resolve("web/data"));
        Files.writeString(old.resolve("db.bin"), "data");

        create(admin, "web").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEPLOYMENT_DIR_NOT_EMPTY"));

        assertThat(deploymentRows()).isZero();
        assertThat(old.resolve("db.bin")).hasContent("data");
        assertThat(hostDir().resolve("web/compose.yaml")).doesNotExist();
    }

    @Test
    void createUsesAnExistingEmptyDirectory() throws Exception {
        Login admin = login("admin");
        Files.createDirectories(hostDir().resolve("web"));

        createdId(admin, "web");

        assertThat(hostDir().resolve("web/compose.yaml")).exists();
    }

    @Test
    void gitCreateRefusesADirectoryThatStillHoldsFiles() throws Exception {
        Login admin = login("admin");
        Path old = Files.createDirectories(hostDir().resolve("web"));
        Files.writeString(old.resolve("old.conf"), "x");

        mvc.perform(admin.write(post(url())).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"web\",\"source\":\"GIT\",\"repoUrl\":\"https://example.invalid/r.git\","
                                + "\"ref\":\"main\",\"composePath\":\"compose.yaml\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEPLOYMENT_DIR_NOT_EMPTY"));

        assertThat(deploymentRows()).isZero();
        assertThat(old.resolve("old.conf")).hasContent("x");
    }

    @Test
    void deleteKeepsTheRecordWhenTheEnvFileWouldStayUnderTheName() throws Exception {
        Login admin = login("admin");
        String id = createdId(admin, "web");
        Files.setPosixFilePermissions(hostDir().resolve("web/.env"), PosixFilePermissions.fromString("r--------"));
        lock(hostDir().resolve("web"));
        lock(hostDir());
        jdbc.update("UPDATE deployments SET status = 'RUNNING'");

        mvc.perform(admin.write(delete(url() + "/" + id))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEPLOYMENT_FILES_NOT_REMOVED"));

        assertThat(deploymentRows()).isEqualTo(1);
        assertThat(files.readEnv(hostId, "web")).isPresent();
        assertThat(files.readCompose(hostId, "web")).isPresent();
        assertThat(removalEvents).isEmpty();
        // compose down already ran, so the kept record must not claim the containers are still up
        assertThat(jdbc.queryForObject("SELECT status FROM deployments", String.class)).isEqualTo("STOPPED");
    }

    @Test
    void aFailedCommitLeavesFilesAndRecordIntactAndDeletingAgainWorks() throws Exception {
        Login admin = login("admin");
        String id = createdId(admin, "web");
        jdbc.execute("CREATE FUNCTION refuse_delete() RETURNS trigger LANGUAGE plpgsql AS "
                + "'BEGIN RAISE EXCEPTION ''commit refused''; END'");
        jdbc.execute("CREATE CONSTRAINT TRIGGER refuse_delete AFTER DELETE ON deployments "
                + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION refuse_delete()");
        try {
            try {
                int code = mvc.perform(admin.write(delete(url() + "/" + id))).andReturn().getResponse().getStatus();
                assertThat(code).isGreaterThanOrEqualTo(400);
            } catch (jakarta.servlet.ServletException expected) {
                // the failed commit surfaces as an unhandled error
            }
            assertThat(deploymentRows()).isEqualTo(1);
            assertThat(files.readCompose(hostId, "web")).isPresent();
            assertThat(files.readEnv(hostId, "web")).isPresent();
            assertThat(removalEvents).isEmpty();
        } finally {
            jdbc.execute("DROP TRIGGER refuse_delete ON deployments");
            jdbc.execute("DROP FUNCTION refuse_delete()");
        }

        mvc.perform(admin.write(delete(url() + "/" + id))).andExpect(status().isNoContent());
        assertThat(deploymentRows()).isZero();
        assertThat(hostDir().resolve("web")).doesNotExist();
    }

    @Test
    void deleteWorksWithoutAComposeFileByRemovingTheProjectByName() throws Exception {
        Login operator = login("operator");
        String id = createdId(login("admin"), "web");
        Files.delete(hostDir().resolve("web/compose.yaml"));
        when(execution.executeProject(eq("web"), eq(ComposeCommand.DOWN), any(), any()))
                .thenReturn(new ComposeProcessResult(0, false, List.of()));
        commands.clear();

        mvc.perform(operator.write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(commands).isEmpty();
        verify(execution).executeProject(eq("web"), eq(ComposeCommand.DOWN), any(), any());
        assertThat(deploymentRows()).isZero();
    }

    @Test
    void aRefusedFirstComposeFileKeepsTheDataOfAnExistingDeployment() throws Exception {
        Login admin = login("admin");
        String id = createdId(admin, "web");
        Path dir = hostDir().resolve("web");
        Files.delete(dir.resolve("compose.yaml"));
        Files.writeString(Files.createDirectory(dir.resolve("data")).resolve("db.bin"), "data");
        Files.createDirectory(dir.resolve("repo"));

        mvc.perform(admin.write(put(url() + "/" + id)).contentType(APPLICATION_JSON)
                        .content("{\"yaml\":\"INVALID\",\"env\":[{\"key\":\"A\",\"value\":\"2\"}]}"))
                .andExpect(status().isBadRequest());

        assertThat(dir.resolve("data/db.bin")).hasContent("data");
        assertThat(dir.resolve("repo")).isDirectory();
        assertThat(dir.resolve("compose.yaml")).doesNotExist();
        assertThat(files.readEnv(hostId, "web")).hasValueSatisfying(env -> assertThat(env).contains("1"));
    }

    @Test
    void revocationIsPublishedOnceAfterTheCommitAndBeforeTheFilesAreDeleted() throws Exception {
        Login admin = login("admin");
        String id = createdId(admin, "web");

        mvc.perform(admin.write(delete(url() + "/" + id))).andExpect(status().isNoContent());

        assertThat(removalEvents).containsExactly(true);
    }

    /** Puts a plain file where the stacks base directory belongs, so it cannot be created. */
    private void withoutBaseDirectory(ThrowingRunnable test) throws Exception {
        Path aside = BASE_DIR.resolveSibling(BASE_DIR.getFileName() + ".aside");
        Files.move(BASE_DIR, aside);
        try {
            Files.writeString(BASE_DIR, "not a directory");
            test.run();
        } finally {
            Files.deleteIfExists(BASE_DIR);
            Files.move(aside, BASE_DIR);
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private void assertFails(MockHttpServletRequestBuilder request) throws Exception {
        try {
            assertThat(mvc.perform(request).andReturn().getResponse().getStatus()).isGreaterThanOrEqualTo(400);
        } catch (jakarta.servlet.ServletException expected) {
            // an unhandled file system error
        }
    }

    @Test
    void aFailingDirectoryCheckLeavesNoRecordOfAFileDeployment() throws Exception {
        Login admin = login("admin");

        withoutBaseDirectory(() -> assertFails(admin.write(post(url())).contentType(APPLICATION_JSON)
                .content(createJson("web", YAML, ENV))));

        assertThat(deploymentRows()).isZero();
        createdId(admin, "web");
    }

    @Test
    void aFailingDirectoryCheckLeavesNoRecordOfAGitDeployment() throws Exception {
        Login admin = login("admin");

        withoutBaseDirectory(() -> assertFails(admin.write(post(url())).contentType(APPLICATION_JSON)
                .content("{\"name\":\"web\",\"source\":\"GIT\",\"repoUrl\":\"https://example.invalid/r.git\","
                        + "\"ref\":\"main\",\"composePath\":\"compose.yaml\"}")));

        assertThat(deploymentRows()).isZero();
    }

    @Test
    void deleteWorksWhenThereIsNoStacksDirectoryAtAll() throws Exception {
        Login operator = login("operator");
        String id = createdId(login("admin"), "web");
        when(execution.executeProject(eq("web"), eq(ComposeCommand.DOWN), any(), any()))
                .thenReturn(new ComposeProcessResult(0, false, List.of()));

        withoutBaseDirectory(() -> mvc.perform(operator.write(delete(url() + "/" + id)))
                .andExpect(status().isNoContent()));

        assertThat(deploymentRows()).isZero();
    }
}
