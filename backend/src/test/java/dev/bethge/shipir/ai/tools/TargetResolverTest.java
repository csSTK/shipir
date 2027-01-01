package dev.bethge.shipir.ai.tools;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.common.exception.CodedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Names on the Confirm card come from the feature services as the signed-in user, not from the model (shipr-sdai.44).
 * Needs no docker compose: the rows are inserted directly.
 */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class TargetResolverTest {

    @Autowired TargetResolver resolver;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;

    UUID hostId;
    UUID deploymentId;
    UUID versionId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM notification_webhooks");
        jdbc.update("DELETE FROM git_credentials");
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
        jdbc.update("INSERT INTO deployment_versions (deployment_id, yaml_content, created_by) "
                + "SELECT ?, 'services: {}', id FROM users WHERE username = 'admin'", deploymentId);
        versionId = jdbc.queryForObject("SELECT id FROM deployment_versions WHERE deployment_id = ?", UUID.class, deploymentId);
        jdbc.update("UPDATE deployments SET current_version_id = ? WHERE id = ?", versionId, deploymentId);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void actAs(Role role) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                role.name().toLowerCase(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role.name()))));
    }

    private Map<String, Object> ids() {
        return Map.of("hostId", hostId.toString(), "deploymentId", deploymentId.toString());
    }

    @Test
    void deploymentTargetsAreNamedFromTheDatabase() {
        actAs(Role.OPERATOR);

        assertThat(resolver.deployment(ids())).containsExactly(Map.entry("host", "Production"), Map.entry("deployment", "shop"));
    }

    @Test
    void unknownDeploymentIsRejectedWithItsCode() {
        actAs(Role.OPERATOR);
        Map<String, Object> args = Map.of("hostId", hostId.toString(), "deploymentId", UUID.randomUUID().toString());

        assertThatThrownBy(() -> resolver.deployment(args)).isInstanceOf(CodedException.class)
                .extracting(e -> ((CodedException) e).code()).isEqualTo("DEPLOYMENT_NOT_FOUND");
    }

    @Test
    void environmentTheUserCannotSeeIsRejected() {
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, host, port, owner_user_id) "
                + "SELECT 'Secret host', 'TCP', 'docker.invalid', 2376, id FROM users WHERE username = 'admin'");
        UUID hidden = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'Secret host'", UUID.class);
        actAs(Role.OPERATOR);

        assertThatThrownBy(() -> resolver.host(Map.of("hostId", hidden.toString()))).isInstanceOf(ToolArgumentException.class);
        assertThat(resolver.host(Map.of("hostId", hostId.toString()))).containsEntry("host", "Production");
    }

    @Test
    void versionMustBelongToTheDeployment() {
        actAs(Role.OPERATOR);
        Map<String, Object> ok = Map.of("hostId", hostId.toString(), "deploymentId", deploymentId.toString(),
                "versionId", versionId.toString());
        Map<String, Object> unknown = Map.of("hostId", hostId.toString(), "deploymentId", deploymentId.toString(),
                "versionId", UUID.randomUUID().toString());

        assertThat(resolver.version(ok)).containsKeys("host", "deployment", "version");
        assertThatThrownBy(() -> resolver.version(unknown)).isInstanceOf(ToolArgumentException.class);
    }

    @Test
    void variablesListKeyNamesNeverValues() {
        Map<String, String> base = Map.of("deployment", "shop");

        Map<String, String> withEnv = TargetResolver.withVariables(Map.of("env", "API_TOKEN=hunter22\nDEBUG=1\n"), base);

        assertThat(withEnv).containsEntry("variables", "API_TOKEN, DEBUG").containsEntry("deployment", "shop");
        assertThat(withEnv.values()).noneMatch(v -> v.contains("hunter22"));
        assertThat(TargetResolver.withVariables(Map.of(), base)).isEqualTo(base);
    }

    @Test
    void variableNamesAreBoundedInCountAndLength() {
        StringBuilder env = new StringBuilder("L".repeat(200) + "=x\n");
        for (int i = 0; i < 100; i++) {
            env.append("K").append(i).append("=v\n");
        }

        String shown = TargetResolver.withVariables(Map.of("env", env.toString()), Map.of()).get("variables");

        assertThat(shown).doesNotContain("L".repeat(65)).contains("(+71)").doesNotContain("K99");
    }

    @Test
    void webhookAndCredentialAreNamedOrRejected() {
        jdbc.update("INSERT INTO notification_webhooks (name, url_encrypted, url_hint, event_types, created_by) "
                        + "SELECT 'ops-hook', ?, 'https://hooks.example', ARRAY['HOST_DOWN'], id FROM users WHERE username = 'admin'",
                "SECRET-URL".getBytes(StandardCharsets.UTF_8));
        UUID hook = jdbc.queryForObject("SELECT id FROM notification_webhooks", UUID.class);
        jdbc.update("INSERT INTO git_credentials (name, username, token_ciphertext, token_hint, created_by) "
                + "SELECT 'deploy-key', 'bob', ?, '...1234', id FROM users WHERE username = 'admin'", new byte[]{1, 2, 3});
        UUID cred = jdbc.queryForObject("SELECT id FROM git_credentials", UUID.class);
        actAs(Role.ADMIN);

        assertThat(resolver.webhook(Map.of("webhookId", hook.toString()))).containsEntry("webhook", "ops-hook");
        assertThat(resolver.credential(Map.of("credentialId", cred.toString()))).containsEntry("credential", "deploy-key");
        assertThatThrownBy(() -> resolver.webhook(Map.of("webhookId", UUID.randomUUID().toString())))
                .isInstanceOf(ToolArgumentException.class);
        assertThatThrownBy(() -> resolver.credential(Map.of("credentialId", UUID.randomUUID().toString())))
                .isInstanceOf(ToolArgumentException.class);
    }
}
