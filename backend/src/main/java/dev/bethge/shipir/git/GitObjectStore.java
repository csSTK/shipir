package dev.bethge.shipir.git;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * The Git directory of a checkout, kept out of reach of containers: the only one JGit ever opens, so nothing a container
 * puts into a deployment directory (config, hooks, attributes, alternates, links) is read. Each checkout has its own:
 * {@code <base>/<host>/<name>/repo} has {@code <base>/.git-store/<host>/<name>}, the staged checkout
 * {@code <base>/.git-store/<host>/.staging/<name>}; {@code ComposeFileRepository} moves and deletes them with their
 * checkouts. A checkout outside the base directory (an image build) has its store beside it and takes it along.
 */
@Component
public class GitObjectStore {

    /** Where in a rebuilt store {@code HEAD} of the unusable one is noted. */
    static final String PREVIOUS = "previous/";
    /** Directory below the stacks base directory; in backups like the checkouts, without the staging stores. */
    public static final String DIRECTORY = ".git-store";

    private static final Logger log = LoggerFactory.getLogger(GitObjectStore.class);

    private final Path base;
    private final ConcurrentHashMap<Path, ReentrantLock> locks = new ConcurrentHashMap<>();

    GitObjectStore(@Value("${shipir.stacks.base-dir:./data/stacks}") Path stacksBaseDir) {
        this.base = stacksBaseDir.toAbsolutePath().normalize();
    }

    /** Exclusive use of the store of this checkout until {@link Lease#close()}. */
    Lease lock(Path repoDir) {
        Path dir = storeOf(repoDir);
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        return new Lease(dir, lock);
    }

    private Path storeOf(Path repoDir) {
        Path absolute = repoDir.toAbsolutePath().normalize();
        // real paths: a base directory reached through a link must not look like "outside", which would put the store
        // next to the checkout, where containers can write
        Path checkout = real(absolute.getParent()).resolve(absolute.getFileName());
        Path realBase = real(base);
        if (checkout.startsWith(realBase)) {
            Path relative = realBase.relativize(checkout).getParent();
            if (relative != null) {
                return realBase.resolve(DIRECTORY).resolve(relative);
            }
        }
        return checkout.resolveSibling(checkout.getFileName() + DIRECTORY);
    }

    /** {@code path} with the links of its existing part resolved. */
    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            Path parent = path.getParent();
            return parent == null ? path : real(parent).resolve(path.getFileName());
        }
    }

    private ReentrantLock lockFor(Path dir) {
        return locks.computeIfAbsent(dir, k -> new ReentrantLock());
    }

    record Lease(Path dir, ReentrantLock lock) implements AutoCloseable {

        boolean exists() {
            return Files.isRegularFile(dir.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS);
        }

        /**
         * Opens the store with {@code workTree} as its checkout, creating it first if needed; the caller closes the
         * repository. Lock files left by an interrupted run are removed (the lease is exclusive). A store that cannot
         * be read is replaced by an empty one which notes the commit the old one had checked out (see {@link #PREVIOUS}).
         */
        Repository open(Path workTree) throws IOException {
            if (Files.isSymbolicLink(dir)) {
                throw new IOException("The Git store must not be a symbolic link");
            }
            Optional<String> previous = Optional.empty();
            if (exists()) {
                removeLockFiles();
                if (!readable(workTree)) {
                    log.warn("Rebuilding an unreadable Git store");
                    previous = StoreCheckout.recordedCommit(dir, "").or(() -> StoreCheckout.recordedCommit(dir, PREVIOUS));
                    wipe();
                }
            }
            boolean create = !exists();
            if (create) {
                Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
                try (Repository bare = new FileRepositoryBuilder().setGitDir(dir.toFile()).setBare().build()) {
                    bare.create(true);
                }
            }
            Repository repository = build(workTree);
            // on every open: without it JGit takes a directory with a planted .git for a submodule and opens that
            repository.getConfig().setBoolean("core", null, "dirNoGitLinks", true);
            repository.getConfig().save();
            if (previous.isPresent()) {
                Files.createDirectories(dir.resolve(PREVIOUS));
                Files.writeString(dir.resolve(PREVIOUS + "HEAD"), previous.get());
            }
            return repository;
        }

        private Repository build(Path workTree) throws IOException {
            return new FileRepositoryBuilder().setGitDir(dir.toFile()).setWorkTree(workTree.toFile()).build();
        }

        /** HEAD, its whole tree, the refs and the index can be read. */
        private boolean readable(Path workTree) {
            try (Repository repository = build(workTree);
                 RevWalk walk = new RevWalk(repository);
                 ObjectReader reader = repository.newObjectReader()) {
                repository.getRefDatabase().getRefs();
                repository.readDirCache();
                ObjectId head = repository.resolve(Constants.HEAD);
                if (head != null) {
                    try (TreeWalk tree = new TreeWalk(reader)) {
                        tree.addTree(walk.parseCommit(head).getTree());
                        tree.setRecursive(true);
                        while (tree.next()) {
                            if (!reader.has(tree.getObjectId(0))
                                    && !FileMode.GITLINK.equals(tree.getFileMode(0))) {
                                return false;
                            }
                        }
                    }
                }
                return true;
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }

        private void removeLockFiles() throws IOException {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path file : files.filter(f -> f.getFileName().toString().endsWith(".lock")).toList()) {
                    Files.delete(file);
                }
            }
        }

        void wipe() {
            CloneGuard.deleteQuietly(dir);
        }

        @Override
        public void close() {
            lock.unlock();
        }
    }
}
