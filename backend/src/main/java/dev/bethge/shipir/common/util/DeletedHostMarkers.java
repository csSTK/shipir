package dev.bethge.shipir.common.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Marker file {@value #MARKER} that Shipir writes into {@code <base>/<hostId>} when it deletes an environment, as the
 * first step of the file cleanup after the delete transaction committed (never before: a marker on a live host would
 * let a restored or empty database get its files swept; a crash before the marker only leaks the directory). A retention sweep removes a host directory later only if it carries this marker (and the host
 * no longer exists): a directory without it, for example one whose host is missing because the database was restored
 * from an older backup or the app runs against an empty database, is never touched. The marker holds the ids of the
 * deployments the host had (one per line) so the sweep can wait for their runs. Everything goes through
 * {@link SecureFiles}: no link is followed (a host directory or marker that is a symlink does not count).
 */
public final class DeletedHostMarkers {

    public static final String MARKER = ".shipir-deleted";

    private static final long MAX_MARKER_BYTES = 64 * 1024;
    private static final FileAttribute<Set<PosixFilePermission>> FILE_PERMISSIONS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    private DeletedHostMarkers() {
    }

    /** A marked host directory and the deployment ids recorded in its marker. */
    public record Marked(UUID hostId, List<UUID> deploymentIds) {
    }

    /** Writes (replaces) the marker if {@code <base>/<hostId>} is a real directory; otherwise does nothing. */
    public static void mark(Path base, UUID hostId, Collection<UUID> deploymentIds, Consumer<String> seam)
            throws IOException {
        if (!java.nio.file.Files.isDirectory(base, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        StringBuilder text = new StringBuilder();
        deploymentIds.forEach(id -> text.append(id).append('\n'));
        try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + MARKER, false, seam)) {
            parent.dir().deleteFileIfExists(MARKER);
            try (SeekableByteChannel channel = parent.dir().createNew(MARKER, FILE_PERMISSIONS)) {
                ByteBuffer buffer = ByteBuffer.wrap(text.toString().getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
            }
        } catch (NoSuchFileException none) {
            // no directory for this host: nothing to mark
        } catch (PathValidationException linked) {
            // a symlinked host directory is never followed
        }
    }

    /**
     * Lists the direct children of {@code base} that are real directories named like a canonical UUID and hold a
     * regular marker file with readable content. Anything else (links, other names, unreadable markers) is skipped.
     * Nothing is listed for a missing base.
     */
    public static List<Marked> list(Path base, Consumer<String> seam) throws IOException {
        List<Marked> result = new ArrayList<>();
        if (!java.nio.file.Files.isDirectory(base, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return result;
        }
        try (SecureFiles.Parent root = SecureFiles.openParent(base, "x", false, seam)) {
            for (String name : root.dir().list()) {
                UUID hostId = parseUuid(name);
                if (hostId == null || !root.dir().isDirectory(name)) {
                    continue;
                }
                try (SecureFiles.Dir hostDir = root.dir().openSubdirectory(name)) {
                    if (!hostDir.isRegularFile(MARKER)) {
                        continue;
                    }
                    List<UUID> ids = parseIds(hostDir.readAll(MARKER, MAX_MARKER_BYTES));
                    if (ids != null) {
                        result.add(new Marked(hostId, ids));
                    }
                } catch (NoSuchFileException | PathValidationException | SecureFiles.NotRegularFileException skipped) {
                    // vanished, swapped for a link or not a plain marker: not ours to sweep
                }
            }
        }
        return result;
    }

    /**
     * Removes {@code <base>/<hostId>} with everything in it, but only if it is a real directory with a regular marker
     * file. Returns false if it is gone or not marked. A symlink inside is unlinked, never followed.
     */
    public static boolean deleteIfMarked(Path base, UUID hostId, Consumer<String> seam) throws IOException {
        if (!java.nio.file.Files.isDirectory(base, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId.toString(), false, seam)) {
            if (!parent.dir().isDirectory(parent.name())) {
                return false;
            }
            try (SecureFiles.Dir hostDir = parent.dir().openSubdirectory(parent.name())) {
                if (!hostDir.isRegularFile(MARKER)) {
                    return false;
                }
            }
            parent.dir().deleteTree(parent.name());
            return true;
        } catch (NoSuchFileException gone) {
            return false;
        } catch (PathValidationException swapped) {
            return false;
        }
    }

    /** Removes the marker file of {@code <base>/<hostId>} (no link followed); true if one was removed. */
    public static boolean removeMarker(Path base, UUID hostId, Consumer<String> seam) throws IOException {
        if (!java.nio.file.Files.isDirectory(base, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (SecureFiles.Parent parent = SecureFiles.openParent(base, hostId + "/" + MARKER, false, seam)) {
            if (!parent.dir().isRegularFile(MARKER)) {
                return false;
            }
            parent.dir().deleteFileIfExists(MARKER);
            return true;
        } catch (NoSuchFileException | PathValidationException gone) {
            return false;
        }
    }

    private static UUID parseUuid(String name) {
        try {
            UUID id = UUID.fromString(name);
            return id.toString().equals(name) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Null if a line is not a canonical UUID (a marker that is not ours is not trusted). */
    private static List<UUID> parseIds(byte[] content) {
        if (content.length > MAX_MARKER_BYTES) {
            return null;
        }
        List<UUID> ids = new ArrayList<>();
        for (String line : new String(content, StandardCharsets.UTF_8).split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            UUID id = parseUuid(line);
            if (id == null) {
                return null;
            }
            ids.add(id);
        }
        return ids;
    }
}
