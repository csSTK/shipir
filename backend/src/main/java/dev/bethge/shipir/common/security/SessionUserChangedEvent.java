package dev.bethge.shipir.common.security;

/**
 * A sign-in of {@code username} is taking over the HTTP session {@code httpSessionId}. Whatever another user still has
 * bound to that session (WebSockets, subscriptions, consoles) has to end, or it would follow the session to the new
 * user when its id is rotated. What {@code username} itself has bound to it stays.
 */
public record SessionUserChangedEvent(String httpSessionId, String username) {
}
