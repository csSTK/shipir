package dev.bethge.shipir.notification;

import dev.bethge.shipir.PostgresTestConfiguration;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** The system-managed lookup of a non-ADMIN's notification read costs the same number of deployment queries for 1 or 5 hosts. */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.session_factory.statement_inspector="
        + "dev.bethge.shipir.notification.NotificationQueryCountTest$DeploymentSelectCounter")
@Import(PostgresTestConfiguration.class)
class NotificationQueryCountTest {

    @Autowired
    NotificationService service;
    @Autowired
    JdbcTemplate jdbc;

    public static class DeploymentSelectCounter implements StatementInspector {
        static final AtomicLong COUNT = new AtomicLong();

        @Override
        public String inspect(String sql) {
            if (sql.toLowerCase(Locale.ROOT).contains("from deployments")) {
                COUNT.incrementAndGet();
            }
            return sql;
        }
    }

    private long deploymentSelectsWithHosts(int hosts) {
        jdbc.update("DELETE FROM permissions");
        jdbc.update("DELETE FROM docker_hosts");
        jdbc.update("DELETE FROM users WHERE username = 'qc-viewer'");
        UUID admin = jdbc.queryForObject("SELECT id FROM users WHERE username = 'admin'", UUID.class);
        UUID user = jdbc.queryForObject("INSERT INTO users (username, password_hash, role, password_changed_at) "
                + "VALUES ('qc-viewer', 'x', 'VIEWER', now()) RETURNING id", UUID.class);
        for (int i = 0; i < hosts; i++) {
            UUID host = jdbc.queryForObject("INSERT INTO docker_hosts (name, connection_type, host, port, owner_user_id) "
                    + "VALUES (?, 'TCP', 'docker.local', 2375, ?) RETURNING id", UUID.class, "h" + i, admin);
            jdbc.update("INSERT INTO permissions (user_id, host_id, level) VALUES (?, ?, 'VIEW')", user, host);
        }
        DeploymentSelectCounter.COUNT.set(0);
        service.unreadCount(user);
        return DeploymentSelectCounter.COUNT.get();
    }

    @Test
    void deploymentQueriesDoNotGrowWithTheNumberOfHosts() {
        long one = deploymentSelectsWithHosts(1);
        long five = deploymentSelectsWithHosts(5);
        jdbc.update("DELETE FROM permissions");
        jdbc.update("DELETE FROM docker_hosts");
        jdbc.update("DELETE FROM users WHERE username = 'qc-viewer'");
        assertThat(five).isEqualTo(one);
    }
}
