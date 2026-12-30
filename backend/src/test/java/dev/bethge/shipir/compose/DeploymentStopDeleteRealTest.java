package dev.bethge.shipir.compose;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.compose.dto.DeploymentCreateRequest;
import dev.bethge.shipir.compose.dto.DeploymentUpdateRequest;
import dev.bethge.shipir.compose.dto.ProfilesRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Real {@code docker compose}: stop and delete remove every container of the deployment's project, also those of services
 * that are no longer in the file or whose profile is no longer active; another project stays untouched.
 */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class DeploymentStopDeleteRealTest {

    static final Path BASE_DIR = baseDir();
    private static final String IMAGE = "busybox:1.36";
    private static final String SERVICE = "    image: " + IMAGE + "\n    command: sleep 300\n    stop_grace_period: 1s\n";

    private static Path baseDir() {
        try {
            return Files.createTempDirectory("shipir-deployments-stopdelete-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("shipir.stacks.base-dir", BASE_DIR::toString);
        registry.add("shipir.docker.local-socket", () -> DockerSupport.socket());
    }

    @Autowired
    DeploymentService deployments;
    @Autowired
    DeploymentRunService runs;
    @Autowired
    JdbcTemplate jdbc;

    private UUID hostId;
    private String name;
    private String otherProject;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "No Docker daemon available");
        Assumptions.assumeTrue(exitCode("docker", "compose", "version") == 0, "docker compose CLI not available");
        jdbc.update("DELETE FROM docker_hosts");
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, owner_user_id) "
                + "SELECT 'Real host', 'LOCAL', id FROM users WHERE username = 'admin'");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts", UUID.class);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        name = "shipir-sd-" + suffix;
        otherProject = "shipir-other-" + suffix;
        output("docker", "run", "-d", "--label", "com.docker.compose.project=" + otherProject,
                "--label", "com.docker.compose.service=web", IMAGE, "sleep", "300");
        assertThat(containers(otherProject)).hasSize(1);
    }

    @AfterEach
    void removeContainers() throws Exception {
        for (String project : java.util.Arrays.asList(name, otherProject)) {
            if (project == null) {
                continue;
            }
            for (String id : containers(project)) {
                output("docker", "rm", "-f", id);
            }
            output("docker", "network", "rm", project + "_default");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removesTheContainersOfAServiceThatADraftNoLongerHas(boolean delete) throws Exception {
        UUID id = create("services:\n  web:\n" + SERVICE + "  worker:\n" + SERVICE);
        deploy(id, 2);
        SystemScope.run(() -> deployments.update(hostId, id,
                new DeploymentUpdateRequest("services:\n  web:\n" + SERVICE, null), "admin"));

        stopOrDelete(id, delete);

        assertThat(containers(name)).isEmpty();
        assertThat(containers(otherProject)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removesTheContainersOfAServiceWhoseProfileWasCleared(boolean delete) throws Exception {
        UUID id = create("services:\n  web:\n" + SERVICE + "  debug:\n" + SERVICE + "    profiles: [debug]\n");
        SystemScope.run(() -> deployments.configureProfiles(hostId, id, new ProfilesRequest(List.of("debug"))));
        deploy(id, 2);
        SystemScope.run(() -> deployments.configureProfiles(hostId, id, new ProfilesRequest(List.of())));

        stopOrDelete(id, delete);

        assertThat(containers(name)).isEmpty();
        assertThat(containers(otherProject)).hasSize(1);
    }

    private UUID create(String yaml) {
        return SystemScope.call(() -> deployments.create(hostId, new DeploymentCreateRequest(name, yaml, null), "admin")).id();
    }

    private void deploy(UUID id, int expectedContainers) throws Exception {
        SystemScope.call(() -> runs.deploy(hostId, id, "admin"));
        await().atMost(3, TimeUnit.MINUTES).pollInterval(500, TimeUnit.MILLISECONDS).until(() ->
                "RUNNING".equals(jdbc.queryForObject("SELECT status FROM deployments WHERE id = ?", String.class, id)));
        assertThat(containers(name)).hasSize(expectedContainers);
    }

    /** Retried while the finished deploy run still holds the deployment lock. */
    private void stopOrDelete(UUID id, boolean delete) {
        await().atMost(1, TimeUnit.MINUTES).ignoreExceptionsMatching(e ->
                        e instanceof DeploymentException d && d.code().equals("DEPLOYMENT_IN_PROGRESS"))
                .untilAsserted(() -> SystemScope.run(() -> {
                    if (delete) {
                        deployments.delete(hostId, id);
                    } else {
                        runs.stop(hostId, id);
                    }
                }));
    }

    private static List<String> containers(String project) throws Exception {
        return output("docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + project)
                .lines().filter(l -> !l.isBlank()).toList();
    }

    private static int exitCode(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }

    /** Standard output only, so warnings are never read as container ids. */
    private static String output(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        return text;
    }
}
