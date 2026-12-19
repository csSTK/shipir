package dev.bethge.shipir.proxy;

import dev.bethge.shipir.TestDatabase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V48 adds the container id columns and proxy_routes.deployment_id. Uses its own throwaway database: it stops at V47,
 * inserts a proxy and a route, then applies V48, so the existing rows must get NULL.
 */
class ProxyContainerIdsMigrationTest {

    static TestDatabase postgres = TestDatabase.create();
    static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateToV47InsertProxyRowsThenApplyV48() {
        postgres.start();
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("47").load().migrate();

        UUID owner = jdbc.queryForObject(
                "INSERT INTO users (username, password_hash, role) VALUES ('admin', 'x', 'ADMIN') RETURNING id", UUID.class);
        UUID host = jdbc.queryForObject(
                "INSERT INTO docker_hosts (name, connection_type, owner_user_id) VALUES ('h', 'LOCAL', ?) RETURNING id",
                UUID.class, owner);
        UUID deployment = jdbc.queryForObject("INSERT INTO deployments (name, host_id, compose_file_path, created_by) "
                + "VALUES ('proxy', ?, 'x', ?) RETURNING id", UUID.class, host, owner);
        jdbc.update("INSERT INTO proxy_instances (host_id, deployment_id, type, default_cert_mode) "
                + "VALUES (?, ?, 'TRAEFIK', 'ACME_HTTP')", host, deployment);
        jdbc.update("INSERT INTO proxy_routes (host_id, hostname, container_name, target_port, cert_mode) "
                + "VALUES (?, 'app.example.com', 'web', 80, 'ACME_HTTP')", host);

        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    @Test
    void existingProxyRowsGetNullContainerIds() {
        assertThat(jdbc.queryForObject("SELECT container_id FROM proxy_instances", String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT container_id FROM proxy_routes", String.class)).isNull();
    }

    @Test
    void existingRoutesGetNullDeploymentId() {
        assertThat(jdbc.queryForObject("SELECT deployment_id FROM proxy_routes", UUID.class)).isNull();
    }

    @Test
    void containerIdColumnsAreNullableVarchar64() {
        for (String table : new String[]{"proxy_instances", "proxy_routes"}) {
            Map<String, Object> column = jdbc.queryForMap("""
                    SELECT data_type, character_maximum_length, is_nullable FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = ? AND column_name = 'container_id'
                    """, table);
            assertThat(column).containsEntry("data_type", "character varying")
                    .containsEntry("character_maximum_length", 64)
                    .containsEntry("is_nullable", "YES");
        }
    }
}
