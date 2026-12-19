package dev.bethge.shipir.auth.dto;

/** Whether self-service password reset works at all (a mailer is configured); no user data. */
public record PasswordResetAvailabilityResponse(boolean available) {
}
