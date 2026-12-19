package dev.bethge.shipir.auth;

/** Delivery port for reset codes (mail later). Implementations must never log the code. */
public interface PasswordResetCodeSender {

    void send(User user, String code);

    /**
     * Whether a sent code can actually reach the user. Password reset is only offered (issued, accepted) when this
     * is true; the default no-op sender says false, so no code is ever stored that nobody could receive.
     */
    default boolean deliversCodes() {
        return true;
    }
}
