package dev.bethge.shipir.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * A fingerprint of everything a sign-in rests on: password hash, role, disabled, SSO identity and whether a second
 * factor is required. Taken when the credentials are checked and compared once the session is registered.
 *
 * <p>A digest, so that the pending second-factor session holds no password hash. The hash is salted, so every new
 * password changes the marker, also one set by an ADMIN (which leaves {@code passwordChangedAt} null, so a timestamp
 * would not do). No {@code UserDetailsPasswordService} is configured, so a login never re-hashes; if one is added,
 * the marker has to be taken after that re-hash.
 */
public final class CredentialMarker {

    private CredentialMarker() {
    }

    public static String of(User user) {
        String state = String.join("\0", user.getPasswordHash(), user.getRole().name(),
                String.valueOf(user.isDisabled()), String.valueOf(user.getExternalIssuer()),
                String.valueOf(user.getExternalSubject()), String.valueOf(user.isTwoFactorEnabled()));
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
