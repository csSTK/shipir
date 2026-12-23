package dev.bethge.shipir.host;

import dev.bethge.shipir.backup.BackupService;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Removes the temporary entries that a crashed or killed backend left behind: their owners delete them in a
 * {@code finally}, which a JVM kill does not run. Runs at startup and then every ten minutes.
 *
 * <p>What is swept:
 * <ul>
 *   <li>Secrets and user data, in the system temp directory: the {@code shipir-tls-*} (client key) and
 *       {@code shipir-docker-config-*} (registry logins) directories of a compose run, the
 *       {@code shipir-backup-*.jsonl} table spools and the {@code shipir-restore-*.tar} volume copies. Stale after
 *       {@code max(1h, 2 x shipir.compose.timeout)}.</li>
 *   <li>Image build spools ({@code shipir-build-*}), stale after {@code max(6h, 2 x shipir.images.build-timeout)}: in
 *       the system temp directory by default, or in {@code shipir.images.build-temp-dir} if set. That directory is
 *       Shipir-owned, so the legacy {@code build-*} names from before the prefix existed are swept there too.</li>
 * </ul>
 *
 * <p>The age limit, not "nothing can be running at startup", protects live entries: another backend or a test run may
 * use the same temp directory. A lock would not tell which entry belongs to which process. So a leftover younger than
 * the limit survives a restart until a later run.
 *
 * <p>Only direct children of the root are considered, only if owned by the backend's own user, and only of the expected
 * kind: symlinks are never followed nor deleted. A failure is logged and never reaches the caller.
 */
@Component
class BuildTempSweeper {

    private static final Logger log = LoggerFactory.getLogger(BuildTempSweeper.class);

    /** Lower bound of the staleness threshold of build spools; the effective one is at least twice the build timeout. */
    static final Duration MIN_STALE_AFTER = Duration.ofHours(6);
    /** Lower bound for credential directories and spool files, kept short because they hold secrets. */
    private static final Duration MIN_SECRET_STALE_AFTER = Duration.ofHours(1);
    /** Spool name used before {@link ImageBuildService#SPOOL_PREFIX}; only swept in an explicitly configured dir. */
    private static final String LEGACY_PREFIX = "build-";

    private static final List<Kind> SECRET_KINDS = List.of(
            Kind.directory(ComposeExecutionService.TLS_DIR_PREFIX),
            Kind.directory(ComposeExecutionService.DOCKER_CONFIG_DIR_PREFIX),
            new Kind(BackupService.SPOOL_PREFIX, BackupService.SPOOL_SUFFIX, false),
            new Kind(VolumeBackupService.RESTORE_COPY_PREFIX, VolumeBackupService.RESTORE_COPY_SUFFIX, false));

    /** A swept name: {@code prefix*suffix}, and whether it must be a real directory or a real regular file. */
    private record Kind(String prefix, String suffix, boolean directory) {
        static Kind directory(String prefix) {
            return new Kind(prefix, "", true);
        }

        boolean matches(Path child) {
            Path name = child.getFileName();
            return name != null && name.toString().startsWith(prefix) && name.toString().endsWith(suffix)
                    && (directory ? Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                    : Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS));
        }
    }

    /** The user that files created by this process in {@code root} belong to; a seam for tests. */
    interface BackendUser {
        UserPrincipal in(Path root) throws IOException;
    }

    private final ImageBuildProperties properties;
    private final Clock clock;
    private final Duration composeTimeout;
    private final BackendUser backendUser;

    @Autowired
    BuildTempSweeper(ImageBuildProperties properties, Clock clock,
                     @Value("${shipir.compose.timeout:10m}") Duration composeTimeout) {
        this(properties, clock, composeTimeout, BuildTempSweeper::probeOwner);
    }

    BuildTempSweeper(ImageBuildProperties properties, Clock clock, Duration composeTimeout, BackendUser backendUser) {
        this.properties = properties;
        this.clock = clock;
        this.composeTimeout = composeTimeout;
        this.backendUser = backendUser;
    }

    /**
     * A spool directory's mtime reflects the build start only, so the threshold must exceed the build timeout, or a
     * live build's spool could be deleted. Twice the timeout leaves headroom for the upload and cleanup phases.
     */
    Duration staleAfter() {
        return atLeast(MIN_STALE_AFTER, properties.buildTimeout().multipliedBy(2));
    }

    private Duration secretStaleAfter() {
        return atLeast(MIN_SECRET_STALE_AFTER, composeTimeout.multipliedBy(2));
    }

    private static Duration atLeast(Duration minimum, Duration duration) {
        return duration.compareTo(minimum) > 0 ? duration : minimum;
    }

    @Scheduled(fixedDelayString = "PT10M")
    void sweep() {
        Instant now = clock.instant();
        Path systemTemp = Path.of(System.getProperty("java.io.tmpdir"));
        sweep(systemTemp, SECRET_KINDS, now.minus(secretStaleAfter()));
        String configured = properties.buildTempDir();
        if (configured == null || configured.isBlank()) {
            sweep(systemTemp, List.of(Kind.directory(ImageBuildService.SPOOL_PREFIX)), now.minus(staleAfter()));
            return;
        }
        try {
            sweepDirectory(Path.of(configured), now);
        } catch (RuntimeException e) {
            log.warn("Could not sweep temporary build directory: {}", e.getClass().getSimpleName());
        }
    }

    /** Package-private for tests: sweeps the build spools of a Shipir-owned {@code root} as if the time were {@code now}. */
    void sweepDirectory(Path root, Instant now) {
        sweep(root, List.of(Kind.directory(ImageBuildService.SPOOL_PREFIX), Kind.directory(LEGACY_PREFIX)),
                now.minus(staleAfter()));
    }

    private void sweep(Path root, List<Kind> kinds, Instant cutoff) {
        int removed = 0;
        try {
            if (!Files.isDirectory(root)) {
                return;
            }
            UserPrincipal self = backendUser.in(root);
            try (Stream<Path> children = Files.list(root)) {
                for (Path child : children.toList()) {
                    if (isStale(child, kinds, self, cutoff)) {
                        deleteTree(child);
                        removed++;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Could not sweep temporary directory: {}", e.getClass().getSimpleName());
        }
        if (removed > 0) {
            log.info("Removed {} stale temporary entries", removed);
        }
    }

    private static boolean isStale(Path child, List<Kind> kinds, UserPrincipal self, Instant cutoff) {
        if (kinds.stream().noneMatch(kind -> kind.matches(child))) {
            return false;
        }
        try {
            return self.equals(Files.getOwner(child, LinkOption.NOFOLLOW_LINKS))
                    && Files.getLastModifiedTime(child, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff);
        } catch (IOException e) {
            return false; // e.g. removed by its owner in the meantime
        }
    }

    private static UserPrincipal probeOwner(Path root) throws IOException {
        Path probe = Files.createTempFile(root, "shipir-owner-", ".probe");
        try {
            return Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    /** Walks without following links, so a symlink inside a stale directory is removed as a link, its target kept. */
    private static void deleteTree(Path entry) {
        try (Stream<Path> paths = Files.walk(entry)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("Could not delete stale temporary file: {}", e.getClass().getSimpleName());
                }
            });
        } catch (IOException | UncheckedIOException e) {
            log.warn("Could not delete stale temporary entry: {}", e.getClass().getSimpleName());
        }
    }
}
