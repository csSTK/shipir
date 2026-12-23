package dev.bethge.shipir.host;

import dev.bethge.shipir.common.util.DeletedHostMarkers;
import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.common.util.SecureFiles;
import dev.bethge.shipir.host.dto.StoredVolumeBackup;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Archives of scheduled backups: {@code <dir>/<hostId>/<volume>/<volume>-<yyyyMMdd'T'HHmmss'Z'>.tar}. Written to a
 * temporary file first and moved into place, so a failed run leaves no partial archive. Retention deletes only
 * files of exactly that name pattern. A crash between the temp file and the move leaves a {@code .backup-*.part}
 * file; {@link #pruneStalePartials} removes those (the scheduler calls it once at start).
 * <p>
 * An archive of a volume that reaches the host is ADMIN only and says so in its name ({@code -<stamp>.admin.tar}). The
 * mark is part of the name the file is moved into place with, so it never exists without it, and it goes wherever the
 * archive goes (retention, deletes). Older archives are marked by renaming them ({@link #markAdminOnly}).
 */
@Component
class VolumeBackupStore {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VolumeBackupStore.class);

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private static final String ADMIN_ONLY_SUFFIX = ".admin.tar";

    private static final Pattern PARTIAL = Pattern.compile("\\.backup-.*\\.part");

    private static final FileAttribute<Set<PosixFilePermission>> DIR_PERMISSIONS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    private static final FileAttribute<Set<PosixFilePermission>> FILE_PERMISSIONS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    private final VolumeBackupProperties properties;
    private final Clock clock;

    VolumeBackupStore(VolumeBackupProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Stores the stream, then deletes all but the newest {@code keep} archives of the volume. Returns the new file.
     * {@code adminOnly} marks the new archive; marked archives are only counted and deleted when {@code pruneAdminOnly}.
     * Host and volume directories are walked (and created when absent) through held no-follow handles and every file
     * operation happens relative to the volume handle, so a link swapped in for a directory is refused or ignored,
     * never followed.
     */
    Path write(UUID hostId, String volume, InputStream content, Instant now, int keep, boolean adminOnly,
               boolean pruneAdminOnly) throws IOException {
        Path base = properties.dir().toAbsolutePath().normalize();
        Files.createDirectories(base);
        Path dir = PathValidationUtil.resolve(base, hostId + "/" + volume);
        String targetName = volume + "-" + STAMP.format(now) + (adminOnly ? ADMIN_ONLY_SUFFIX : ".tar");
        String partialName = ".backup-" + UUID.randomUUID() + ".part";
        try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + volume + "/" + targetName, true, seam,
                DIR_PERMISSIONS)) {
            SecureFiles.Dir volumeDir = parent.dir();
            try {
                try (SeekableByteChannel out = volumeDir.createNew(partialName, FILE_PERMISSIONS);
                     OutputStream stream = Channels.newOutputStream(out)) {
                    content.transferTo(stream);
                }
                volumeDir.move(partialName, targetName);
            } finally {
                volumeDir.deleteFileIfExists(partialName);
            }
        }
        // A directory stream only sees the entries present when it was opened (at least on macOS), so retention walks
        // the volume directory again with a fresh no-follow handle to see the archive just moved into place.
        try (SecureFiles.Parent fresh = SecureFiles.openParent(base, hostId + "/" + volume + "/" + targetName, false, seam)) {
            prune(fresh.dir(), volume, keep, pruneAdminOnly);
        } catch (PathValidationException | NoSuchFileException swapped) {
            // the directory became a link or vanished after the archive was stored: retention is skipped (next run), never followed
        }
        return dir.resolve(targetName);
    }

    /** {@link #write} of an unmarked archive with retention over all archives. */
    Path write(UUID hostId, String volume, InputStream content, Instant now, int keep) throws IOException {
        return write(hostId, volume, content, now, keep, false, true);
    }

    static boolean isAdminOnly(String fileName) {
        return fileName != null && fileName.endsWith(ADMIN_ONLY_SUFFIX);
    }

    /** Marks every still unmarked archive of the volume as ADMIN only; links and other files are left alone. */
    void markAdminOnly(UUID hostId, String volume) {
        Path base = properties.dir().toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            return;
        }
        Pattern name = namePattern(volume);
        try {
            PathValidationUtil.resolve(base, hostId + "/" + volume); // up-front validation (traversal)
            try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + volume + "/x", false, seam)) {
                for (String file : parent.dir().list()) {
                    if (!name.matcher(file).matches() || isAdminOnly(file) || !parent.dir().isRegularFile(file)) {
                        continue;
                    }
                    try {
                        parent.dir().move(file, file.substring(0, file.length() - ".tar".length()) + ADMIN_ONLY_SUFFIX);
                    } catch (NoSuchFileException gone) {
                        // removed or marked concurrently
                    }
                }
            }
        } catch (NoSuchFileException | PathValidationException e) {
            // missing, or a symlink on the way: nothing of this host is served from there
        } catch (IOException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED",
                    "The stored backups could not be protected");
        }
    }

    /** A volume on a host, as named by the backup directory. */
    record StoredVolume(UUID hostId, String volume) {
    }

    /** Volumes with at least one unmarked archive. Links are not followed; empty when nothing was stored. */
    List<StoredVolume> listUnmarked() {
        Path base = properties.dir().toAbsolutePath().normalize();
        List<StoredVolume> result = new ArrayList<>();
        if (!Files.isDirectory(base)) {
            return result;
        }
        try (SecureFiles.Parent root = SecureFiles.openParent(base, "x", false, seam)) {
            for (String host : root.dir().list()) {
                UUID hostId;
                try {
                    hostId = UUID.fromString(host);
                } catch (IllegalArgumentException notOurs) {
                    continue;
                }
                try (SecureFiles.Dir hostDir = openRealDirectory(root.dir(), host)) {
                    if (hostDir == null) {
                        continue;
                    }
                    for (String volume : hostDir.list()) {
                        Pattern name = namePattern(volume);
                        try (SecureFiles.Dir volumeDir = openRealDirectory(hostDir, volume)) {
                            if (volumeDir != null && volumeDir.list().stream()
                                    .anyMatch(f -> name.matcher(f).matches() && !isAdminOnly(f))) {
                                result.add(new StoredVolume(hostId, volume));
                            }
                        }
                    }
                }
            }
        } catch (NoSuchFileException | PathValidationException e) {
            return result; // no store directory (or it is a symlink)
        } catch (IOException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED", "The stored backups could not be read");
        }
        return result;
    }

    /** The stored archives of one volume on one host, newest first. Empty when nothing was stored yet. */
    List<StoredVolumeBackup> list(UUID hostId, String volume) {
        Path base = properties.dir().toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            return List.of();
        }
        PathValidationUtil.resolve(base, hostId + "/" + volume); // up-front validation (traversal)
        Pattern name = namePattern(volume);
        try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + volume + "/x", false, seam)) {
            List<StoredVolumeBackup> result = new ArrayList<>();
            for (String file : parent.dir().list()) {
                if (!name.matcher(file).matches()) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = parent.dir().attributes(file);
                } catch (NoSuchFileException gone) {
                    continue;
                } catch (IOException unreadable) {
                    log.warn("Skipping stored backup {} of volume {}: attributes unreadable ({})", file, volume, unreadable.toString());
                    continue;
                }
                StoredVolumeBackup backup = attrs.isRegularFile() ? toBackup(file, attrs.size(), volume) : null;
                if (backup != null) {
                    result.add(backup);
                }
            }
            result.sort(Comparator.comparing(StoredVolumeBackup::name).reversed());
            return List.copyOf(result);
        } catch (NoSuchFileException | PathValidationException e) {
            return List.of(); // missing, or a symlinked host/volume directory: not this host's data
        } catch (IOException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED", "The stored backups could not be read");
        }
    }

    /**
     * Opens one stored archive for reading, or empty when it does not exist. The name must be exactly
     * {@code <volume>-<yyyyMMdd'T'HHmmss'Z'>[.admin].tar} (400 INVALID_RESOURCE_ID otherwise), spelled exactly like the
     * directory entries: a case-insensitive file system must not open another volume's archive. Host directory, volume directory and
     * file are opened one step at a time relative to held handles without following links ({@link SecureFiles}), so a
     * link swapped in between the check and the open is never followed: a symlinked directory or archive, a directory
     * or other non-regular entry counts as not found. Any other I/O failure is thrown. The caller closes the stream.
     */
    Optional<InputStream> open(UUID hostId, String volume, String fileName) throws IOException {
        if (fileName == null || !namePattern(volume).matcher(fileName).matches()) {
            throw new HostException(HttpStatus.BAD_REQUEST, "INVALID_RESOURCE_ID", "Invalid resource id");
        }
        Path base = properties.dir().toAbsolutePath().normalize();
        try {
            PathValidationUtil.resolve(base, hostId + "/" + volume + "/" + fileName);
            if (!listedExactly(base, hostId.toString(), volume, fileName)) {
                return Optional.empty();
            }
            try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + volume + "/" + fileName, false, seam)) {
                if (!parent.dir().isRegularFile(parent.name())) {
                    return Optional.empty();
                }
                // the directory handle is closed on leaving the block; the channel keeps its own descriptor
                return Optional.of(Channels.newInputStream(parent.dir().openRead(parent.name())));
            }
        } catch (NoSuchFileException | PathValidationException | SecureFiles.NotRegularFileException e) {
            return Optional.empty(); // missing, or a symlink on the way: not this host's data
        }
    }

    /** True when each step is listed under exactly this name; links are refused, not followed. */
    private boolean listedExactly(Path base, String host, String volume, String fileName) throws IOException {
        try (SecureFiles.Parent root = SecureFiles.openParent(base, "x", false, seam)) {
            if (!listing.apply(root.dir().list()).contains(host)) {
                return false;
            }
            try (SecureFiles.Dir hostDir = root.dir().openSubdirectory(host)) {
                if (!listing.apply(hostDir.list()).contains(volume)) {
                    return false;
                }
                try (SecureFiles.Dir volumeDir = hostDir.openSubdirectory(volume)) {
                    return listing.apply(volumeDir.list()).contains(fileName);
                }
            }
        }
    }

    /** Test seam: receives the stages of {@link SecureFiles} (where a symlink swap could strike); null = none. */
    Consumer<String> seam;

    /** Test seam: what a directory listing reports, to stand in for a case-insensitive file system. */
    UnaryOperator<List<String>> listing = UnaryOperator.identity();

    private static Pattern namePattern(String volume) {
        return Pattern.compile(Pattern.quote(volume) + "-(\\d{8}T\\d{6}Z)(\\.admin)?\\.tar");
    }

    private static StoredVolumeBackup toBackup(String name, long size, String volume) {
        int start = volume.length() + 1;
        String stamp = name.substring(start, name.indexOf('.', start));
        try {
            return new StoredVolumeBackup(name, size, Instant.from(STAMP.parse(stamp)));
        } catch (DateTimeException e) {
            return null; // right shape, impossible date: not one of ours
        }
    }

    /**
     * Deletes every stored archive of the volume (exact name pattern only) and then the volume directory if it is
     * empty. The host directory is held open and the volume directory is opened from it without following links, so a
     * symlinked host/volume directory or a symlinked archive is left alone, and a directory swapped for a link while
     * deleting is never followed. Returns the number of deleted archives; 0 when nothing was stored.
     */
    int deleteAll(UUID hostId, String volume) {
        try {
            Path base = properties.dir().toAbsolutePath().normalize();
            if (!Files.isDirectory(base)) {
                return 0;
            }
            PathValidationUtil.resolve(base, hostId + "/" + volume); // up-front validation (traversal)
            Pattern name = namePattern(volume);
            int deleted = 0;
            try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + volume, false, seam)) {
                try (SecureFiles.Dir volumeDir = parent.dir().openSubdirectory(parent.name())) {
                    for (String file : volumeDir.list()) {
                        if (name.matcher(file).matches() && volumeDir.isRegularFile(file)) {
                            try {
                                volumeDir.deleteFile(file);
                                deleted++;
                            } catch (NoSuchFileException gone) {
                                // removed concurrently
                            }
                        }
                    }
                }
                try {
                    parent.dir().deleteDirectory(parent.name()); // only succeeds when empty
                } catch (DirectoryNotEmptyException e) {
                    // other files stay, so does the directory
                }
            }
            return deleted;
        } catch (NoSuchFileException | PathValidationException e) {
            return 0; // missing, or a symlink on the way: not ours to touch
        } catch (IOException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED", "The stored backups could not be deleted");
        }
    }

    /**
     * Deletes everything stored for the host: {@code <dir>/<hostId>} with all volume directories. The tree is deleted
     * through held no-follow handles, so a symlink inside is unlinked and its target is left alone. Nothing stored (or
     * no store directory) is not an error.
     */
    void deleteHost(UUID hostId) {
        Path base = properties.dir().toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            return;
        }
        try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId.toString(), false, seam)) {
            parent.dir().deleteTree(parent.name());
        } catch (NoSuchFileException missing) {
            // nothing stored for this host
        } catch (IOException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED", "The stored backups could not be deleted");
        }
    }

    /** Marks {@code <dir>/<hostId>} as the backups of a deleted environment (see {@link DeletedHostMarkers}); no-op if absent. */
    void markHostDeleted(UUID hostId) {
        try {
            DeletedHostMarkers.mark(properties.dir().toAbsolutePath().normalize(), hostId, List.of(), seam);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not mark the backup directory", e);
        }
    }

    /** Host directories carrying a deleted-environment marker (links never followed); empty if the store cannot be read. */
    List<DeletedHostMarkers.Marked> listDeletedHosts() {
        try {
            return DeletedHostMarkers.list(properties.dir().toAbsolutePath().normalize(), seam);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not list the volume backup directory: {}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** Removes the marker of a host directory whose host exists again (no link followed); true if one was removed. */
    boolean clearDeletedMarker(UUID hostId) {
        try {
            return DeletedHostMarkers.removeMarker(properties.dir().toAbsolutePath().normalize(), hostId, seam);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not remove the marker", e);
        }
    }

    /** Removes the host's backup directory only if it is still marked as deleted; false if gone or unmarked. */
    boolean deleteDeletedHost(UUID hostId) {
        try {
            return DeletedHostMarkers.deleteIfMarked(properties.dir().toAbsolutePath().normalize(), hostId, seam);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the backup directory", e);
        }
    }

    /**
     * Deletes leftover {@code .backup-*.part} files (a crash between the temp file and the atomic move in
     * {@link #write}) at depth {@code <dir>/<hostId>/<volume>/} that were last modified at least {@code minAge} ago.
     * Host and volume directories are opened from held handles without following links: symlinked directories and
     * symlinked files are never followed or touched. Returns the number of deleted files; 0 when the store directory
     * does not exist (or is itself a symlink).
     */
    int pruneStalePartials(Duration minAge) {
        Path base = properties.dir().toAbsolutePath().normalize();
        FileTime cutoff = FileTime.from(clock.instant().minus(minAge));
        int deleted = 0;
        if (!Files.isDirectory(base)) {
            return 0;
        }
        try (SecureFiles.Parent root = SecureFiles.openParent(base, "x", false, seam)) {
            for (String host : root.dir().list()) {
                try (SecureFiles.Dir hostDir = openRealDirectory(root.dir(), host)) {
                    if (hostDir == null) {
                        continue;
                    }
                    for (String volume : hostDir.list()) {
                        try (SecureFiles.Dir volumeDir = openRealDirectory(hostDir, volume)) {
                            if (volumeDir != null) {
                                deleted += prunePartials(volumeDir, cutoff);
                            }
                        }
                    }
                }
            }
        } catch (NoSuchFileException | PathValidationException e) {
            return deleted; // no store directory (or it is a symlink): nothing to clean
        } catch (IOException e) {
            throw new HostException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_STORE_FAILED", "The stored backups could not be cleaned up");
        }
        return deleted;
    }

    private static int prunePartials(SecureFiles.Dir volumeDir, FileTime cutoff) throws IOException {
        int deleted = 0;
        for (String file : volumeDir.list()) {
            if (!PARTIAL.matcher(file).matches() || !volumeDir.isRegularFile(file)) {
                continue;
            }
            try {
                if (volumeDir.lastModified(file).compareTo(cutoff) <= 0) {
                    volumeDir.deleteFile(file);
                    deleted++;
                }
            } catch (NoSuchFileException gone) {
                // removed concurrently
            }
        }
        return deleted;
    }

    /** The real (non-symlink) subdirectory {@code name} of {@code parent}, or null for a file, a link or a vanished entry. */
    private static SecureFiles.Dir openRealDirectory(SecureFiles.Dir parent, String name) throws IOException {
        if (!parent.isDirectory(name)) {
            return null;
        }
        try {
            return parent.openSubdirectory(name);
        } catch (NoSuchFileException | PathValidationException swapped) {
            return null;
        }
    }

    private static void prune(SecureFiles.Dir volumeDir, String volume, int keep, boolean adminOnlyToo) throws IOException {
        Pattern name = namePattern(volume);
        List<String> archives = volumeDir.list().stream()
                .filter(n -> name.matcher(n).matches() && (adminOnlyToo || !isAdminOnly(n)))
                .filter(volumeDir::isRegularFile)
                .sorted(Comparator.reverseOrder())
                .toList();
        for (String old : archives.stream().skip(keep).toList()) {
            volumeDir.deleteFileIfExists(old);
        }
    }
}
