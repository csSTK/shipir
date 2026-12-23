package dev.bethge.shipir.compose.validation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Which directory compose resolves a relative path against, verified with {@code docker compose config} (v5.8.1): inside an
 * included file it is the include's {@code project_directory}, else the directory of its first path; inside an extended file
 * the directory of the referenced path (not of a symlink's target); {@code ..} is removed textually before symlinks are
 * followed. Layout: {@code <root>/hostA/web} is the deployment, {@code <root>/hostA/victim} belongs to someone else.
 */
class ComposeFilePolicyIncludeBaseTest {

    @TempDir
    Path root;

    private Path dir;
    private Path compose;

    @BeforeEach
    void setUp() throws IOException {
        dir = Files.createDirectories(root.resolve("hostA/web"));
        compose = dir.resolve("compose.yaml");
        Files.createDirectories(root.resolve("hostA/victim"));
        Files.writeString(root.resolve("hostA/victim/.env"), "SECRET=victimpw\n");
        Files.writeString(root.resolve("hostA/victim/compose.yaml"), "services:\n  v:\n    image: a\n");
    }

    private void write(String file, String yaml) throws IOException {
        Path path = dir.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, yaml);
    }

    private static String service(String line) {
        return "services:\n  s:\n    image: a\n    " + line + "\n";
    }

    /** The finding must show in every pass the deployment gate and the deploy hash use. */
    private void assertRefused(String entryYaml) throws IOException {
        Files.writeString(compose, entryYaml);
        assertThat(ComposeFilePolicy.violations(compose, dir, true)).as("strict").isNotEmpty();
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).as("lenient").isNotEmpty();
        assertThat(ComposeFilePolicy.unhashedReferences(compose, dir, List.of())).as("unhashed").isNotEmpty();
    }

    private void assertAllowed(String entryYaml) throws IOException {
        Files.writeString(compose, entryYaml);
        assertThat(ComposeFilePolicy.violations(compose, dir, true)).isEmpty();
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).isEmpty();
        assertThat(ComposeFilePolicy.unhashedReferences(compose, dir, List.of())).isEmpty();
    }

    /** Each of these stays inside seen from {@code a/b/c}, and escapes seen from the deployment directory. */
    private static final String[] ESCAPING = {
            "services:\n  s:\n    image: a\n    env_file: ../victim/.env\n",
            "services:\n  s:\n    image: a\n    env_file:\n      - path: ../victim/.env\n        required: false\n",
            "services:\n  s:\n    image: a\n    label_file: ../victim/.env\n",
            "services:\n  s:\n    extends:\n      file: ../victim/compose.yaml\n      service: v\n",
            "include:\n  - ../victim/compose.yaml\n",
            "include:\n  - path: other.yaml\n    env_file: ../victim/.env\n",
            "include:\n  - path: other.yaml\n    project_directory: ../victim\n",
            "secrets:\n  q:\n    file: ../victim/.env\n",
            "configs:\n  q:\n    file: ../victim/.env\n"};

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8})
    void resolvesPathsOfAnIncludedFileAgainstProjectDirectory(int i) throws IOException {
        write("a/b/c/inc.yaml", ESCAPING[i]);
        assertRefused("include:\n  - path: a/b/c/inc.yaml\n    project_directory: .\n");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8})
    void resolvesPathsOfEveryIncludePathAgainstTheFirstPathsDirectory(int i) throws IOException {
        write("first.yaml", "services: {}\n");
        write("a/b/c/inc.yaml", ESCAPING[i]);
        assertRefused("include:\n  - path: [first.yaml, a/b/c/inc.yaml]\n");
    }

    @Test
    void resolvesNestedIncludesAgainstTheOuterProjectDirectory() throws IOException {
        write("a/b/c/inc.yaml", "include:\n  - nest.yaml\n");
        // the file compose loads is <dir>/nest.yaml, not the harmless one next to inc.yaml
        write("a/b/c/nest.yaml", "services: {}\n");
        write("nest.yaml", service("env_file: ../victim/.env"));
        assertRefused("include:\n  - path: a/b/c/inc.yaml\n    project_directory: .\n");
    }

    @Test
    void resolvesARelativeProjectDirectoryOfANestedIncludeAgainstTheOuterOne() throws IOException {
        write("a/b/c/inc.yaml", "include:\n  - path: nest.yaml\n    project_directory: ../victim\n");
        write("nest.yaml", "services: {}\n");
        assertRefused("include:\n  - path: a/b/c/inc.yaml\n    project_directory: .\n");
    }

    @Test
    void resolvesAnExtendsChainFromTheProjectDirectory() throws IOException {
        write("a/b/c/inc.yaml", "services:\n  s:\n    extends:\n      file: ext.yaml\n      service: s\n");
        write("ext.yaml", service("env_file: ../victim/.env"));
        assertRefused("include:\n  - path: a/b/c/inc.yaml\n    project_directory: .\n");
    }

    @Test
    void checksAFileAgainForEveryBaseItIsLoadedWith() throws IOException {
        write("a/b/c/inc.yaml", service("env_file: ../victim/.env"));
        assertRefused("include:\n  - a/b/c/inc.yaml\n  - path: a/b/c/inc.yaml\n    project_directory: .\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"include: [link.yaml]\n", "services:\n  s:\n    extends:\n      file: link.yaml\n      service: s\n"})
    void resolvesAgainstTheDirectoryOfASymlinkNotOfItsTarget(String entry) throws IOException {
        write("a/b/c/real.yaml", service("env_file: ../victim/.env"));
        Files.createSymbolicLink(dir.resolve("link.yaml"), dir.resolve("a/b/c/real.yaml"));
        assertRefused(entry);
    }

    /** compose removes {@code link/..} textually, so this leaves the directory although the OS would stay inside. */
    @ParameterizedTest
    @ValueSource(strings = {
            "services:\n  s:\n    image: a\n    env_file: link/../../victim/.env\n",
            "include: [link/../../victim/compose.yaml]\n",
            "services:\n  s:\n    extends:\n      file: link/../../victim/compose.yaml\n      service: v\n",
            "include:\n  - path: inc.yaml\n    project_directory: link/../..\n"})
    void rejectsDotDotAfterASymlinkThatLeavesTheDirectoryTextually(String entry) throws IOException {
        Files.createDirectories(dir.resolve("a/b"));
        Files.createSymbolicLink(dir.resolve("link"), dir.resolve("a/b"));
        write("inc.yaml", "services: {}\n");
        assertRefused(entry);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "include:\n  - path: ''\n",
            "include:\n  - path: ['', a/b/c/inc.yaml]\n",
            "include:\n  - path: [1, a/b/c/inc.yaml]\n",
            "include:\n  - project_directory: .\n",
            "include:\n  - path: a/b/c/inc.yaml\n    project_directory: 5\n",
            "include:\n  - path: a/b/c/inc.yaml\n    project_directory: [a]\n",
            "include:\n  - path: a/b/c/inc.yaml\n    project_directory: '  '\n"})
    void failsClosedOnIncludeFormsWithoutAKnownBase(String entry) throws IOException {
        write("a/b/c/inc.yaml", service("env_file: ../victim/.env"));
        assertRefused(entry);
    }

    @Test
    void allowsIncludesWhosePathsStayInsideTheProjectDirectory() throws IOException {
        write("app.env", "A=1\n");
        write("sub/common.env", "A=1\n");
        write("first.yaml", "services: {}\n");
        write("a/b/c/inc.yaml", "services:\n  s:\n    image: a\n    env_file: app.env\n"
                + "secrets:\n  q:\n    file: app.env\n");
        assertAllowed("include:\n  - path: a/b/c/inc.yaml\n    project_directory: .\n");
        assertAllowed("include:\n  - path: a/b/c/inc.yaml\n    project_directory: ''\n");
        assertAllowed("include:\n  - path: [first.yaml, a/b/c/inc.yaml]\n");
    }

    /**
     * Deliberately conservative: compose stays inside here ({@code x/y/z/../app.env}), but every path must also stay inside
     * seen from the file's own folder, so that a base computed differently than compose does can never widen access.
     */
    @Test
    void refusesAPathThatEscapesOnlySeenFromTheFilesOwnFolder() throws IOException {
        Files.createDirectories(dir.resolve("x/y/z"));
        write("inc.yaml", service("env_file: ../app.env"));
        assertRefused("include:\n  - path: inc.yaml\n    project_directory: x/y/z\n");
    }

    /** Also the files only the own-folder reading names are followed. */
    @Test
    void followsTheFileNamedSeenFromTheOwnFolderToo() throws IOException {
        write("sub/inc.yaml", "include:\n  - n.yaml\n");
        write("n.yaml", "services: {}\n");
        write("sub/n.yaml", service("env_file: ../../victim/.env"));
        assertRefused("include:\n  - path: sub/inc.yaml\n    project_directory: .\n");
    }

    /** compose 5.8.1 resolves against the parent of the included file instead of such a directory. */
    @ParameterizedTest
    @ValueSource(strings = {"nope", "inc.yaml", "nope/deeper"})
    void rejectsAProjectDirectoryThatIsNotAnExistingDirectory(String declared) throws IOException {
        write("inc.yaml", "services: {}\n");
        assertRefused("include:\n  - path: inc.yaml\n    project_directory: " + declared + "\n");
        write("mid.yaml", "include:\n  - path: inc.yaml\n    project_directory: " + declared + "\n");
        assertRefused("include: [mid.yaml]\n");
    }

    /** The three ways a reviewer found compose using another base than the computed one. */
    @ParameterizedTest
    @ValueSource(strings = {
            "include:\n  - path: a/b/c/inc.yaml\n    project_directory: .\n",
            "include:\n  - path: inc.yaml\n    project_directory: !reset a/b\n",
            "include:\n  - path: inc.yaml\n    project_directory: nope\n"})
    void refusesEveryKnownWayOfMovingTheBase(String entry) throws IOException {
        write("inc.yaml", service("env_file: ../victim/.env"));
        write("a/b/c/inc.yaml", service("env_file: ../victim/.env"));
        assertRefused(entry);
    }

    @Test
    void allowsALargeRealisticProject() throws IOException {
        StringBuilder services = new StringBuilder("services:\n");
        for (int i = 0; i < 200; i++) {
            services.append("  s").append(i).append(":\n    image: a\n    env_file: [common.env, s").append(i)
                    .append(".env]\n    label_file: labels.env\n");
        }
        write("stack/inc.yaml", services.toString());
        assertAllowed("include: [stack/inc.yaml]\n");
    }

    private static String manyEnvFiles(java.util.function.IntFunction<String> path) {
        StringBuilder yaml = new StringBuilder("services:\n  s:\n    image: a\n    env_file:\n");
        for (int i = 0; yaml.length() < 1_000_000; i++) {
            yaml.append("    - ").append(path.apply(i)).append('\n');
        }
        return yaml.toString();
    }

    /** One large file under many project directories: the work is bounded by the number of references checked. */
    @Test
    void endsQuicklyOnALargeFileLoadedWithManyProjectDirectories() throws IOException {
        write("big.yaml", manyEnvFiles(Integer::toHexString));
        StringBuilder entry = new StringBuilder("include:\n");
        for (int i = 0; i < 128; i++) {
            Files.createDirectories(dir.resolve("p" + i));
            entry.append("  - path: big.yaml\n    project_directory: p").append(i).append('\n');
        }
        assertBounded(entry.toString(), "too many file references");
    }

    @Test
    void endsQuicklyOnAHugeNumberOfEscapingReferences() throws IOException {
        write("big.yaml", manyEnvFiles(i -> "/" + Integer.toHexString(i)));
        assertBounded("include: [big.yaml]\n", "too many findings");
    }

    @Test
    void refusesAPathTooLongToResolve() throws IOException {
        assertBounded(service("env_file: " + "a/".repeat(100_000) + "x"), "path is too long");
    }

    private void assertBounded(String entry, String message) throws IOException {
        Files.writeString(compose, entry);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            List<String> found = ComposeFilePolicy.violations(compose, dir, true);
            assertThat(found).anyMatch(v -> v.contains(message)).hasSizeLessThanOrEqualTo(101);
        });
    }

    /** A dropped finding must never let stop/delete pass: hitting the cap is itself an execution risk. */
    @Test
    void cappedFindingsStillCountAsAnExecutionRisk() throws IOException {
        StringBuilder yaml = new StringBuilder("services:\n  s:\n    image: a\n    env_file:\n");
        for (int i = 0; i < 200; i++) {
            yaml.append("    - /x").append(i).append('\n');
        }
        Files.writeString(compose, yaml.append("  p:\n    provider:\n      type: /bin/x\n").toString());
        assertThat(ComposeFileViolation.executionRisks(compose, dir)).isNotEmpty();
    }

    /**
     * compose drops a {@code !reset} node, the YAML tree keeps its value: below {@code include} that moves the project
     * directory. Each entry would leak with compose 5.8.1.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "include:\n  - path: inc.yaml\n    project_directory: !reset a/b\n",
            "include:\n  - path: inc.yaml\n    project_directory: !reset null\n",
            "include:\n  - path: inc.yaml\n    ? !!str project_directory\n    : !reset a/b\n",
            "include:\n  - path:\n      - !reset a/b/first.yaml\n      - inc.yaml\n",
            "include:\n  - path: !reset [a/b/first.yaml]\n",
            "include:\n  - !reset a/b/first.yaml\n  - inc.yaml\n",
            "include:\n  - !reset {path: a/b/first.yaml}\n  - inc.yaml\n",
            "include: !reset [a/b/first.yaml]\n",
            "include:\n  - path: a/b/mid.yaml\n",
            "include:\n  - path: inc.yaml\n    env_file: !reset [a/b/first.yaml]\n",
            "include:\n  - path: inc.yaml\n    project_directory: !<!reset> a/b\n"})
    void refusesResetAtOrBelowInclude(String entry) throws IOException {
        write("a/b/first.yaml", "services: {}\n");
        write("a/b/mid.yaml", "include:\n  - path: ../../inc.yaml\n    project_directory: !reset x/y\n");
        write("inc.yaml", service("env_file: ../victim/.env"));
        assertRefused(entry);
    }

    /** Nothing else is wrong with these entries, so only the {@code !reset} rule for scalar nodes can refuse them. */
    @ParameterizedTest
    @ValueSource(strings = {
            "include:\n  - path: part.yaml\n    project_directory: !reset .\n",
            "include:\n  - !reset part.yaml\n",
            "include:\n  - path: [!reset part.yaml]\n"})
    void refusesAScalarResetBelowIncludeForThatReasonAlone(String entry) throws IOException {
        write("part.yaml", "services: {}\n");
        Files.writeString(compose, entry);
        assertThat(ComposeFilePolicy.violations(compose, dir, true))
                .containsExactly("compose.yaml: !reset is not allowed at or below include");
    }

    /** The same layouts with an {@code extends.file} in the included file; harmless seen from a base below the directory. */
    @ParameterizedTest
    @ValueSource(strings = {
            "include:\n  - path: inc.yaml\n    project_directory: !reset a/b\n",
            "include:\n  - path: inc.yaml\n    project_directory: !reset null\n",
            "include:\n  - path:\n      - !reset a/b/first.yaml\n      - inc.yaml\n"})
    void refusesResetThatWouldMoveTheBaseOfAnExtendsFile(String entry) throws IOException {
        write("a/b/first.yaml", "services: {}\n");
        write("inc.yaml", "services:\n  s:\n    extends:\n      file: ../victim/compose.yaml\n      service: v\n");
        assertRefused(entry);
    }

    /** Elsewhere {@code !reset} only makes compose read less than the policy checks, and {@code !override} keeps the value. */
    @ParameterizedTest
    @ValueSource(strings = {
            "services:\n  s:\n    image: a\n    ports: !reset []\n    env_file: !reset [app.env]\n",
            "services:\n  s:\n    extends:\n      file: !reset part.yaml\n      service: t\n  t:\n    image: a\n",
            "services:\n  s:\n    extends: !reset\n      file: part.yaml\n      service: t\n    image: a\n",
            "include:\n  - path: !override [part.yaml]\n    project_directory: !override .\n",
            "include: [part.yaml]\nservices:\n  s:\n    image: a\n    ports: !reset []\n"})
    void allowsResetWhereItCannotMoveABase(String entry) throws IOException {
        write("part.yaml", "services:\n  p:\n    image: a\n    ports: !reset []\n");
        assertAllowed(entry);
    }

    @Test
    void allowsFarMoreDistinctFilesThanTheCapOnRepeatedOnes() throws IOException {
        StringBuilder entry = new StringBuilder("include:\n");
        for (int i = 0; i < 300; i++) {
            write("parts/p" + i + ".yaml", "services: {}\n");
            entry.append("  - parts/p").append(i).append(".yaml\n");
        }
        assertAllowed(entry.toString());
    }

    /** Six branches and eight levels are 1.7 million scans: only the cap on new project directories ends this in time. */
    @Test
    void endsQuicklyWhenIncludesKeepInventingNewBases() throws IOException {
        StringBuilder self = new StringBuilder("include:\n");
        for (int i = 0; i < 6; i++) {
            Files.createSymbolicLink(dir.resolve("s" + i), dir);
            self.append("  - path: a.yaml\n    project_directory: s").append(i).append('\n');
        }
        write("a.yaml", self.toString());
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertRefused("include: [a.yaml]\n");
            assertThat(ComposeFilePolicy.violations(compose, dir, true))
                    .anyMatch(v -> v.contains("too many project directories"));
        });
    }
}
