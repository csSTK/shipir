package dev.bethge.shipir.compose.file;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.compose.DeploymentProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ComposeFileRepositoryTest {

    private static final UUID HOST = UUID.randomUUID();

    @TempDir
    Path base;

    ComposeFileRepository repo;

    @BeforeEach
    void setUp() {
        repo = new ComposeFileRepository(new DeploymentProperties(base));
    }

    @Test
    void writesAndReadsComposeAndEnv() {
        repo.write(HOST, "web", "services: {}\n", "A=1\n");

        assertThat(repo.readCompose(HOST, "web")).contains("services: {}\n");
        assertThat(repo.readEnv(HOST, "web")).contains("A=1\n");
        assertThat(base.resolve(HOST.toString()).resolve("web").resolve("compose.yaml")).exists();
    }

    @Test
    void readsEmptyForUnknownDeployment() {
        assertThat(repo.readCompose(HOST, "nope")).isEmpty();
        assertThat(repo.readEnv(HOST, "nope")).isEmpty();
    }

    @Test
    void overwriteReplacesContentAndNullEnvRemovesEnvFile() {
        repo.write(HOST, "web", "v1", "A=1");
        repo.write(HOST, "web", "v2", "A=2");
        assertThat(repo.readCompose(HOST, "web")).contains("v2");
        assertThat(repo.readEnv(HOST, "web")).contains("A=2");

        repo.write(HOST, "web", "v3", null);
        assertThat(repo.readEnv(HOST, "web")).isEmpty();
    }

    @Test
    void deleteRemovesDeploymentDirectoryIncludingRepoCheckout() throws IOException {
        repo.write(HOST, "web", "x", "A=1");
        Path checkout = repo.repoDir(HOST, "web");
        Files.createDirectories(checkout.resolve(".git"));
        Files.writeString(checkout.resolve("compose.yaml"), "y");

        repo.delete(HOST, "web");

        assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
        assertThat(repo.readCompose(HOST, "web")).isEmpty();
        repo.delete(HOST, "web");
    }

    @Test
    void deleteRemovesACheckoutHoldingNamesWithABackslash() throws IOException {
        repo.write(HOST, "web", "x", "A=1");
        Path checkout = repo.repoDir(HOST, "web");
        Files.createDirectories(checkout.resolve("d\\e"));
        Files.writeString(checkout.resolve("a\\b"), "x");
        Files.writeString(checkout.resolve("d\\e/x\\y"), "x");

        assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.REMOVED);

        try (Stream<Path> left = Files.walk(base)) {
            assertThat(left.filter(p -> !Files.isDirectory(p))).isEmpty();
        }
        assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
    }

    @Test
    void deleteDoesNotFollowSymlinksIntoOutsideDirectories(@TempDir Path outside) throws IOException {
        Files.writeString(outside.resolve("keep.txt"), "keep");
        repo.write(HOST, "web", "x", null);
        Files.createSymbolicLink(repo.deploymentDir(HOST, "web").resolve("link"), outside);

        repo.delete(HOST, "web");

        assertThat(outside.resolve("keep.txt")).exists();
    }

    @Test
    void deleteManagedFilesRemovesOnlyShipirFilesAndKeepsRepoCheckout() throws IOException {
        repo.write(HOST, "web", "x", "A=1");
        repo.writeRollbackOverride(HOST, "web", "y");
        Path checkout = repo.repoDir(HOST, "web");
        Files.createDirectories(checkout.resolve(".git"));
        Files.writeString(checkout.resolve("compose.yaml"), "from git");

        repo.deleteManagedFiles(HOST, "web");

        Path dir = repo.deploymentDir(HOST, "web");
        assertThat(dir.resolve(ComposeFileRepository.COMPOSE_FILE)).doesNotExist();
        assertThat(dir.resolve(ComposeFileRepository.ENV_FILE)).doesNotExist();
        assertThat(dir.resolve(ComposeFileRepository.ROLLBACK_OVERRIDE_FILE)).doesNotExist();
        assertThat(checkout.resolve("compose.yaml")).hasContent("from git");
        assertThat(checkout.resolve(".git")).isDirectory();
    }

    @Test
    void deleteManagedFilesLeavesOtherFilesInTheDirectoryAlone() throws IOException {
        repo.write(HOST, "web", "x", null);
        Path other = repo.deploymentDir(HOST, "web").resolve("notes.txt");
        Files.writeString(other, "keep");

        repo.deleteManagedFiles(HOST, "web");

        assertThat(other).hasContent("keep");
    }

    @Test
    void deleteManagedFilesOnMissingDeploymentIsNoOp() {
        assertThatCode(() -> repo.deleteManagedFiles(HOST, "nope")).doesNotThrowAnyException();
        assertThat(repo.deploymentDir(HOST, "nope")).doesNotExist();
    }

    @Test
    void deleteManagedFilesUnlinksSymlinksWithoutFollowingThem(@TempDir Path outside) throws IOException {
        Path targetFile = outside.resolve("target.yaml");
        Files.writeString(targetFile, "keep");
        Files.createDirectory(outside.resolve("outside-dir"));
        Files.writeString(outside.resolve("outside-dir").resolve("inner.txt"), "keep");
        repo.write(HOST, "web", "x", null);
        Path dir = repo.deploymentDir(HOST, "web");
        Files.delete(dir.resolve("compose.yaml"));
        Files.createSymbolicLink(dir.resolve("compose.yaml"), targetFile);
        Files.createSymbolicLink(dir.resolve(ComposeFileRepository.ENV_FILE), outside.resolve("outside-dir"));

        repo.deleteManagedFiles(HOST, "web");

        assertThat(Files.exists(dir.resolve("compose.yaml"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(Files.exists(dir.resolve(ComposeFileRepository.ENV_FILE), LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(targetFile).hasContent("keep");
        assertThat(outside.resolve("outside-dir").resolve("inner.txt")).hasContent("keep");
    }

    @Test
    void deleteManagedFilesFailsLoudlyWhenAManagedFileCannotBeRemoved() throws IOException {
        repo.write(HOST, "web", "x", null);
        Path compose = repo.deploymentDir(HOST, "web").resolve("compose.yaml");
        Files.delete(compose);
        Files.createDirectory(compose);
        Files.writeString(compose.resolve("blocker"), "x");

        assertThatThrownBy(() -> repo.deleteManagedFiles(HOST, "web"))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("compose.yaml");
    }

    @Test
    void writeLeavesNoTempFilesBehind() throws IOException {
        repo.write(HOST, "web", "v1", "A=1");
        Path dir = repo.deploymentDir(HOST, "web");
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("compose.yaml", ".env");
        }
    }

    @Test
    void failedWriteKeepsPreviousContentIntact() throws IOException {
        repo.write(HOST, "web", "v1", null);
        Path compose = repo.deploymentDir(HOST, "web").resolve("compose.yaml");
        // a directory named like the target makes the final move fail after the temp file was written
        Files.delete(compose);
        Files.createDirectory(compose);
        Files.writeString(compose.resolve("blocker"), "x");

        assertThatThrownBy(() -> repo.write(HOST, "web", "v2", null)).isInstanceOf(java.io.UncheckedIOException.class);

        try (Stream<Path> files = Files.list(repo.deploymentDir(HOST, "web"))) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("compose.yaml");
        }
    }

    @Test
    void createsDirectoriesWith0700AndFilesWith0600() throws IOException {
        repo.write(HOST, "web", "x", "SECRET=1");
        Path dir = repo.deploymentDir(HOST, "web");

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir))).isEqualTo("rwx------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.getParent()))).isEqualTo("rwx------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(".env")))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("compose.yaml")))).isEqualTo("rw-------");
    }

    @Test
    void createsMissingBaseDirectory(@TempDir Path parent) {
        Path missing = parent.resolve("nested/deployments");
        new ComposeFileRepository(new DeploymentProperties(missing)).write(HOST, "web", "x", null);

        assertThat(missing.resolve(HOST.toString()).resolve("web").resolve("compose.yaml")).exists();
    }

    @ParameterizedTest
    @ValueSource(strings = {"../evil", "..", "a/b", "/etc", "..%2fevil", "a\\b", "UPPER", "", " ", ".hidden", "web\0"})
    void rejectsMaliciousDeploymentNames(String name) {
        assertThatThrownBy(() -> repo.write(HOST, name, "x", "y")).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.readCompose(HOST, name)).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.readEnv(HOST, name)).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.delete(HOST, name)).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.repoDir(HOST, name)).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.deleteManagedFiles(HOST, name)).isInstanceOf(PathValidationException.class);
    }

    @Test
    void rejectsDeploymentDirectoryThatIsASymlinkOutsideBase(@TempDir Path outside) throws IOException {
        Files.createDirectories(base.resolve(HOST.toString()));
        Files.createSymbolicLink(base.resolve(HOST.toString()).resolve("web"), outside);

        assertThatThrownBy(() -> repo.write(HOST, "web", "x", "y")).isInstanceOf(PathValidationException.class);
        assertThat(outside).isEmptyDirectory();
    }

    @Test
    void shipirWrittenFilesNamesEveryFileTheRepositoryWrites() throws IOException {
        repo.write(HOST, "web", "x", "A=1");
        repo.writeRollbackOverride(HOST, "web", "y");
        try (var entries = Files.list(repo.deploymentDir(HOST, "web"))) {
            assertThat(entries.map(p -> p.getFileName().toString()))
                    .allMatch(ComposeFileRepository.SHIPIR_WRITTEN_FILES::contains);
        }
        assertThat(ComposeFileRepository.SHIPIR_WRITTEN_FILES)
                .containsExactlyInAnyOrder(ComposeFileRepository.COMPOSE_FILE, ComposeFileRepository.ENV_FILE,
                        ComposeFileRepository.ROLLBACK_OVERRIDE_FILE);
    }

    @Test
    void repoDirIsSubdirectoryOfDeploymentDir() {
        assertThat(repo.repoDir(HOST, "web")).isEqualTo(repo.deploymentDir(HOST, "web").resolve("repo"));
    }

    /** The read cap is the config editor's default ({@code shipir.config-editor.max-file-bytes}, 1 MiB). */
    private static final int CAP = 1024 * 1024;

    @Test
    void readRejectsComposeFileLargerThanTheCap() throws IOException {
        repo.write(HOST, "web", "x", null);
        Files.write(repo.deploymentDir(HOST, "web").resolve("compose.yaml"), filled(CAP + 1));

        assertThatThrownBy(() -> repo.readCompose(HOST, "web"))
                .isInstanceOfSatisfying(DeploymentException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
                    assertThat(e.code()).isEqualTo("FILE_TOO_LARGE");
                });
    }

    @Test
    void readRejectsEnvFileLargerThanTheCap() throws IOException {
        repo.write(HOST, "web", "x", "A=1");
        Files.write(repo.deploymentDir(HOST, "web").resolve(".env"), filled(CAP + 1));

        assertThatThrownBy(() -> repo.readEnv(HOST, "web"))
                .isInstanceOfSatisfying(DeploymentException.class,
                        e -> assertThat(e.code()).isEqualTo("FILE_TOO_LARGE"));
    }

    @Test
    void readReturnsFileExactlyAtTheCap() throws IOException {
        repo.write(HOST, "web", "x", null);
        Files.write(repo.deploymentDir(HOST, "web").resolve("compose.yaml"), filled(CAP));

        assertThat(repo.readCompose(HOST, "web")).hasValueSatisfying(text -> assertThat(text).hasSize(CAP));
    }

    private static byte[] filled(int size) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) 'a');
        return bytes;
    }

    @Test
    void writeRejectsEnvContentOverTheCapInBytesAndLeavesFilesUntouched() {
        repo.write(HOST, "web", "v1", "A=1");
        String oversizedEnv = "B=" + "a".repeat(CAP);

        assertThatThrownBy(() -> repo.write(HOST, "web", "v2", oversizedEnv))
                .isInstanceOfSatisfying(DeploymentException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
                    assertThat(e.code()).isEqualTo("FILE_TOO_LARGE");
                });
        assertThat(repo.readCompose(HOST, "web")).contains("v1");
        assertThat(repo.readEnv(HOST, "web")).contains("A=1");
    }

    @Test
    void writeRejectsComposeWithMultibyteContentOverTheCapInBytes() {
        // 400_000 characters (under the 500_000-character write limit of the API) of three-byte characters: 1_200_000
        // UTF-8 bytes, above the cap. A character count check alone would let this through.
        String multibyte = "€".repeat(400_000);

        assertThatThrownBy(() -> repo.write(HOST, "web", multibyte, null))
                .isInstanceOfSatisfying(DeploymentException.class,
                        e -> assertThat(e.code()).isEqualTo("FILE_TOO_LARGE"));
        assertThat(repo.readCompose(HOST, "web")).isEmpty();
    }

    @Test
    void writeAcceptsContentExactlyAtTheCapInBytes() {
        // "B=" is 2 bytes and each "ä" 2 bytes, so this env content is exactly CAP bytes
        String envAtCap = "B=" + "ä".repeat((CAP - 2) / 2);
        repo.write(HOST, "web", "a".repeat(CAP), envAtCap);

        assertThat(repo.readCompose(HOST, "web")).hasValueSatisfying(text -> assertThat(text).hasSize(CAP));
        assertThat(repo.readEnv(HOST, "web")).hasValueSatisfying(
                text -> assertThat(text.getBytes(StandardCharsets.UTF_8)).hasSize(CAP));
    }

    @Test
    void neverLogsEnvContent() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            repo.write(HOST, "web", "x", "DB_PASSWORD=topsecret-value");
            repo.readEnv(HOST, "web");
            assertThatThrownBy(() -> repo.write(HOST, "../x", "x", "DB_PASSWORD=topsecret-value"))
                    .satisfies(e -> assertThat(String.valueOf(e.getMessage())).doesNotContain("topsecret"));
            repo.delete(HOST, "web");
        } finally {
            root.detachAppender(appender);
        }
        assertThat(appender.list).noneMatch(e -> e.getFormattedMessage().contains("topsecret"));
    }

    @Test
    void stagingAreaLiesOutsideTheDeploymentDirectory() {
        assertThat(repo.stagingDir(HOST, "web")).isEqualTo(base.resolve(HOST.toString()).resolve(".staging").resolve("web"));
        assertThat(repo.stagingDir(HOST, "web").startsWith(repo.deploymentDir(HOST, "web"))).isFalse();
        assertThat(repo.stagingRepoDir(HOST, "web")).isEqualTo(repo.stagingDir(HOST, "web").resolve("repo"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../web", "..", ".staging", "web/../../x", "a/b", ""})
    void stagingRejectsNamesThatAreNotDeploymentNames(String name) {
        assertThatThrownBy(() -> repo.stagingDir(HOST, name)).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.writeStaged(HOST, name, "x", null)).isInstanceOf(PathValidationException.class);
        assertThatThrownBy(() -> repo.discardStaging(HOST, name)).isInstanceOf(PathValidationException.class);
    }

    @Test
    void stagedFilesAreWrittenApartFromTheLiveOnes() {
        repo.write(HOST, "web", "live\n", "A=live\n");

        repo.writeStaged(HOST, "web", "staged\n", "A=staged\n");

        assertThat(repo.readCompose(HOST, "web")).contains("live\n");
        assertThat(repo.stagingDir(HOST, "web").resolve("compose.yaml")).hasContent("staged\n");
        assertThat(repo.stagingDir(HOST, "web").resolve(".env")).hasContent("A=staged\n");
    }

    @Test
    void promoteStagedRepoReplacesTheLiveCheckoutAndClearsTheStaging() throws IOException {
        repo.write(HOST, "web", "live\n", null);
        Files.createDirectories(repo.repoDir(HOST, "web"));
        Files.writeString(repo.repoDir(HOST, "web").resolve("old.txt"), "old");
        repo.writeStaged(HOST, "web", "staged\n", null);
        Files.createDirectories(repo.stagingRepoDir(HOST, "web"));
        Files.writeString(repo.stagingRepoDir(HOST, "web").resolve("new.txt"), "new");

        repo.promoteStagedRepo(HOST, "web");

        assertThat(repo.repoDir(HOST, "web").resolve("new.txt")).hasContent("new");
        assertThat(repo.repoDir(HOST, "web").resolve("old.txt")).doesNotExist();
        assertThat(repo.stagingDir(HOST, "web")).doesNotExist();
        assertThat(repo.readCompose(HOST, "web")).contains("live\n"); // compose.yaml is written by the run, not by promotion
    }

    @Test
    void promoteStagedRepoWithoutALiveCheckoutJustMovesTheStagedOne() throws IOException {
        repo.write(HOST, "web", "live\n", null);
        Files.createDirectories(repo.stagingRepoDir(HOST, "web"));
        Files.writeString(repo.stagingRepoDir(HOST, "web").resolve("new.txt"), "new");

        repo.promoteStagedRepo(HOST, "web");

        assertThat(repo.repoDir(HOST, "web").resolve("new.txt")).hasContent("new");
    }

    @Test
    void promoteStagedRepoWithoutStagingFailsAndKeepsTheLiveCheckout() throws IOException {
        Files.createDirectories(repo.repoDir(HOST, "web"));
        Files.writeString(repo.repoDir(HOST, "web").resolve("old.txt"), "old");

        assertThatThrownBy(() -> repo.promoteStagedRepo(HOST, "web")).isInstanceOf(IllegalStateException.class);

        assertThat(repo.repoDir(HOST, "web").resolve("old.txt")).hasContent("old");
    }

    @Test
    void discardStagingIsIdempotentAndDeletingTheDeploymentRemovesItsStaging() {
        repo.discardStaging(HOST, "web");
        repo.write(HOST, "web", "live\n", null);
        repo.writeStaged(HOST, "web", "staged\n", null);

        repo.delete(HOST, "web");

        assertThat(repo.stagingDir(HOST, "web")).doesNotExist();
        assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void promoteStagedRepoWorksWhenTheLiveDirectoryHoldsAnEntryNamedPrevious(boolean asDirectory) throws IOException {
        repo.write(HOST, "web", "live\n", null);
        Path previous = repo.deploymentDir(HOST, "web").resolve("previous");
        if (asDirectory) {
            Files.createDirectories(previous);
            Files.writeString(previous.resolve("a.txt"), "a");
        } else {
            Files.writeString(previous, "a");
        }
        Files.createDirectories(repo.repoDir(HOST, "web"));
        Files.writeString(repo.repoDir(HOST, "web").resolve("old.txt"), "old");
        repo.writeStaged(HOST, "web", "staged\n", null);
        Files.createDirectories(repo.stagingRepoDir(HOST, "web"));
        Files.writeString(repo.stagingRepoDir(HOST, "web").resolve("new.txt"), "new");
        repo.copyLiveFilesToStaging(HOST, "web");

        repo.promoteStagedRepo(HOST, "web");

        assertThat(repo.repoDir(HOST, "web").resolve("new.txt")).hasContent("new");
        assertThat(repo.repoDir(HOST, "web").resolve("old.txt")).doesNotExist();
        assertThat(previous).exists();
        assertThat(repo.stagingDir(HOST, "web")).doesNotExist();
        assertThat(repo.stagingDir(HOST, "web").resolveSibling("web.previous")).doesNotExist();
    }

    // ---- removal when parts of the directory cannot be deleted ----

    /** Takes away write (or all) permission; skips the test where that has no effect (root). */
    private static void lock(Path dir, String permissions) throws IOException {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(permissions));
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(dir),
                "skipped: permissions have no effect for this user (root)");
    }

    /** Gives write permission back to everything below the temp dir so it can be cleaned up. */
    private void unlockAll() throws IOException {
        try (Stream<Path> entries = Files.list(base)) {
            for (Path entry : entries.toList()) {
                unlock(entry);
            }
        }
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx------"));
    }

    private static void unlock(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        try (Stream<Path> entries = Files.list(path)) {
            for (Path entry : entries.toList()) {
                unlock(entry);
            }
        }
    }

    private Path lockedData(String permissions) throws IOException {
        repo.write(HOST, "web", "services: {}\n", "A=1");
        Path data = Files.createDirectory(repo.deploymentDir(HOST, "web").resolve("data"));
        Files.writeString(data.resolve("db.bin"), "data");
        lock(data, permissions);
        return data;
    }

    private Path hostDir() {
        return base.resolve(HOST.toString());
    }

    private java.util.List<Path> leftovers() throws IOException {
        try (Stream<Path> entries = Files.list(hostDir())) {
            return entries.filter(p -> p.getFileName().toString().startsWith(".leftover-")).toList();
        }
    }

    private java.util.List<String> fileNames() throws IOException {
        java.util.List<String> names = new java.util.ArrayList<>();
        Files.walkFileTree(base, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                names.add(file.getFileName().toString());
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException e) {
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        return names;
    }

    @Test
    void deleteWithAnUndeletableSubdirectoryRemovesShipirFilesAndFreesTheName() throws IOException {
        try {
            lockedData("r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

            assertThat(fileNames()).doesNotContain(".env", "compose.yaml");
            assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
            assertThat(repo.isDeploymentDirFree(HOST, "web")).isTrue();
            assertThat(leftovers()).singleElement()
                    .satisfies(p -> assertThat(p.resolve("data/db.bin")).exists());
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteWithAnUnreadableSubdirectoryStillSucceeds() throws IOException {
        try {
            lockedData("---------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

            assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteSetsAsideAnUnwritableDeploymentDirectory() throws IOException {
        try {
            repo.write(HOST, "web", "x", "A=1");
            lock(repo.deploymentDir(HOST, "web"), "r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

            assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
            assertThat(leftovers()).hasSize(1);
            assertNoEnvContent();
        } finally {
            unlockAll();
        }
    }

    @Test
    void twoRemovalsOfTheSameNameKeepSeparateLeftovers() throws IOException {
        try {
            lockedData("r-x------");
            repo.delete(HOST, "web");
            lockedData("r-x------");
            repo.delete(HOST, "web");

            assertThat(leftovers()).hasSize(2);
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteRemovesShipirFilesEvenWhenTheDirectoryCannotBeSetAside() throws IOException {
        try {
            lockedData("r-x------");
            lock(hostDir(), "r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

            assertThat(fileNames()).doesNotContain(".env", "compose.yaml");
            assertThat(repo.isDeploymentDirFree(HOST, "web")).isFalse();
            assertNoEnvContent();
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteIsBlockedAndChangesNothingWhenTheEnvFileWouldStayUnderTheName() throws IOException {
        try {
            repo.write(HOST, "web", "x", "A=1");
            Path dir = repo.deploymentDir(HOST, "web");
            Files.setPosixFilePermissions(dir.resolve(".env"), PosixFilePermissions.fromString("r--------"));
            lock(dir, "r-x------");
            lock(hostDir(), "r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.BLOCKED);

            assertThat(dir.resolve(".env")).hasContent("A=1");
            assertThat(dir.resolve("compose.yaml")).hasContent("x");
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteWithLeftoversNeverFollowsALinkedSubdirectory(@TempDir Path outside) throws IOException {
        try {
            Files.writeString(outside.resolve("keep.txt"), "keep");
            lockedData("r-x------");
            Files.createSymbolicLink(repo.deploymentDir(HOST, "web").resolve("link"), outside);

            repo.delete(HOST, "web");

            assertThat(outside.resolve("keep.txt")).hasContent("keep");
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteRefusesALinkedDeploymentDirectoryAndLeavesItsTargetAlone(@TempDir Path outside) throws IOException {
        Files.writeString(outside.resolve(".env"), "keep");
        Files.createDirectories(hostDir());
        Files.createSymbolicLink(hostDir().resolve("web"), outside);

        assertThatThrownBy(() -> repo.delete(HOST, "web")).isInstanceOf(PathValidationException.class);

        assertThat(outside.resolve(".env")).hasContent("keep");
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isFalse();
    }

    @Test
    void aMissingOrEmptyDeploymentDirectoryIsFreeAndOneWithContentIsNot() throws IOException {
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isTrue();
        Path dir = Files.createDirectories(hostDir().resolve("web"));
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isTrue();
        Files.writeString(dir.resolve("old.conf"), "x");
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isFalse();
    }

    /** No env file anywhere below the base directory holds any text. */
    private void assertNoEnvContent() throws IOException {
        try (Stream<Path> all = Files.walk(base)) {
            assertThat(all.filter(p -> p.getFileName().toString().startsWith(".env")
                    && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)))
                    .allSatisfy(p -> assertThat(p).isEmptyFile());
        }
    }

    @Test
    void deleteEmptiesEnvFilesThatCannotBeUnlinked() throws IOException {
        try {
            repo.write(HOST, "web", "x", "A=1");
            Files.writeString(repo.deploymentDir(HOST, "web").resolve(".env." + UUID.randomUUID() + ".tmp"), "A=1");
            lock(repo.deploymentDir(HOST, "web"), "r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

            assertNoEnvContent();
        } finally {
            unlockAll();
        }
    }

    @Test
    void deleteRenamesBackWhenTheEnvFileCanNeitherBeUnlinkedNorEmptied() throws IOException {
        try {
            repo.write(HOST, "web", "x", "A=1");
            Path dir = repo.deploymentDir(HOST, "web");
            Files.setPosixFilePermissions(dir.resolve(".env"), PosixFilePermissions.fromString("r--------"));
            lock(dir, "r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.BLOCKED);

            assertThat(dir.resolve(".env")).hasContent("A=1");
            assertThat(leftovers()).isEmpty();
        } finally {
            unlockAll();
        }
    }

    @Test
    void reattachPutsADetachedDirectoryBack() {
        repo.write(HOST, "web", "x", "A=1");

        ComposeFileRepository.Detached detached = repo.detach(HOST, "web", UUID.randomUUID());
        assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
        repo.reattach(detached);

        assertThat(repo.readCompose(HOST, "web")).contains("x");
        assertThat(repo.readEnv(HOST, "web")).contains("A=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {".staging", ".git-store"})
    void deleteReportsLeftoversForALinkedStagingOrStoreEntry(String linked, @TempDir Path outside) throws IOException {
        Files.writeString(Files.createDirectories(outside.resolve(HOST + "/web")).resolve("keep.txt"), "keep");
        Files.writeString(Files.createDirectories(outside.resolve("web")).resolve("keep.txt"), "keep");
        repo.write(HOST, "web", "x", "A=1");
        Path link = linked.equals(".staging") ? hostDir().resolve(linked) : base.resolve(linked);
        Files.createSymbolicLink(link, outside);

        assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

        assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
        assertThat(outside.resolve(HOST + "/web/keep.txt")).hasContent("keep");
        assertThat(outside.resolve("web/keep.txt")).hasContent("keep");
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isFalse();
    }

    @Test
    void takingBackAFirstComposeFileKeepsDataAndCheckoutAndRestoresTheEnvFile() throws IOException {
        repo.write(HOST, "web", "refused", "A=2");
        Path dir = repo.deploymentDir(HOST, "web");
        Files.writeString(Files.createDirectory(dir.resolve("data")).resolve("db.bin"), "data");
        Files.createDirectory(dir.resolve("repo"));

        repo.takeBackCompose(HOST, "web", "A=1");

        assertThat(dir.resolve("compose.yaml")).doesNotExist();
        assertThat(repo.readEnv(HOST, "web")).contains("A=1");
        assertThat(dir.resolve("data/db.bin")).hasContent("data");
        assertThat(dir.resolve("repo")).isDirectory();
    }

    /** The places keyed by the deployment name besides its directory. */
    private java.util.List<Path> nameEntries(String name) {
        Path store = base.resolve(".git-store").resolve(HOST.toString());
        return java.util.List.of(hostDir().resolve(".staging").resolve(name),
                hostDir().resolve(".staging").resolve(name + ".previous"), store.resolve(name),
                store.resolve(".staging").resolve(name));
    }

    private void fillNameEntries(String content) throws IOException {
        for (Path entry : nameEntries("web")) {
            Files.writeString(Files.createDirectories(entry).resolve("object"), content);
        }
    }

    @Test
    void aDeploymentCreatedBetweenCommitAndDiscardKeepsItsStoreAndStaging() throws IOException {
        repo.write(HOST, "web", "old", null);
        fillNameEntries("old");

        ComposeFileRepository.Detached detached = repo.detach(HOST, "web", UUID.randomUUID());
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isTrue();
        repo.write(HOST, "web", "new", null);
        fillNameEntries("new");
        assertThat(repo.discard(detached)).isEqualTo(ComposeFileRepository.Removal.REMOVED);

        for (Path entry : nameEntries("web")) {
            assertThat(entry.resolve("object")).hasContent("new");
        }
        assertThat(repo.readCompose(HOST, "web")).contains("new");
    }

    @Test
    void reattachPutsStoreAndStagingBack() throws IOException {
        repo.write(HOST, "web", "x", null);
        fillNameEntries("kept");

        repo.reattach(repo.detach(HOST, "web", UUID.randomUUID()));

        for (Path entry : nameEntries("web")) {
            assertThat(entry.resolve("object")).hasContent("kept");
        }
    }

    @Test
    void aNameWithAStoreOrStagingEntryIsNotFree() throws IOException {
        for (Path entry : nameEntries("web")) {
            Files.createDirectories(entry);
            assertThat(repo.isDeploymentDirFree(HOST, "web")).as(entry.toString()).isFalse();
            Files.delete(entry);
        }
        assertThat(repo.isDeploymentDirFree(HOST, "web")).isTrue();
    }

    @Test
    void aStoreThatCannotBeRenamedKeepsTheNameTaken() throws IOException {
        try {
            repo.write(HOST, "web", "x", null);
            fillNameEntries("old");
            Path stores = base.resolve(".git-store").resolve(HOST.toString());
            lock(stores, "r-x------");

            assertThat(repo.delete(HOST, "web")).isEqualTo(ComposeFileRepository.Removal.LEFTOVERS);

            assertThat(repo.deploymentDir(HOST, "web")).doesNotExist();
            assertThat(repo.isDeploymentDirFree(HOST, "web")).isFalse();
        } finally {
            unlockAll();
        }
    }
}
