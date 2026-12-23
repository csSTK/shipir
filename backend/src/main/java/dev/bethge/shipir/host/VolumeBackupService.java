package dev.bethge.shipir.host;

import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.common.security.EncryptionKeyMissingException;
import dev.bethge.shipir.common.security.SecretDecryptionException;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.VolumeArchiveService;
import dev.bethge.shipir.host.dto.StoredVolumeBackup;
import dev.bethge.shipir.host.dto.VolumeBackupDownload;
import dev.bethge.shipir.permission.CurrentAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Backup (tar download) and restore (tar upload) of a named volume, plus the unattended backup used by schedules.
 * ADMIN/OPERATOR via SecurityConfig, and host-level OPERATE here: 404 when the host is not visible, 403 without it.
 * Volumes of the system-managed proxy (also after it was removed) and volumes that reach the host are ADMIN only ({@link SystemManagedGuard}).
 * Stored archives of a volume that reaches the host stay ADMIN only after the volume is gone or replaced: they are marked
 * ({@link VolumeBackupStore}). Unmarked archives whose volume was already gone cannot be told apart and stay as they are.
 * Archive contents never reach the audit log or the logs.
 */
@Service
@EnableConfigurationProperties(VolumeBackupProperties.class)
public class VolumeBackupService {

    static final String RESTORE_COPY_PREFIX = "shipir-restore-";
    static final String RESTORE_COPY_SUFFIX = ".tar";

    private static final Logger log = LoggerFactory.getLogger(VolumeBackupService.class);

    /** Pause before a host that could not be asked by {@link #markHostAccessArchives} is tried again. */
    private static final Duration CATCH_UP_RETRY = Duration.ofMinutes(10);

    private final Set<UUID> caughtUp = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Instant> catchUpNotBefore = new ConcurrentHashMap<>();

    private static final Pattern VOLUME_NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final DockerHostRepository hosts;
    private final HostEndpointResolver endpoints;
    private final VolumeArchiveService archives;
    private final VolumeBackupStore store;
    private final CurrentAccess access;
    private final VolumeBackupProperties properties;
    private final Clock clock;
    private final SystemManagedGuard systemManaged;
    private final UserRepository users;

    VolumeBackupService(DockerHostRepository hosts, HostEndpointResolver endpoints, VolumeArchiveService archives,
                        VolumeBackupStore store, CurrentAccess access, VolumeBackupProperties properties, Clock clock,
                        SystemManagedGuard systemManaged, UserRepository users) {
        this.users = users;
        this.systemManaged = systemManaged;
        this.hosts = hosts;
        this.endpoints = endpoints;
        this.archives = archives;
        this.store = store;
        this.access = access;
        this.properties = properties;
        this.clock = clock;
    }

    /** Opens the backup stream; the caller must close it (that removes the helper container). */
    @Auditable(action = "VOLUME_BACKUP", targetType = "VOLUME", targetId = "#volume")
    public VolumeBackupDownload backup(UUID hostId, String volume) {
        requireOperate(hostId);
        validateVolumeName(volume);
        systemManaged.requireNotSystemManagedVolume(hostId, volume);
        systemManaged.requireNoHostAccessVolume(hostId, volume);
        long max = properties.maxBytes().toBytes();
        InputStream content = call(hostId, (id, endpoint) ->
                archives.backup(id, endpoint, volume, properties.helperImage(), max));
        return new VolumeBackupDownload(content, volume + "-" + STAMP.format(clock.instant()) + ".tar");
    }

    /**
     * Extracts the uploaded tar into the existing volume (merging over what is there). A volume that a container
     * mounts is refused unless {@code confirm} is true.
     */
    @Auditable(action = "VOLUME_RESTORE", targetType = "VOLUME", targetId = "#volume",
            details = "{'confirm': #confirm, 'bytes': #file?.size}")
    public void restore(UUID hostId, String volume, MultipartFile file, boolean confirm) {
        requireOperate(hostId);
        validateVolumeName(volume);
        systemManaged.requireNotSystemManagedVolume(hostId, volume);
        systemManaged.requireNoHostAccessVolume(hostId, volume);
        if (file == null || file.isEmpty()) {
            throw new HostException(HttpStatus.BAD_REQUEST, "INVALID_ARCHIVE", "The upload is empty");
        }
        long max = properties.maxBytes().toBytes();
        if (file.getSize() > max) {
            throw sizeLimit();
        }
        call(hostId, (id, endpoint) -> {
            archives.restore(id, endpoint, volume, properties.helperImage(), file::getInputStream, max, confirm);
            return null;
        });
    }

    /**
     * Unattended run of a schedule: writes the archive to the store and applies retention. Audited as the system
     * user; no permission check (the schedule itself was created by a permitted user), except that a volume of the managed
     * proxy or one that reaches the host is only backed up while the schedule's creator is an enabled ADMIN.
     */
    @Auditable(action = "VOLUME_BACKUP", targetType = "VOLUME", targetId = "#volume", username = "'system'",
            details = "{'scheduled': true}")
    public void storeScheduledBackup(UUID hostId, String volume, int keep, UUID createdBy) {
        validateVolumeName(volume);
        boolean adminCreator = users.findById(createdBy)
                .filter(u -> u.getRole() == Role.ADMIN && !u.isDisabled()).isPresent();
        if (!adminCreator && systemManaged.isProxyVolume(hostId, volume)) {
            throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "The volume belongs to the managed proxy; only a schedule of an ADMIN may back it up");
        }
        if (!adminCreator && systemManaged.volumeReachesHost(hostId, volume)) {
            throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "The volume reaches the host; only a schedule of an ADMIN may back it up");
        }
        long max = properties.maxBytes().toBytes();
        try (InputStream content = call(hostId, (id, endpoint) ->
                archives.backup(id, endpoint, volume, properties.helperImage(), max))) {
            // asked again while the open stream's helper holds the volume, so it cannot be replaced underneath
            boolean reachesHost = systemManaged.volumeReachesHost(hostId, volume);
            if (reachesHost && !adminCreator) {
                throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                        "The volume reaches the host; only a schedule of an ADMIN may back it up");
            }
            store.write(hostId, volume, content, clock.instant(), keep, reachesHost, adminCreator);
        } catch (IOException | PathValidationException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED", "The backup could not be stored");
        }
    }

    /** Archives written by scheduled backups for this volume, newest first; marked ones only for ADMIN. */
    public List<StoredVolumeBackup> listStored(UUID hostId, String volume) {
        requireOperate(hostId);
        validateVolumeName(volume);
        systemManaged.requireNotSystemManagedVolume(hostId, volume);
        boolean admin = access.isAdmin();
        try {
            markIfReachesHost(hostId, volume);
        } catch (HostException e) {
            if (!admin) {
                throw e;
            }
            log.warn("Could not check the volume {} on host {} before listing its backups: {}", volume, hostId, e.code());
        }
        return store.list(hostId, volume).stream()
                .filter(b -> admin || !VolumeBackupStore.isAdminOnly(b.name()))
                .toList();
    }

    /**
     * Marks the older archives of every volume that currently reaches the host, so that they stay ADMIN only once the
     * volume is gone. New archives are marked when stored, so each host is only asked until it has answered once since
     * the application started; a host that cannot be asked is tried again after {@link #CATCH_UP_RETRY}.
     */
    public void markHostAccessArchives() {
        Instant now = clock.instant();
        Map<UUID, List<String>> pending = store.listUnmarked().stream()
                .filter(v -> !caughtUp.contains(v.hostId())
                        && !now.isBefore(catchUpNotBefore.getOrDefault(v.hostId(), now)))
                .collect(Collectors.groupingBy(VolumeBackupStore.StoredVolume::hostId,
                        Collectors.mapping(VolumeBackupStore.StoredVolume::volume, Collectors.toList())));
        pending.forEach((hostId, names) -> {
            try {
                Set<String> reaching = systemManaged.hostAccessVolumes(hostId);
                names.stream().filter(reaching::contains).forEach(name -> store.markAdminOnly(hostId, name));
                caughtUp.add(hostId);
            } catch (RuntimeException e) {
                catchUpNotBefore.put(hostId, clock.instant().plus(CATCH_UP_RETRY));
                log.warn("Could not protect the stored backups of host {}: {}", hostId, e.getClass().getSimpleName());
            }
        });
    }

    private void markIfReachesHost(UUID hostId, String volume) {
        boolean unmarked = store.list(hostId, volume).stream()
                .anyMatch(b -> !VolumeBackupStore.isAdminOnly(b.name()));
        if (unmarked && systemManaged.volumeReachesHost(hostId, volume)) {
            store.markAdminOnly(hostId, volume);
        }
    }

    private void requireAdminForMarked(String fileName) {
        if (VolumeBackupStore.isAdminOnly(fileName) && !access.isAdmin()) {
            throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "The backup is of a volume that reaches the host; only the ADMIN role may use it");
        }
    }

    /** Opens one stored archive for download; the caller must close the stream. */
    @Auditable(action = "VOLUME_BACKUP_DOWNLOAD", targetType = "VOLUME", targetId = "#volume", details = "{'file': #fileName}")
    public VolumeBackupDownload downloadStored(UUID hostId, String volume, String fileName) {
        requireOperate(hostId);
        validateVolumeName(volume);
        systemManaged.requireNotSystemManagedVolume(hostId, volume);
        systemManaged.requireNoHostAccessVolume(hostId, volume);
        requireAdminForMarked(fileName);
        return new VolumeBackupDownload(openStored(hostId, volume, fileName), fileName);
    }

    /** Opens a stored archive through the store's no-follow handle walk: 404 if missing or a link, 500 on other I/O errors. */
    private InputStream openStored(UUID hostId, String volume, String fileName) {
        try {
            return store.open(hostId, volume, fileName).orElseThrow(
                    () -> new HostException(HttpStatus.NOT_FOUND, "STORED_BACKUP_NOT_FOUND", "Stored backup not found"));
        } catch (IOException e) {
            throw unreadable();
        }
    }

    /**
     * Restores a stored scheduled archive through the same pipeline as an upload (tar validation, size cap, the
     * unused-or-confirm rule, helper container always removed). Permission is checked before the name is resolved.
     */
    @Auditable(action = "VOLUME_RESTORE", targetType = "VOLUME", targetId = "#volume",
            details = "{'confirm': #confirm, 'file': #fileName, 'source': 'stored'}")
    public void restoreStored(UUID hostId, String volume, String fileName, boolean confirm) {
        requireOperate(hostId);
        validateVolumeName(volume);
        systemManaged.requireNotSystemManagedVolume(hostId, volume);
        systemManaged.requireNoHostAccessVolume(hostId, volume);
        requireAdminForMarked(fileName);
        long max = properties.maxBytes().toBytes();
        // The archive is read from disk exactly once, into a private copy; the restore pipeline (which opens its source
        // twice, to validate and to stream) works on the copy. A file swapped or rewritten in the backup directory
        // meanwhile can therefore never make the validated bytes differ from the extracted bytes. This is an integrity
        // guard, not an access control: someone who can write the backup directory can still plant a (valid) archive
        // before the copy is made.
        Path copy;
        try (InputStream stored = openStored(hostId, volume, fileName)) {
            copy = copyPrivately(stored, max, null);
        } catch (IOException e) {
            throw unreadable();
        }
        try {
            call(hostId, (id, endpoint) -> {
                archives.restore(id, endpoint, volume, properties.helperImage(), () -> Files.newInputStream(copy), max, confirm);
                return null;
            });
        } catch (HostException e) {
            if ("INVALID_ARCHIVE".equals(e.code())) {
                throw new HostException(HttpStatus.BAD_REQUEST, "INVALID_ARCHIVE", "The stored archive is not a valid, safe volume archive");
            }
            throw e;
        } finally {
            try {
                Files.deleteIfExists(copy);
            } catch (IOException e) {
                log.warn("Could not delete the temporary restore copy {}: {}", copy.getFileName(), e.toString());
            }
        }
    }

    private static HostException unreadable() {
        return new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "STORED_BACKUP_UNREADABLE",
                "The stored backup could not be read");
    }

    /**
     * Copies the stored archive (already opened through the store's no-follow walk) into an owner-only temp file,
     * reading at most {@code max} bytes (413 when it is larger).
     * <p>
     * The temp file is created in {@code tempDir}, {@code null} for {@code java.io.tmpdir}, which may be a small tmpfs
     * (e.g. in a container). A full tmpdir or an archive that cannot be read is a server problem and gives 500
     * STORED_BACKUP_UNREADABLE.
     */
    static Path copyPrivately(InputStream in, long max, Path tempDir) {
        Path copy = null;
        try {
            copy = tempDir == null
                    ? Files.createTempFile(RESTORE_COPY_PREFIX, RESTORE_COPY_SUFFIX)
                    : Files.createTempFile(tempDir, RESTORE_COPY_PREFIX, RESTORE_COPY_SUFFIX); // owner-only (0600) on POSIX
            try (var out = Files.newOutputStream(copy)) {
                // at most max + 1 bytes: a file that grew past the limit is refused without filling the disk
                long copied = copyBounded(in, out, max + 1);
                if (copied > max) {
                    throw sizeLimit();
                }
            }
            return copy;
        } catch (IOException e) {
            deleteQuietly(copy);
            throw unreadable();
        } catch (RuntimeException e) {
            deleteQuietly(copy);
            throw e;
        }
    }

    private static long copyBounded(InputStream in, java.io.OutputStream out, long limit) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        while (total < limit) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, limit - total));
            if (n < 0) {
                break;
            }
            out.write(buf, 0, n);
            total += n;
        }
        return total;
    }

    private static void deleteQuietly(Path p) {
        if (p != null) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    static void validateVolumeName(String name) {
        if (name == null || !VOLUME_NAME.matcher(name).matches()) {
            throw new HostException(HttpStatus.BAD_REQUEST, "INVALID_RESOURCE_ID", "Invalid resource id");
        }
    }

    private void requireOperate(UUID hostId) {
        if (!access.canView(hostId)) {
            throw new HostException(HttpStatus.NOT_FOUND, "HOST_NOT_FOUND", "Environment not found");
        }
        if (!access.canOperate(hostId)) {
            throw new HostException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
        }
    }

    private <T> T call(UUID hostId, BiFunction<UUID, DockerEndpoint, T> action) {
        DockerHost host = hosts.findById(hostId).orElseThrow(
                () -> new HostException(HttpStatus.NOT_FOUND, "HOST_NOT_FOUND", "Environment not found"));
        try {
            return action.apply(host.getId(), endpoints.endpointOf(host));
        } catch (DockerConnectionException e) {
            throw translate(e);
        } catch (EncryptionKeyMissingException e) {
            throw new HostException(HttpStatus.BAD_GATEWAY, "ENCRYPTION_KEY_MISSING", "No encryption key is configured");
        } catch (SecretDecryptionException e) {
            throw new HostException(HttpStatus.BAD_GATEWAY, "DECRYPTION_FAILED",
                    "Stored connection secrets could not be decrypted");
        }
    }

    private HostException translate(DockerConnectionException e) {
        return switch (e.getCode()) {
            case NOT_FOUND -> new HostException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Volume not found");
            case IN_USE -> new HostException(HttpStatus.CONFLICT, "VOLUME_IN_USE",
                    "The volume is used by a container; stop it or confirm the restore");
            case INVALID_ARCHIVE -> new HostException(HttpStatus.BAD_REQUEST, "INVALID_ARCHIVE",
                    "The upload is not a valid, safe volume archive");
            case INVALID_VOLUME_NAME -> new HostException(HttpStatus.BAD_REQUEST, "INVALID_RESOURCE_ID", "Invalid resource id");
            case SIZE_LIMIT_EXCEEDED -> sizeLimit();
            default -> new HostException(HttpStatus.BAD_GATEWAY, ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()), "Environment could not be reached");
        };
    }

    private static HostException sizeLimit() {
        return new HostException(HttpStatus.PAYLOAD_TOO_LARGE, "SIZE_LIMIT_EXCEEDED", "The transfer exceeds the size limit");
    }
}
