package dev.bethge.shipir.compose;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.compose.dto.DeploymentCreateRequest;
import dev.bethge.shipir.git.GitCheckout;
import dev.bethge.shipir.git.GitRepositoryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Real {@code docker compose}: deploy, Git redeploy and rollback rebuild services with {@code build:}. */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class DeploymentRealBuildTest {

    static final Path BASE_DIR = baseDir();
    private static final String BASE_IMAGE = "busybox:1.36";
    private static final String DOCKERFILE = "FROM " + BASE_IMAGE + "\nCOPY content.txt /content.txt\n";
    private static final String YAML = """
            services:
              web:
                build: .
                command: sleep 300
                stop_grace_period: 1s
              side:
                image: %s
                command: sleep 300
                stop_grace_period: 1s
            """.formatted(BASE_IMAGE);
    private static final String FIRST = "a".repeat(40);
    private static final String SECOND = "b".repeat(40);
    private static final String BROKEN = "c".repeat(40);

    private static Path baseDir() {
        try {
            return Files.createTempDirectory("shipir-deployments-build-");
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
    @Autowired
    dev.bethge.shipir.compose.file.ComposeFileRepository files;
    @MockitoBean
    GitRepositoryService git;

    private UUID hostId;
    private String name;
    private volatile String head = FIRST;
    private final Set<String> builtImages = new LinkedHashSet<>();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "No Docker daemon available");
        Assumptions.assumeTrue(exitCode("docker", "compose", "version") == 0, "docker compose CLI not available");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM deployments");
        jdbc.update("DELETE FROM docker_hosts");
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, owner_user_id) "
                + "SELECT 'Build host', 'LOCAL', id FROM users WHERE username = 'admin'");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts", UUID.class);
        name = "shipir-build-" + UUID.randomUUID().toString().substring(0, 8);
        when(git.sync(any(), any(), any(), any(), any())).thenAnswer(inv -> checkout(inv.getArgument(0), head));
        when(git.ensureCommit(any(), any(), any(), any(), any()))
                .thenAnswer(inv -> checkout(inv.getArgument(0), inv.getArgument(2)));
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (name == null) {
            return;
        }
        for (String id : output("docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + name)
                .split("\\s+")) {
            if (!id.isBlank()) {
                output("docker", "rm", "-f", id);
            }
        }
        output("docker", "network", "rm", name + "_default");
        for (String service : new String[]{"web", "base", "dep"}) {
            output("docker", "image", "rm", "-f", name + "-" + service);
        }
        for (String image : builtImages) {
            output("docker", "image", "rm", "-f", image);
        }
    }

    /** The checkout of a fake remote: per commit only the copied file (or, for {@code BROKEN}, the Dockerfile) differs. */
    private static GitCheckout checkout(Path repoDir, String commit) throws IOException {
        Path app = Files.createDirectories(repoDir.resolve("app"));
        Files.writeString(app.resolve("compose.yaml"), YAML);
        Files.writeString(app.resolve("Dockerfile"), commit.equals(BROKEN) ? DOCKERFILE + "RUN false\n" : DOCKERFILE);
        Files.writeString(app.resolve("content.txt"), commit);
        return new GitCheckout(commit, YAML);
    }

    @Test
    void gitRedeployAndRollbackRebuildAndAFailedBuildLeavesTheContainersAlone() throws Exception {
        UUID id = SystemScope.call(() -> deployments.create(hostId, new DeploymentCreateRequest(name, null, null,
                DeploymentSource.GIT, "https://example.com/r.git", "main", "app/compose.yaml", null), "admin")).id();

        SystemScope.call(() -> runs.deploy(hostId, id, "admin"));
        awaitResult("DEPLOYMENT_DEPLOY_RESULT", "SUCCESS");
        assertThat(content()).isEqualTo(FIRST);
        String firstImage = builtImage();
        String side = containerId("side");

        head = SECOND;
        SystemScope.call(() -> runs.autoUpdate(id));
        awaitResult("DEPLOYMENT_AUTO_UPDATE_RESULT", "SUCCESS");
        assertThat(content()).isEqualTo(SECOND);
        assertThat(builtImage()).isNotEqualTo(firstImage);
        assertThat(containerId("side")).as("a service without build: is left as before").isEqualTo(side);
        String web = containerId("web");

        head = BROKEN;
        jdbc.update("DELETE FROM audit_log");
        SystemScope.call(() -> runs.autoUpdate(id));
        awaitResult("DEPLOYMENT_AUTO_UPDATE_RESULT", "FAILURE");
        assertThat(jdbc.queryForObject("SELECT details->>'failedStep' FROM audit_log "
                + "WHERE action = 'DEPLOYMENT_AUTO_UPDATE_RESULT'", String.class)).isEqualTo("BUILD");
        assertThat(jdbc.queryForObject("SELECT status FROM deployments WHERE id = ?", String.class, id))
                .isEqualTo("ERROR");
        assertThat(containerId("web")).isEqualTo(web);
        assertThat(content()).isEqualTo(SECOND);

        UUID firstVersion = jdbc.queryForObject("SELECT id FROM deployment_versions WHERE deployment_id = ? "
                + "AND commit_sha = ? AND deploy_succeeded_at IS NOT NULL ORDER BY created_at LIMIT 1", UUID.class, id, FIRST);
        SystemScope.call(() -> runs.rollback(hostId, id, firstVersion, "admin"));
        awaitResult("DEPLOYMENT_ROLLBACK_RESULT", "SUCCESS");
        assertThat(content()).isEqualTo(FIRST);
    }

    /** A file pasted without the sources of one service, next to services that are built (one of them needed by another). */
    @Test
    void aServiceWithImageAndMissingSourcesIsPulledWhileTheOthersAreBuilt() throws Exception {
        String yaml = """
                services:
                  web:
                    build:
                      context: .
                      additional_contexts:
                        base: service:base
                    command: sleep 300
                    stop_grace_period: 1s
                    depends_on: [dep]
                  base:
                    build: ./base
                    command: sleep 300
                    stop_grace_period: 1s
                  dep:
                    build: ./base
                    command: sleep 300
                    stop_grace_period: 1s
                  pasted:
                    image: %s
                    build: ./missing
                    command: sleep 300
                    stop_grace_period: 1s
                """.formatted(BASE_IMAGE);
        UUID id = SystemScope.call(() -> deployments.create(hostId,
                new DeploymentCreateRequest(name, yaml, null), "admin")).id();
        Path dir = files.deploymentDir(hostId, name);
        Files.createDirectories(dir.resolve("base"));
        Files.writeString(dir.resolve("base/Dockerfile"), DOCKERFILE);
        Files.writeString(dir.resolve("base/content.txt"), "from base");
        Files.writeString(dir.resolve("Dockerfile"), "FROM base\nCOPY content.txt /content.txt\n");
        Files.writeString(dir.resolve("content.txt"), "from web");

        SystemScope.call(() -> runs.deploy(hostId, id, "admin"));
        awaitResult("DEPLOYMENT_DEPLOY_RESULT", "SUCCESS");

        assertThat(content()).isEqualTo("from web");
        assertThat(output("docker", "inspect", containerId("pasted"), "--format", "{{.Config.Image}}").trim())
                .isEqualTo(BASE_IMAGE);
        for (String service : new String[]{"base", "dep"}) {
            assertThat(containerId(service)).isNotEmpty();
            builtImages.add(output("docker", "image", "inspect", name + "-" + service, "--format", "{{.Id}}").trim());
        }
        builtImage();
    }

    @Test
    void imageRollbackUsesThePinnedImageWithoutBuildingOrRetagging() throws Exception {
        String yaml = YAML.replace("    build: .\n", "    build: .\n    pull_policy: build\n");
        UUID id = SystemScope.call(() -> deployments.create(hostId,
                new DeploymentCreateRequest(name, yaml, null), "admin")).id();
        Path dir = files.deploymentDir(hostId, name);
        Files.writeString(dir.resolve("Dockerfile"), DOCKERFILE);
        Files.writeString(dir.resolve("content.txt"), "built");
        SystemScope.call(() -> runs.deploy(hostId, id, "admin"));
        awaitResult("DEPLOYMENT_DEPLOY_RESULT", "SUCCESS");
        String built = builtImage();
        String digest = output("docker", "image", "inspect", BASE_IMAGE, "--format", "{{index .RepoDigests 0}}").trim();

        assertThat(runs.rollbackImages(id, Map.of("web", digest))).isTrue();

        assertThat(output("docker", "inspect", containerId("web"), "--format", "{{.Config.Image}}").trim()).isEqualTo(digest);
        assertThat(builtImage()).isEqualTo(built);
    }

    private void awaitResult(String action, String outcome) {
        await().atMost(3, TimeUnit.MINUTES).pollInterval(500, TimeUnit.MILLISECONDS).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = ?", Integer.class, action) > 0);
        assertThat(jdbc.queryForObject("SELECT outcome FROM audit_log WHERE action = ?", String.class, action))
                .isEqualTo(outcome);
    }

    /** The image the service tag points to now; remembered so it is removed even after a rebuild untags it. */
    private String builtImage() throws Exception {
        String image = output("docker", "image", "inspect", name + "-web", "--format", "{{.Id}}").trim();
        assertThat(image).startsWith("sha256:");
        builtImages.add(image);
        return image;
    }

    private String containerId(String service) throws Exception {
        return output("docker", "ps", "-q", "--filter", "label=com.docker.compose.project=" + name,
                "--filter", "label=com.docker.compose.service=" + service).trim();
    }

    private String content() throws Exception {
        return output("docker", "exec", containerId("web"), "cat", "/content.txt").trim();
    }

    private static int exitCode(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor();
    }

    private static String output(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }
}
