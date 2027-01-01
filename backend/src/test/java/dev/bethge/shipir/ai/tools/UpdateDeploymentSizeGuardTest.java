package dev.bethge.shipir.ai.tools;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * shipr-sdai.91: a tool result is cut at {@code shipir.ai.tools.max-result-chars}, so the model cannot read a larger
 * Compose file from get_managed_deployment. update_deployment replaces the whole file, so it is refused (no Confirm
 * card) when the current file is larger than what the model could have read. Needs no docker compose: rows are
 * inserted directly and the proposal stops before anything runs.
 */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class UpdateDeploymentSizeGuardTest {

    static final UUID SESSION = UUID.randomUUID();

    @Autowired AiToolRegistry registry;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper mapper;

    UUID hostId;
    UUID deploymentId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM deployments");
        jdbc.update("DELETE FROM docker_hosts");
        for (Role role : Role.values()) {
            String name = role.name().toLowerCase();
            User u = users.findByUsername(name).orElseGet(() -> new User(name, "x", role));
            u.changePasswordHash(encoder.encode("irrelevant-Passw0rd-for-tools!"), Instant.now());
            users.save(u);
        }
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, owner_user_id) "
                + "SELECT 'Production', 'LOCAL', id FROM users WHERE username = 'admin'");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'Production'", UUID.class);
        jdbc.update("INSERT INTO permissions (user_id, host_id, level) SELECT id, ?, 'OPERATE' FROM users WHERE username = 'operator'", hostId);
        jdbc.update("INSERT INTO deployments (name, host_id, compose_file_path, created_by) "
                + "SELECT 'shop', ?, 'shop/compose.yaml', id FROM users WHERE username = 'admin'", hostId);
        deploymentId = jdbc.queryForObject("SELECT id FROM deployments WHERE name = 'shop'", UUID.class);
    }

    private void storeYaml(String yaml) {
        jdbc.update("INSERT INTO deployment_versions (deployment_id, yaml_content, created_by) "
                + "SELECT ?, ?, id FROM users WHERE username = 'admin'", deploymentId, yaml);
        UUID versionId = jdbc.queryForObject("SELECT id FROM deployment_versions WHERE deployment_id = ?", UUID.class, deploymentId);
        jdbc.update("UPDATE deployments SET current_version_id = ? WHERE id = ?", versionId, deploymentId);
    }

    private static String composeOfAbout(int chars) {
        StringBuilder yaml = new StringBuilder("services:\n");
        for (int i = 0; yaml.length() < chars; i++) {
            yaml.append("  svc").append(i).append(":\n    image: nginx:1.27\n");
        }
        return yaml.toString();
    }

    private ProposalResult proposeUpdate() {
        ToolContext ctx = new ToolContext(users.findByUsername("operator").orElseThrow().getId(), "operator", Role.OPERATOR);
        return registry.propose("update_deployment", mapper.writeValueAsString(Map.of("hostId", hostId.toString(),
                "deploymentId", deploymentId.toString(), "yaml", "services:\n  web:\n    image: nginx:1.28\n")), ctx, SESSION);
    }

    @Test
    void refusesUpdateWhenTheCurrentFileIsLargerThanTheModelCouldRead() {
        String big = composeOfAbout(10_000);
        assertThat(big.length()).isGreaterThan(AiToolProperties.DEFAULT_MAX_RESULT_CHARS);
        storeYaml(big);

        ProposalResult result = proposeUpdate();

        assertThat(result.accepted()).isFalse();
        assertThat(result.error().error()).isTrue();
        assertThat(result.error().content()).contains("INVALID_ARGUMENTS").contains("too large");
    }

    @Test
    void proposesUpdateForAFileBelowTheCap() {
        storeYaml(composeOfAbout(1_000));

        ProposalResult result = proposeUpdate();

        assertThat(result.accepted()).as(String.valueOf(result.error())).isTrue();
    }
}
