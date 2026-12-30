package dev.bethge.shipir.git;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.bethge.shipir.common.net.EgressPolicy;
import dev.bethge.shipir.common.net.EgressProperties;
import dev.bethge.shipir.common.security.SecretCipher;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.transport.PacketLineOut;
import org.eclipse.jgit.transport.RefAdvertiser;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UploadPack;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** The Git store of a checkout does not grow with the number of syncs. */
class GitStoreGrowthTest {

    private static final int MB = 1_000_000;

    @TempDir
    Path tmp;
    private HttpServer server;
    private Git origin;
    private Path work;
    private Path dir;
    private Path store;
    private String url;
    private final Random random = new Random(7);

    @BeforeEach
    void start() throws Exception {
        work = tmp.resolve("origin");
        origin = Git.init().setDirectory(work.toFile()).setInitialBranch("main").call();
        Files.writeString(work.resolve("compose.yaml"), "services: {}\n");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/r.git";
        dir = tmp.resolve("stacks/host/app/repo");
        store = tmp.resolve("stacks/.git-store/host/app");
    }

    @AfterEach
    void stop() {
        server.stop(0);
        origin.close();
    }

    private void serve(HttpExchange ex) throws IOException {
        UploadPack up = new UploadPack(origin.getRepository());
        up.setRequestPolicy(UploadPack.RequestPolicy.ANY);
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

    private GitRepositoryService service(DataSize cap) {
        EgressPolicy policy = new EgressPolicy(new EgressProperties(true), InetAddress::getAllByName);
        GitProperties props = new GitProperties(true, Duration.ofSeconds(5), Duration.ofMinutes(1), cap);
        return new GitRepositoryService(mock(GitCredentialRepository.class), mock(SecretCipher.class),
                new GitRemoteChecker(props, policy), props, new GitObjectStore(tmp.resolve("stacks")));
    }

    private GitCheckout sync(DataSize cap) {
        return service(cap).sync(dir, url, "main", "compose.yaml", null);
    }

    private String commit(String file, byte[] content) throws Exception {
        Files.write(work.resolve(file), content);
        origin.add().addFilepattern(".").call();
        return origin.commit().setMessage("c").setSign(false).setAuthor("t", "t@example.com")
                .setCommitter("t", "t@example.com").call().getName();
    }

    private byte[] noise(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return bytes;
    }

    private long onDisk() {
        return CloneGuard.size(dir) + CloneGuard.size(store);
    }

    @Test
    void manySyncsStayWithinASmallMultipleOfOneCheckoutAndKeepOfflineRollback() throws Exception {
        DataSize cap = DataSize.ofMegabytes(20);
        List<String> commits = new ArrayList<>();
        List<byte[]> contents = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            contents.add(noise(MB));
            commits.add(commit("data.bin", contents.get(i)));
            assertThat(sync(cap).commitSha()).isEqualTo(commits.get(i));
            assertThat(onDisk()).as("bytes on disk after sync %d", i + 1).isLessThan(5L * MB);
        }

        // a commit no longer stored is fetched again
        service(cap).ensureCommit(dir, url, commits.get(0), "compose.yaml", null);
        assertThat(dir.resolve("data.bin")).hasBinaryContent(contents.get(0));
        assertThat(onDisk()).isLessThan(5L * MB);

        server.stop(0);
        service(cap).ensureCommit(dir, url, commits.get(69), "compose.yaml", null);
        assertThat(dir.resolve("data.bin")).hasBinaryContent(contents.get(69));
    }

    @Test
    void smallChangesKeepEarlierVersionsAvailableOffline() throws Exception {
        commit("asset.bin", noise(MB));
        List<String> commits = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            commits.add(commit("version.txt", ("v" + i).getBytes()));
            sync(DataSize.ofMegabytes(50));
        }
        server.stop(0);
        for (int i = 11; i >= 0; i--) {
            service(DataSize.ofMegabytes(50)).ensureCommit(dir, url, commits.get(i), "compose.yaml", null);
            assertThat(dir.resolve("version.txt")).hasContent("v" + i);
        }
    }

    /** Fills the store with commits nothing refers to, as earlier versions left them behind. */
    private void leaveOldPacks(int count) throws Exception {
        try (Git git = Git.open(store.toFile())) {
            for (int i = 0; i < count; i++) {
                commit("data.bin", noise(MB));
                git.fetch().setRemote(work.toUri().toString()).setDepth(1)
                        .setRefSpecs(new RefSpec("+refs/heads/main:refs/shipir/target")).call();
            }
        }
    }

    @Test
    void aStoreOverTheCapOnlyBecauseOfOldPacksRecoversOnTheNextSync() throws Exception {
        DataSize cap = DataSize.ofMegabytes(6);
        commit("data.bin", noise(MB));
        sync(cap);
        leaveOldPacks(8);
        assertThat(onDisk()).isGreaterThan(cap.toBytes());

        String latest = commit("data.bin", noise(MB));

        assertThat(sync(cap).commitSha()).isEqualTo(latest);
        assertThat(onDisk()).isLessThan(5L * MB);
    }

    @Test
    void aFailingRemoteLeavesTheStoreUsable() throws Exception {
        DataSize cap = DataSize.ofMegabytes(6);
        String first = commit("data.bin", noise(MB));
        sync(cap);
        leaveOldPacks(8);
        server.stop(0);

        assertThatThrownBy(() -> sync(cap)).isInstanceOfSatisfying(GitOperationException.class,
                e -> assertThat(e.code()).isEqualTo("GIT_UNREACHABLE"));

        assertThat(service(cap).headCommit(dir)).isEqualTo(first);
        assertThat(service(cap).ensureCommit(dir, url, first, "compose.yaml", null).commitSha()).isEqualTo(first);
    }

    @Test
    void keptHistoryNeverMakesARepositoryTooLarge() throws Exception {
        DataSize cap = DataSize.ofMegabytes(10);
        commit("stable.bin", noise(MB));
        commit("data.bin", noise(9 * MB / 5));
        sync(cap);
        commit("data.bin", noise(9 * MB / 5));
        sync(cap);

        String latest = commit("data.bin", noise(16 * MB / 5));

        assertThat(sync(cap).commitSha()).isEqualTo(latest);
    }

    /** A loose object makes the next successful sync compact the store. */
    private void addLooseObject() throws IOException {
        try (Git git = Git.open(store.toFile());
             ObjectInserter inserter = git.getRepository().newObjectInserter()) {
            inserter.insert(Constants.OBJ_BLOB, noise(100));
            inserter.flush();
        }
    }

    private List<Path> files(Path directory, String suffix) throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(f -> f.getFileName().toString().endsWith(suffix)).toList();
        }
    }

    @Test
    void anIndexLeftWithoutItsPackDoesNotCostTheStoreItsObjects() throws Exception {
        DataSize cap = DataSize.ofMegabytes(50);
        String first = commit("version.txt", "v1".getBytes());
        sync(cap);
        String second = commit("version.txt", "v2".getBytes());
        sync(cap);
        Path packs = store.resolve("objects/pack");
        Path index = files(packs, ".idx").getFirst();
        Path pack = files(packs, ".pack").getFirst();
        String other = "pack-" + "0".repeat(40);
        Files.copy(index, packs.resolve(other + ".idx"));
        Files.move(pack, packs.resolve(other + ".pack"));
        addLooseObject();

        sync(cap);

        server.stop(0);
        service(cap).ensureCommit(dir, url, first, "compose.yaml", null);
        assertThat(dir.resolve("version.txt")).hasContent("v1");
        service(cap).ensureCommit(dir, url, second, "compose.yaml", null);
        assertThat(dir.resolve("version.txt")).hasContent("v2");
    }

    @Test
    void aLinkedPackDirectoryIsNotCompacted() throws Exception {
        DataSize cap = DataSize.ofMegabytes(50);
        commit("version.txt", "v1".getBytes());
        sync(cap);
        Path packs = store.resolve("objects/pack");
        Path elsewhere = tmp.resolve("elsewhere");
        Files.move(packs, elsewhere);
        Files.createSymbolicLink(packs, elsewhere);
        Path victim = Files.writeString(elsewhere.resolve("victim"), "mine");
        addLooseObject();

        sync(cap);

        assertThat(victim).hasContent("mine");
    }

    @Test
    void aLinkedStoreIsNeverTouched() throws Exception {
        DataSize cap = DataSize.ofMegabytes(50);
        commit("version.txt", "v1".getBytes());
        sync(cap);
        addLooseObject();
        Path elsewhere = tmp.resolve("elsewhere");
        Files.move(store, elsewhere);
        Files.createSymbolicLink(store, elsewhere);
        Path victim = Files.writeString(elsewhere.resolve("objects/pack/victim"), "mine");

        assertThatThrownBy(() -> sync(cap)).isInstanceOf(GitOperationException.class);

        assertThat(victim).hasContent("mine");
    }
}
