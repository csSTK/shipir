package dev.bethge.shipir.common.security;

/**
 * All HTTP sessions of the user were revoked, except {@code keptHttpSessionId} (null: none is kept). Whatever is
 * bound to a revoked session and outlives its requests (WebSockets, consoles) has to end.
 */
public record SessionsRevokedEvent(String username, String keptHttpSessionId) {
}
