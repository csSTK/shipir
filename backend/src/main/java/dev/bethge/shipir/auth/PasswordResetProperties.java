package dev.bethge.shipir.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Bound from {@code shipir.password-reset.*}. Besides the per-code attempt cap there is a per-account budget over
 * {@code budgetWindow}: at most {@code maxFailedGuesses} failed guesses (over all codes) and {@code maxIssuedCodes}
 * issued codes, so an attacker cannot keep guessing by requesting fresh codes.
 */
@ConfigurationProperties("shipir.password-reset")
public record PasswordResetProperties(@DefaultValue("5m") Duration codeTtl, @DefaultValue("5") int maxAttempts,
                                      @DefaultValue("24h") Duration budgetWindow,
                                      @DefaultValue("10") int maxFailedGuesses,
                                      @DefaultValue("5") int maxIssuedCodes) {
}
