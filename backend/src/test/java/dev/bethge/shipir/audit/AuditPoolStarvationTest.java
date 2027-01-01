package dev.bethge.shipir.audit;

import com.zaxxer.hikari.HikariDataSource;
import dev.bethge.shipir.PostgresTestConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An audited {@code @Transactional} call writes its entry in a second, own transaction. As many such calls as the pool
 * has connections, all finishing at the same moment, must not wait for each other's connection: the finished
 * transaction has to be out of the way (connection released) before the audit entry is written.
 */
@SpringBootTest
@Import({PostgresTestConfiguration.class, AuditPoolStarvationTest.TestBeans.class})
class AuditPoolStarvationTest {

    static final ThreadLocal<CyclicBarrier> BARRIER = new ThreadLocal<>();

    static class BarrierService {
        @Auditable(action = "TEST_POOL_STARVATION", targetType = "USER")
        @Transactional
        public void writeAndWaitForTheOthers() {
            // Runs before the audit write; holds every caller at the point where all transactions are finished.
            CyclicBarrier barrier = BARRIER.get();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        BarrierService barrierService() {
            return new BarrierService();
        }
    }

    @Autowired
    BarrierService service;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    DataSource dataSource;

    @BeforeEach
    void clearEntries() {
        jdbc.update("DELETE FROM audit_log WHERE action = 'TEST_POOL_STARVATION'");
    }

    @Test
    void auditEntriesAreWrittenWhenAsManyCallsFinishTogetherAsThePoolHasConnections() throws Exception {
        int calls = dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
        CyclicBarrier barrier = new CyclicBarrier(calls);
        ExecutorService executor = Executors.newFixedThreadPool(calls);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                futures.add(executor.submit(() -> {
                    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                            "admin", "n/a", AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
                    BARRIER.set(barrier);
                    try {
                        service.writeAndWaitForTheOthers();
                    } finally {
                        BARRIER.remove();
                        SecurityContextHolder.clearContext();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(Duration.ofSeconds(20).toSeconds(), TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'TEST_POOL_STARVATION' AND outcome = 'SUCCESS'",
                Long.class)).isEqualTo(calls);
    }
}
