package dev.bethge.shipir.auth;

import dev.bethge.shipir.auth.stepup.StepUpSession;
import dev.bethge.shipir.common.security.SessionUserChangedEvent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

/** The last step of every sign-in (password, second factor, single sign-on): binds a user to the HTTP session. */
@Component
public class SessionSignIn {

    private final SessionAuthenticationStrategy sessionAuthenticationStrategy;
    private final SecurityContextRepository securityContextRepository;
    private final SessionRegistry registry;
    private final UserRepository users;
    private final ApplicationEventPublisher events;

    SessionSignIn(SessionAuthenticationStrategy sessionAuthenticationStrategy,
                  SecurityContextRepository securityContextRepository, SessionRegistry registry, UserRepository users,
                  ApplicationEventPublisher events) {
        this.sessionAuthenticationStrategy = sessionAuthenticationStrategy;
        this.securityContextRepository = securityContextRepository;
        this.registry = registry;
        this.users = users;
        this.events = events;
    }

    /**
     * Rotates the session id and CSRF token and stores the security context. {@code verifiedMarker} is the
     * {@link CredentialMarker} of what was checked: if the account has changed since, the session is ended and false
     * returned. A change that commits after this comparison finds the session registered and expires it.
     */
    public boolean signIn(Authentication authentication, String verifiedMarker, HttpServletRequest request,
                          HttpServletResponse response) {
        String username = authentication.getName();
        // Before the rotation, while the session still has the id everything is bound to; and again after it, for what
        // was bound in between.
        handOver(request, username);
        sessionAuthenticationStrategy.onAuthentication(authentication, request, response);
        handOver(request, username);
        if (!isCurrent(username, verifiedMarker)) {
            discard(request);
            return false;
        }
        // The id rotation keeps session attributes: an earlier SSO user's auth_time must not count for this user
        StepUpSession.clear(request.getSession(true));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
        return true;
    }

    /** {@code username} is taking over the session: ends what other users still have bound to it. */
    public void handOver(HttpServletRequest request, String username) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            events.publishEvent(new SessionUserChangedEvent(session.getId(), username));
        }
    }

    /** Is the account still in the state the marker was taken from? */
    public boolean isCurrent(String username, String marker) {
        return users.findByUsername(username).map(CredentialMarker::of).filter(m -> m.equals(marker)).isPresent();
    }

    private void discard(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            registry.removeSessionInformation(session.getId());
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
    }
}
