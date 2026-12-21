package dev.bethge.shipir.auth;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest
@Import({PostgresTestConfiguration.class, PasswordResetServiceTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
class PasswordResetServiceTest {

    private static final String OLD_PASSWORD = "Old-Passw0rd-for-tests!";
    private static final String NEW_PASSWORD = "A-brand-new-Passw0rd!";

    static class CapturingSender implements PasswordResetCodeSender {
        final List<String> codes = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public void send(User user, String code) {
            codes.add(code);
        }

        String last() {
            return codes.get(codes.size() - 1);
        }
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        CapturingSender capturingSender() {
            return new CapturingSender();
        }

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-01-01T12:00:00Z"));
        }
    }

    @Autowired
    private PasswordResetService service;
    @Autowired
    private UserRepository users;
    @Autowired
    private PasswordEncoder encoder;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private CapturingSender sender;
    @Autowired
    private MutableClock clock;
    @Autowired
    private org.springframework.security.core.session.SessionRegistry sessionRegistry;

    private String username;

    @BeforeEach
    void createUser() {
        username = "user-" + UUID.randomUUID().toString().substring(0, 8);
        users.save(new User(username, encoder.encode(OLD_PASSWORD), Role.OPERATOR));
        sender.codes.clear();
    }

    private User user() {
        return users.findByUsername(username).orElseThrow();
    }

    private String requestCode() {
        service.requestReset(username);
        return sender.last();
    }

    private String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    private int failedAttemptsOf(String name) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(c.failed_attempts), 0) FROM password_reset_codes c
                JOIN users u ON u.id = c.user_id WHERE u.username = ?""", Integer.class, name);
    }

    private String createExternalUser() {
        String name = "sso-" + UUID.randomUUID().toString().substring(0, 8);
        users.save(User.external(name, encoder.encode(OLD_PASSWORD), Role.OPERATOR,
                "https://idp.example", "sub-" + name, clock.instant()));
        return name;
    }

    @Test
    void requestResetForExternalUserSendsNoCodeAndStoresNone() {
        String name = createExternalUser();

        service.requestReset(name);

        assertThat(sender.codes).isEmpty();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM password_reset_codes c JOIN users u ON u.id = c.user_id WHERE u.username = ?",
                Integer.class, name)).isZero();
    }

    @Test
    void confirmResetForExternalUserIsRefusedAndKeepsHash() {
        String name = createExternalUser();
        String hashBefore = users.findByUsername(name).orElseThrow().getPasswordHash();

        assertThatThrownBy(() -> service.confirmReset(name, "123456", NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);
        assertThat(users.findByUsername(name).orElseThrow().getPasswordHash()).isEqualTo(hashBefore);
    }

    @Test
    void confirmResetRefusesExternalUserEvenWithAValidOpenCode() {
        String name = createExternalUser();
        User external = users.findByUsername(name).orElseThrow();
        // a code that existed before the account was linked to SSO
        jdbc.update("INSERT INTO password_reset_codes (user_id, code_hash, expires_at, created_at) "
                        + "VALUES (?, encode(sha256('123456'::bytea), 'hex'), ?, ?)",
                external.getId(), java.sql.Timestamp.from(clock.instant().plusSeconds(60)),
                java.sql.Timestamp.from(clock.instant()));

        assertThatThrownBy(() -> service.confirmReset(name, "123456", NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);
        assertThat(encoder.matches(NEW_PASSWORD, users.findByUsername(name).orElseThrow().getPasswordHash()))
                .isFalse();
    }

    private void setDisabled(boolean disabled) {
        User u = user();
        if (disabled) {
            u.disable(clock.instant());
        } else {
            u.enable();
        }
        users.save(u);
    }

    @Test
    void requestResetForDisabledUserSendsNoCodeAndStoresNone() {
        setDisabled(true);

        service.requestReset(username);

        assertThat(sender.codes).isEmpty();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM password_reset_codes c JOIN users u ON u.id = c.user_id WHERE u.username = ?",
                Integer.class, username)).isZero();
    }

    @Test
    void confirmResetRefusesCodeIssuedBeforeTheAccountWasDisabledAndChangesNothing() {
        String code = requestCode();
        setDisabled(true);
        String hashBefore = user().getPasswordHash();

        assertThatThrownBy(() -> service.confirmReset(username, code, NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);

        User after = user();
        assertThat(after.getPasswordHash()).isEqualTo(hashBefore);
        assertThat(after.isDisabled()).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM password_reset_codes c JOIN users u ON u.id = c.user_id "
                        + "WHERE u.username = ? AND c.used_at IS NOT NULL", Integer.class, username)).isZero();
    }

    @Test
    void resetWorksAgainAfterTheAccountWasDisabledAndEnabledAgain() {
        setDisabled(true);
        setDisabled(false);

        String code = requestCode();
        service.confirmReset(username, code, NEW_PASSWORD);

        assertThat(encoder.matches(NEW_PASSWORD, user().getPasswordHash())).isTrue();
        assertThat(user().isDisabled()).isFalse();
    }

    @Test
    void validCodeResetsPasswordAndSetsPasswordChangedAt() {
        assertThat(user().isSetupRequired()).isTrue();
        String code = requestCode();

        service.confirmReset(username, code, NEW_PASSWORD);

        assertThat(encoder.matches(NEW_PASSWORD, user().getPasswordHash())).isTrue();
        assertThat(user().getPasswordChangedAt()).isEqualTo(clock.instant());
        assertThat(user().isSetupRequired()).isFalse();
    }

    @Test
    void codeIsSingleUse() {
        String code = requestCode();
        service.confirmReset(username, code, NEW_PASSWORD);

        assertThatThrownBy(() -> service.confirmReset(username, code, "Another-Passw0rd-123!"))
                .isInstanceOf(InvalidResetCodeException.class);
    }

    @Test
    void codeExpiresAfterTtl() {
        String code = requestCode();
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        assertThatThrownBy(() -> service.confirmReset(username, code, NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);
    }

    @Test
    void codeIsStillValidJustBeforeTtl() {
        String code = requestCode();
        clock.advance(Duration.ofMinutes(4).plusSeconds(59));

        service.confirmReset(username, code, NEW_PASSWORD);
        assertThat(encoder.matches(NEW_PASSWORD, user().getPasswordHash())).isTrue();
    }

    @Test
    void correctCodeFailsAfterFiveWrongAttempts() {
        String code = requestCode();
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> service.confirmReset(username, wrong(code), NEW_PASSWORD))
                    .isInstanceOf(InvalidResetCodeException.class);
        }

        assertThatThrownBy(() -> service.confirmReset(username, code, NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);
        assertThat(encoder.matches(OLD_PASSWORD, user().getPasswordHash())).isTrue();
    }

    @Test
    void newRequestInvalidatesPreviousCode() {
        String first = requestCode();
        String second = requestCode();

        if (!first.equals(second)) {
            assertThatThrownBy(() -> service.confirmReset(username, first, NEW_PASSWORD))
                    .isInstanceOf(InvalidResetCodeException.class);
        }
        Integer open = jdbc.queryForObject("""
                SELECT count(*) FROM password_reset_codes c JOIN users u ON u.id = c.user_id
                WHERE u.username = ? AND c.used_at IS NULL""", Integer.class, username);
        assertThat(open).isEqualTo(1);
        service.confirmReset(username, second, NEW_PASSWORD);
    }

    @Test
    void unknownUsernameRequestIsSilentNoOp() {
        service.requestReset("nobody-" + UUID.randomUUID());

        assertThat(sender.codes).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM password_reset_codes WHERE user_id NOT IN "
                + "(SELECT id FROM users)", Integer.class)).isZero();
    }

    @Test
    void unknownUsernameConfirmThrowsSameExceptionAsWrongCode() {
        String code = requestCode();
        Throwable wrongCode = catchThrowable(
                () -> service.confirmReset(username, wrong(code), NEW_PASSWORD));
        Throwable unknownUser = catchThrowable(
                () -> service.confirmReset("nobody-" + UUID.randomUUID(), code, NEW_PASSWORD));

        assertThat(unknownUser).isInstanceOf(InvalidResetCodeException.class);
        assertThat(wrongCode).isInstanceOf(InvalidResetCodeException.class)
                .hasMessage(unknownUser.getMessage());
    }

    @Test
    void policyViolationsAreReportedAndCodeIsNotConsumed() {
        String code = requestCode();

        assertThatThrownBy(() -> service.confirmReset(username, code, "short"))
                .isInstanceOfSatisfying(UserService.PasswordPolicyException.class,
                        e -> assertThat(e.violations()).contains(PasswordPolicy.Violation.TOO_SHORT));
        assertThatThrownBy(() -> service.confirmReset(username, code, OLD_PASSWORD))
                .isInstanceOfSatisfying(UserService.PasswordPolicyException.class,
                        e -> assertThat(e.violations()).contains(PasswordPolicy.Violation.SAME_AS_CURRENT));

        service.confirmReset(username, code, NEW_PASSWORD);
        assertThat(encoder.matches(NEW_PASSWORD, user().getPasswordHash())).isTrue();
    }

    @Test
    void storesOnlySha256HexHashNeverTheCode() {
        String code = requestCode();

        List<String> hashes = jdbc.queryForList("""
                SELECT c.code_hash FROM password_reset_codes c JOIN users u ON u.id = c.user_id
                WHERE u.username = ?""", String.class, username);
        assertThat(hashes).hasSize(1);
        assertThat(hashes.get(0)).hasSize(64).matches("[0-9a-f]{64}").isNotEqualTo(code);
    }


    @Test
    void issuedCodeIsA256BitUrlSafeRandomToken() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            String code = requestCode();
            // 32 random bytes as unpadded base64url = 43 characters
            assertThat(code).matches("[A-Za-z0-9_-]{43}");
            assertThat(seen.add(code)).isTrue();
            clock.advance(Duration.ofMinutes(1));
        }
    }

    @Test
    void attackerLoopOver24HoursStaysWithinTheAccountBudget() {
        Instant end = clock.instant().plus(Duration.ofHours(24)).minusSeconds(1);
        int guesses = 0;
        while (clock.instant().isBefore(end)) {
            int before = sender.codes.size();
            service.requestReset(username);
            String guess = sender.codes.size() > before ? wrong(sender.last()) : "x";
            for (int i = 0; i < 5; i++) {
                try {
                    service.confirmReset(username, guess, NEW_PASSWORD);
                } catch (InvalidResetCodeException expected) {
                    guesses++;
                }
            }
            clock.advance(Duration.ofMinutes(16));
        }

        assertThat(failedAttemptsOf(username)).isEqualTo(10);
        assertThat(sender.codes).hasSize(5);
        assertThat(guesses).isGreaterThan(10); // later guesses were refused without being counted as attempts
    }
    @Test
    void correctCodeIsRefusedOnceGuessBudgetIsSpentAndWorksAgainAfter24Hours() {
        String first = requestCode();
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> service.confirmReset(username, wrong(first), NEW_PASSWORD))
                    .isInstanceOf(InvalidResetCodeException.class);
        }
        clock.advance(Duration.ofMinutes(16));
        String second = requestCode();
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> service.confirmReset(username, wrong(second), NEW_PASSWORD))
                    .isInstanceOf(InvalidResetCodeException.class);
        }
        clock.advance(Duration.ofMinutes(16));
        String third = requestCode();

        assertThatThrownBy(() -> service.confirmReset(username, third, NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);
        assertThat(failedAttemptsOf(username)).isEqualTo(10);
        assertThat(encoder.matches(OLD_PASSWORD, user().getPasswordHash())).isTrue();

        clock.advance(Duration.ofHours(24));
        String fresh = requestCode();
        service.confirmReset(username, fresh, NEW_PASSWORD);
        assertThat(encoder.matches(NEW_PASSWORD, user().getPasswordHash())).isTrue();
    }

    @Test
    void issuedCodesPerAccountAreBudgetedOver24HoursAndResetAfterwards() {
        for (int i = 0; i < 8; i++) {
            service.requestReset(username);
            clock.advance(Duration.ofMinutes(1));
        }
        assertThat(sender.codes).hasSize(5);

        clock.advance(Duration.ofHours(24));
        service.requestReset(username);
        assertThat(sender.codes).hasSize(6);
    }

    @Test
    void noOpSenderDoesNotDeliver() {
        assertThat(new NoOpPasswordResetCodeSender().deliversCodes()).isFalse();
        assertThat(sender.deliversCodes()).isTrue();
    }
    @Test
    void codeNeverAppearsInLogs(CapturedOutput output) {
        String code = requestCode();
        service.confirmReset(username, code, NEW_PASSWORD);

        assertThat(output.getAll()).doesNotContain(code);
    }

    /** Runs the task on {@code n} threads released at the same moment; returns how many threw nothing. */
    private int runConcurrently(int n, java.util.function.Consumer<Integer> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        task.accept(idx);
                        succeeded.incrementAndGet();
                    } catch (InvalidResetCodeException expected) {
                        // counted as failure
                    }
                    return null;
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        return succeeded.get();
    }

    @Test
    void concurrentRequestsCannotExceedIssuedCodesCap() throws Exception {
        runConcurrently(20, i -> service.requestReset(username));

        Integer rows = jdbc.queryForObject("""
                SELECT count(*) FROM password_reset_codes c JOIN users u ON u.id = c.user_id
                WHERE u.username = ?""", Integer.class, username);
        assertThat(rows).isEqualTo(5);
        assertThat(sender.codes).hasSize(5);
    }

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Test
    void confirmLocksUserBeforeCodeSoItCannotDeadlockWithRequest() throws Exception {
        String code = requestCode();
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Plays a concurrent requestReset: holds the user row, then invalidates the open codes.
            Throwable requestSide = tx.execute(status -> {
                users.findByUsernameForUpdate(username);
                Future<?> confirm = pool.submit(() -> service.confirmReset(username, code, NEW_PASSWORD));
                sleepQuietly(700);
                Throwable failure = null;
                try {
                    jdbc.update("UPDATE password_reset_codes SET used_at = now() WHERE used_at IS NULL AND user_id = ?",
                            user().getId());
                } catch (RuntimeException e) {
                    failure = e;
                }
                confirmFuture = confirm;
                return failure;
            });

            assertThat(requestSide).as("request side must not lose a deadlock").isNull();
            assertThatThrownBy(() -> confirmFuture.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(InvalidResetCodeException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    private Future<?> confirmFuture;

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void concurrentWrongGuessesCannotExceedMaxAttempts() throws Exception {
        String code = requestCode();
        String wrong = wrong(code);

        runConcurrently(20, i -> service.confirmReset(username, wrong, NEW_PASSWORD));

        Integer attempts = jdbc.queryForObject("""
                SELECT c.failed_attempts FROM password_reset_codes c JOIN users u ON u.id = c.user_id
                WHERE u.username = ?""", Integer.class, username);
        assertThat(attempts).isEqualTo(5);
        assertThatThrownBy(() -> service.confirmReset(username, code, NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);
    }

    @Test
    void concurrentCorrectConfirmsSucceedExactlyOnce() throws Exception {
        String code = requestCode();

        int succeeded = runConcurrently(10, i -> service.confirmReset(username, code, NEW_PASSWORD));

        assertThat(succeeded).isEqualTo(1);
    }

    @Test
    void confirmResetExpiresAllSessionsOfTheUserOnly() {
        var principal = org.springframework.security.core.userdetails.User.withUsername(username)
                .password("x").roles("OPERATOR").build();
        var other = org.springframework.security.core.userdetails.User.withUsername("other-" + username)
                .password("x").roles("OPERATOR").build();
        sessionRegistry.registerNewSession("sess-1-" + username, principal);
        sessionRegistry.registerNewSession("sess-2-" + username, principal);
        sessionRegistry.registerNewSession("sess-o-" + username, other);
        String code = requestCode();

        service.confirmReset(username, code, NEW_PASSWORD);

        assertThat(sessionRegistry.getSessionInformation("sess-1-" + username).isExpired()).isTrue();
        assertThat(sessionRegistry.getSessionInformation("sess-2-" + username).isExpired()).isTrue();
        assertThat(sessionRegistry.getSessionInformation("sess-o-" + username).isExpired()).isFalse();
    }

    @Test
    void failedResetLeavesSessionsAlone() {
        var principal = org.springframework.security.core.userdetails.User.withUsername(username)
                .password("x").roles("OPERATOR").build();
        sessionRegistry.registerNewSession("sess-f-" + username, principal);
        String code = requestCode();

        assertThatThrownBy(() -> service.confirmReset(username, wrong(code), NEW_PASSWORD))
                .isInstanceOf(InvalidResetCodeException.class);

        assertThat(sessionRegistry.getSessionInformation("sess-f-" + username).isExpired()).isFalse();
    }
}
