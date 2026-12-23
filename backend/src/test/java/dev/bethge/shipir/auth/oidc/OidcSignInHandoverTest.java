package dev.bethge.shipir.auth.oidc;

import dev.bethge.shipir.auth.SessionInvalidator;
import dev.bethge.shipir.common.security.SessionUserChangedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Single sign-on has the same two gaps as the password sign-in: a change under way, and a session of someone else. */
@RecordApplicationEvents
class OidcSignInHandoverTest extends OidcTestBase {

    @Autowired
    SessionInvalidator invalidator;
    @Autowired
    ApplicationEvents events;
    @MockitoSpyBean
    SessionAuthenticationStrategy strategy;

    /** Runs {@code change} after the identity was resolved and before the new session is registered. */
    private void beforeRegistration(Runnable change) {
        doAnswer(invocation -> {
            change.run();
            return invocation.callRealMethod();
        }).when(strategy).onAuthentication(any(), any(), any());
    }

    private void assertRefused(Flow flow) throws Exception {
        assertThat(flow.callbackLocation()).startsWith("/?oidc_error=");
        if (!flow.session().isInvalid()) {
            assertThat(meJson(flow.session())).contains("UNAUTHENTICATED");
        }
    }

    @Test
    void anUnlinkDuringTheSignInLeavesNoUsableSession() throws Exception {
        configure(true, true);
        signIn(claims("sub-unlink", "unlinked", "ops"));
        beforeRegistration(() -> {
            jdbc.update("UPDATE users SET external_issuer = NULL, external_subject = NULL WHERE username = 'unlinked'");
            invalidator.expireSessionsOf("unlinked");
        });

        assertRefused(signIn(claims("sub-unlink", "unlinked", "ops")));
        jdbc.update("DELETE FROM users WHERE username = 'unlinked'");
    }

    @Test
    void aDisableDuringTheSignInLeavesNoUsableSession() throws Exception {
        configure(true, true);
        beforeRegistration(() -> {
            jdbc.update("UPDATE users SET disabled_at = now() WHERE username = 'disabled-sso'");
            invalidator.expireSessionsOf("disabled-sso");
        });

        assertRefused(signIn(claims("sub-disable", "disabled-sso", "ops")));
    }

    @Test
    void signingInOverAnotherUsersSessionAnnouncesTheHandover() throws Exception {
        configure(true, true);
        MockHttpSession session = login("operator").session();
        String previousId = session.getId();
        events.clear();

        MvcResult authorize = mvc.perform(get("/api/auth/oidc/authorize").session(session).with(request -> {
            request.setRemoteAddr("10.11.0.1");
            return request;
        })).andReturn();
        Map<String, String> q = query(authorize.getResponse().getHeader("Location"));
        String code = "code-" + UUID.randomUUID();
        provider.grant(code, q.get("code_challenge"), q.get("nonce"), claims("sub-take", "taker", "ops"));
        MvcResult callback = mvc.perform(get("/api/auth/oidc/callback")
                .param("code", code).param("state", q.get("state")).session(session)).andReturn();

        assertThat(callback.getResponse().getHeader("Location")).isEqualTo("/");
        assertThat(events.stream(SessionUserChangedEvent.class))
                .contains(new SessionUserChangedEvent(previousId, "taker"));
    }
}
