package dev.bethge.shipir.auth.token;

import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.auth.CredentialMarker;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.auth.token.dto.ApiTokenResponse;
import dev.bethge.shipir.auth.token.dto.CreateApiTokenRequest;
import dev.bethge.shipir.auth.token.dto.CreatedApiTokenResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A user's own API tokens. The plaintext is returned by {@link #create} and never stored or logged; audit entries
 * carry the prefix only.
 */
@Service
public class ApiTokenService {

    private final ApiTokenRepository tokens;
    private final UserRepository users;
    private final Clock clock;
    private final ApiTokenProperties properties;

    ApiTokenService(ApiTokenRepository tokens, UserRepository users, Clock clock, ApiTokenProperties properties) {
        this.tokens = tokens;
        this.users = users;
        this.clock = clock;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public List<ApiTokenResponse> list(String username) {
        return tokens.findByUserIdOrderByCreatedAtDesc(userOf(username).getId()).stream()
                .map(t -> new ApiTokenResponse(t.getId(), t.getName(), t.getPrefix(), t.getCreatedAt(), t.getExpiresAt(),
                        t.getLastUsedAt()))
                .toList();
    }

    /** The user's {@link CredentialMarker}, to take before the request is authorised and pass to {@link #create}. */
    @Transactional(readOnly = true)
    public String credentialMarker(String username) {
        return CredentialMarker.of(userOf(username));
    }

    /**
     * @throws ApiTokenException 401 UNAUTHENTICATED if the account was disabled or has changed since {@code verifiedMarker}
     * @throws ApiTokenException 400 INVALID_EXPIRY if {@code expiresAt} is not in the future or beyond the maximum lifetime
     * @throws ApiTokenException 409 TOKEN_LIMIT_REACHED if the user already holds the maximum number of tokens
     */
    @Transactional
    @Auditable(action = "API_TOKEN_CREATE", targetType = "API_TOKEN", targetId = "#result?.id",
            details = "{'prefix': #result.prefix}")
    public CreatedApiTokenResponse create(String username, CreateApiTokenRequest request, String verifiedMarker) {
        // Locked until the commit: a reset either is visible here, or waits and then revokes the new token too.
        // The lock also makes parallel creations of one user count one after the other.
        User user = users.findByUsernameForUpdate(username)
                .filter(u -> !u.isDisabled() && CredentialMarker.of(u).equals(verifiedMarker))
                .orElseThrow(ApiTokenService::unauthenticated);
        Instant now = clock.instant();
        Instant latest = now.plus(properties.maxLifetime());
        Instant expiresAt = request.expiresAt() == null ? latest : request.expiresAt();
        if (!expiresAt.isAfter(now) || expiresAt.isAfter(latest)) {
            throw new ApiTokenException(HttpStatus.BAD_REQUEST, "INVALID_EXPIRY",
                    "The expiry must be in the future and within " + properties.maxLifetime().toDays() + " days");
        }
        if (tokens.countByUserId(user.getId()) >= properties.maxPerUser()) {
            throw new ApiTokenException(HttpStatus.CONFLICT, "TOKEN_LIMIT_REACHED",
                    "At most " + properties.maxPerUser() + " API tokens are allowed per user; revoke one first");
        }
        String token = TokenCodec.newToken(ApiTokenAuthenticator.SCHEME_PREFIX);
        ApiToken saved = tokens.save(new ApiToken(user.getId(), request.name().strip(), TokenCodec.sha256Hex(token),
                TokenCodec.displayPrefix(token), now, expiresAt));
        return new CreatedApiTokenResponse(saved.getId(), saved.getName(), saved.getPrefix(), saved.getCreatedAt(),
                saved.getExpiresAt(), token);
    }

    /** @throws ApiTokenException 404 TOKEN_NOT_FOUND if the token does not exist or belongs to someone else */
    @Transactional
    @Auditable(action = "API_TOKEN_REVOKE", targetType = "API_TOKEN", targetId = "#id")
    public void revoke(String username, UUID id) {
        ApiToken token = tokens.findByIdAndUserId(id, userOf(username).getId()).orElseThrow(
                () -> new ApiTokenException(HttpStatus.NOT_FOUND, "TOKEN_NOT_FOUND", "Token not found"));
        tokens.delete(token);
    }

    /**
     * Deletes every token of the user. Called when the password changes or is reset: a credential change must end
     * all access that does not need the password, including tokens a thief may have minted from a stolen session.
     * Joins the caller's transaction, so the revocation is committed together with the new password.
     */
    @Transactional
    public void revokeAllOf(UUID userId) {
        // Same row lock as create: a creation in flight finishes first, so its new token is deleted too.
        tokens.lockUser(userId);
        tokens.deleteAllByUserId(userId);
    }

    private User userOf(String username) {
        return users.findByUsername(username).orElseThrow(ApiTokenService::unauthenticated);
    }

    private static ApiTokenException unauthenticated() {
        return new ApiTokenException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Authentication required");
    }
}
