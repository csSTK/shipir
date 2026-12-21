package dev.bethge.shipir.notification;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.bethge.shipir.host.ManagedDeploymentLookup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** If the system-managed lookup fails, a non-ADMIN sees nothing (fail closed) and the cause is logged, once per outage. */
class NotificationLookupFailureTest extends NotificationTestBase {

    @MockitoBean
    ManagedDeploymentLookup managed;

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Logger logger;

    @BeforeEach
    void capture() {
        logger = (Logger) LoggerFactory.getLogger(NotificationService.class);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void release() {
        logger.detachAppender(appender);
    }

    @Test
    void failedLookupHidesEverythingFromNonAdminsAndWarnsOncePerOutage() throws Exception {
        insertNotification("operator", "HOST_DOWN", false, Instant.now());
        when(managed.systemManagedDeploymentIds(any(Collection.class))).thenThrow(new IllegalStateException("db down"));
        Login l = login("operator");
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/api/notifications/unread-count").session(l.session())).andExpect(jsonPath("$.count").value(0));
        }
        assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage()).contains(visibleHost.toString());
        // recovery: sees the host again, and a new outage warns again
        when(managed.systemManagedDeploymentIds(any(Collection.class))).thenReturn(java.util.Set.of());
        mvc.perform(get("/api/notifications/unread-count").session(l.session())).andExpect(jsonPath("$.count").value(1));
        when(managed.systemManagedDeploymentIds(any(Collection.class))).thenThrow(new IllegalStateException("db down"));
        mvc.perform(get("/api/notifications/unread-count").session(l.session())).andExpect(jsonPath("$.count").value(0));
        assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2);
    }
}
