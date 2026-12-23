package dev.bethge.shipir.auth;

import dev.bethge.shipir.PostgresTestConfiguration;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A change of one's own account that overlaps a not yet committed reset or disable must wait for it (row lock) and
 * then work on what was committed, never write back what it read before.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration.class)
class LocalUserLockTest {

    private static final String PASSWORD = "A-test-Passw0rd-for-the-lock!";

    @Autowired
    MockMvc mvc;
    @Autowired
    UserAdminService admin;
    @Autowired
    UserService userService;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PlatformTransactionManager txManager;
    @MockitoSpyBean
    SessionAuthenticationStrategy sessionStrategy;

    private final List<UUID> created = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        created.forEach(id -> {
            jdbc.update("DELETE FROM audit_log WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        });
    }

    private User newUser(Role role) {
        User user = new User("lock-" + UUID.randomUUID().toString().substring(0, 8), "x", role);
        user.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        user = users.save(user);
        created.add(user.getId());
        return user;
    }

    private String column(UUID id, String column) {
        return jdbc.queryForObject("SELECT " + column + "::text FROM users WHERE id = ?", String.class, id);
    }

    /** Runs {@code change} in an open transaction, starts {@code other}, and commits once that waits for a lock. */
    private <T> CompletableFuture<T> overlapping(Runnable change, java.util.function.Supplier<T> other) throws Exception {
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() ->
                new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    change.run();
                    changed.countDown();
                    awaitLatch(release);
                }));
        assertThat(changed.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<T> overlapped = CompletableFuture.supplyAsync(other);
        try {
            await().atMost(10, TimeUnit.SECONDS).until(() -> overlapped.isDone() || someoneWaitsForALock());
        } finally {
            release.countDown();
        }
        holder.get(10, TimeUnit.SECONDS);
        return overlapped;
    }

    private boolean someoneWaitsForALock() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity "
                + "WHERE datname = current_database() AND wait_event_type = 'Lock'", Integer.class) > 0;
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private CompletableFuture<Void> localeChangeDuring(Runnable change, User user) throws Exception {
        CompletableFuture<Void> locale = overlapping(change, () -> {
            userService.changeLocale(user.getUsername(), "de");
            return null;
        });
        locale.get(10, TimeUnit.SECONDS);
        assertThat(column(user.getId(), "locale")).isEqualTo("de");
        return locale;
    }

    @Test
    void aLocaleChangeDoesNotUndoAConcurrentPasswordReset() throws Exception {
        User user = newUser(Role.OPERATOR);
        String oldHash = user.getPasswordHash();

        localeChangeDuring(() -> admin.resetPassword(user.getId(), "nobody"), user);

        assertThat(column(user.getId(), "password_hash")).isNotEqualTo(oldHash);
        assertThat(column(user.getId(), "password_changed_at")).isNull();
    }

    @Test
    void aLocaleChangeDoesNotUndoAConcurrentDisable() throws Exception {
        User user = newUser(Role.OPERATOR);

        localeChangeDuring(() -> admin.disable(user.getId(), "nobody"), user);

        assertThat(column(user.getId(), "disabled_at")).isNotNull();
    }

    @Test
    void aLocaleChangeDoesNotUndoAConcurrentTwoFactorReset() throws Exception {
        User user = newUser(Role.OPERATOR);
        jdbc.update("UPDATE users SET totp_enabled_at = now(), totp_secret_ciphertext = '\\x00'::bytea WHERE id = ?",
                user.getId());

        localeChangeDuring(() -> admin.resetTwoFactor(user.getId(), "nobody"), user);

        assertThat(column(user.getId(), "totp_enabled_at")).isNull();
        assertThat(column(user.getId(), "totp_secret_ciphertext")).isNull();
    }

    @Test
    void aPasswordChangeVerifiedAgainstTheOldPasswordFailsAfterAConcurrentReset() throws Exception {
        User user = newUser(Role.OPERATOR);
        String[] oneTime = new String[1];

        CompletableFuture<Void> change = overlapping(
                () -> oneTime[0] = admin.resetPassword(user.getId(), "nobody").oneTimePassword(),
                () -> {
                    userService.changePassword(user.getUsername(), PASSWORD, "Another-Str0ng-Passw0rd-42!");
                    return null;
                });

        assertThatThrownBy(() -> change.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(UserService.InvalidCurrentPasswordException.class);
        assertThat(encoder.matches(oneTime[0], column(user.getId(), "password_hash"))).isTrue();
    }

    @Test
    void aResetCommittedBetweenAuthorisationAndTokenCreationLeavesNoToken() throws Exception {
        User user = newUser(Role.OPERATOR);
        Cookie csrf = mvc.perform(get("/api/auth/me")).andReturn().getResponse().getCookie("XSRF-TOKEN");
        MvcResult login = mvc.perform(post("/api/auth/login").cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue())
                .contentType(APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(user.getUsername(), PASSWORD))).andReturn();
        MockHttpSession session = (MockHttpSession) login.getRequest().getSession(false);
        Cookie rotated = mvc.perform(get("/api/auth/me").session(session)).andReturn().getResponse().getCookie("XSRF-TOKEN");
        Cookie token = rotated == null ? csrf : rotated;

        // the password step-up still sees the old hash, the reset is not committed yet
        CompletableFuture<MvcResult> creation = overlapping(() -> admin.resetPassword(user.getId(), "nobody"), () -> {
            try {
                return mvc.perform(post("/api/account/tokens").session(session).cookie(token)
                        .header("X-XSRF-TOKEN", token.getValue()).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"late\",\"stepUp\":{\"password\":\"%s\"}}".formatted(PASSWORD))).andReturn();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(creation.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_tokens WHERE user_id = ?", Integer.class,
                user.getId())).isZero();
    }

    @Test
    void aSessionExpiredByAResetBeforeItsRotationStaysExpired() throws Exception {
        User user = newUser(Role.OPERATOR);
        Cookie csrf = mvc.perform(get("/api/auth/me")).andReturn().getResponse().getCookie("XSRF-TOKEN");
        MockHttpSession session = (MockHttpSession) mvc.perform(post("/api/auth/login").cookie(csrf)
                        .header("X-XSRF-TOKEN", csrf.getValue()).contentType(APPLICATION_JSON)
                        .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(user.getUsername(), PASSWORD)))
                .andReturn().getRequest().getSession(false);
        String idBefore = session.getId();
        // the reset commits after the change and its session expiry, right before the id rotation
        doAnswer(invocation -> {
            admin.resetPassword(user.getId(), "nobody");
            return invocation.callRealMethod();
        }).when(sessionStrategy).onAuthentication(any(), any(), any());

        MvcResult change = mvc.perform(post("/api/auth/password").session(session)
                .with(request -> {
                    request.setRequestedSessionId(session.getId());
                    return request;
                })
                .cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue()).contentType(APPLICATION_JSON)
                .content("{\"currentPassword\":\"%s\",\"newPassword\":\"Another-Str0ng-Passw0rd-42!\"}"
                        .formatted(PASSWORD))).andReturn();

        assertThat(change.getResponse().getStatus()).isEqualTo(204);
        assertThat(session.getId()).isNotEqualTo(idBefore);
        mvc.perform(get("/api/auth/me").session(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void aPasswordChangeOfAConcurrentlyDisabledUserIsRefused() throws Exception {
        User user = newUser(Role.OPERATOR);
        String oldHash = user.getPasswordHash();

        CompletableFuture<Void> change = overlapping(() -> admin.disable(user.getId(), "nobody"), () -> {
            userService.changePassword(user.getUsername(), PASSWORD, "Another-Str0ng-Passw0rd-42!");
            return null;
        });

        assertThatThrownBy(() -> change.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(UserService.InvalidCurrentPasswordException.class);
        assertThat(column(user.getId(), "password_hash")).isEqualTo(oldHash);
    }

    /**
     * Lock order: the enabled ADMIN rows (by id) before the target. While an admin action waits for the lowest ADMIN
     * row it must hold nothing on its target, or two of them could deadlock.
     */
    @Test
    void anAdminRemovalLocksTheAdminRowsBeforeItsTarget() throws Exception {
        UUID lowest = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID target = UUID.fromString("ffffffff-ffff-ffff-ffff-fffffffffff1");
        for (UUID id : List.of(lowest, target)) {
            jdbc.update("INSERT INTO users (id, username, password_hash, role) VALUES (?, ?, 'x', 'ADMIN')", id,
                    "order-" + id);
            created.add(id);
        }
        CompletableFuture<?>[] removal = new CompletableFuture<?>[1];

        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", lowest);
            removal[0] = CompletableFuture.supplyAsync(() -> admin.disable(target, "nobody"));
            await().atMost(10, TimeUnit.SECONDS).until(() -> removal[0].isDone() || someoneWaitsForALock());
            assertThat(removal[0]).isNotDone();
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE NOWAIT", target);
        });

        removal[0].get(10, TimeUnit.SECONDS);
    }
}
