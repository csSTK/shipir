package dev.bethge.shipir.auth.totp;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.SessionInvalidator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.session.HttpSessionIdChangedEvent;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A second-factor step pending on a session that another user was signed in on must not stay that user's session. */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class PendingSessionRegistrationTest {

    @Autowired
    TotpService totp;
    @Autowired
    SessionRegistry registry;
    @Autowired
    SessionInvalidator invalidator;

    @Test
    void expiringThePreviousUsersSessionsDoesNotEndAPendingStep() {
        String previous = "prev-" + UUID.randomUUID();
        // Like the servlet container with HttpSessionEventPublisher: a new id keeps the registration
        MockHttpServletRequest request = new MockHttpServletRequest() {
            @Override
            public String changeSessionId() {
                String old = getSession().getId();
                String id = super.changeSessionId();
                ((SessionRegistryImpl) registry).onApplicationEvent(new HttpSessionIdChangedEvent(getSession(), old));
                return id;
            }
        };
        registry.registerNewSession(request.getSession(true).getId(),
                User.withUsername(previous).password("x").roles("VIEWER").build());

        totp.beginPending(request, "next-" + UUID.randomUUID(), "marker");
        invalidator.expireSessionsOf(previous);

        SessionInformation info = registry.getSessionInformation(request.getSession().getId());
        assertThat(info == null || !info.isExpired()).as("the pending step is not expired").isTrue();
    }
}
