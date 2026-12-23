package dev.bethge.shipir.auth.oidc;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** The role update of an SSO sign-in against a concurrent account change, and its lock order. */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class OidcUserLockTest {

    private static final String ISSUER = "https://idp.lock.example.test";
    private static final UUID LOWEST = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID TARGET = UUID.fromString("ffffffff-ffff-ffff-ffff-fffffffffff2");

    @Autowired
    OidcUserResolver resolver;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PlatformTransactionManager txManager;
    @MockitoSpyBean
    PasswordEncoder encoder;

    private final OidcConfig config = new OidcConfig(ISSUER, "client", "secret", "openid", "groups",
            Map.of(Role.OPERATOR, List.of("operators")), false);

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM audit_log WHERE user_id IN (?, ?)", LOWEST, TARGET);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", LOWEST, TARGET);
        jdbc.update("DELETE FROM users WHERE external_issuer = ?", ISSUER);
    }

    private void insert(UUID id, String role, String subject) {
        jdbc.update("INSERT INTO users (id, username, password_hash, role, external_issuer, external_subject) "
                + "VALUES (?, ?, 'x', ?, ?, ?)", id, subject, role, ISSUER, subject);
    }

    private boolean someoneWaitsForALock() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity "
                + "WHERE datname = current_database() AND wait_event_type = 'Lock'", Integer.class) > 0;
    }

    @Test
    void aRoleUpdateDoesNotUndoAConcurrentDisable() throws Exception {
        insert(TARGET, "VIEWER", "lock-target");
        CountDownLatch disabled = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() ->
                new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    jdbc.update("UPDATE users SET disabled_at = now() WHERE id = ?", TARGET);
                    disabled.countDown();
                    try {
                        release.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        assertThat(disabled.await(10, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<?> signIn = CompletableFuture.supplyAsync(
                () -> resolver.resolve(config, "lock-target", "lock-target", List.of("operators")));
        try {
            await().atMost(10, TimeUnit.SECONDS).until(() -> signIn.isDone() || someoneWaitsForALock());
        } finally {
            release.countDown();
        }
        holder.get(10, TimeUnit.SECONDS);

        assertThatThrownBy(() -> signIn.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(OidcException.class).hasRootCauseMessage("The account is disabled");
        assertThat(jdbc.queryForObject("SELECT disabled_at IS NOT NULL AND role = 'VIEWER' FROM users WHERE id = ?",
                Boolean.class, TARGET)).isTrue();
    }

    @Test
    void aDemotingSignInLocksTheAdminRowsBeforeItsOwn() throws Exception {
        jdbc.update("INSERT INTO users (id, username, password_hash, role) VALUES (?, 'lock-lowest', 'x', 'ADMIN')",
                LOWEST);
        insert(TARGET, "ADMIN", "lock-target");
        CompletableFuture<?>[] signIn = new CompletableFuture<?>[1];

        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", LOWEST);
            signIn[0] = CompletableFuture.supplyAsync(
                    () -> resolver.resolve(config, "lock-target", "lock-target", List.of("operators")));
            await().atMost(10, TimeUnit.SECONDS).until(() -> signIn[0].isDone() || someoneWaitsForALock());
            assertThat(signIn[0]).isNotDone();
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE NOWAIT", TARGET);
        });

        signIn[0].get(10, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String.class, TARGET))
                .isEqualTo("OPERATOR");
    }

    @Test
    void firstTimeProvisioningHashesBeforeItLocksTheAdminRows() {
        jdbc.update("INSERT INTO users (id, username, password_hash, role) VALUES (?, 'lock-lowest', 'x', 'ADMIN')",
                LOWEST);
        OidcConfig provisioning = new OidcConfig(ISSUER, "client", "secret", "openid", "groups",
                Map.of(Role.OPERATOR, List.of("operators")), true);
        List<Boolean> adminRowFree = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            // another thread, so another connection: NOWAIT fails if the signing-in transaction holds the row
            adminRowFree.add(CompletableFuture.supplyAsync(() -> jdbc.queryForList(
                            "SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE NOWAIT", LOWEST))
                    .handle((rows, failure) -> failure == null).get(10, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(encoder).encode(any());

        resolver.resolve(provisioning, "lock-new", "lock-new", List.of("operators"));

        assertThat(adminRowFree).containsExactly(true);
    }
}
