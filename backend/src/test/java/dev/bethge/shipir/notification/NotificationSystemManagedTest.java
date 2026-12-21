package dev.bethge.shipir.notification;

import dev.bethge.shipir.compose.DeploymentRunFailedEvent;
import dev.bethge.shipir.compose.GitAutoUpdateFailedEvent;
import dev.bethge.shipir.compose.ImageAutoUpdateEvent;
import dev.bethge.shipir.compose.UptimeStateChangedEvent;
import dev.bethge.shipir.host.ContainerProblemEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Notifications about a system-managed deployment (the managed proxy) are ADMIN-only, for every type, in the rows
 * created, in list/unread/mark-read (also for rows stored before the rule) and after a role change.
 */
class NotificationSystemManagedTest extends NotificationTestBase {

    private static final Instant T = Instant.parse("2026-12-21T10:00:00Z");

    @Autowired
    ApplicationEventPublisher publisher;

    private UUID proxy;
    private UUID web;

    @BeforeEach
    void deployments() {
        jdbc.update("DELETE FROM permissions");
        for (String name : new String[]{"operator", "viewer"}) {
            jdbc.update("INSERT INTO permissions (user_id, host_id, level) VALUES (?, ?, 'VIEW')", userId(name), visibleHost);
        }
        proxy = jdbc.queryForObject("INSERT INTO deployments (name, host_id, compose_file_path, created_by, "
                + "system_managed) SELECT 'shipir-proxy', ?, 'x', id, true FROM users WHERE username = 'admin' "
                + "RETURNING id", UUID.class, visibleHost);
        web = jdbc.queryForObject("INSERT INTO deployments (name, host_id, compose_file_path, created_by) "
                + "SELECT 'web', ?, 'x', id FROM users WHERE username = 'admin' RETURNING id", UUID.class, visibleHost);
    }

    private List<String> recipients(String type) {
        return jdbc.queryForList("SELECT u.username FROM notifications n JOIN users u ON u.id = n.user_id "
                + "WHERE n.type = ? ORDER BY u.username", String.class, type);
    }

    private void crash(UUID deploymentId, String name) {
        publisher.publishEvent(new ContainerProblemEvent(ContainerProblemEvent.Kind.CRASHED, visibleHost, "notif-host",
                "abc", name + "-1", deploymentId, name, 1, T));
    }

    @Test
    void proxyContainerCrashAndUnhealthyReachOnlyAdmins() {
        crash(proxy, "shipir-proxy");
        publisher.publishEvent(new ContainerProblemEvent(ContainerProblemEvent.Kind.UNHEALTHY, visibleHost,
                "notif-host", "abc", "p-1", proxy, "shipir-proxy", null, T));
        assertThat(recipients("CONTAINER_CRASHED")).containsExactly("admin");
        assertThat(recipients("CONTAINER_UNHEALTHY")).containsExactly("admin");
    }

    @Test
    void normalDeploymentCrashStillReachesHostGrantUsers() {
        crash(web, "web");
        assertThat(recipients("CONTAINER_CRASHED")).containsExactly("admin", "operator", "viewer");
    }

    @Test
    void containerOutsideAnyDeploymentStillReachesHostGrantUsers() {
        crash(null, "loose");
        assertThat(recipients("CONTAINER_CRASHED")).containsExactly("admin", "operator", "viewer");
    }

    @Test
    void everyTypeAboutTheProxyReachesOnlyAdmins() {
        publisher.publishEvent(new DeploymentRunFailedEvent(visibleHost, "notif-host", proxy, "shipir-proxy", "UP", 1,
                false, null, T));
        publisher.publishEvent(new GitAutoUpdateFailedEvent(visibleHost, "notif-host", proxy, "shipir-proxy", "AUTH", T));
        publisher.publishEvent(new ImageAutoUpdateEvent(visibleHost, "notif-host", proxy, "shipir-proxy", true, null, T));
        publisher.publishEvent(new ImageAutoUpdateEvent(visibleHost, "notif-host", proxy, "shipir-proxy", false,
                "PULL_FAILED", T));
        publisher.publishEvent(new UptimeStateChangedEvent(visibleHost, "notif-host", proxy, "shipir-proxy", "c", true,
                "HTTP_500", T));
        publisher.publishEvent(new UptimeStateChangedEvent(visibleHost, "notif-host", proxy, "shipir-proxy", "c", false,
                null, T));
        assertThat(jdbc.queryForList("SELECT DISTINCT u.username FROM notifications n JOIN users u ON u.id = n.user_id",
                String.class)).containsExactly("admin");
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT type) FROM notifications", Integer.class)).isEqualTo(6);
    }

    @Test
    void normalDeploymentNotificationsOfEveryTypeStillReachHostGrantUsers() {
        publisher.publishEvent(new DeploymentRunFailedEvent(visibleHost, "notif-host", web, "web", "UP", 1, false, null, T));
        publisher.publishEvent(new UptimeStateChangedEvent(visibleHost, "notif-host", web, "web", "c", true, "X", T));
        assertThat(recipients("DEPLOYMENT_FAILED")).containsExactly("admin", "operator", "viewer");
        assertThat(recipients("UPTIME_DOWN")).containsExactly("admin", "operator", "viewer");
    }

    private void storedRows(String username) {
        for (String type : new String[]{"CONTAINER_CRASHED", "DEPLOYMENT_FAILED", "VULNERABILITIES_FOUND"}) {
            jdbc.update("INSERT INTO notifications (id, user_id, type, host_id, host_name, deployment_id, "
                            + "deployment_name, message, created_at) VALUES (?, ?, ?, ?, 'h', ?, 'shipir-proxy', 'm', now())",
                    UUID.randomUUID(), userId(username), type, visibleHost, proxy);
        }
        jdbc.update("INSERT INTO notifications (id, user_id, type, host_id, host_name, deployment_id, deployment_name, "
                        + "message, created_at) VALUES (?, ?, 'DEPLOYMENT_FAILED', ?, 'h', ?, 'web', 'm', now())",
                UUID.randomUUID(), userId(username), visibleHost, web);
    }

    @Test
    void rowsStoredBeforeTheRuleAreHiddenFromListUnreadCountAndMarkRead() throws Exception {
        storedRows("operator");
        UUID hidden = jdbc.queryForObject("SELECT id FROM notifications WHERE type = 'CONTAINER_CRASHED'", UUID.class);
        Login l = login("operator");
        mvc.perform(get("/api/notifications").session(l.session()))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].deploymentId").value(web.toString()));
        mvc.perform(get("/api/notifications/unread-count").session(l.session()))
                .andExpect(jsonPath("$.count").value(1));
        mvc.perform(l.write(post("/api/notifications/{id}/read", hidden))).andExpect(status().isNotFound());
        mvc.perform(l.write(post("/api/notifications/read-all"))).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE read_at IS NULL", Integer.class))
                .isEqualTo(3);
    }

    @Test
    void adminSeesProxyRows() throws Exception {
        storedRows("admin");
        mvc.perform(get("/api/notifications").session(login("admin").session()))
                .andExpect(jsonPath("$.totalElements").value(4));
    }

    @Test
    void userDemotedFromAdminNoLongerSeesProxyRowsTheyReceivedAsAdmin() throws Exception {
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE username = 'operator'");
        storedRows("operator");
        jdbc.update("UPDATE users SET role = 'OPERATOR' WHERE username = 'operator'");
        mvc.perform(get("/api/notifications/unread-count").session(login("operator").session()))
                .andExpect(jsonPath("$.count").value(1));
    }

    @Test
    void deploymentGrantOnTheProxyDoesNotRevealItsRows() throws Exception {
        jdbc.update("DELETE FROM permissions WHERE user_id = ?", userId("viewer"));
        jdbc.update("INSERT INTO permissions (user_id, deployment_id, level) VALUES (?, ?, 'VIEW')", userId("viewer"), proxy);
        storedRows("viewer");
        mvc.perform(get("/api/notifications/unread-count").session(login("viewer").session()))
                .andExpect(jsonPath("$.count").value(0));
    }

    private void insertRow(String username, UUID deploymentId, String deploymentName) {
        jdbc.update("INSERT INTO notifications (id, user_id, type, host_id, host_name, deployment_id, deployment_name, "
                        + "message, created_at) VALUES (?, ?, 'CONTAINER_CRASHED', ?, 'h', ?, ?, 'm', now())",
                UUID.randomUUID(), userId(username), visibleHost, deploymentId, deploymentName);
    }

    @Test
    void proxyRowsStayHiddenAfterTheProxyDeploymentIsDeleted() throws Exception {
        insertRow("operator", proxy, "shipir-proxy");
        UUID ordinary = jdbc.queryForObject("INSERT INTO deployments (name, host_id, compose_file_path, created_by) "
                + "SELECT 'gone', ?, 'x', id FROM users WHERE username = 'admin' RETURNING id", UUID.class, visibleHost);
        insertRow("operator", ordinary, "gone");
        insertRow("operator", null, null);
        jdbc.update("DELETE FROM deployments WHERE id IN (?, ?)", proxy, ordinary); // ON DELETE SET NULL on the rows
        UUID proxyRow = jdbc.queryForObject("SELECT id FROM notifications WHERE deployment_name = 'shipir-proxy'", UUID.class);
        Login l = login("operator");
        mvc.perform(get("/api/notifications").session(l.session())).andExpect(jsonPath("$.totalElements").value(2));
        mvc.perform(get("/api/notifications/unread-count").session(l.session())).andExpect(jsonPath("$.count").value(2));
        mvc.perform(l.write(post("/api/notifications/{id}/read", proxyRow))).andExpect(status().isNotFound());
        mvc.perform(l.write(post("/api/notifications/read-all"))).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT read_at IS NULL FROM notifications WHERE id = ?", Boolean.class, proxyRow)).isTrue();
        insertRow("admin", null, "shipir-proxy");
        mvc.perform(get("/api/notifications").session(login("admin").session())).andExpect(jsonPath("$.totalElements").value(1));
    }
}
