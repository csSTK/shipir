package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import dev.bethge.shipir.MutableClock;
import dev.bethge.shipir.common.net.EgressHttpClient;
import dev.bethge.shipir.common.net.EgressPolicy;
import dev.bethge.shipir.common.net.EgressProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Many checks changing state at once against a small connection pool. The small pool is simulated by holding all but
 * {@code n} connections of the shared context's pool for the duration of a test, with a short connection timeout.
 */
@RecordApplicationEvents
class UptimeSchedulerPoolTest extends DeploymentTestBase {

    private static final int CHECKS = 8;

    @Autowired
    UptimeCheckRepository checks;
    @Autowired
    UptimeCheckService service;
    @Autowired
    DataSource dataSource;
    @Autowired
    ApplicationEvents events;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-03-10T03:00:00Z"));
    private final List<Connection> held = new ArrayList<>();
    private final List<String> webhookBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final CountDownLatch webhooksArrived = new CountDownLatch(CHECKS);
    private long connectionTimeout;
    private HttpServer stub;
    private String base;
    private UUID deploymentId;
    /** Released when every probe of a round is in flight, so that all of them end together. */
    private volatile CountDownLatch inFlight;
    private volatile Runnable beforeResponse = () -> {
    };
    private UptimeScheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM notification_webhooks");
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        stub.createContext("/check", this::failingTarget);
        stub.createContext("/hook", ex -> {
            webhookBodies.add(new String(ex.getRequestBody().readAllBytes()));
            ex.sendResponseHeaders(204, -1);
            ex.close();
            webhooksArrived.countDown();
        });
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
        scheduler = new UptimeScheduler(checks, service, probe(), properties(), clock);
        Login admin = login("admin");
        String body = mvc.perform(admin.write(post(url())).contentType(APPLICATION_JSON)
                        .content(createJson("web", YAML, null)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        deploymentId = UUID.fromString(JsonPath.read(body, "$.id"));
        mvc.perform(admin.write(post("/api/notifications/webhooks")).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"hook\",\"url\":\"%s/hook\",\"eventTypes\":[\"UPTIME_DOWN\"]}".formatted(base)))
                .andExpect(status().isCreated());
        connectionTimeout = pool().getConnectionTimeout();
    }

    @AfterEach
    void tearDown() throws SQLException {
        for (Connection c : held) {
            c.close();
        }
        pool().setConnectionTimeout(connectionTimeout);
        jdbc.execute("ALTER TABLE notifications DROP CONSTRAINT IF EXISTS test_reject_uptime");
        jdbc.update("DELETE FROM notification_webhooks");
        stub.stop(0);
    }

    private void failingTarget(HttpExchange ex) throws IOException {
        CountDownLatch latch = inFlight;
        if (latch != null) {
            latch.countDown();
            try {
                latch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        beforeResponse.run();
        ex.sendResponseHeaders(500, -1);
        ex.close();
    }

    private static UptimeProbe probe() {
        return new UptimeProbe(new EgressHttpClient(new EgressPolicy(new EgressProperties(true)), Duration.ofSeconds(2)));
    }

    private static UptimeProperties properties() {
        return new UptimeProperties(true, Duration.ofSeconds(10), 2, Duration.ofDays(14));
    }

    private HikariDataSource pool() throws SQLException {
        return dataSource.unwrap(HikariDataSource.class);
    }

    /** Leaves {@code free} connections of the pool to the code under test. */
    private void shrinkPoolTo(int free) throws SQLException {
        for (int i = pool().getMaximumPoolSize() - free; i > 0; i--) {
            held.add(dataSource.getConnection());
        }
        pool().setConnectionTimeout(3000);
    }

    private void releasePool() throws SQLException {
        for (Connection c : held) {
            c.close();
        }
        held.clear();
    }

    private UptimeCheck addCheck(String name) {
        return checks.save(new UptimeCheck(deploymentId, name, base + "/check", null, 30, 10, true, clock.instant()));
    }

    private void tickWithAllProbesOverlapping(int probes) {
        inFlight = new CountDownLatch(probes);
        scheduler.tick();
        assertThat(inFlight.getCount()).as("all probes were in flight at once").isZero();
        clock.advance(Duration.ofSeconds(31));
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    @Test
    @Timeout(90)
    void allChecksTurningDownAtOnceWithAPoolOfTwoStoreEverythingAndNotifyOnce() throws Exception {
        for (int i = 0; i < CHECKS; i++) {
            addCheck("c" + i);
        }
        shrinkPoolTo(2);
        tickWithAllProbesOverlapping(CHECKS);
        tickWithAllProbesOverlapping(CHECKS); // second failure: every check turns DOWN
        assertThat(webhooksArrived.await(20, TimeUnit.SECONDS)).isTrue();
        releasePool();

        assertThat(count("SELECT count(*) FROM uptime_results")).isEqualTo(2 * CHECKS);
        assertThat(checks.findByEnabledTrue()).hasSize(CHECKS).allSatisfy(c -> {
            assertThat(c.getLastStatus()).isEqualTo(UptimeCheck.State.DOWN);
            assertThat(c.getConsecutiveFailures()).isEqualTo(2);
        });
        assertThat(jdbc.queryForList("""
                SELECT n.message FROM notifications n JOIN users u ON u.id = n.user_id
                WHERE u.username = 'admin' AND n.type = 'UPTIME_DOWN'
                """, String.class)).hasSize(CHECKS).doesNotHaveDuplicates();
        assertThat(events.stream(UptimeStateChangedEvent.class).map(UptimeStateChangedEvent::checkName))
                .hasSize(CHECKS).doesNotHaveDuplicates();
        assertThat(webhookBodies).hasSize(CHECKS);
    }

    @Test
    @Timeout(60)
    void theStateChangeIsPublishedAfterTheConnectionWasReleased() throws Exception {
        UptimeCheck c = addCheck("single");
        UptimeProbe.ProbeResult failure = new UptimeProbe.ProbeResult(false, 500, 1, "UNEXPECTED_STATUS");
        service.record(c.getId(), failure, clock.instant());
        shrinkPoolTo(1);
        service.record(c.getId(), failure, clock.instant().plusSeconds(31));
        releasePool();

        assertThat(count("SELECT count(*) FROM uptime_results")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM notifications n JOIN users u ON u.id = n.user_id "
                + "WHERE u.username = 'admin'")).isEqualTo(1);
    }

    @Test
    @Timeout(60)
    void aFailingListenerNeverLosesTheStoredResultsNorStopsOtherChecks() {
        addCheck("a");
        addCheck("b");
        jdbc.execute("ALTER TABLE notifications ADD CONSTRAINT test_reject_uptime CHECK (type <> 'UPTIME_DOWN') NOT VALID");
        tickWithAllProbesOverlapping(2);
        tickWithAllProbesOverlapping(2);

        assertThat(count("SELECT count(*) FROM uptime_results")).isEqualTo(4);
        assertThat(checks.findByEnabledTrue()).hasSize(2)
                .allSatisfy(c -> assertThat(c.getLastStatus()).isEqualTo(UptimeCheck.State.DOWN));
    }

    @Test
    @Timeout(60)
    void aCheckDisabledWhileItIsProbedStoresNothingAndDoesNotNotify() {
        UptimeCheck c = addCheck("off");
        scheduler.tick();
        clock.advance(Duration.ofSeconds(31));
        beforeResponse = () -> jdbc.update("UPDATE uptime_checks SET enabled = false WHERE id = ?", c.getId());

        scheduler.tick();

        assertThat(count("SELECT count(*) FROM uptime_results")).isEqualTo(1);
        assertThat(checks.findById(c.getId()).orElseThrow().getLastStatus()).isNotEqualTo(UptimeCheck.State.DOWN);
        assertThat(events.stream(UptimeStateChangedEvent.class)).isEmpty();
    }

    @Test
    @Timeout(60)
    void aCheckDeletedWhileItIsProbedDoesNotReappearOrNotify() {
        UptimeCheck c = addCheck("gone");
        scheduler.tick();
        clock.advance(Duration.ofSeconds(31));
        beforeResponse = () -> jdbc.update("DELETE FROM uptime_checks WHERE id = ?", c.getId());

        scheduler.tick();

        assertThat(count("SELECT count(*) FROM uptime_checks")).isZero();
        assertThat(count("SELECT count(*) FROM uptime_results")).isZero();
        assertThat(events.stream(UptimeStateChangedEvent.class)).isEmpty();
    }

    /** The database part runs one at a time, so a burst of results leaves the rest of the pool to other callers. */
    @Test
    @Timeout(60)
    void resultsAreRecordedOneAtATime() {
        UptimeCheckRepository repository = mock(UptimeCheckRepository.class);
        UptimeCheckService recorder = mock(UptimeCheckService.class);
        List<UptimeCheck> due = List.of(new UptimeCheck(deploymentId, "x", base + "/check", null, 30, 10, true,
                clock.instant()), new UptimeCheck(deploymentId, "y", base + "/check", null, 30, 10, true,
                clock.instant()));
        when(repository.findByEnabledTrue()).thenReturn(due);
        CountDownLatch secondEntered = new CountDownLatch(2);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        AtomicInteger recorded = new AtomicInteger();
        doAnswer(invocation -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            secondEntered.countDown();
            secondEntered.await(500, TimeUnit.MILLISECONDS); // ends early only if the other one gets in too
            running.decrementAndGet();
            recorded.incrementAndGet();
            return null;
        }).when(recorder).record(any(), any(), any());
        inFlight = new CountDownLatch(2);

        new UptimeScheduler(repository, recorder, probe(), properties(), clock).tick();

        assertThat(recorded).hasValue(2);
        assertThat(maxRunning).hasValue(1);
    }
}
