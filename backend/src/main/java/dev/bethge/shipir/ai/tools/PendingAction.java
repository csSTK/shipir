package dev.bethge.shipir.ai.tools;

import java.time.Instant;
import java.util.Map;

/**
 * A write tool call waiting for the user's yes. Shown to the user to confirm; the {@code token} is the only way to
 * run it ({@link AiToolRegistry#executeConfirmed}). The registry keeps the real arguments; {@code arguments} here is
 * for display only, with {@code env} values masked. {@code targets} names what the call acts on (environment,
 * deployment, ...), read from the database when proposing (see {@link TargetResolver}), plus env key names.
 */
public record PendingAction(String token, String toolName, String description, Map<String, Object> arguments,
                            Map<String, String> targets, Instant expiresAt) {
}
