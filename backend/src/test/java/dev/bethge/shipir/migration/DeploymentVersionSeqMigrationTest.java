package dev.bethge.shipir.migration;

import dev.bethge.shipir.TestDatabase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V49 numbers deployment versions. Uses its own throwaway database because it must stop at V48, insert rows and only
 * then apply V49.
 */
class DeploymentVersionSeqMigrationTest {

    static TestDatabase postgres = TestDatabase.create();
    static JdbcTemplate jdbc;

    static UUID user;
    static UUID deployment;

    @BeforeAll
    static void migrateToV48InsertVersionsThenApplyTheRest() {
        postgres.start();
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("48").load().migrate();

        user = jdbc.queryForObject("""
                INSERT INTO users (username, password_hash, role) VALUES ('alice', 'x', 'ADMIN') RETURNING id
                """, UUID.class);
        UUID host = jdbc.queryForObject("""
                INSERT INTO docker_hosts (name, connection_type, owner_user_id) VALUES ('local', 'LOCAL', ?) RETURNING id
                """, UUID.class, user);
        deployment = jdbc.queryForObject("""
                INSERT INTO deployments (name, host_id, compose_file_path, created_by, status)
                VALUES ('web', ?, 'web/compose.yaml', ?, 'RUNNING') RETURNING id
                """, UUID.class, host, user);
        // inserted out of chronological order
        insert("third", "2026-03-03T10:00:00Z");
        insert("first", "2026-03-01T10:00:00Z");
        insert("second", "2026-03-02T10:00:00Z");

        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    private static void insert(String yaml, String createdAt) {
        jdbc.update("INSERT INTO deployment_versions (deployment_id, yaml_content, created_by, created_at) "
                + "VALUES (?, ?, ?, ?::timestamptz)", deployment, yaml, user, createdAt);
    }

    @Test
    void existingRowsAreNumberedByCreationTimeAndNewRowsContinueAfterThem() {
        insert("fourth", "2020-01-01T00:00:00Z");

        List<String> numbered = jdbc.queryForList(
                "SELECT seq || ':' || yaml_content FROM deployment_versions ORDER BY seq", String.class);
        assertThat(numbered).containsExactly("1:first", "2:second", "3:third", "4:fourth");
    }

    @Test
    void theIndexServesVersionsOfADeploymentNewestFirst() {
        assertThat(jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_deployment_versions_deployment_id'", String.class))
                .endsWith("(deployment_id, seq DESC)");
    }
}
