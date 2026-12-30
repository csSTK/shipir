package dev.bethge.shipir.git;

import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.SecureFiles;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code reset --hard} with the Git directory in the {@link GitObjectStore}: config, attributes and hooks come from
 * there, never from the checkout, which has no {@code .git}. Links a container put where the repository has a directory
 * are removed first. A link swapped in <em>during</em> the checkout is not covered here.
 */
final class StoreCheckout {

    private static final Logger log = LoggerFactory.getLogger(StoreCheckout.class);
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern HEAD_REF = Pattern.compile("ref: (refs/heads/[A-Za-z0-9][A-Za-z0-9_-]{0,199})");

    private StoreCheckout() {
    }

    static void reset(Repository repository, Path repoDir, ObjectId commit) throws IOException, GitAPIException {
        removeLinkedDirectories(repository, repoDir, commit);
        try (Git git = new Git(repository)) {
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(commit.name()).call();
        }
        removeGitDirectory(repoDir);
    }

    /** Bytes of the files {@code commit} checks out. */
    static long size(Repository repository, ObjectId commit, CloneGuard deadline) throws IOException {
        long size = 0;
        try (RevWalk revWalk = new RevWalk(repository); TreeWalk walk = new TreeWalk(repository)) {
            walk.addTree(revWalk.parseCommit(commit).getTree());
            walk.setRecursive(true);
            while (walk.next()) {
                if (deadline.check() != null) {
                    throw new IOException("Reading the commit took too long");
                }
                if (!FileMode.GITLINK.equals(walk.getFileMode(0))) {
                    size += walk.getObjectReader().getObjectSize(walk.getObjectId(0), Constants.OBJ_BLOB);
                }
            }
        }
        return size;
    }

    /**
     * The commit {@code HEAD} below {@code dir/gitDir} names, directly or through one branch file; empty if it cannot be
     * told. Read as plain data without following links and only its first bytes, as {@code dir} may be a checkout.
     */
    static Optional<String> recordedCommit(Path dir, String gitDir) {
        Optional<String> head = readLine(dir, gitDir + "HEAD");
        var ref = HEAD_REF.matcher(head.orElse(""));
        if (ref.matches()) {
            head = readLine(dir, gitDir + ref.group(1));
        }
        return head.filter(line -> SHA.matcher(line).matches());
    }

    private static Optional<String> readLine(Path dir, String path) {
        Path absolute = dir.toAbsolutePath().normalize();
        try (SecureFiles.Parent parent = SecureFiles.openParent(absolute.getParent(),
                absolute.getFileName() + "/" + path, false, null)) {
            return Optional.of(new String(parent.dir().readAll(parent.name(), 256), StandardCharsets.UTF_8).strip());
        } catch (IOException | PathValidationException e) {
            return Optional.empty();
        }
    }

    /** Notes the files of {@code commit} as checked out, so the next reset deletes those its target does not have. */
    static void seedIndex(Repository repository, ObjectId commit) throws IOException {
        DirCache index = repository.lockDirCache();
        try (RevWalk walk = new RevWalk(repository); ObjectReader reader = repository.newObjectReader()) {
            DirCacheBuilder builder = index.builder();
            builder.addTree(new byte[0], DirCacheEntry.STAGE_0, reader, walk.parseCommit(commit).getTree());
            builder.commit();
        } finally {
            index.unlock();
        }
    }

    /** JGit would delete or write through a link that stands where the last or the new commit has a directory. */
    private static void removeLinkedDirectories(Repository repository, Path repoDir, ObjectId commit)
            throws IOException {
        Path root = repoDir.toAbsolutePath().normalize();
        Set<String> paths = new HashSet<>();
        DirCache index = repository.readDirCache();
        for (int i = 0; i < index.getEntryCount(); i++) {
            paths.add(index.getEntry(i).getPathString());
        }
        try (RevWalk revWalk = new RevWalk(repository); TreeWalk walk = new TreeWalk(repository)) {
            walk.addTree(revWalk.parseCommit(commit).getTree());
            walk.setRecursive(true);
            while (walk.next()) {
                paths.add(walk.getPathString());
            }
        }
        for (String path : paths) {
            // parents first, so no parent of the one being looked at is still a link
            for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
                Path directory = root.resolve(path.substring(0, slash));
                if (directory.equals(directory.normalize()) && directory.startsWith(root)
                        && Files.isSymbolicLink(directory)) {
                    Files.delete(directory);
                }
            }
        }
    }

    /** Removes the {@code .git} left by an earlier version (or planted since); links are deleted, never followed. */
    static void removeGitDirectory(Path repoDir) {
        Path absolute = repoDir.toAbsolutePath().normalize();
        try (SecureFiles.Parent parent = SecureFiles.openParent(absolute.getParent(),
                absolute.getFileName() + "/.git", false, null)) {
            parent.dir().deleteTree(parent.name());
        } catch (IOException | PathValidationException e) {
            log.warn("Could not remove .git from a checkout: {}", e.getClass().getSimpleName());
        }
    }
}
