package dev.bethge.shipir.git;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.bethge.shipir.common.net.EgressPolicy;
import dev.bethge.shipir.common.net.EgressProperties;
import dev.bethge.shipir.compose.DeploymentProperties;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.common.security.SecretCipher;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.PacketLineOut;
import org.eclipse.jgit.transport.PreUploadHook;
import org.eclipse.jgit.transport.RefAdvertiser;
import org.eclipse.jgit.transport.ServiceMayNotContinueException;
import org.eclipse.jgit.transport.UploadPack;
import org.eclipse.jgit.util.FS;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The checkout directory is writable by containers: nothing in {@code repo/.git} may configure JGit and no planted link
 * may redirect a write outside the checkout.
 */
class GitUntrustedCheckoutTest {

    @TempDir
    Path tmp;
    private HttpServer server;
    private Git origin;
    private Path work;
    private Path dir;
    private Path outside;
    private String url;
    private String first;
    private volatile boolean tipsOnly;
    private Duration cloneTimeout = Duration.ofMinutes(1);

    @BeforeEach
    void start() throws Exception {
        work = tmp.resolve("origin");
        origin = Git.init().setDirectory(work.toFile()).setInitialBranch("main").call();
        write("compose.yaml", "services: {}\n");
        write("conf/app.txt", "v1\n");
        write("old.txt", "old\n");
        write(".gitattributes", "* filter=x\n*.bat text eol=crlf\n");
        write("win.bat", "a\n");
        write("back\\slash.txt", "b\n");
        write("deep/er/same.txt", "same\n");
        write("run.sh", "#!/bin/sh\n");
        work.resolve("run.sh").toFile().setExecutable(true);
        Files.createSymbolicLink(work.resolve("link"), Path.of("conf/app.txt"));
        first = commit();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/r.git";
        dir = tmp.resolve("stacks/host/app/repo");
        outside = Files.createDirectories(tmp.resolve("outside"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
        origin.close();
    }

    private void write(String path, String content) throws IOException {
        Path file = work.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private String commit() throws Exception {
        origin.add().addFilepattern(".").call();
        origin.add().setUpdate(true).addFilepattern(".").call();
        return origin.commit().setMessage("c").setSign(false).setAuthor("t", "t@example.com")
                .setCommitter("t", "t@example.com").call().getName();
    }

    private String secondCommit() throws Exception {
        write("conf/app.txt", "v2\n");
        write("new.txt", "new\n");
        Files.delete(work.resolve("old.txt"));
        return commit();
    }

    private void serve(HttpExchange ex) throws IOException {
        UploadPack up = new UploadPack(origin.getRepository());
        up.setRequestPolicy(UploadPack.RequestPolicy.ANY);
        if (tipsOnly) {
            String tip = origin.getRepository().resolve("main").name();
            up.setPreUploadHook(new PreUploadHook() {
                @Override
                public void onBeginNegotiateRound(UploadPack u, Collection<? extends ObjectId> wants, int offered)
                        throws ServiceMayNotContinueException {
                    if (wants.stream().anyMatch(want -> !want.name().equals(tip))) {
                        throw new ServiceMayNotContinueException("want not valid");
                    }
                }

                @Override
                public void onEndNegotiateRound(UploadPack u, Collection<? extends ObjectId> wants, int common,
                                                int notFound, boolean ready) {
                }

                @Override
                public void onSendPack(UploadPack u, Collection<? extends ObjectId> wants,
                                       Collection<? extends ObjectId> haves) {
                }
            });
        }
        up.setBiDirectionalPipe(false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String type;
        if (ex.getRequestURI().getPath().endsWith("/info/refs")) {
            PacketLineOut pckOut = new PacketLineOut(out);
            pckOut.writeString("# service=git-upload-pack\n");
            pckOut.end();
            up.sendAdvertisedRefs(new RefAdvertiser.PacketLineOutRefAdvertiser(pckOut));
            type = "application/x-git-upload-pack-advertisement";
        } else {
            InputStream in = ex.getRequestBody();
            if ("gzip".equals(ex.getRequestHeaders().getFirst("Content-Encoding"))) {
                in = new GZIPInputStream(in);
            }
            up.upload(in, out, null);
            type = "application/x-git-upload-pack-result";
        }
        ex.getResponseHeaders().add("Content-Type", type);
        byte[] body = out.toByteArray();
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private GitRepositoryService service() {
        return service(mock(GitCredentialRepository.class), mock(SecretCipher.class));
    }

    private GitRepositoryService service(DataSize cap) {
        return service(mock(GitCredentialRepository.class), mock(SecretCipher.class), cap);
    }

    private GitRepositoryService service(GitCredentialRepository credentials, SecretCipher cipher) {
        return service(credentials, cipher, DataSize.ofMegabytes(50));
    }

    private GitRepositoryService service(GitCredentialRepository credentials, SecretCipher cipher, DataSize cap) {
        EgressPolicy policy = new EgressPolicy(new EgressProperties(true), InetAddress::getAllByName);
        GitProperties props = new GitProperties(true, Duration.ofSeconds(5), cloneTimeout,
                cap);
        return new GitRepositoryService(credentials, cipher,
                new GitRemoteChecker(props, policy), props,
                new GitObjectStore(tmp.resolve("stacks")));
    }

    private GitCheckout sync(String ref) {
        return service().sync(dir, url, ref, "compose.yaml", null);
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void tamperConfig(Path marker) throws IOException {
        Files.createDirectories(dir.resolve(".git/info"));
        Files.writeString(dir.resolve(".git/config"), "[core]\n\trepositoryformatversion = 0\n\tworktree = "
                + outside + "\n[filter \"x\"]\n\tsmudge = touch " + marker + " && cat\n");
        Files.writeString(dir.resolve(".git/info/attributes"), "* filter=x\n");
    }

    private void assertOutsideEmpty() throws IOException {
        try (var entries = Files.list(outside)) {
            assertThat(entries).isEmpty();
        }
    }

    @Test
    void checksOutFilesModesAndLinks() throws IOException {
        assertThat(sync("main").commitSha()).isEqualTo(first);
        assertThat(dir.resolve("conf/app.txt")).hasContent("v1\n");
        assertThat(Files.isExecutable(dir.resolve("run.sh"))).isTrue();
        assertThat(Files.isSymbolicLink(dir.resolve("link"))).isTrue();
        assertThat(service().headCommit(dir)).isEqualTo(first);
    }

    @Test
    void updateRemovesDeletedFilesAndKeepsUntrackedOnes() throws Exception {
        sync("main");
        Files.writeString(dir.resolve("data.db"), "container data");
        String second = secondCommit();
        assertThat(sync("main").commitSha()).isEqualTo(second);
        assertThat(dir.resolve("conf/app.txt")).hasContent("v2\n");
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
        assertThat(dir.resolve("old.txt")).doesNotExist();
        assertThat(dir.resolve("data.db")).hasContent("container data");
    }

    @Test
    void rollsBackToAnOlderCommitWithoutTheRemote() throws Exception {
        sync("main");
        secondCommit();
        sync("main");
        server.stop(0);
        assertThat(service().ensureCommit(dir, url, first, "compose.yaml", null).commitSha()).isEqualTo(first);
        assertThat(dir.resolve("conf/app.txt")).hasContent("v1\n");
        assertThat(dir.resolve("old.txt")).hasContent("old\n");
        assertThat(dir.resolve("new.txt")).doesNotExist();
    }

    @Test
    void updatesAndRollsBackACheckoutMadeByAnEarlierVersion() throws Exception {
        try (Git old = Git.init().setDirectory(Files.createDirectories(dir).toFile()).call()) {
            old.fetch().setRemote(work.toUri().toString()).setRefSpecs("+refs/heads/main:refs/shipir/target").call();
            old.reset().setMode(ResetCommand.ResetType.HARD).setRef(first).call();
        }
        String second = secondCommit();
        assertThat(sync("main").commitSha()).isEqualTo(second);
        assertThat(dir.resolve("old.txt")).doesNotExist();
        assertThat(service().ensureCommit(dir, url, first, "compose.yaml", null).commitSha()).isEqualTo(first);
        assertThat(dir.resolve("old.txt")).hasContent("old\n");
    }

    @Test
    void ignoresAHostileConfigOnSync() throws Exception {
        sync("main");
        Path marker = tmp.resolve("marker");
        tamperConfig(marker);
        secondCommit();
        sync("main");
        assertThat(marker).doesNotExist();
        assertOutsideEmpty();
        assertThat(dir.resolve("conf/app.txt")).hasContent("v2\n");
    }

    @Test
    void ignoresAHostileConfigOnRollback() throws Exception {
        sync("main");
        secondCommit();
        sync("main");
        Path marker = tmp.resolve("marker");
        tamperConfig(marker);
        service().ensureCommit(dir, url, first, "compose.yaml", null);
        assertThat(marker).doesNotExist();
        assertOutsideEmpty();
        assertThat(dir.resolve("conf/app.txt")).hasContent("v1\n");
    }

    @Test
    void replacesASymlinkedGitDirWithoutTouchingItsTarget() throws Exception {
        sync("main");
        Path elsewhere = tmp.resolve("elsewhere");
        Files.createDirectories(elsewhere);
        Files.writeString(elsewhere.resolve("HEAD"), "untouched");
        Files.createSymbolicLink(dir.resolve(".git"), elsewhere);
        secondCommit();
        sync("main");
        assertThat(elsewhere.resolve("HEAD")).hasContent("untouched");
        assertThat(Files.isSymbolicLink(dir.resolve(".git"))).isFalse();
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
    }

    @Test
    void ignoresAGitFilePointingElsewhere() throws Exception {
        sync("main");
        delete(dir.resolve(".git"));
        Files.writeString(dir.resolve(".git"), "gitdir: " + outside + "\n");
        secondCommit();
        sync("main");
        assertOutsideEmpty();
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
    }

    @Test
    void doesNotWriteThroughPlantedLinksInTheWorkingTree() throws Exception {
        sync("main");
        delete(dir.resolve("conf"));
        Files.createSymbolicLink(dir.resolve("conf"), outside);
        Files.createSymbolicLink(dir.resolve("new.txt"), outside.resolve("leaf"));
        secondCommit();
        sync("main");
        assertOutsideEmpty();
        assertThat(Files.isSymbolicLink(dir.resolve("conf"))).isFalse();
        assertThat(dir.resolve("conf/app.txt")).hasContent("v2\n");
        assertThat(Files.isSymbolicLink(dir.resolve("new.txt"))).isFalse();
    }

    @Test
    void appliesCommittedEndOfLineAttributesAndKeepsOddFileNames() {
        sync("main");
        assertThat(dir.resolve("win.bat")).hasContent("a\r\n");
        assertThat(dir.resolve("back\\slash.txt")).hasContent("b\n");
    }

    @Test
    void leavesUnchangedFilesInPlace() throws Exception {
        sync("main");
        Object before = Files.readAttributes(dir.resolve("deep/er/same.txt"), BasicFileAttributes.class).fileKey();
        secondCommit();
        sync("main");
        assertThat(Files.readAttributes(dir.resolve("deep/er/same.txt"), BasicFileAttributes.class).fileKey())
                .isEqualTo(before);
    }

    @Test
    void neitherWritesNorDeletesThroughALinkedParentDirectory() throws Exception {
        sync("main");
        delete(dir.resolve("deep"));
        Files.createSymbolicLink(dir.resolve("deep"), outside);
        delete(dir.resolve("conf"));
        Files.createSymbolicLink(dir.resolve("conf"), outside);
        Files.createDirectories(outside.resolve("er"));
        Files.writeString(outside.resolve("er/same.txt"), "mine");
        Files.writeString(outside.resolve("app.txt"), "mine");
        Files.delete(work.resolve("conf/app.txt"));
        commit();
        sync("main");
        assertThat(outside.resolve("app.txt")).hasContent("mine");
        assertThat(outside.resolve("er/same.txt")).hasContent("mine");
        assertThat(dir.resolve("deep/er/same.txt")).hasContent("same\n");
        assertThat(Files.isSymbolicLink(dir.resolve("deep"))).isFalse();
    }

    @Test
    void ignoresAGitDirectoryPlantedInASubdirectory() throws Exception {
        sync("main");
        Files.createDirectories(dir.resolve("conf/.git/objects"));
        Files.createDirectories(dir.resolve("conf/.git/refs"));
        Files.writeString(dir.resolve("conf/.git/HEAD"), first + "\n");
        Files.writeString(dir.resolve("conf/data.db"), "container data");
        secondCommit();
        sync("main");
        assertThat(dir.resolve("conf/app.txt")).hasContent("v2\n");
        assertThat(dir.resolve("conf/data.db")).hasContent("container data");
    }

    @Test
    void twoCheckoutsOfTheSameSourceDoNotDisturbEachOther() throws Exception {
        Path other = tmp.resolve("stacks/host/other/repo");
        sync("main");
        service().sync(other, url, "main", "compose.yaml", null);
        secondCommit();
        sync("main");
        assertThat(other.resolve("old.txt")).hasContent("old\n");
        service().sync(other, url, "main", "compose.yaml", null);
        assertThat(other.resolve("old.txt")).doesNotExist();
        service().ensureCommit(other, url, first, "compose.yaml", null);
        assertThat(other.resolve("old.txt")).hasContent("old\n");
        assertThat(dir.resolve("old.txt")).doesNotExist();
        assertThat(service().headCommit(dir)).isNotEqualTo(first);
    }

    @Test
    void keepsObjectsFetchedWithACredentialApartAndStoresNoSecret() throws Exception {
        UUID credentialId = UUID.randomUUID();
        String token = "ghp_secret_token_value";
        GitCredential credential = mock(GitCredential.class);
        when(credential.getHost()).thenReturn("127.0.0.1");
        when(credential.getUsername()).thenReturn("bot");
        GitCredentialRepository credentials = mock(GitCredentialRepository.class);
        when(credentials.findById(credentialId)).thenReturn(Optional.of(credential));
        SecretCipher cipher = mock(SecretCipher.class);
        when(cipher.decrypt(any())).thenReturn(token);
        service(credentials, cipher).sync(dir, url, "main", "compose.yaml", credentialId);

        try (var files = Files.walk(tmp.resolve("stacks"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)).doesNotContain(token);
                assertThat(file.toString()).doesNotContain(token, credentialId.toString());
            }
        }
        server.stop(0);
        Path other = tmp.resolve("stacks/host/other/repo");
        assertThatThrownBy(() -> service().ensureCommit(other, url, first, "compose.yaml", null))
                .isInstanceOf(GitOperationException.class);
        assertThat(other.resolve("compose.yaml")).doesNotExist();
    }

    @Test
    void anUpdateTransfersOnlyWhatChangedSoItFitsTheSizeCap() throws Exception {
        byte[] noise = new byte[3_000_000];
        new Random(1).nextBytes(noise);
        Files.write(work.resolve("big.bin"), noise);
        commit();
        DataSize cap = DataSize.ofMegabytes(8);
        service(cap).sync(dir, url, "main", "compose.yaml", null);
        secondCommit();
        service(cap).sync(dir, url, "main", "compose.yaml", null);
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
    }

    @Test
    void leftoverLockFilesDoNotBlockTheCheckout() throws Exception {
        sync("main");
        Path store = tmp.resolve("stacks/.git-store/host/app");
        Files.createDirectories(store.resolve("refs/heads"));
        for (String lock : new String[]{"index.lock", "shallow.lock", "HEAD.lock", "config.lock",
                "refs/heads/master.lock"}) {
            Files.writeString(store.resolve(lock), "");
        }
        Files.createDirectories(store.resolve("refs/shipir"));
        Files.writeString(store.resolve("refs/shipir/target.lock"), "");
        String second = secondCommit();
        assertThat(sync("main").commitSha()).isEqualTo(second);
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
    }

    @Test
    void anUnusableStoreIsRebuiltAndStillRemovesDeletedFiles() throws Exception {
        sync("main");
        Files.writeString(tmp.resolve("stacks/.git-store/host/app/config"), "[broken\n");
        secondCommit();
        sync("main");
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
        assertThat(dir.resolve("old.txt")).doesNotExist();
    }

    @Test
    void rollsBackToAForcePushedCommitWithoutTheRemote() throws Exception {
        sync("main");
        origin.checkout().setOrphan(true).setName("rewritten").call();
        write("conf/app.txt", "rewritten\n");
        commit();
        origin.branchDelete().setBranchNames("main").setForce(true).call();
        origin.branchRename().setNewName("main").call();
        sync("main");
        server.stop(0);
        service().ensureCommit(dir, url, first, "compose.yaml", null);
        assertThat(dir.resolve("conf/app.txt")).hasContent("v1\n");
    }

    private void checkOutLikeAnEarlierVersion() throws Exception {
        try (Git old = Git.init().setDirectory(Files.createDirectories(dir).toFile()).call()) {
            old.fetch().setRemote(work.toUri().toString()).setRefSpecs("+refs/heads/main:refs/shipir/target").call();
            old.reset().setMode(ResetCommand.ResetType.HARD).setRef(first).call();
        }
    }

    @Test
    void saysSoOnceWhenTheServerRefusesTheEarlierCommit() throws Exception {
        checkOutLikeAnEarlierVersion();
        tipsOnly = true;
        secondCommit();
        assertThatThrownBy(() -> sync("main")).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_UNREACHABLE"));
        assertThatThrownBy(() -> sync("main")).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_PREVIOUS_FILES_UNKNOWN"));
        sync("main");
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
        assertThatThrownBy(() -> service().ensureCommit(dir, url, first, "compose.yaml", null))
                .isInstanceOfSatisfying(GitOperationException.class, e -> {
                    assertThat(e.code()).isEqualTo("GIT_COMMIT_UNAVAILABLE");
                    assertThat(e.getMessage()).contains("older version");
                });
    }

    @Test
    void oneFailedFetchOfTheEarlierCommitStillRemovesDeletedFilesOnTheNextRun() throws Exception {
        checkOutLikeAnEarlierVersion();
        secondCommit();
        tipsOnly = true;
        assertThatThrownBy(() -> sync("main")).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_UNREACHABLE"));
        assertThat(dir.resolve("old.txt")).exists();

        tipsOnly = false;
        sync("main"); // a new service, as after a restart

        assertThat(dir.resolve("new.txt")).hasContent("new\n");
        assertThat(dir.resolve("old.txt")).doesNotExist();
    }

    @Test
    void saysSoOnceWhenTheOlderCheckoutHasNoReadableCommit() throws Exception {
        checkOutLikeAnEarlierVersion();
        Files.writeString(dir.resolve(".git/HEAD"), "ref: refs/heads/../../x\n" + "a".repeat(5000));
        secondCommit();
        assertThatThrownBy(() -> sync("main")).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_PREVIOUS_FILES_UNKNOWN"));
        sync("main");
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
    }

    @Test
    void doesNotWriteThroughAHeadLinkPlantedInTheCheckout() throws Exception {
        sync("main");
        Path victim = Files.writeString(outside.resolve("victim"), "mine");
        delete(dir.resolve(".git"));
        Files.createDirectories(dir.resolve(".git"));
        Files.createSymbolicLink(dir.resolve(".git/HEAD"), victim);
        secondCommit();
        sync("main");
        assertThat(victim).hasContent("mine");
        assertThat(dir.resolve(".git")).doesNotExist();
    }

    @Test
    void thePromotedCheckoutKeepsItsStoreAndDeletingRemovesIt() throws Exception {
        ComposeFileRepository files = new ComposeFileRepository(new DeploymentProperties(tmp.resolve("stacks")));
        UUID host = UUID.randomUUID();
        Path live = files.repoDir(host, "app");
        Path staged = files.stagingRepoDir(host, "app");
        // SecureFiles refuses to delete a name with a backslash, unrelated to the store
        Files.delete(work.resolve("back\\slash.txt"));
        commit();
        service().sync(live, url, "main", "compose.yaml", null);
        String second = secondCommit();
        service().sync(staged, url, "main", "compose.yaml", null);
        files.promoteStagedRepo(host, "app");
        assertThat(service().headCommit(staged)).isNull();
        assertThat(service().headCommit(live)).isEqualTo(second);
        server.stop(0);
        service().ensureCommit(live, url, second, "compose.yaml", null);
        Path stores = tmp.resolve("stacks/.git-store").resolve(host.toString());
        assertThat(stores.resolve(".staging/app")).doesNotExist();
        files.delete(host, "app");
        assertThat(stores.resolve("app")).doesNotExist();
        files.deleteHost(host);
        assertThat(stores).doesNotExist();
    }

    @Test
    void theStoreOfABuildGoesAwayWithItsDirectory() throws Exception {
        Path build = tmp.resolve("build");
        service().sync(build.resolve("repo"), url, "main", "compose.yaml", null);
        assertThat(build.resolve("repo/.git")).doesNotExist();
        assertThat(tmp.resolve("stacks/.git-store")).doesNotExist();
        delete(build);
        try (var left = Files.walk(tmp)) {
            assertThat(left.filter(p -> p.toString().contains("git-store"))).isEmpty();
        }
    }

    @Test
    void discardedStagingAndDeletedDeploymentsLeaveNoStore() throws Exception {
        Files.delete(work.resolve("back\\slash.txt"));
        commit();
        ComposeFileRepository files = new ComposeFileRepository(new DeploymentProperties(tmp.resolve("stacks")));
        UUID host = UUID.randomUUID();
        Path stores = tmp.resolve("stacks/.git-store").resolve(host.toString());
        service().sync(files.stagingRepoDir(host, "app"), url, "main", "compose.yaml", null);
        files.discardStaging(host, "app");
        assertThat(stores.resolve(".staging/app")).doesNotExist();
        service().sync(files.stagingRepoDir(host, "app"), url, "main", "compose.yaml", null);
        assertThat(files.deleteStagingEntryIfOlder(host, "app", Instant.now().plusSeconds(60))).isTrue();
        assertThat(stores.resolve(".staging/app")).doesNotExist();
        service().sync(files.repoDir(host, "app"), url, "main", "compose.yaml", null);
        files.markHostDeleted(host, List.of());
        assertThat(files.deleteDeletedHost(host)).isTrue();
        assertThat(stores).doesNotExist();
    }

    private Path containerData() throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("compose.yaml"), "services: {}\n");
        return Files.writeString(dir.resolve("data.db"), "container data");
    }

    @Test
    void anExistingCheckoutWithoutStoreSurvivesTheSizeCap() throws IOException {
        Path data = containerData();
        assertThatThrownBy(() -> service(DataSize.ofBytes(10)).sync(dir, url, "main", "compose.yaml", null))
                .isInstanceOfSatisfying(GitOperationException.class,
                        e -> assertThat(e.code()).isEqualTo("GIT_REPO_TOO_LARGE"));
        assertThat(data).hasContent("container data");
        assertThat(dir.resolve("compose.yaml")).exists();
    }

    @Test
    void anExistingCheckoutWithoutStoreSurvivesATimeout() throws IOException {
        Path data = containerData();
        cloneTimeout = Duration.ofNanos(1);
        assertThatThrownBy(() -> sync("main")).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_CLONE_TIMEOUT"));
        assertThat(data).hasContent("container data");
    }

    /** The old index is container-writable: whatever it claims, it is never parsed. */
    @Test
    void ignoresACraftedIndexOfAnOlderCheckout() throws Exception {
        checkOutLikeAnEarlierVersion();
        Files.write(dir.resolve(".git/index"),
                new byte[]{'D', 'I', 'R', 'C', 0, 0, 0, 2, 0x7f, -1, -1, -1});
        secondCommit();
        sync("main");
        assertThat(dir.resolve("old.txt")).doesNotExist();
    }

    @Test
    void ignoresADeepPathInTheIndexOfAnOlderCheckout() throws Exception {
        checkOutLikeAnEarlierVersion();
        DirCache index = DirCache.lock(dir.resolve(".git/index").toFile(), FS.DETECTED);
        DirCacheBuilder builder = index.builder();
        DirCacheEntry entry = new DirCacheEntry("d/".repeat(2000) + "f");
        entry.setFileMode(FileMode.REGULAR_FILE);
        builder.add(entry);
        builder.commit();
        secondCommit();
        sync("main");
        assertThat(dir.resolve("old.txt")).doesNotExist();
        assertThat(dir.resolve("new.txt")).hasContent("new\n");
    }

    @Test
    void removingAnUnreadableOlderGitDirectoryNeverFollowsLinks() throws Exception {
        containerData();
        Path victim = Files.writeString(outside.resolve("victim"), "mine");
        Files.createDirectories(dir.resolve(".git"));
        Files.createSymbolicLink(dir.resolve(".git/objects"), outside);
        Files.createSymbolicLink(dir.resolve(".git/HEAD"), victim);
        assertThatThrownBy(() -> sync("main")).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_PREVIOUS_FILES_UNKNOWN"));
        assertThat(dir.resolve(".git")).doesNotExist();
        assertThat(victim).hasContent("mine");
    }

    @Test
    void refusesACheckoutDirectorySwappedForALink() throws Exception {
        sync("main");
        delete(dir);
        Files.createSymbolicLink(dir, outside);
        assertThatThrownBy(() -> sync("main")).isInstanceOf(RuntimeException.class);
        assertOutsideEmpty();
    }
}
