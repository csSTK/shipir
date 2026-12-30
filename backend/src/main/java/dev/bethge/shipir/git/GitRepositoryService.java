package dev.bethge.shipir.git;

import dev.bethge.shipir.common.security.EncryptionKeyMissingException;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.common.security.SecretDecryptionException;
import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.common.util.SecureFiles;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TagOpt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collection;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Shallow clone/fetch of one ref through JGit (no git binary, no shell) into a deployment's checkout directory, and reading
 * of the compose file from it. The token is decrypted only for the call and handed to a {@link CredentialsProvider};
 * it never ends up in a URL, log line, exception message or the on-disk git config. JGit messages are not forwarded.
 */
@Service
public class GitRepositoryService {

    private static final Logger log = LoggerFactory.getLogger(GitRepositoryService.class);
    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{40}");
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}");
    private static final String TARGET_REF = "refs/shipir/target";
    private static final long MAX_COMPOSE_BYTES = 500_000;
    static final String MISMATCH_MESSAGE = "The credential is bound to a different host than the repository URL";

    private final GitCredentialRepository credentials;
    private final SecretCipher cipher;
    private final GitRemoteChecker checker;
    private final GitProperties properties;
    private final GitObjectStore store;

    GitRepositoryService(GitCredentialRepository credentials, SecretCipher cipher, GitRemoteChecker checker,
                         GitProperties properties, GitObjectStore store) {
        this.store = store;
        this.credentials = credentials;
        this.cipher = cipher;
        this.checker = checker;
        this.properties = properties;
    }

    /**
     * Branch, tag or commit name as {@link #sync} looks it up: starts with a letter or digit (no option injection),
     * only {@code A-Za-z0-9._/-}, at most 200 characters, no {@code ..}, {@code //}, {@code /.}, trailing slash or
     * {@code .lock}. Surrounding whitespace is trimmed first; the trimmed ref is returned, so callers use that value
     * and never trim again. Fails with 400 INVALID_GIT_REF. Callers may reject early; {@link #sync} and
     * {@link #remoteCommit} check again so no path can bypass it.
     */
    public static String validateRef(String ref) {
        String r = ref == null ? "" : ref.trim();
        if (!REF.matcher(r).matches() || r.contains("..") || r.contains("//") || r.endsWith("/") || r.endsWith(".lock")
                || r.contains("/.")) {
            throw new GitOperationException(HttpStatus.BAD_REQUEST, "INVALID_GIT_REF", "Invalid Git branch, tag or commit");
        }
        return r;
    }

    /** Same rules as the connection test: absolute https URL (http only with the test flag), no userinfo. */
    public void validateUrl(String repoUrl) {
        try {
            checker.validateUrl(repoUrl);
        } catch (GitException e) {
            throw new GitOperationException(e.status(), e.code(), e.getMessage());
        }
    }

    /**
     * Fails with 400 CREDENTIAL_HOST_MISMATCH unless the credential is bound to the host of {@code repoUrl}, and with 404
     * if it does not exist. Callers use it to reject early; {@link #sync}, {@link #ensureCommit} and {@link #remoteCommit}
     * enforce it again right where the token is read, so no path can bypass it. {@code credentialId == null} passes.
     */
    public void requireCredentialForUrl(UUID credentialId, String repoUrl) {
        if (credentialId != null) {
            credentialFor(credentialId, repoUrl);
        }
    }

    /** True if a credential with this id exists. */
    public boolean credentialExists(UUID credentialId) {
        return credentials.existsById(credentialId);
    }

    /**
     * Fetches {@code ref} (branch, tag or full commit SHA) with depth 1, checks that commit out into {@code repoDir}
     * and returns it together with the compose file at {@code composePath}. Not transactional: it does network I/O.
     * JGit only works in the checkout's {@link GitObjectStore}; {@link StoreCheckout} writes the working tree.
     *
     * @param credentialId optional; null for public repositories
     */
    public GitCheckout sync(Path repoDir, String repoUrl, String ref, String composePath, UUID credentialId) {
        validateUrl(repoUrl);
        String gitRef = validateRef(ref);
        CredentialsProvider provider = provider(credentialId, repoUrl);
        boolean absent = !Files.exists(repoDir, LinkOption.NOFOLLOW_LINKS);
        boolean gitLeft = Files.exists(repoDir.resolve(".git"), LinkOption.NOFOLLOW_LINKS);
        prepare(repoDir);
        // reject a traversing/absolute path before any network traffic (the final check follows the checkout)
        composeFile(repoDir, composePath);

        String commit = null;
        CloneGuard.Violation violation;
        try (GitObjectStore.Lease lease = store.lock(repoDir)) {
            if (absent) {
                lease.wipe(); // no checkout, no history: as if the Git directory were inside it
            }
            long maxBytes = properties.maxCheckoutSize().toBytes();
            Optional<String> previous = lease.checkedOut();
            Attempt attempt = attempt(lease, repoDir, gitLeft, repoUrl.trim(), gitRef, provider, 0);
            // old objects must never be why a repository is too large: keep only the checked-out commit and try once
            // more. Its objects are needed to check out the next one, so they do not count while it is still that one
            if (attempt.violation() == CloneGuard.Violation.TOO_LARGE && !attempt.targetTooLarge() && !absent) {
                OptionalLong kept = lease.compact(repoDir, 0, properties.cloneTimeout());
                if (kept.isPresent()) {
                    long allowance = previous.equals(lease.checkedOut()) ? kept.getAsLong() : 0;
                    attempt = attempt(lease, repoDir, gitLeft, repoUrl.trim(), gitRef, provider, allowance);
                }
            }
            commit = attempt.commit();
            violation = attempt.violation();
            if (violation == null) {
                // the verdict is in: compaction cannot make this sync fail any more
                lease.compact(repoDir, maxBytes, properties.cloneTimeout());
            }
            if (violation != null && absent) {
                lease.wipe();
            }
        }
        if (violation != null) {
            if (absent) {
                // only a checkout this call created is removed; an existing one may back a running stack
                CloneGuard.deleteQuietly(repoDir);
            }
            log.warn("Git checkout aborted: {}", violation);
            throw violation == CloneGuard.Violation.TIMEOUT
                    ? new GitOperationException(HttpStatus.GATEWAY_TIMEOUT, "GIT_CLONE_TIMEOUT",
                            "Reading the repository took too long")
                    : new GitOperationException(HttpStatus.PAYLOAD_TOO_LARGE, "GIT_REPO_TOO_LARGE",
                            "The repository is larger than the allowed checkout size");
        }
        return new GitCheckout(commit, readComposeFile(repoDir, composePath, null));
    }

    /**
     * One fetch and checkout under its own guard. A failure after the guard tripped is not thrown: the guard's
     * violation is the result then.
     *
     * @param allowance store bytes of the checked-out commit, which do not count while another one is fetched
     */
    private Attempt attempt(GitObjectStore.Lease lease, Path repoDir, boolean gitLeft, String url, String gitRef,
                            CredentialsProvider provider, long allowance) {
        long maxBytes = properties.maxCheckoutSize().toBytes();
        CloneGuard guard = new CloneGuard(repoDir, lease.dir(), maxBytes + allowance,
                properties.cloneTimeout().toNanos());
        String commit = null;
        try (Repository repository = lease.open(repoDir); Git git = new Git(repository)) {
            boolean first = repository.resolve("HEAD") == null; // nothing was checked out from this store yet
            if (first) {
                lease.discardObjects();
            }
            commit = fetch(git, url, gitRef, provider, guard);
            if (guard.check() == null) {
                if (first) {
                    long recalled = recallEarlierFiles(git, lease.dir(), repoDir, gitLeft, url, provider, guard);
                    if (recalled > 0) {
                        guard = new CloneGuard(repoDir, lease.dir(), maxBytes + recalled, guard.remainingNanos());
                    }
                }
                // what the store and the checkout hold afterwards, shared objects included, before any file changes
                ObjectId target = ObjectId.fromString(commit);
                CloneGuard deadline = new CloneGuard(null, null, Long.MAX_VALUE, guard.remainingNanos());
                if (lease.footprint(repository, target, deadline)
                        + StoreCheckout.size(repository, target, deadline) > maxBytes) {
                    return new Attempt(commit, CloneGuard.Violation.TOO_LARGE, true);
                }
                StoreCheckout.reset(repository, repoDir, ObjectId.fromString(commit));
                lease.remember(ObjectId.fromString(commit));
                guard.check();
            }
        } catch (GitAPIException | IOException | RuntimeException e) {
            if (guard.check() == null) {
                if (e instanceof RuntimeException r) {
                    throw r;
                }
                log.warn("Git checkout failed: {}", e.getClass().getSimpleName());
                throw new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_UNREACHABLE",
                        "The repository could not be read");
            }
        }
        return new Attempt(commit, guard.violation(), false);
    }

    /** {@code targetTooLarge}: the commit itself does not fit, whatever else the store holds. */
    private record Attempt(String commit, CloneGuard.Violation violation, boolean targetTooLarge) {
    }

    /**
     * Makes the checkout match {@code commitSha} (deploy and rollback run the files of a recorded version). If the
     * commit is already in the checkout's store (fetched before) the working tree is written without network access;
     * otherwise the commit is fetched like a SHA ref by {@link #sync}.
     */
    public GitCheckout ensureCommit(Path repoDir, String repoUrl, String commitSha, String composePath,
                                    UUID credentialId) {
        if (commitSha == null || !SHA.matcher(commitSha).matches()) {
            return sync(repoDir, repoUrl, commitSha, composePath, credentialId);
        }
        try (GitObjectStore.Lease lease = store.lock(repoDir)) {
            if (lease.exists()) {
                prepare(repoDir);
                composeFile(repoDir, composePath);
                try (Repository repository = lease.open(repoDir)) {
                    ObjectId local = repository.resolve(commitSha + "^{commit}");
                    // without a finished checkout the files to delete are not known yet: sync finds them out
                    if (local != null && repository.resolve("HEAD") != null) {
                        StoreCheckout.reset(repository, repoDir, local);
                        lease.remember(local);
                        return new GitCheckout(local.name(), readComposeFile(repoDir, composePath, null));
                    }
                } catch (GitAPIException | IOException e) {
                    log.warn("Local git check failed: {}", e.getClass().getSimpleName());
                }
            }
        }
        try {
            return sync(repoDir, repoUrl, commitSha, composePath, credentialId);
        } catch (GitOperationException e) {
            // servers that refuse single commits answer like an unreachable one
            if (e.code().equals("GIT_REF_NOT_FOUND") || e.code().equals("GIT_UNREACHABLE")) {
                throw new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_COMMIT_UNAVAILABLE",
                        "This older version is not stored on the Shipir server and the Git server did not provide it "
                                + "(it may be unreachable, have removed the commit, or not allow fetching a single "
                                + "one). Redeploy the latest version instead.");
            }
            throw e;
        }
    }

    /** The commit the checkout in {@code repoDir} is on, read locally (no network); null if there is no readable checkout. */
    public String headCommit(Path repoDir) {
        if (!Files.isDirectory(repoDir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (GitObjectStore.Lease lease = store.lock(repoDir)) {
            if (!lease.exists()) {
                return null;
            }
            try (Repository repository = lease.open(repoDir)) {
                ObjectId head = repository.resolve("HEAD^{commit}");
                return head == null ? null : head.name();
            } catch (IOException | RuntimeException e) {
                log.warn("Local git check failed: {}", e.getClass().getSimpleName());
                return null;
            }
        }
    }

    /**
     * The commit {@code ref} points to on the remote right now, via {@code ls-remote} only (nothing is downloaded).
     * Annotated tags are peeled to their commit, so the value equals what {@link #sync} would check out. A full commit
     * SHA is returned as is.
     */
    public String remoteCommit(String repoUrl, String ref, UUID credentialId) {
        validateUrl(repoUrl);
        String gitRef = validateRef(ref);
        CredentialsProvider provider = provider(credentialId, repoUrl);
        if (SHA.matcher(gitRef).matches()) {
            return gitRef.toLowerCase();
        }
        Ref found = lookupRemoteRef(repoUrl.trim(), gitRef, provider,
                new CloneGuard(null, null, Long.MAX_VALUE, properties.cloneTimeout().toNanos()));
        ObjectId peeled = found.getPeeledObjectId();
        return (peeled != null ? peeled : found.getObjectId()).name();
    }

    /**
     * For the first checkout from a store: a checkout made by an earlier version (or with a store since rebuilt) holds
     * files of a commit the store does not know. That commit is fetched, so the reset deletes what is gone since. The old
     * {@code .git} is container-writable: a forged {@code HEAD} can only pick another commit of the same repository.
     * A fetch may fail for a passing reason, so the files are only given up on after two failures in a row.
     * That commit is not part of the checkout's size: it may add up to the cap once more, until it is compacted away.
     *
     * @return the bytes it added to the store
     */
    private long recallEarlierFiles(Git git, Path storeDir, Path repoDir, boolean gitLeft, String url,
                                    CredentialsProvider provider, CloneGuard guard) throws GitAPIException, IOException {
        Optional<String> noted = StoreCheckout.recordedCommit(storeDir, GitObjectStore.PREVIOUS);
        if (noted.isEmpty() && !gitLeft) {
            return 0;
        }
        ObjectId earlier = noted.or(() -> StoreCheckout.recordedCommit(repoDir, ".git/")).map(ObjectId::fromString)
                .orElseThrow(() -> previousFilesUnknown(storeDir, repoDir));
        Path failedBefore = storeDir.resolve(GitObjectStore.RECALL_FAILED);
        long before = CloneGuard.size(storeDir);
        long added = 0;
        try {
            if (!git.getRepository().getObjectDatabase().has(earlier)) {
                long used = CloneGuard.size(repoDir) - CloneGuard.size(repoDir.resolve(".git")) + before;
                fetch(git, url, earlier.name(), provider, new CloneGuard(repoDir, storeDir,
                        used + properties.maxCheckoutSize().toBytes(), guard.remainingNanos()));
                added = CloneGuard.size(storeDir) - before;
            }
            StoreCheckout.seedIndex(git.getRepository(), earlier);
            Files.deleteIfExists(failedBefore);
            return added;
        } catch (GitAPIException | IOException | GitOperationException e) {
            if (guard.remainingNanos() <= 0) {
                throw e; // reported as a timeout; the next run tries again
            }
            if (Files.exists(failedBefore, LinkOption.NOFOLLOW_LINKS)) {
                throw previousFilesUnknown(storeDir, repoDir);
            }
            Files.createFile(failedBefore);
            if (e instanceof GitOperationException o && !o.code().equals("GIT_REF_NOT_FOUND")) {
                throw o;
            }
            // not "ref not found": the ref that was asked for is there
            throw new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_UNREACHABLE",
                    "The files of the last version could not be fetched. Run the action again.");
        }
    }

    private String fetch(Git git, String url, String ref, CredentialsProvider provider, CloneGuard guard)
            throws GitAPIException, IOException {
        String source = resolveRemoteRef(url, ref, provider, guard);
        // a stale target from the previous sync must never be mistaken for the result of this fetch
        RefUpdate stale = git.getRepository().updateRef(TARGET_REF);
        stale.setForceUpdate(true);
        if (git.getRepository().exactRef(TARGET_REF) != null) {
            stale.delete();
        }
        try {
            FetchCommand fetch = git.fetch().setRemote(url)
                    .setRefSpecs(new RefSpec("+" + source + ":" + TARGET_REF))
                    .setDepth(1)
                    .setTagOpt(TagOpt.NO_TAGS)
                    .setTimeout((int) Math.max(1, Math.min(timeoutSeconds(), guard.remainingNanos() / 1_000_000_000L)))
                    .setProgressMonitor(guard)
                    .setCredentialsProvider(provider);
            checker.guard(fetch);
            bounded(fetch::call, guard);
        } catch (TransportException e) {
            throw map(e, SHA.matcher(ref).matches());
        }
        ObjectId id = git.getRepository().resolve(TARGET_REF + "^{commit}");
        if (id == null && SHA.matcher(ref).matches()) {
            id = git.getRepository().resolve(ref + "^{commit}");
        }
        if (id == null) {
            throw refNotFound();
        }
        return id.name();
    }

    /** Finds the full remote ref name for a branch or tag name; a commit SHA is fetched as is. */
    private String resolveRemoteRef(String url, String ref, CredentialsProvider provider, CloneGuard guard) {
        if (SHA.matcher(ref).matches()) {
            return ref.toLowerCase();
        }
        return lookupRemoteRef(url, ref, provider, guard).getName();
    }

    /**
     * ls-remote bounded by the guard's overall deadline (JGit's own timeout only fires on silence, so a server dripping
     * the ref advertisement could otherwise hold the caller). The call runs on its own thread; on timeout it is
     * abandoned and ends by itself at the latest on the transport's inactivity timeout.
     */
    private static <T> T bounded(java.util.concurrent.Callable<T> call, CloneGuard guard) throws GitAPIException {
        FutureTask<T> task = new FutureTask<>(call);
        Thread.ofVirtual().start(task);
        try {
            return task.get(Math.max(1, guard.remainingNanos()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            guard.check();
            throw new GitOperationException(HttpStatus.GATEWAY_TIMEOUT, "GIT_CLONE_TIMEOUT",
                    "Reading the repository took too long");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            throw new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_UNREACHABLE", "The repository could not be read");
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case GitAPIException g -> throw g;
                case RuntimeException r -> throw r;
                default -> throw new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_UNREACHABLE",
                        "The repository could not be read");
            }
        }
    }

    private Ref lookupRemoteRef(String url, String ref, CredentialsProvider provider, CloneGuard guard) {
        Collection<Ref> remote;
        LsRemoteCommand lsRemote = Git.lsRemoteRepository().setRemote(url).setHeads(true).setTags(true)
                .setTimeout((int) Math.max(1, Math.min(timeoutSeconds(), guard.remainingNanos() / 1_000_000_000L)))
                .setCredentialsProvider(provider);
        checker.guard(lsRemote);
        try {
            remote = bounded(lsRemote::call, guard);
        } catch (TransportException e) {
            throw map(e, false);
        } catch (GitAPIException e) {
            log.warn("Git ls-remote failed: {}", e.getClass().getSimpleName());
            throw new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_UNREACHABLE", "The repository could not be read");
        }
        if (guard.check() == CloneGuard.Violation.TIMEOUT) {
            throw new GitOperationException(HttpStatus.GATEWAY_TIMEOUT, "GIT_CLONE_TIMEOUT",
                    "Reading the repository took too long");
        }
        for (String candidate : new String[]{ref, Constants.R_HEADS + ref, Constants.R_TAGS + ref}) {
            if (candidate.startsWith("refs/")) {
                for (Ref r : remote) {
                    if (r.getName().equals(candidate)) {
                        return r;
                    }
                }
            }
        }
        throw refNotFound();
    }

    static GitOperationException map(TransportException e, boolean byCommit) {
        String outcome = GitRemoteChecker.classify(e);
        log.warn("Git transport failed: {}", outcome);
        return switch (outcome) {
            case GitRemoteChecker.AUTH_FAILED -> new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_AUTH_FAILED",
                    "The repository rejected the credential or requires one");
            case GitRemoteChecker.NOT_FOUND -> new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_REPO_NOT_FOUND",
                    "The repository was not found");
            default -> byCommit && GitRemoteChecker.isMissingFetchSpec(e) ? refNotFound()
                    : new GitOperationException(HttpStatus.BAD_GATEWAY, "GIT_UNREACHABLE", "The repository could not be reached");
        };
    }

    /** Raised once: forgets the earlier checkout, so the next run goes on without knowing its files. */
    private static GitOperationException previousFilesUnknown(Path storeDir, Path repoDir) {
        StoreCheckout.removeGitDirectory(repoDir);
        CloneGuard.deleteQuietly(storeDir.resolve(GitObjectStore.PREVIOUS));
        CloneGuard.deleteQuietly(storeDir.resolve(GitObjectStore.RECALL_FAILED));
        return new GitOperationException(HttpStatus.CONFLICT, "GIT_PREVIOUS_FILES_UNKNOWN",
                "Shipir could not tell which files the last version had, so files that were removed from the "
                        + "repository may stay in the deployment. Run the action again to continue.");
    }

    private static GitOperationException refNotFound() {
        return new GitOperationException(HttpStatus.BAD_REQUEST, "GIT_REF_NOT_FOUND",
                "The branch, tag or commit was not found in the repository");
    }

    private GitCredential credentialFor(UUID credentialId, String repoUrl) {
        GitCredential c = credentials.findById(credentialId).orElseThrow(() -> new GitOperationException(
                HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND", "Git credential not found"));
        URI uri;
        try {
            uri = new URI(repoUrl.trim());
        } catch (URISyntaxException e) {
            uri = null;
        }
        if (!GitHostBinding.matches(c.getHost(), uri)) {
            log.warn("Git credential {} refused for a repository on another host", credentialId);
            throw new GitOperationException(HttpStatus.BAD_REQUEST, "CREDENTIAL_HOST_MISMATCH", MISMATCH_MESSAGE);
        }
        return c;
    }

    /** The only place a token is decrypted for a repository operation; it checks the host binding first. */
    private CredentialsProvider provider(UUID credentialId, String repoUrl) {
        if (credentialId == null) {
            return null;
        }
        GitCredential c = credentialFor(credentialId, repoUrl);
        try {
            return new HostBoundCredentialsProvider(c.getHost(), c.getUsername(), cipher.decrypt(c.getTokenCiphertext()));
        } catch (EncryptionKeyMissingException e) {
            throw new GitOperationException(HttpStatus.CONFLICT, "ENCRYPTION_KEY_MISSING",
                    "Git credentials need shipir.encryption-key (SHIPIR_ENCRYPTION_KEY)");
        } catch (SecretDecryptionException e) {
            throw new GitOperationException(HttpStatus.BAD_GATEWAY, "DECRYPTION_FAILED",
                    "The stored Git credential could not be decrypted");
        }
    }

    private static void prepare(Path repoDir) {
        try {
            if (Files.isSymbolicLink(repoDir)) {
                throw new IOException("The checkout directory is a symbolic link");
            }
            if (!Files.exists(repoDir, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(repoDir, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(new IOException("Could not prepare checkout directory"));
        }
    }

    /** Validated location of the compose file (traversal, absolute and existing symlink-out paths are refused). */
    private static Path composeFile(Path repoDir, String composePath) {
        try {
            return PathValidationUtil.resolve(repoDir, composePath);
        } catch (PathValidationException e) {
            throw invalidComposePath();
        }
    }

    private static GitOperationException invalidComposePath() {
        return new GitOperationException(HttpStatus.BAD_REQUEST, "INVALID_COMPOSE_PATH",
                "The compose file path must be a relative path inside the repository");
    }

    /**
     * Reads the compose file from the checkout through no-follow directory handles ({@link SecureFiles}), so a link that
     * a repository (or a racing process) puts in place after the path check is refused instead of followed. The file the
     * subprocess later runs is still addressed by path; that is inherent to {@code docker compose -f}.
     */
    static String readComposeFile(Path repoDir, String composePath, Consumer<String> seam) {
        Path file = composeFile(repoDir, composePath);
        String rel = repoDir.relativize(file).toString().replace('\\', '/');
        try (SecureFiles.Parent parent = SecureFiles.openParent(repoDir, rel, false, seam)) {
            if (!parent.dir().isRegularFile(parent.name())) {
                throw composeNotFound("The compose file does not exist in the repository at this ref");
            }
            byte[] bytes = parent.dir().readAll(parent.name(), MAX_COMPOSE_BYTES);
            if (bytes.length > MAX_COMPOSE_BYTES) {
                throw new GitOperationException(HttpStatus.BAD_REQUEST, "COMPOSE_FILE_TOO_LARGE",
                        "The compose file is larger than 500 KB");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (PathValidationException e) {
            throw invalidComposePath();
        } catch (NoSuchFileException e) {
            throw composeNotFound("The compose file does not exist in the repository at this ref");
        } catch (IOException e) {
            throw composeNotFound("The compose file could not be read");
        }
    }

    private static GitOperationException composeNotFound(String message) {
        return new GitOperationException(HttpStatus.BAD_REQUEST, "COMPOSE_FILE_NOT_FOUND", message);
    }

    private int timeoutSeconds() {
        return (int) Math.max(1, properties.connectTimeout().toSeconds());
    }
}
