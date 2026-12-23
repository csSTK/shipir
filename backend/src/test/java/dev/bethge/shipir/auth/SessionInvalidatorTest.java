package dev.bethge.shipir.auth;

import dev.bethge.shipir.PostgresTestConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** When the sessions are expired relative to the transaction that changes the credentials. */
@SpringBootTest
@Import(PostgresTestConfiguration.class)
class SessionInvalidatorTest {

    @Autowired
    SessionInvalidator invalidator;
    @Autowired
    SessionRegistry registry;
    @Autowired
    PlatformTransactionManager transactionManager;

    private final String username = "invalidated-" + UUID.randomUUID();
    private final UserDetails principal = org.springframework.security.core.userdetails.User
            .withUsername(username).password("x").authorities(List.of()).build();

    private String session() {
        String id = UUID.randomUUID().toString();
        registry.registerNewSession(id, principal);
        return id;
    }

    private boolean expired(String id) {
        return registry.getSessionInformation(id).isExpired();
    }

    @AfterEach
    void forgetSessions() {
        registry.getAllSessions(principal, true).forEach(s -> registry.removeSessionInformation(s.getSessionId()));
    }

    @Test
    void aSessionCreatedBetweenTheRevocationCallAndTheCommitIsRevokedToo() {
        String before = session();
        String[] between = new String[1];

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            invalidator.expireSessionsOf(username);
            between[0] = session();
        });

        assertThat(expired(before)).isTrue();
        assertThat(expired(between[0])).isTrue();
    }

    @Test
    void aRolledBackChangeRevokesNothing() {
        String id = session();

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            invalidator.expireSessionsOf(username);
            throw new IllegalStateException("rolled back");
        })).isInstanceOf(IllegalStateException.class);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            invalidator.expireSessionsOf(username);
            tx.setRollbackOnly();
        });

        assertThat(expired(id)).isFalse();
    }

    @Test
    void theKeptSessionSurvivesTheDeferredRevocation() {
        String kept = session();
        String other = session();

        new TransactionTemplate(transactionManager).executeWithoutResult(
                tx -> invalidator.expireSessionsExcept(username, kept));

        assertThat(expired(kept)).isFalse();
        assertThat(expired(other)).isTrue();
    }

    @Test
    void withoutATransactionTheSessionsExpireAtOnce() {
        String id = session();

        invalidator.expireSessionsOf(username);

        assertThat(expired(id)).isTrue();
    }
}
