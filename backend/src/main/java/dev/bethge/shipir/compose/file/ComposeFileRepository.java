package dev.bethge.shipir.compose.file;

import dev.bethge.shipir.git.GitObjectStore;
import dev.bethge.shipir.common.util.DeletedHostMarkers;
import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.common.util.SecureFiles;
import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.compose.DeploymentProperties;
import org.springframework.http.HttpStatus;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stores {@code <base>/<hostId>/<deploymentName>/{compose.yaml,.env}} on disk. Every path is resolved through
 * {@link PathValidationUtil}. Directories are 0700, files 0600. File contents (especially {@code .env}) are never logged.
 */
@Repository
@EnableConfigurationProperties(DeploymentProperties.class)
public class ComposeFileRepository {

    public static final String COMPOSE_FILE = "compose.yaml";
    public static final String ENV_FILE = ".env";
    /** Temporary compose file merged over {@code compose.yaml} while rolling back an image update. */
    public static final String ROLLBACK_OVERRIDE_FILE = "compose.rollback.yaml";
    public static final String REPO_DIR = "repo";
    /** Name of a removed deployment's directory that could not be deleted completely; a deployment name has no dot. */
    private static final String LEFTOVER_PREFIX = ".leftover-";
    private static final Pattern LEFTOVER_NAME =
            Pattern.compile(
            "\\.leftover-[a-z0-9][a-z0-9_-]{0,62}\\.([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\\.[0-9a-f-]{36}");
    /**
     * Per-host directory of the Git staging areas {@code <base>/<hostId>/.staging/<deploymentName>/} (same layout as a
     * deployment directory: {@code compose.yaml}, {@code .env}, {@code repo/}). A deployment name never starts with a dot,
     * so a staging directory cannot collide with a deployment directory, and it lies outside every deployment directory:
     * the config editor, the graph hash and compose never see it.
     */
    public static final String STAGING_DIR = ".staging";
    /** Suffix of the entry beside a staging directory where a promote parks the replaced checkout. */
    public static final String PREVIOUS_SUFFIX = ".previous";
    /** Every file this repository writes into a deployment directory (other files there are not Shipir-approved). */
    public static final Set<String> SHIPIR_WRITTEN_FILES = Set.of(COMPOSE_FILE, ENV_FILE, ROLLBACK_OVERRIDE_FILE);
    /**
     * Largest UTF-8 size of a {@code compose.yaml} or {@code .env} that {@link #write} stores and {@link #readCompose}/
     * {@link #readEnv} return (bytes). Same default as the config editor's {@code shipir.config-editor.max-file-bytes}
     * (1 MiB). Not configurable: these files are read whole into memory on many paths and no operator need for a larger one
     * has come up. Larger content fails with 413 FILE_TOO_LARGE, on write before anything touches the disk.
     */
    public static final long MAX_FILE_BYTES = 1024 * 1024;

    private static final FileAttribute<Set<PosixFilePermission>> DIR_PERMISSIONS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    private static final FileAttribute<Set<PosixFilePermission>> FILE_PERMISSIONS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ComposeFileRepository.class);

    private final Path baseDir;

    /** Test seam: receives the stages of {@link SecureFiles} (where a symlink swap could strike); null = none. */
    Consumer<String> seam;

    public ComposeFileRepository(DeploymentProperties properties) {
        this.baseDir = properties.baseDir().toAbsolutePath().normalize();
    }

    /** Writes compose.yaml and, if {@code envContent} is non-null, .env; a null {@code envContent} removes an existing .env. */
    public void write(UUID hostId, String deploymentName, String composeContent, String envContent) {
        deploymentDir(hostId, deploymentName); // up-front validation (traversal, existing symlinks)
        writeIn(segment(hostId, deploymentName), composeContent, envContent);
    }

    /** Like {@link #write} but into the Git staging area of the deployment (see {@link #STAGING_DIR}). */
    public void writeStaged(UUID hostId, String deploymentName, String composeContent, String envContent) {
        stagingDir(hostId, deploymentName); // up-front validation (traversal, existing symlinks)
        writeIn(stagingSegment(hostId, deploymentName), composeContent, envContent);
    }

    private void writeIn(String dirSegment, String composeContent, String envContent) {
        // checked before the disk is touched: a file that read() would refuse must never be stored
        requireWithinCap(COMPOSE_FILE, composeContent);
        if (envContent != null) {
            requireWithinCap(ENV_FILE, envContent);
        }
        try (SecureFiles.Parent parent = openDir(dirSegment, true)) {
            writeAtomically(parent.dir(), COMPOSE_FILE, composeContent);
            if (envContent != null) {
                writeAtomically(parent.dir(), ENV_FILE, envContent);
            } else {
                deleteQuietly(parent.dir(), ENV_FILE);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write deployment files", e);
        }
    }

    /** Writes the temporary rollback override next to {@code compose.yaml}; returns its path. */
    public Path writeRollbackOverride(UUID hostId, String deploymentName, String content) {
        Path file = deploymentDir(hostId, deploymentName).resolve(ROLLBACK_OVERRIDE_FILE);
        requireWithinCap(ROLLBACK_OVERRIDE_FILE, content);
        try (SecureFiles.Parent parent = openDeploymentDir(hostId, deploymentName, true)) {
            writeAtomically(parent.dir(), ROLLBACK_OVERRIDE_FILE, content);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + ROLLBACK_OVERRIDE_FILE, e);
        }
        return file;
    }

    public void deleteRollbackOverride(UUID hostId, String deploymentName) {
        try (SecureFiles.Parent parent = openDeploymentDir(hostId, deploymentName, false)) {
            deleteQuietly(parent.dir(), ROLLBACK_OVERRIDE_FILE);
        } catch (IOException | RuntimeException ignored) {
            // best effort: nothing to remove, or the directory was swapped and is refused
        }
    }

    public Optional<String> readCompose(UUID hostId, String deploymentName) {
        return read(hostId, deploymentName, COMPOSE_FILE);
    }

    public Optional<String> readEnv(UUID hostId, String deploymentName) {
        return read(hostId, deploymentName, ENV_FILE);
    }

    /** How a removal ended. */
    public enum Removal {
        /** Nothing of the deployment is left. */
        REMOVED,
        /** No env file under the deployment's directory has content; some entries could not be deleted. */
        LEFTOVERS,
        /** An env file could be neither removed nor emptied; the directory keeps its name. */
        BLOCKED
    }

    /**
     * A removed deployment's directory and name-keyed entries (staging area, replaced checkout, Git stores) taken out of
     * the way of its name, not yet deleted. {@code leftover} is the directory's new name, or null if it could not be
     * renamed (or did not exist, see {@code present}); {@code moved} are the renamed name-keyed entries, {@code stuck}
     * is true if one of them could not be renamed. {@code blocked}: an env file would stay readable, so nothing was moved.
     */
    public record Detached(UUID hostId, String name, String leftover, boolean present, List<Moved> moved, boolean stuck,
                           boolean blocked) {
    }

    /** A name-keyed entry that was renamed from {@code original} to {@code leftover} within {@code location}. */
    public record Moved(Location location, String original, String leftover) {
    }

    /** The directories of a host that hold entries keyed by a deployment name, and so leftovers of removed ones. */
    public enum Location {
        DEPLOYMENTS, STAGING, STORE, STAGING_STORE;

        private String directory(UUID hostId) {
            return switch (this) {
                case DEPLOYMENTS -> hostId.toString();
                case STAGING -> hostId + "/" + STAGING_DIR;
                case STORE -> storeSegment(hostId.toString());
                case STAGING_STORE -> storeSegment(hostId + "/" + STAGING_DIR);
            };
        }
    }

    /** {@link #detach} and {@link #discard} in one step, for directories no database record depends on. */
    public Removal delete(UUID hostId, String deploymentName) {
        Detached detached = detach(hostId, deploymentName, UUID.randomUUID());
        return detached.blocked() ? Removal.BLOCKED : discard(detached);
    }

    /**
     * First step of a removal, fast and reversible ({@link #reattach}): renames the directory and every entry keyed by
     * the name (staging area, replaced checkout, Git stores) to reserved leftover names, which no deployment can have,
     * carrying {@code deploymentId}. After this the name can be used again. All of it is renamed back on reattach,
     * including what could be fetched again, so a reviewed pull and the offline Git history survive a failed delete.
     * <p>
     * If something cannot be renamed, its env files are removed (or emptied) in place instead, which cannot be undone,
     * and {@link #isDeploymentDirFree} keeps refusing the name while it is there. The result is blocked, with everything
     * renamed back, if an env file could not be made empty.
     *
     * @throws PathValidationException for an invalid name or a linked directory
     */
    public Detached detach(UUID hostId, String deploymentName, UUID deploymentId) {
        if (hasNothingStored()) {
            return new Detached(hostId, deploymentName, null, false, List.of(), false, false);
        }
        deploymentDir(hostId, deploymentName); // up-front validation (traversal, existing symlinks)
        String segment = segment(hostId, deploymentName);
        boolean present = !isAbsent(segment);
        String leftover = null;
        if (present) {
            String newName = leftoverName(deploymentName, deploymentId);
            if (rename(segment, newName)) {
                leftover = newName;
                if (!canClearEnv(hostId + "/" + newName)) {
                    rename(hostId + "/" + newName, deploymentName);
                    return blocked(hostId, deploymentName);
                }
            } else if (!clearEnv(segment)) {
                return blocked(hostId, deploymentName);
            }
        }
        List<Moved> moved = new ArrayList<>();
        boolean stuck = false;
        boolean readable = false;
        for (Map.Entry<Location, String> entry : nameEntries(deploymentName)) {
            Location location = entry.getKey();
            String directory = location.directory(hostId) + "/";
            String original = entry.getValue();
            if (isAbsent(directory + original)) {
                continue;
            }
            String newName = leftoverName(deploymentName, deploymentId);
            if (rename(directory + original, newName)) {
                moved.add(new Moved(location, original, newName));
                readable |= location == Location.STAGING && isDirectory(directory + newName)
                        && !canClearEnv(directory + newName);
            } else {
                stuck = true;
                readable |= location == Location.STAGING && isDirectory(directory + original)
                        && !clearEnv(directory + original);
            }
        }
        Detached detached = new Detached(hostId, deploymentName, leftover, present, moved, stuck, false);
        if (readable) {
            reattach(detached);
            return blocked(hostId, deploymentName);
        }
        return detached;
    }

    /** Takes back {@link #detach}: the directory and the name-keyed entries get their names again. */
    public void reattach(Detached detached) {
        if (detached.leftover() != null) {
            rename(detached.hostId() + "/" + detached.leftover(), detached.name());
        }
        for (Moved moved : detached.moved()) {
            rename(moved.location().directory(detached.hostId()) + "/" + moved.leftover(), moved.original());
        }
    }

    /**
     * Deletes what {@link #detach} took out of the way: Shipir's own files first. Only uniquely named leftovers are
     * touched (and a directory that could not be renamed, which stays taken until it is empty), so a new deployment of
     * the name is never affected. Entries that cannot be deleted (for example owned by another user) do not stop the
     * rest, and nothing is thrown: {@link #deleteLeftover} retries them. All of it goes through held no-follow directory
     * handles ({@link SecureFiles}): symlinks are unlinked, never followed.
     */
    public Removal discard(Detached detached) {
        UUID hostId = detached.hostId();
        boolean complete = !detached.stuck();
        if (detached.present()) {
            String remaining = detached.leftover() != null ? detached.leftover() : detached.name();
            complete &= attempt(() -> deleteOwnFilesFirst(hostId + "/" + remaining, detached.leftover() != null));
        }
        for (Moved moved : detached.moved()) {
            complete &= attempt(() -> deleteLeftover(new Leftover(hostId, moved.location(), moved.leftover())));
        }
        if (!complete) {
            log.warn("Could not remove everything of deployment {} of host {}{}", detached.name(), hostId,
                    detached.leftover() == null ? "" : "; its directory is now " + detached.leftover());
        }
        return complete ? Removal.REMOVED : Removal.LEFTOVERS;
    }

    private static Detached blocked(UUID hostId, String deploymentName) {
        return new Detached(hostId, deploymentName, null, true, List.of(), false, true);
    }

    private static List<Map.Entry<Location, String>> nameEntries(String deploymentName) {
        return List.of(Map.entry(Location.STAGING, deploymentName),
                Map.entry(Location.STAGING, deploymentName + PREVIOUS_SUFFIX),
                Map.entry(Location.STORE, deploymentName), Map.entry(Location.STAGING_STORE, deploymentName));
    }

    private static String leftoverName(String deploymentName, UUID deploymentId) {
        return LEFTOVER_PREFIX + deploymentName + "." + deploymentId + "." + UUID.randomUUID();
    }

    /**
     * Takes back a first {@code compose.yaml} of a deployment that had none: removes it and puts the env file back
     * ({@code null}: none). Nothing else in the directory is touched.
     */
    public void takeBackCompose(UUID hostId, String deploymentName, String previousEnv) {
        try (SecureFiles.Parent parent = openDeploymentDir(hostId, deploymentName, false)) {
            parent.dir().deleteFileIfExists(COMPOSE_FILE);
            if (previousEnv != null) {
                writeAtomically(parent.dir(), ENV_FILE, previousEnv);
            } else {
                parent.dir().deleteFileIfExists(ENV_FILE);
            }
        } catch (NoSuchFileException missing) {
            // nothing was written
        } catch (IOException e) {
            throw new UncheckedIOException("Could not restore the deployment files", e);
        }
    }

    /** True only if there is definitely no deployment file at all: no stacks directory, or a plain file in its place. */
    public boolean hasNothingStored() {
        return Files.notExists(baseDir, LinkOption.NOFOLLOW_LINKS) || Files.isRegularFile(baseDir, LinkOption.NOFOLLOW_LINKS);
    }

    /** True only if there is definitely no file at the validated compose file location {@code file}. */
    public boolean isMissing(Path file) {
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * True if a new deployment of that name takes nothing over: its directory does not exist or is an empty real
     * directory, and there is no staging area, replaced checkout or Git store under the name. Anything else (content,
     * a link, unreadable) would become part of the new deployment.
     */
    public boolean isDeploymentDirFree(UUID hostId, String deploymentName) {
        String segment = segment(hostId, deploymentName);
        for (Map.Entry<Location, String> entry : nameEntries(deploymentName)) {
            if (!isAbsent(entry.getKey().directory(hostId) + "/" + entry.getValue())) {
                return false;
            }
        }
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), segment, false, seam)) {
            if (!parent.dir().attributes(parent.name()).isDirectory()) {
                return false;
            }
            try (SecureFiles.Dir dir = parent.dir().openSubdirectory(parent.name())) {
                return dir.list().isEmpty();
            }
        } catch (NoSuchFileException missing) {
            return true;
        } catch (IOException | PathValidationException | DirectoryIteratorException e) {
            return false;
        }
    }

    /** A directory or entry {@link #detach} renamed away that has not been deleted completely. */
    public record Leftover(UUID hostId, Location location, String name) {
        /** The id the removed deployment had. */
        public UUID deploymentId() {
            Matcher matcher = LEFTOVER_NAME.matcher(name);
            if (!matcher.matches()) {
                throw new IllegalStateException("Not a leftover");
            }
            return UUID.fromString(matcher.group(1));
        }
    }

    /** Lists the leftovers in every {@link Location} of every UUID-named host (read-only; links never followed). */
    public List<Leftover> listLeftovers() {
        List<Leftover> result = new ArrayList<>();
        if (!Files.isDirectory(baseDir, LinkOption.NOFOLLOW_LINKS)) {
            return result;
        }
        Set<UUID> hosts = new LinkedHashSet<>();
        for (String directory : List.of("", GitObjectStore.DIRECTORY + "/")) {
            listIfPresent(directory).stream().map(ComposeFileRepository::parseUuid).filter(Objects::nonNull)
                    .forEach(hosts::add);
        }
        for (UUID hostId : hosts) {
            for (Location location : Location.values()) {
                listIfPresent(location.directory(hostId) + "/").stream()
                        .filter(n -> LEFTOVER_NAME.matcher(n).matches())
                        .forEach(n -> result.add(new Leftover(hostId, location, n)));
            }
        }
        return result;
    }

    /** The entries of a directory below the base ({@code ""} or ending in a slash); empty if it cannot be listed. */
    private List<String> listIfPresent(String directory) {
        try (SecureFiles.Parent parent = SecureFiles.openParent(baseDir, directory + "x", false, seam)) {
            return parent.dir().list();
        } catch (NoSuchFileException missing) {
            return List.of();
        } catch (IOException | RuntimeException e) {
            log.warn("Could not list the deployments directory {}: {}", directory, e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** Deletes as much of a leftover as possible (no link followed); true if nothing of it is left. */
    public boolean deleteLeftover(Leftover leftover) {
        if (leftover.hostId() == null || !LEFTOVER_NAME.matcher(leftover.name()).matches()) {
            throw new IllegalArgumentException("Not a leftover");
        }
        String segment = leftover.location().directory(leftover.hostId()) + "/" + leftover.name();
        if (leftover.location() == Location.DEPLOYMENTS) {
            return deleteOwnFilesFirst(segment, true);
        }
        boolean cleared = !isDirectory(segment) || clearEnv(segment); // a staging area holds an env file
        return deleteAsFarAsPossible(segment) && cleared;
    }

    /**
     * Deletes as much of a directory as possible. A renamed one loses Shipir's own files first; one still under its name
     * keeps the compose file to the last, so it never looks free to a new deployment while it is being emptied, and only
     * the empty directory is removed then. True if nothing is left and no env file kept its content.
     */
    private boolean deleteOwnFilesFirst(String dirSegment, boolean renamed) {
        boolean cleared = clearEnv(dirSegment);
        if (renamed) {
            deleteComposeFiles(dirSegment);
            return deleteAsFarAsPossible(dirSegment) && cleared;
        }
        try (SecureFiles.Parent parent = openDir(dirSegment, false)) {
            for (String name : parent.dir().list()) {
                if (!isOwnFile(name, COMPOSE_FILE)) {
                    parent.dir().deleteTreeAsFarAsPossible(name);
                }
            }
        } catch (IOException | PathValidationException | DirectoryIteratorException e) {
            return false;
        }
        deleteComposeFiles(dirSegment);
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), dirSegment, false, seam)) {
            parent.dir().deleteDirectory(parent.name()); // never recursive: a new deployment may be writing here
            return cleared;
        } catch (IOException | PathValidationException e) {
            return false;
        }
    }

    private void deleteComposeFiles(String dirSegment) {
        try (SecureFiles.Parent parent = openDir(dirSegment, false)) {
            for (String name : parent.dir().list()) {
                if (isOwnFile(name, COMPOSE_FILE) || isOwnFile(name, ROLLBACK_OVERRIDE_FILE)) {
                    deleteQuietly(parent.dir(), name);
                }
            }
        } catch (IOException | PathValidationException | DirectoryIteratorException e) {
            // the tree delete that follows reports what is left
        }
    }

    /**
     * Unlinks the env file and unfinished writes of it, or empties what cannot be unlinked. False if one of them may
     * still hold text.
     */
    private boolean clearEnv(String dirSegment) {
        try (SecureFiles.Parent parent = openDir(dirSegment, false)) {
            boolean cleared = true;
            for (String name : parent.dir().list()) {
                if (!isOwnFile(name, ENV_FILE)) {
                    continue;
                }
                try {
                    parent.dir().deleteFileIfExists(name);
                } catch (IOException denied) {
                    cleared &= empty(parent.dir(), name);
                }
            }
            return cleared;
        } catch (NoSuchFileException missing) {
            return true;
        } catch (IOException | PathValidationException | DirectoryIteratorException e) {
            return false;
        }
    }

    private static boolean empty(SecureFiles.Dir dir, String name) {
        try (SeekableByteChannel channel = dir.openExisting(name)) {
            channel.truncate(0);
            return true;
        } catch (SecureFiles.NotRegularFileException | NoSuchFileException noText) {
            return true;
        } catch (IOException | PathValidationException e) {
            return false;
        }
    }

    /** Whether {@link #clearEnv} can work, without changing any env file. */
    private boolean canClearEnv(String dirSegment) {
        try (SecureFiles.Parent parent = openDir(dirSegment, false)) {
            java.util.List<String> names = parent.dir().list().stream().filter(n -> isOwnFile(n, ENV_FILE)).toList();
            if (names.isEmpty() || canUnlinkIn(parent.dir())) {
                return true;
            }
            for (String name : names) {
                try (SeekableByteChannel channel = parent.dir().openExisting(name)) {
                    // writable
                } catch (SecureFiles.NotRegularFileException noText) {
                    // nothing to empty
                }
            }
            return true;
        } catch (IOException | PathValidationException | DirectoryIteratorException e) {
            return false;
        }
    }

    /** Creating and removing an entry needs the same permission on the directory as unlinking one. */
    private static boolean canUnlinkIn(SecureFiles.Dir dir) {
        String probe = ENV_FILE + "." + UUID.randomUUID() + ".tmp";
        try {
            dir.createNew(probe, FILE_PERMISSIONS).close();
            dir.deleteFile(probe);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The file itself or a temp file {@link #writeAtomically} left of it. */
    private static boolean isOwnFile(String name, String file) {
        return name.equals(file) || name.startsWith(file + ".") && name.endsWith(".tmp");
    }

    private boolean isAbsent(String dirSegment) {
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), dirSegment, false, seam)) {
            parent.dir().attributes(parent.name());
            return false;
        } catch (NoSuchFileException missing) {
            return true;
        } catch (IOException | PathValidationException e) {
            return false;
        }
    }

    private boolean isDirectory(String segment) {
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), segment, false, seam)) {
            return parent.dir().isDirectory(parent.name());
        } catch (IOException | PathValidationException e) {
            return false;
        }
    }

    /** Renames the entry {@code dirSegment} within its parent; false if that is not possible. */
    private boolean rename(String dirSegment, String newName) {
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), dirSegment, false, seam)) {
            parent.dir().move(parent.name(), newName);
            return true;
        } catch (IOException | PathValidationException e) {
            log.warn("Could not rename {} to {}: {}", dirSegment, newName, e.getClass().getSimpleName());
            return false;
        }
    }

    private boolean deleteAsFarAsPossible(String dirSegment) {
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), dirSegment, false, seam)) {
            return parent.dir().deleteTreeAsFarAsPossible(parent.name());
        } catch (NoSuchFileException gone) {
            return true;
        } catch (IOException | PathValidationException e) {
            return false;
        }
    }

    /** Runs one part of a removal; a failure (a refused link included) never stops the other parts. */
    private static boolean attempt(java.util.function.BooleanSupplier deletion) {
        try {
            return deletion.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean attempt(Runnable deletion) {
        return attempt(() -> {
            deletion.run();
            return true;
        });
    }

    /**
     * Removes {@code <base>/<hostId>} with every deployment directory, Git checkout and staging area in it (no-op if
     * there is none). Same no-follow tree delete as {@link #delete}: a symlink inside is unlinked, never followed, and
     * a host directory that is itself a link is unlinked.
     */
    public void deleteHost(UUID hostId) {
        if (hostId == null) {
            throw new IllegalArgumentException("hostId is required");
        }
        deleteTree(storeSegment(hostId.toString()), "Could not delete the Git stores");
        deleteTree(hostId.toString(), "Could not delete host directory");
    }

    /**
     * Marks {@code <base>/<hostId>} as the directory of a deleted environment (see {@link DeletedHostMarkers}) and records
     * the ids of its deployments, so a leftover can be swept later. No-op if the directory does not exist.
     */
    public void markHostDeleted(UUID hostId, java.util.Collection<UUID> deploymentIds) {
        try {
            DeletedHostMarkers.mark(baseDir, hostId, deploymentIds, seam);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not mark the host directory", e);
        }
    }

    /** Host directories carrying a deleted-environment marker (read-only; links never followed). */
    public java.util.List<DeletedHostMarkers.Marked> listDeletedHosts() {
        try {
            return DeletedHostMarkers.list(baseDir, seam);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not list the deployments base directory: {}", e.getClass().getSimpleName());
            return java.util.List.of();
        }
    }

    /** Removes the marker of a host directory whose host exists again (no link followed); true if one was removed. */
    public boolean clearDeletedMarker(UUID hostId) {
        try {
            return DeletedHostMarkers.removeMarker(baseDir, hostId, seam);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not remove the marker", e);
        }
    }

    /** Removes the host directory only if it is still marked as deleted; false if gone or unmarked. */
    public boolean deleteDeletedHost(UUID hostId) {
        if (listDeletedHosts().stream().anyMatch(marked -> marked.hostId().equals(hostId))) {
            deleteTree(storeSegment(hostId.toString()), "Could not delete the Git stores");
        }
        try {
            return DeletedHostMarkers.deleteIfMarked(baseDir, hostId, seam);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete host directory", e);
        }
    }

    /** Removes the Git staging area of the deployment (no-op if there is none), links unlinked and never followed. */
    public void discardStaging(UUID hostId, String deploymentName) {
        stagingDir(hostId, deploymentName); // up-front validation
        deleteTree(storeSegment(stagingSegment(hostId, deploymentName)), "Could not delete the Git store");
        deleteTree(stagingSegment(hostId, deploymentName), "Could not delete the staging directory");
        deleteTree(previousSegment(hostId, deploymentName), "Could not delete the replaced checkout");
    }

    /** An entry of a host's {@code .staging} directory: {@code <name>} or {@code <name>.previous}, with its own mtime (no link followed). */
    public record StagingEntry(UUID hostId, String name, java.time.Instant modified) {
    }

    /**
     * Lists the entries of every {@code <base>/<host>/.staging} directory (read-only; no-op for a missing base). Only
     * UUID-named host directories and entries named like a deployment (optionally with {@code .previous}) are returned.
     * A host directory or {@code .staging} that is a symlink, or that cannot be read, is skipped (logged) without
     * affecting the others; a link is never followed.
     */
    public java.util.List<StagingEntry> listStaging() {
        java.util.List<StagingEntry> result = new java.util.ArrayList<>();
        if (!Files.isDirectory(baseDir, LinkOption.NOFOLLOW_LINKS)) {
            return result;
        }
        java.util.List<String> hostNames;
        try (SecureFiles.Parent root = SecureFiles.openParent(baseDir, "x", false, seam)) {
            hostNames = root.dir().list();
        } catch (IOException | RuntimeException e) {
            log.warn("Could not list the deployments base directory: {}", e.getClass().getSimpleName());
            return result;
        }
        for (String hostName : hostNames) {
            UUID hostId = parseUuid(hostName);
            if (hostId == null) {
                continue;
            }
            try (SecureFiles.Parent staging = SecureFiles.openParent(baseDir,
                    hostName + "/" + STAGING_DIR + "/x", false, seam)) {
                for (String entry : staging.dir().list()) {
                    if (!isStagingEntryName(entry)) {
                        continue;
                    }
                    try {
                        result.add(new StagingEntry(hostId, entry,
                                staging.dir().lastModified(entry).toInstant()));
                    } catch (NoSuchFileException vanished) {
                        // removed meanwhile
                    }
                }
            } catch (NoSuchFileException none) {
                // no staging for this host
            } catch (IOException | RuntimeException e) {
                log.warn("Could not list the staging directory of host {}: {}", hostId, e.getClass().getSimpleName());
            }
        }
        return result;
    }

    /**
     * Removes the staging entry {@code <hostId>/.staging/<entry>} (a directory with everything in it, or a link as a single
     * unlink; never followed) if its own mtime is before {@code cutoff}. Returns false if it is gone or newer. The
     * location is fixed below {@code .staging}: {@code entry} must be a deployment name, optionally with {@code .previous}.
     */
    public boolean deleteStagingEntryIfOlder(UUID hostId, String entry, java.time.Instant cutoff) {
        if (hostId == null || !isStagingEntryName(entry)) {
            throw new IllegalArgumentException("Not a staging entry");
        }
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(),
                hostId + "/" + STAGING_DIR + "/" + entry, false, seam)) {
            if (!parent.dir().lastModified(entry).toInstant().isBefore(cutoff)) {
                return false;
            }
            if (!entry.endsWith(PREVIOUS_SUFFIX)) {
                deleteTree(storeSegment(stagingSegment(hostId, entry)), "Could not delete the Git store");
            }
            parent.dir().deleteTree(entry);
            return true;
        } catch (NoSuchFileException gone) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the staging entry", e);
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

    private static boolean isStagingEntryName(String entry) {
        String name = entry.endsWith(PREVIOUS_SUFFIX) ? entry.substring(0, entry.length() - PREVIOUS_SUFFIX.length()) : entry;
        try {
            PathValidationUtil.validateDeploymentName(name);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Copies everything the live deployment directory holds besides what a pull replaces or Shipir writes itself
     * ({@code repo/}, {@code compose.yaml}, {@code .env}, the rollback override, the config editor's backups) into the
     * staging area, so the staged tree is what the live directory will contain after promotion: the review shows those files
     * and the staged graph hash covers them. Links are recreated as links with the same text, never followed; the entry and
     * size caps are the graph hash's (a directory over them cannot be approved anyway: 413 DEPLOYMENT_DIR_TOO_LARGE).
     */
    public void copyLiveFilesToStaging(UUID hostId, String deploymentName) {
        Path live = deploymentDir(hostId, deploymentName);
        Path staging = stagingDir(hostId, deploymentName);
        if (!Files.isDirectory(live, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        long[] budget = {ComposeGraphHasher.MAX_BYTES, ComposeGraphHasher.MAX_ENTRIES};
        try {
            Files.walkFileTree(live, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws IOException {
                    if (dir.equals(live)) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    if (skipped(live, dir)) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    count();
                    Files.createDirectories(staging.resolve(live.relativize(dir)), DIR_PERMISSIONS);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws IOException {
                    if (skipped(live, file)) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    count();
                    Path target = staging.resolve(live.relativize(file));
                    if (attrs.isSymbolicLink()) {
                        Files.createSymbolicLink(target, Files.readSymbolicLink(file));
                    } else if (attrs.isRegularFile()) {
                        if ((budget[0] -= attrs.size()) < 0) {
                            throw tooLargeDir();
                        }
                        Files.copy(file, target, java.nio.file.LinkOption.NOFOLLOW_LINKS); // a source swapped for a link is copied as that link, never followed
                    } else {
                        throw tooLargeDir(); // a socket, FIFO or device: nothing that can be reviewed or approved
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                private void count() {
                    if (--budget[1] < 0) {
                        throw tooLargeDir();
                    }
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Could not copy the deployment files into the staging area", e);
        }
    }

    private static boolean skipped(Path live, Path path) {
        Path rel = live.relativize(path);
        String top = rel.getName(0).toString();
        return top.equals(REPO_DIR) || top.equals(".shipir-backups")
                || (rel.getNameCount() == 1 && SHIPIR_WRITTEN_FILES.contains(top));
    }

    private static DeploymentException tooLargeDir() {
        return new DeploymentException(HttpStatus.CONTENT_TOO_LARGE, "DEPLOYMENT_DIR_TOO_LARGE",
                "The deployment directory is too large or holds unsupported files and cannot be reviewed");
    }

    private void deleteTree(String dirSegment, String failure) {
        try (SecureFiles.Parent parent = SecureFiles.openParent(existingBaseDir(), dirSegment, false, seam)) {
            parent.dir().deleteTree(parent.name());
        } catch (NoSuchFileException missing) {
            // nothing there, nothing to delete
        } catch (IOException e) {
            throw new UncheckedIOException(failure, e);
        }
    }

    /**
     * Makes the staged checkout the live one: the current {@code repo/} (if any) is renamed away, the staged one renamed
     * into its place (both on the same file system, so each step is atomic), then the rest of the staging area is removed.
     * If the second rename fails the first is undone. The deployment's {@code compose.yaml} and {@code .env} are not touched.
     *
     * @throws IllegalStateException if there is no staged checkout
     */
    public void promoteStagedRepo(UUID hostId, String deploymentName) {
        Path staged = stagingRepoDir(hostId, deploymentName);
        Path live = repoDir(hostId, deploymentName);
        // a sibling of the staging dir, not inside it: the staged tree holds copies of live entries, any name of which may occur
        Path previous = previousDir(hostId, deploymentName);
        if (!Files.isDirectory(staged, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("No staged checkout to promote");
        }
        try {
            boolean hadLive = Files.exists(live, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (hadLive) {
                Files.move(live, previous, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            try {
                Files.move(staged, live, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                if (hadLive) {
                    Files.move(previous, live, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                }
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not promote the staged checkout", e);
        }
        promoteStore(hostId, deploymentName);
        try {
            discardStaging(hostId, deploymentName);
        } catch (RuntimeException e) {
            log.warn("Could not remove the staging area of deployment {} after promoting it: {}", deploymentName, e.toString());
        }
    }

    /** The Git store (see {@link GitObjectStore}) belongs to the checkout and moves with it. */
    private void promoteStore(UUID hostId, String deploymentName) {
        Path staged = baseDir.resolve(storeSegment(stagingSegment(hostId, deploymentName)));
        if (!Files.isDirectory(staged, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            deleteTree(storeSegment(segment(hostId, deploymentName)), "Could not replace the Git store");
            Path live = baseDir.resolve(storeSegment(segment(hostId, deploymentName)));
            Files.createDirectories(live.getParent(), DIR_PERMISSIONS);
            Files.move(staged, live, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | UncheckedIOException e) {
            // a cache: the next run fetches what it misses
            log.warn("Could not move the Git store of deployment {}: {}", deploymentName, e.getClass().getSimpleName());
        }
    }

    private static String storeSegment(String checkoutSegment) {
        return GitObjectStore.DIRECTORY + "/" + checkoutSegment;
    }

    /**
     * Removes only the files Shipir writes ({@code compose.yaml}, {@code .env}, the rollback override) and leaves the rest
     * of the directory, notably a Git checkout in {@code repo/}, alone. A symlink at one of those names is unlinked, never
     * followed. Unlike {@link #write} this fails loudly: callers use it to take back a refused file.
     */
    public void deleteManagedFiles(UUID hostId, String deploymentName) {
        try (SecureFiles.Parent parent = openDeploymentDir(hostId, deploymentName, false)) {
            for (String file : SHIPIR_WRITTEN_FILES) {
                try {
                    parent.dir().deleteFileIfExists(file);
                } catch (IOException e) {
                    throw new UncheckedIOException("Could not delete " + file, e);
                }
            }
        } catch (NoSuchFileException missing) {
            // no deployment directory, nothing to take back
        } catch (IOException e) {
            throw new UncheckedIOException("Could not open deployment directory", e);
        }
    }

    /** Validated deployment directory (may not exist yet); working directory for compose execution. */
    public Path deploymentDir(UUID hostId, String deploymentName) {
        return PathValidationUtil.resolve(existingBaseDir(), segment(hostId, deploymentName));
    }

    /** Validated Git checkout location {@code <deploymentDir>/repo} (may not exist yet). */
    public Path repoDir(UUID hostId, String deploymentName) {
        return PathValidationUtil.resolve(existingBaseDir(), segment(hostId, deploymentName) + "/" + REPO_DIR);
    }

    /**
     * Validated location of a Git deployment's compose file {@code <deploymentDir>/repo/<composePath>} (symlinks leaving the
     * checkout are rejected); working directory source for relative paths in the compose file.
     *
     * @throws PathValidationException for traversal, absolute or escaping paths
     */
    public Path repoComposeFile(UUID hostId, String deploymentName, String composePath) {
        return PathValidationUtil.resolve(repoDir(hostId, deploymentName), composePath);
    }

    /** Validated Git staging directory {@code <base>/<hostId>/.staging/<name>} (may not exist); never inside a deployment directory. */
    public Path stagingDir(UUID hostId, String deploymentName) {
        return PathValidationUtil.resolve(existingBaseDir(), stagingSegment(hostId, deploymentName));
    }

    /** Validated checkout location inside the staging directory ({@code <stagingDir>/repo}, may not exist). */
    public Path stagingRepoDir(UUID hostId, String deploymentName) {
        return PathValidationUtil.resolve(existingBaseDir(), stagingSegment(hostId, deploymentName) + "/" + REPO_DIR);
    }

    /** Validated location of the compose file inside the staged checkout (same rules as {@link #repoComposeFile}). */
    public Path stagingRepoComposeFile(UUID hostId, String deploymentName, String composePath) {
        return PathValidationUtil.resolve(stagingRepoDir(hostId, deploymentName), composePath);
    }

    /** Where {@link #promoteStagedRepo} parks the replaced checkout: {@code <hostId>/.staging/<name>.previous}, beside the staging dir (a name has no dot, so it never clashes with one). */
    private Path previousDir(UUID hostId, String deploymentName) {
        return PathValidationUtil.resolve(existingBaseDir(), previousSegment(hostId, deploymentName));
    }

    private static String previousSegment(UUID hostId, String deploymentName) {
        return stagingSegment(hostId, deploymentName) + PREVIOUS_SUFFIX;
    }

    private static String stagingSegment(UUID hostId, String deploymentName) {
        if (hostId == null) {
            throw new IllegalArgumentException("hostId is required");
        }
        return hostId + "/" + STAGING_DIR + "/" + PathValidationUtil.validateDeploymentName(deploymentName);
    }

    private static String segment(UUID hostId, String deploymentName) {
        if (hostId == null) {
            throw new IllegalArgumentException("hostId is required");
        }
        return hostId + "/" + PathValidationUtil.validateDeploymentName(deploymentName);
    }

    private Path existingBaseDir() {
        try {
            Files.createDirectories(baseDir, DIR_PERMISSIONS);
            return baseDir;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create deployments base directory", e);
        }
    }

    /**
     * Opens {@code <base>/<host>/<name>} as a held, no-follow directory handle (the returned parent's leaf is a dummy
     * name). All file use below happens relative to that handle, so a link swapped in after the path check is refused or
     * ignored, never followed.
     */
    private SecureFiles.Parent openDeploymentDir(UUID hostId, String deploymentName, boolean create) throws IOException {
        deploymentDir(hostId, deploymentName); // up-front validation (traversal, existing symlinks)
        return openDir(segment(hostId, deploymentName), create);
    }

    private SecureFiles.Parent openDir(String dirSegment, boolean create) throws IOException {
        return SecureFiles.openParent(existingBaseDir(), dirSegment + "/" + COMPOSE_FILE, create, seam, DIR_PERMISSIONS);
    }

    private static void writeAtomically(SecureFiles.Dir dir, String name, String content) throws IOException {
        String temp = name + "." + UUID.randomUUID() + ".tmp";
        try {
            try (SeekableByteChannel channel = dir.createNew(temp, FILE_PERMISSIONS)) {
                ByteBuffer buffer = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
            }
            dir.move(temp, name);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(dir, temp);
            throw e instanceof IOException io
                    ? new UncheckedIOException("Could not write " + name, io)
                    : (RuntimeException) e;
        }
    }

    private Optional<String> read(UUID hostId, String deploymentName, String name) {
        try (SecureFiles.Parent parent = openDeploymentDir(hostId, deploymentName, false)) {
            if (!parent.dir().isRegularFile(name)) {
                return Optional.empty();
            }
            // readAll returns at most MAX_FILE_BYTES + 1 bytes, so one extra byte reveals an oversized file
            byte[] bytes = parent.dir().readAll(name, MAX_FILE_BYTES);
            if (bytes.length > MAX_FILE_BYTES) {
                throw tooLarge(name);
            }
            return Optional.of(new String(bytes, StandardCharsets.UTF_8));
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        } catch (SecureFiles.NotRegularFileException e) {
            // swapped for a FIFO/device after the type check: a client-visible conflict, not a server error
            throw new DeploymentException(HttpStatus.BAD_REQUEST, "NOT_A_FILE", "The deployment file is not a regular file");
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + name, e);
        }
    }

    /**
     * Refuses content whose UTF-8 size exceeds {@link #MAX_FILE_BYTES}. Counted in bytes, not characters: the API's
     * character limits allow several MB of multibyte text, which read() would then refuse (a self-lock).
     */
    private static void requireWithinCap(String name, String content) {
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
            throw tooLarge(name);
        }
    }

    private static DeploymentException tooLarge(String name) {
        return new DeploymentException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE",
                "The deployment file " + name + " is larger than " + MAX_FILE_BYTES + " bytes");
    }

    private static void deleteQuietly(SecureFiles.Dir dir, String name) {
        try {
            dir.deleteFileIfExists(name);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
