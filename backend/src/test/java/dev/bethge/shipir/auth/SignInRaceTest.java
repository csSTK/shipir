package dev.bethge.shipir.auth;

import dev.bethge.shipir.PostgresTestConfiguration;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * A credential change that commits while a sign-in is under way: the sessions are expired before the new one is
 * registered, so the sign-in itself has to notice that what it checked is no longer current.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration.class)
class SignInRaceTest {

    private static final String PASSWORD = "A-test-Passw0rd-for-the-race!";
    private static final String RECOVERY = "ABCDE-23456";

    @Autowired
    MockMvc mvc;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    SessionInvalidator invalidator;
    @Autowired
    SessionRegistry registry;
    @MockitoSpyBean
    SessionAuthenticationStrategy strategy;

    private String name;
    private UUID id;
    private Cookie csrf;

    @BeforeEach
    void setUp() throws Exception {
        name = "racer-" + UUID.randomUUID().toString().substring(0, 8);
        User user = new User(name, "x", Role.OPERATOR);
        user.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        id = users.save(user).getId();
        csrf = mvc.perform(get("/api/auth/me")).andReturn().getResponse().getCookie("XSRF-TOKEN");
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM user_recovery_codes WHERE user_id = ?", id);
        jdbc.update("DELETE FROM users WHERE id = ?", id);
    }

    /** What a password reset does: new hash, then every session of the user expires. */
    private void resetPassword() {
        jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
                encoder.encode("Another-test-Passw0rd-after-reset!"), id);
        invalidator.expireSessionsOf(name);
    }

    /** Runs {@code change} after the credentials were checked and before the new session is registered. */
    private void beforeRegistration(Runnable change) {
        doAnswer(invocation -> {
            change.run();
            return invocation.callRealMethod();
        }).when(strategy).onAuthentication(any(), any(), any());
    }

    private MvcResult login(MockHttpSession session) throws Exception {
        var request = post("/api/auth/login").cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue())
                .contentType(APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(name, PASSWORD));
        return mvc.perform(session == null ? request : request.session(session)).andReturn();
    }

    private MvcResult verify(MockHttpSession session) throws Exception {
        return mvc.perform(post("/api/auth/2fa/verify").session(session).cookie(csrf)
                .header("X-XSRF-TOKEN", csrf.getValue()).contentType(APPLICATION_JSON)
                .content("{\"code\":\"%s\"}".formatted(RECOVERY))).andReturn();
    }

    private MockHttpSession passwordStepOfATwoFactorUser() throws Exception {
        jdbc.update("UPDATE users SET totp_enabled_at = now(), totp_secret_ciphertext = '\\x00'::bytea WHERE id = ?", id);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(RECOVERY.replace("-", "").getBytes(StandardCharsets.UTF_8)));
        jdbc.update("INSERT INTO user_recovery_codes (user_id, code_hash, created_at) VALUES (?, ?, now())", id, hash);
        MvcResult step = login(null);
        assertThat(step.getResponse().getContentAsString()).contains("mfaRequired");
        return (MockHttpSession) step.getRequest().getSession(false);
    }

    private void assertNotSignedIn(MvcResult result, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(result.getResponse().getContentAsString()).contains(code);
        var session = (MockHttpSession) result.getRequest().getSession(false);
        if (session != null && !session.isInvalid()) {
            assertThat(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).isNull();
        }
        assertThat(liveSessions()).isZero();
    }

    private long liveSessions() {
        return registry.getAllPrincipals().stream()
                .filter(p -> p instanceof org.springframework.security.core.userdetails.UserDetails d
                        && d.getUsername().equals(name))
                .mapToLong(p -> registry.getAllSessions(p, false).size())
                .sum();
    }

    @Test
    void aResetBetweenPasswordCheckAndRegistrationLeavesNoUsableSession() throws Exception {
        beforeRegistration(this::resetPassword);

        assertNotSignedIn(login(null), "INVALID_CREDENTIALS");
    }

    @Test
    void aDisableBetweenPasswordCheckAndRegistrationLeavesNoUsableSession() throws Exception {
        beforeRegistration(() -> {
            jdbc.update("UPDATE users SET disabled_at = now() WHERE id = ?", id);
            invalidator.expireSessionsOf(name);
        });

        assertNotSignedIn(login(null), "INVALID_CREDENTIALS");
    }

    @Test
    void aRoleChangeBetweenPasswordCheckAndRegistrationLeavesNoSessionWithTheOldRole() throws Exception {
        beforeRegistration(() -> {
            jdbc.update("UPDATE users SET role = 'VIEWER' WHERE id = ?", id);
            invalidator.expireSessionsOf(name);
        });

        assertNotSignedIn(login(null), "INVALID_CREDENTIALS");
    }

    @Test
    void aPendingSecondFactorCannotBeCompletedAfterAReset() throws Exception {
        MockHttpSession pending = passwordStepOfATwoFactorUser();
        resetPassword();

        assertNotSignedIn(verify(pending), "UNAUTHENTICATED");
        // the stale step did not use up the code
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_recovery_codes WHERE user_id = ? AND used_at IS NULL",
                Integer.class, id)).isEqualTo(1);
    }

    @Test
    void aResetBetweenCodeCheckAndRegistrationLeavesNoUsableSession() throws Exception {
        MockHttpSession pending = passwordStepOfATwoFactorUser();
        beforeRegistration(this::resetPassword);

        assertNotSignedIn(verify(pending), "UNAUTHENTICATED");
    }

    @Test
    void thePendingStepKeepsNoPasswordHashInTheSession() throws Exception {
        MockHttpSession pending = passwordStepOfATwoFactorUser();
        String hash = users.findById(id).orElseThrow().getPasswordHash();

        for (String attribute : Collections.list(pending.getAttributeNames())) {
            assertThat(String.valueOf(pending.getAttribute(attribute))).doesNotContain(hash);
        }
    }

    @Test
    void anUndisturbedSecondFactorSignsIn() throws Exception {
        MvcResult result = verify(passwordStepOfATwoFactorUser());

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(liveSessions()).isEqualTo(1);
    }

    private String auditedVerifyUsername() {
        return jdbc.queryForObject(
                "SELECT username FROM audit_log WHERE action = 'MFA_VERIFY' ORDER BY occurred_at DESC LIMIT 1",
                String.class);
    }

    @Test
    void anExpiredPendingStepIsAuditedUnderItsUser() throws Exception {
        MockHttpSession pending = passwordStepOfATwoFactorUser();
        pending.setAttribute("shipir.mfa.pending.until", Instant.now().minusSeconds(1));
        jdbc.update("DELETE FROM audit_log");

        assertNotSignedIn(verify(pending), "UNAUTHENTICATED");
        assertThat(auditedVerifyUsername()).isEqualTo(name);
    }

    @Test
    void aStalePendingStepIsAuditedUnderItsUser() throws Exception {
        MockHttpSession pending = passwordStepOfATwoFactorUser();
        resetPassword();
        jdbc.update("DELETE FROM audit_log");

        assertNotSignedIn(verify(pending), "UNAUTHENTICATED");
        assertThat(auditedVerifyUsername()).isEqualTo(name);
    }

    @Test
    void aVerifyWithoutAnyPendingStepIsAuditedAsAnonymous() throws Exception {
        jdbc.update("DELETE FROM audit_log");

        MvcResult result = mvc.perform(post("/api/auth/2fa/verify").cookie(csrf)
                .header("X-XSRF-TOKEN", csrf.getValue()).contentType(APPLICATION_JSON)
                .content("{\"code\":\"%s\"}".formatted(RECOVERY))).andReturn();

        assertNotSignedIn(result, "UNAUTHENTICATED");
        assertThat(auditedVerifyUsername()).isEqualTo("anonymous");
    }

    /** Guards against a re-hash on login being mistaken for a password change, should one ever be configured. */
    @Test
    void aUserWithAnOlderHashFormatSignsIn() throws Exception {
        jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
                "{bcrypt}" + new BCryptPasswordEncoder().encode(PASSWORD), id);

        assertThat(login(null).getResponse().getStatus()).isEqualTo(200);
        assertThat(liveSessions()).isEqualTo(1);
    }
}
