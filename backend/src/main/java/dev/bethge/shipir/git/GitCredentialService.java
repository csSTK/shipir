package dev.bethge.shipir.git;

import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.git.dto.GitConnectionTestRequest;
import dev.bethge.shipir.git.dto.GitConnectionTestResponse;
import dev.bethge.shipir.git.dto.GitCredentialRequest;
import dev.bethge.shipir.git.dto.GitCredentialResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Service
public class GitCredentialService {

    private final GitCredentialRepository credentials;
    private final UserRepository users;
    private final SecretCipher cipher;
    private final GitRemoteChecker checker;
    private final Clock clock;

    GitCredentialService(GitCredentialRepository credentials, UserRepository users, SecretCipher cipher,
                         GitRemoteChecker checker, Clock clock) {
        this.credentials = credentials;
        this.users = users;
        this.cipher = cipher;
        this.checker = checker;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<GitCredentialResponse> list() {
        return credentials.findAll().stream()
                .sorted(Comparator.comparing(GitCredential::getName, String.CASE_INSENSITIVE_ORDER))
                .map(GitCredentialService::toResponse)
                .toList();
    }

    @Auditable(action = "GIT_CREDENTIAL_CREATE", targetType = "GIT_CREDENTIAL", targetId = "#result?.id")
    GitCredentialResponse create(GitCredentialRequest request, String username) {
        if (request.token() == null || request.token().isBlank()) {
            throw new GitException(HttpStatus.BAD_REQUEST, "TOKEN_REQUIRED", "A token is required");
        }
        requireKey();
        if (credentials.existsByName(request.name())) {
            throw nameTaken();
        }
        String host = GitHostBinding.normalize(request.host());
        UUID ownerId = users.findByUsername(username).orElseThrow().getId();
        GitCredential c = new GitCredential(request.name(), host, request.username(), cipher.encrypt(request.token()),
                hint(request.token()), ownerId, clock.instant());
        try {
            return toResponse(credentials.saveAndFlush(c));
        } catch (DataIntegrityViolationException e) {
            throw nameTaken();
        }
    }

    @Auditable(action = "GIT_CREDENTIAL_UPDATE", targetType = "GIT_CREDENTIAL", targetId = "#id",
            before = "hostOf(#id)", details = "{'oldHost': #before, 'newHost': #result?.host()}")
    @Transactional
    GitCredentialResponse update(UUID id, GitCredentialRequest request) {
        GitCredential c = find(id);
        String host = GitHostBinding.normalize(request.host());
        if (!c.getName().equals(request.name()) && credentials.existsByName(request.name())) {
            throw nameTaken();
        }
        boolean newToken = request.token() != null && !request.token().isBlank();
        // Both sides are normalised; any remaining difference (even an explicit default port) counts as another host.
        // An unbound credential (no host yet) needs the token too.
        if (!newToken && !host.equals(c.getHost())) {
            throw new GitException(HttpStatus.BAD_REQUEST, "TOKEN_REQUIRED",
                    "The stored token is not sent to a different host: enter the access token again");
        }
        if (newToken) {
            requireKey();
            c.replaceToken(cipher.encrypt(request.token()), hint(request.token()));
        }
        c.update(request.name(), host, request.username(), clock.instant());
        try {
            credentials.flush();
        } catch (DataIntegrityViolationException e) {
            throw nameTaken();
        }
        return toResponse(c);
    }

    /**
     * Audit helper: the host a credential is bound to right now (null if unknown). Hosts are not secrets. Update
     * always records old and new host, also when unchanged, so a repointed token is visible in the audit log.
     */
    public String hostOf(UUID id) {
        return credentials.findById(id).map(GitCredential::getHost).orElse(null);
    }

    @Auditable(action = "GIT_CREDENTIAL_DELETE", targetType = "GIT_CREDENTIAL", targetId = "#id")
    @Transactional
    public void delete(UUID id) {
        GitCredential c = find(id);
        if (credentials.countDeploymentsUsing(id) > 0) {
            throw new GitException(HttpStatus.CONFLICT, "CREDENTIAL_IN_USE",
                    "The credential is used by at least one deployment");
        }
        credentials.delete(c);
        try {
            credentials.flush();
        } catch (DataIntegrityViolationException e) {
            // a deployment referenced it between the check and the delete (FK is RESTRICT)
            throw new GitException(HttpStatus.CONFLICT, "CREDENTIAL_IN_USE",
                    "The credential is used by at least one deployment");
        }
    }

    /** Not transactional: the network call must not hold a database connection. */
    GitConnectionTestResponse test(UUID id, GitConnectionTestRequest request) {
        checker.validateUrl(request.repoUrl());
        GitCredential c = credentials.findById(id).orElseThrow(GitCredentialService::notFound);
        if (!GitHostBinding.matches(c.getHost(), URI.create(request.repoUrl().trim()))) {
            throw new GitException(HttpStatus.BAD_REQUEST, "CREDENTIAL_HOST_MISMATCH", GitRepositoryService.MISMATCH_MESSAGE);
        }
        requireKey();
        String token = cipher.decrypt(c.getTokenCiphertext());
        return new GitConnectionTestResponse(checker.check(request.repoUrl(), c.getHost(), c.getUsername(), token));
    }

    private GitCredential find(UUID id) {
        return credentials.findById(id).orElseThrow(GitCredentialService::notFound);
    }

    private void requireKey() {
        if (!cipher.isConfigured()) {
            throw new GitException(HttpStatus.CONFLICT, "ENCRYPTION_KEY_MISSING",
                    "Git credentials need shipir.encryption-key (SHIPIR_ENCRYPTION_KEY) to store their token");
        }
    }

    /** Masked display value: the last four characters of a long token, otherwise only dots. */
    static String hint(String token) {
        String t = token.trim();
        return t.length() >= 12 ? "••••" + t.substring(t.length() - 4) : "••••";
    }

    private static GitException notFound() {
        return new GitException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND", "Git credential not found");
    }

    private static GitException nameTaken() {
        return new GitException(HttpStatus.CONFLICT, "CREDENTIAL_NAME_TAKEN",
                "A Git credential with this name already exists");
    }

    private static GitCredentialResponse toResponse(GitCredential c) {
        return new GitCredentialResponse(c.getId(), c.getName(), c.getHost(), c.getUsername(), c.getTokenHint(),
                c.getCreatedAt(), c.getUpdatedAt());
    }
}
