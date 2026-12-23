package dev.bethge.shipir.auth;

import dev.bethge.shipir.common.security.SessionsRevokedEvent;
import dev.bethge.shipir.common.security.UserAccessChangedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Ends all active sessions of a user: they are marked expired in the {@link SessionRegistry}, the next request
 * on each of them is answered with 401 (see the concurrent-session filter in SecurityConfig). Marking a session
 * expired does not touch WebSockets or exec consoles that are already open, so a {@link SessionsRevokedEvent} is
 * published, on which the streaming module ends everything bound to those sessions, and a
 * {@link UserAccessChangedEvent}, on which it re-checks what the kept session may still follow.
 *
 * <p>Inside a transaction all of this happens after the commit, and not at all on rollback. Sessions live in memory, so
 * a crash between commit and revocation ends them anyway.
 */
@Component
public class SessionInvalidator {

    private final SessionRegistry registry;
    private final ApplicationEventPublisher events;

    SessionInvalidator(SessionRegistry registry, ApplicationEventPublisher events) {
        this.registry = registry;
        this.events = events;
    }

    public void expireSessionsOf(String username) {
        expireSessionsExcept(username, null);
    }

    /** Like {@link #expireSessionsOf} but keeps the session with {@code keepSessionId} (null keeps none). */
    public void expireSessionsExcept(String username, String keepSessionId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            // Only once the change is committed: a login before that still sees the old credentials, and its session
            // must be among the expired ones. Registered before the events below, so it runs before their listeners.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    // an unknown outcome may have committed: fail closed
                    if (status != STATUS_ROLLED_BACK) {
                        expire(username, keepSessionId);
                    }
                }
            });
        } else {
            expire(username, keepSessionId);
        }
        // their listeners wait for the commit themselves and drop the event on rollback
        events.publishEvent(new SessionsRevokedEvent(username, keepSessionId));
        events.publishEvent(new UserAccessChangedEvent(username));
    }

    private void expire(String username, String keepSessionId) {
        for (Object principal : registry.getAllPrincipals()) {
            if (principal instanceof UserDetails details && details.getUsername().equals(username)) {
                registry.getAllSessions(principal, false).stream()
                        .filter(s -> !s.getSessionId().equals(keepSessionId))
                        .forEach(s -> s.expireNow());
            }
        }
    }
}
