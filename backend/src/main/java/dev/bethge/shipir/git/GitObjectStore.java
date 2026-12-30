package dev.bethge.shipir.git;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.internal.storage.pack.PackWriter;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevBlob;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.pack.PackConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.io.CountingOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * The Git directory of a checkout, kept out of reach of containers: the only one JGit ever opens, so nothing a container
 * puts into a deployment directory (config, hooks, attributes, alternates, links) is read. Each checkout has its own:
 * {@code <base>/<host>/<name>/repo} has {@code <base>/.git-store/<host>/<name>}, the staged checkout
 * {@code <base>/.git-store/<host>/.staging/<name>}; {@code ComposeFileRepository} moves and deletes them with their
 * checkouts. A checkout outside the base directory (an image build) has its store beside it and takes it along.
 * Every fetch adds objects, so the store is compacted to the last checked-out commits (see {@link Lease#compact}).
 */
@Component
public class GitObjectStore {

    /** Where in a rebuilt store {@code HEAD} of the unusable one is noted. */
    static final String PREVIOUS = "previous/";
    /** Present while the last fetch of the files of an earlier checkout has failed. */
    static final String RECALL_FAILED = "recall-failed";
    /** Directory below the stacks base directory; in backups like the checkouts, without the staging stores. */
    public static final String DIRECTORY = ".git-store";
    /** Commits checked out from a store, latest first. */
    private static final String HISTORY = "history";
    private static final int MAX_HISTORY = 50;
    /** Room for earlier commits that even a tiny repository gets. */
    private static final long MIN_EARLIER_BYTES = 1_000_000;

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

        /** The commit {@code HEAD} of the store names; empty before the first checkout. */
        Optional<String> checkedOut() {
            return StoreCheckout.recordedCommit(dir, "");
        }

        /** Drops what failed runs left in a store nothing was checked out from, so it cannot count against this one. */
        void discardObjects() throws IOException {
            Path objects = dir.resolve("objects");
            if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(objects)) {
                return;
            }
            CloneGuard.deleteQuietly(objects);
            CloneGuard.deleteQuietly(dir.resolve("refs/shipir"));
            Files.deleteIfExists(dir.resolve("shallow"));
            Files.createDirectories(objects.resolve("pack"));
            Files.createDirectories(objects.resolve("info"));
        }

        /** Size of the store once it holds {@code commit} only, packed as {@link #compact} does it. */
        long footprint(Repository repository, ObjectId commit, CloneGuard deadline) throws IOException {
            Set<RevObject> objects = new LinkedHashSet<>();
            try (RevWalk walk = new RevWalk(repository); ObjectReader reader = repository.newObjectReader()) {
                add(walk, reader, commit, objects, deadline);
            }
            CountingOutputStream pack = new CountingOutputStream(OutputStream.nullOutputStream());
            try (ObjectReader reader = repository.newObjectReader();
                 PackWriter writer = packWriter(repository, reader)) {
                writer.preparePack(objects.iterator());
                writer.writePack(NullProgressMonitor.INSTANCE, deadline, pack);
                writer.writeIndex(pack);
            }
            return CloneGuard.size(dir) - CloneGuard.size(dir.resolve("objects")) + pack.getCount();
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
            // JGit's own GC keeps what old fetches left behind and writes more packs: compact() replaces it
            repository.getConfig().setInt("gc", null, "auto", 0);
            repository.getConfig().setInt("gc", null, "autoPackLimit", 0);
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

        /** Notes {@code commit} as the latest one checked out. */
        void remember(ObjectId commit) {
            List<String> history = new ArrayList<>(history());
            history.remove(commit.name());
            history.addFirst(commit.name());
            try {
                Path next = dir.resolve(HISTORY + ".tmp");
                Files.write(next, history.subList(0, Math.min(history.size(), MAX_HISTORY)));
                Files.move(next, dir.resolve(HISTORY), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                log.warn("Could not note a checked-out commit: {}", e.getClass().getSimpleName());
            }
        }

        private List<String> history() {
            try {
                return Files.readAllLines(dir.resolve(HISTORY)).stream().filter(ObjectId::isId).toList();
            } catch (IOException e) {
                return List.of();
            }
        }

        /**
         * Rewrites the store as one pack holding the checked-out commit and as many of the commits checked out before
         * it as fit: their additional objects may take twice the size of the current one (at least
         * {@link #MIN_EARLIER_BYTES}), and current and earlier together at most half of {@code maxBytes}. With
         * {@code maxBytes} 0 only the checked-out commit is kept. Works offline and stops after {@code timeout}; old
         * objects are deleted only once the new pack is on disk, so a failure leaves a usable store. Returns the size
         * of the rewritten store, empty if it was not rewritten.
         */
        OptionalLong compact(Path workTree, long maxBytes, Duration timeout) {
            Path objectsDir = dir.resolve("objects");
            Path packs = objectsDir.resolve("pack");
            // a link would take the deletions somewhere else
            if (!exists() || Stream.of(dir, objectsDir, packs).anyMatch(Files::isSymbolicLink)) {
                return OptionalLong.empty();
            }
            try {
                List<Path> loose = list(objectsDir, "").stream()
                        .filter(path -> path.getFileName().toString().length() == 2).toList();
                if (maxBytes > 0 && loose.isEmpty() && list(packs, ".pack").size() <= 1) {
                    return OptionalLong.empty();
                }
                CloneGuard deadline = new CloneGuard(null, null, Long.MAX_VALUE, timeout.toNanos());
                String keptPack;
                try (Repository repository = build(workTree)) {
                    ObjectId head = repository.resolve(Constants.HEAD);
                    if (head == null) {
                        return OptionalLong.empty();
                    }
                    Set<ObjectId> commits = new LinkedHashSet<>();
                    Set<RevObject> objects = new LinkedHashSet<>();
                    collect(repository, head, maxBytes, commits, objects, deadline);
                    keptPack = writePack(repository, objects, packs, deadline);
                    removeOtherRefs(repository);
                    repository.getObjectDatabase().setShallowCommits(commits);
                }
                // indexes go before their packs: an index without its pack must not be left behind
                List<Path> old = list(packs, "").stream()
                        .filter(file -> !file.getFileName().toString().startsWith(keptPack + "."))
                        .sorted(Comparator.comparing((Path file) -> file.getFileName().toString().endsWith(".pack")))
                        .toList();
                for (Path file : old) {
                    Files.delete(file);
                }
                loose.forEach(CloneGuard::deleteQuietly);
                return OptionalLong.of(CloneGuard.size(dir));
            } catch (IOException | RuntimeException e) {
                log.warn("Could not compact a Git store: {}", e.getClass().getSimpleName());
                return OptionalLong.empty();
            }
        }

        /** HEAD with everything it needs, then earlier commits while they fit. */
        private void collect(Repository repository, ObjectId head, long maxBytes, Set<ObjectId> commits,
                             Set<RevObject> objects, CloneGuard deadline) throws IOException {
            try (RevWalk walk = new RevWalk(repository); ObjectReader reader = repository.newObjectReader()) {
                long current = add(walk, reader, head, objects, deadline);
                commits.add(head.copy());
                long room = Math.max(0, Math.min(Math.max(2 * current, MIN_EARLIER_BYTES), maxBytes / 2 - current));
                for (String name : history()) {
                    ObjectId commit = ObjectId.fromString(name);
                    if (commits.contains(commit) || !reader.has(commit)) {
                        continue;
                    }
                    Set<RevObject> more = new LinkedHashSet<>(objects);
                    room -= add(walk, reader, commit, more, deadline);
                    if (room < 0) {
                        break;
                    }
                    objects.addAll(more);
                    commits.add(commit);
                }
            }
        }

        /** Adds the commit, its trees and blobs; returns the size of those not in {@code objects} before. */
        private long add(RevWalk walk, ObjectReader reader, ObjectId id, Set<RevObject> objects, CloneGuard deadline)
                throws IOException {
            RevCommit commit = walk.parseCommit(id);
            long size = 0;
            if (objects.add(commit)) {
                size += reader.getObjectSize(commit, Constants.OBJ_COMMIT);
            }
            Deque<RevTree> trees = new ArrayDeque<>();
            trees.add(commit.getTree());
            while (!trees.isEmpty()) {
                RevTree tree = trees.pop();
                if (!objects.add(tree)) {
                    continue;
                }
                size += reader.getObjectSize(tree, Constants.OBJ_TREE);
                try (TreeWalk entries = new TreeWalk(reader)) {
                    entries.addTree(tree);
                    while (entries.next()) {
                        checkTime(deadline);
                        FileMode mode = entries.getFileMode(0);
                        if (FileMode.TREE.equals(mode)) {
                            trees.add(walk.lookupTree(entries.getObjectId(0)));
                        } else if (!FileMode.GITLINK.equals(mode)) {
                            RevBlob blob = walk.lookupBlob(entries.getObjectId(0));
                            if (objects.add(blob)) {
                                size += reader.getObjectSize(blob, Constants.OBJ_BLOB);
                            }
                        }
                    }
                }
            }
            return size;
        }

        /**
         * Writes {@code objects} as one pack, forced to disk, and returns its file name without extension. Throws
         * without touching the existing packs if that is not done before {@code deadline}.
         */
        private String writePack(Repository repository, Set<RevObject> objects, Path packs, CloneGuard deadline)
                throws IOException {
            Path pack = packs.resolve("compact.pack.tmp");
            Path index = packs.resolve("compact.idx.tmp");
            try (ObjectReader reader = repository.newObjectReader();
                 PackWriter writer = packWriter(repository, reader)) {
                writer.preparePack(objects.iterator());
                String name = "pack-" + writer.computeName().name();
                write(pack, out -> writer.writePack(NullProgressMonitor.INSTANCE, deadline, out));
                write(index, writer::writeIndex);
                checkTime(deadline);
                Path keptPack = packs.resolve(name + ".pack");
                Path keptIndex = packs.resolve(name + ".idx");
                // the same objects give the same name: such a pack is only good with both of its files
                if (!Files.isRegularFile(keptPack) || !Files.isRegularFile(keptIndex)) {
                    Files.move(pack, keptPack, StandardCopyOption.ATOMIC_MOVE);
                    Files.move(index, keptIndex, StandardCopyOption.ATOMIC_MOVE);
                    try (FileChannel directory = FileChannel.open(packs, StandardOpenOption.READ)) {
                        directory.force(true);
                    }
                }
                return name;
            } finally {
                Files.deleteIfExists(pack);
                Files.deleteIfExists(index);
            }
        }

        /** The remote chooses the content: existing deltas are reused, none are searched for. */
        private static PackWriter packWriter(Repository repository, ObjectReader reader) {
            PackConfig config = new PackConfig(repository);
            config.setDeltaCompress(false);
            config.setThreads(1);
            return new PackWriter(config, reader);
        }

        private static void checkTime(CloneGuard deadline) throws IOException {
            if (deadline.check() != null) {
                throw new IOException("Compaction took too long");
            }
        }

        private static void write(Path file, Content content) throws IOException {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                OutputStream out = new BufferedOutputStream(Channels.newOutputStream(channel));
                content.writeTo(out);
                out.flush();
                channel.force(true);
            }
        }

        private interface Content {
            void writeTo(OutputStream out) throws IOException;
        }

        /** Refs to commits that are not kept would be offered to the server by the next fetch. */
        private void removeOtherRefs(Repository repository) throws IOException {
            String branch = repository.getFullBranch();
            for (Ref ref : repository.getRefDatabase().getRefs()) {
                if (!ref.getName().equals(branch) && !ref.getName().equals(Constants.HEAD)) {
                    RefUpdate update = repository.updateRef(ref.getName());
                    update.setForceUpdate(true);
                    update.delete();
                }
            }
        }

        private static List<Path> list(Path directory, String suffix) throws IOException {
            try (Stream<Path> files = Files.list(directory)) {
                return files.filter(path -> path.getFileName().toString().endsWith(suffix)).toList();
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
