package dev.bethge.shipir.compose;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.compose.dto.DeploymentCreateRequest;
import dev.bethge.shipir.compose.dto.DeploymentDetailResponse;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * shipr-kqbc.100: real Compose (2.40) starts a {@code provider:} service's executable (as {@code <provider> compose metadata}) when it
 * loads the file, even for {@code down}. So stop and delete are ADMIN-only for such a stored file. The provider here is a script that
 * only writes a marker file in a temp directory; a network is the sole resource.
 */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class DeploymentProviderStopRealTest {

    static final Path BASE_DIR = tempDir("shipir-deployments-provider-");

    static Path tempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void stopAndDeleteOfAStoredProviderFileNeedAnAdminBecauseComposeRunsTheProvider(boolean viaAlias) throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "No Docker daemon available");
        Process version = new ProcessBuilder("docker", "compose", "version").redirectErrorStream(true).start();
        version.getInputStream().readAllBytes();
        Assumptions.assumeTrue(version.waitFor() == 0, "docker compose CLI not available");

        Path scriptDir = tempDir("shipir-provider-script-");
        Path marker = scriptDir.resolve("marker");
        Path script = scriptDir.resolve("provider.sh");
        Files.writeString(script, "#!/bin/sh\necho \"$@\" >> '" + marker + "'\necho '{\"type\":\"debug\",\"message\":\"x\"}'\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));

        jdbc.update("DELETE FROM docker_hosts");
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, owner_user_id) "
                + "SELECT 'Provider host', 'LOCAL', id FROM users WHERE username = 'admin'");
        UUID hostId = jdbc.queryForObject("SELECT id FROM docker_hosts", UUID.class);
        String name = (viaAlias ? "shipir-provalias-" : "shipir-prov-") + UUID.randomUUID().toString().substring(0, 8);
        // an ADMIN stored it (writes by others are refused); the network gives `down` something to remove
        String yaml = viaAlias
                ? "x-p: &p\n  type: " + script + "\nservices:\n  p:\n    provider: *p\n    networks: [n]\nnetworks:\n  n: {}\n"
                : "services:\n  p:\n    provider:\n      type: " + script + "\n    networks: [n]\nnetworks:\n  n: {}\n";
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        DeploymentDetailResponse deployment;
        try {
            deployment = deployments.create(hostId, new DeploymentCreateRequest(name, yaml, null), "admin");
        } finally {
            SecurityContextHolder.clearContext();
        }
        UUID deploymentId = deployment.id();
        Path dir = BASE_DIR.resolve(hostId.toString()).resolve(name);
        if (!Files.isDirectory(dir)) {
            dir = Files.walk(BASE_DIR).filter(p -> p.getFileName().toString().equals(name)).findFirst().orElseThrow();
        }
        try {
            Process up = new ProcessBuilder("docker", "compose", "-p", name, "up", "-d")
                    .directory(dir.toFile()).redirectErrorStream(true).start();
            up.getInputStream().readAllBytes();
            up.waitFor(); // the provider's own `up` is expected here; it only writes the marker
            Files.deleteIfExists(marker);

            // a non-ADMIN (here: the system scope, which is no ADMIN) is refused before compose loads the file
            assertThatThrownBy(() -> SystemScope.run(() -> runs.stop(hostId, deploymentId)))
                    .isInstanceOfSatisfying(DeploymentException.class, e -> assertThat(e.code()).isEqualTo("ADMIN_REQUIRED"));
            assertThatThrownBy(() -> SystemScope.run(() -> deployments.delete(hostId, deploymentId)))
                    .isInstanceOfSatisfying(DeploymentException.class, e -> assertThat(e.code()).isEqualTo("ADMIN_REQUIRED"));
            assertThat(marker).as("a refused stop/delete must not start the provider executable").doesNotExist();

            // an ADMIN may; this is why the guard exists: real compose asks the provider for its metadata even on down
            SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            try {
                runs.stop(hostId, deploymentId);
                deployments.delete(hostId, deploymentId);
            } finally {
                SecurityContextHolder.clearContext();
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM deployments WHERE id = ?", Integer.class, deploymentId))
                    .isZero();
        } finally {
            new ProcessBuilder("docker", "network", "rm", name + "_n").redirectErrorStream(true).start().waitFor();
        }
    }
}
