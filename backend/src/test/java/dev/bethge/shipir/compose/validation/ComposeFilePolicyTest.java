package dev.bethge.shipir.compose.validation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * compose inlines env_file contents into the resolved config, so the paths are only visible in the raw YAML. Layout:
 * {@code <root>/hostA/web/compose.yaml} is the deployment, {@code <root>/hostA/other/.env} belongs to someone else.
 */
class ComposeFilePolicyTest {

    @TempDir
    Path root;

    private Path dir;
    private Path compose;

    @BeforeEach
    void setUp() throws IOException {
        dir = Files.createDirectories(root.resolve("hostA/web"));
        compose = dir.resolve("compose.yaml");
        Files.createDirectories(root.resolve("hostA/other"));
        Files.writeString(root.resolve("hostA/other/.env"), "SECRET=1\n");
    }

    private List<String> check(String yaml) throws IOException {
        Files.writeString(compose, yaml);
        return ComposeFilePolicy.violations(compose, dir, true);
    }

    private static String envFile(String value) {
        return "services:\n  x:\n    image: alpine\n    env_file: " + value + "\n";
    }

    @ParameterizedTest
    @ValueSource(strings = {"/proc/self/environ", "/etc/passwd", "../other/.env", "./../other/.env", "sub/../../other/.env",
            "'${HOME}/.env'", "'~/.env'", "'https://example.com/x.env'"})
    void rejectsEnvFileOutsideTheDeploymentDirectory(String path) throws IOException {
        assertThat(check(envFile(path))).isNotEmpty();
    }

    @Test
    void rejectsOtherDeploymentsDotEnvInEveryEnvFileForm() throws IOException {
        assertThat(check("services:\n  x:\n    image: a\n    env_file: [ok.env, ../other/.env]\n")).hasSize(1);
        assertThat(check("services:\n  x:\n    image: a\n    env_file:\n      - path: ../other/.env\n        required: false\n"))
                .hasSize(1);
        assertThat(check("services:\n  x:\n    image: a\n    env_file:\n      path: ../other/.env\n")).hasSize(1);
    }

    @Test
    void rejectsEnvFileHiddenBehindAnchorAndMergeKey() throws IOException {
        String yaml = "x-common: &common\n  env_file: /proc/self/environ\nservices:\n  x:\n    <<: *common\n    image: a\n";
        assertThat(check(yaml)).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x-p: &p /proc/self/environ\nservices:\n  x:\n    image: a\n    env_file: *p\n",
            "x-l: &l [/proc/self/environ]\nservices:\n  x:\n    image: a\n    env_file: *l\n",
            "x-l: &l [{path: /proc/self/environ}]\nservices:\n  x:\n    image: a\n    env_file: *l\n",
            "x-p: &p /proc/self/environ\nservices:\n  x:\n    image: a\n    env_file: [{path: *p}]\n",
            "x-p: &p /proc/self/environ\nservices:\n  x:\n    image: a\n    env_file: [ok.env, *p]\n",
            "x-i: &i [../other/compose.yaml]\ninclude: *i\nservices: {}\n",
            "x-p: &p ../other/compose.yaml\ninclude:\n  - path: *p\nservices: {}\n",
            "x-f: &f ../other/compose.yaml\nservices:\n  x:\n    extends:\n      file: *f\n      service: y\n",
            "x-f: &f /etc/passwd\nsecrets:\n  s:\n    file: *f\nservices: {}\n",
            "x-f: &f /etc/passwd\nconfigs:\n  c:\n    file: *f\nservices: {}\n",
            "x-s: &s {s: {file: /etc/passwd}}\nsecrets: *s\nservices: {}\n",
            "x-b: &b {file: /etc/passwd}\nsecrets:\n  s:\n    <<: *b\nservices: {}\n",
            "x-b: &b {include: [../other/compose.yaml]}\n<<: *b\nservices: {}\n",
            "x-i: &i {include: [../other/compose.yaml]}\n<<: [*i]\nservices: {}\n",
            "x-s: &s {secrets: {a: {file: /etc/passwd}}}\n<<: [*s]\nservices: {}\n",
            "x-a: &a {restart: always}\nx-s: &s {secrets: {a: {file: /etc/passwd}}}\n<<: [*a, *s]\nservices: {}\n",
            "x-a: &y {include: [/etc/passwd]}\n<<: {<<: *y}\nservices: {}\n",
            "x-a: &y {include: [/etc/passwd]}\n<<: [{<<: *y}]\nservices: {}\n",
            "<<: {include: [/etc/passwd]}\nservices: {}\n",
            "<<: [{secrets: {a: {file: /etc/passwd}}}]\nservices: {}\n",
            "secrets:\n  s:\n    <<: {file: /etc/passwd}\nservices: {}\n"})
    void rejectsAliasesWhereAFilePathIsExpected(String yaml) throws IOException {
        assertThat(check(yaml)).isNotEmpty();
    }

    @Test
    void aliasCheckThatCannotRunNeverPassesSilently() throws IOException {
        assertThat(ComposeFilePolicy.aliasViolations("services: [unclosed\n")).isEmpty();
        assertThat(ComposeFilePolicy.aliasViolations("services: {}\n")).hasValue(List.of());
        assertThat(ComposeFilePolicy.aliasViolations("a: &x 1\nb: *x\n")).hasValue(List.of());
    }

    @Test
    void aliasesElsewhereAndMergeKeysOfMappingsStayAllowed() throws IOException {
        assertThat(check("x-img: &img alpine\nservices:\n  x:\n    image: *img\n  y:\n    image: *img\n")).isEmpty();
        assertThat(check("x-c: &c {restart: always}\nservices:\n  x:\n    <<: *c\n    image: a\n")).isEmpty();
    }

    @Test
    void allowsEnvFileInsideTheDeploymentDirectory() throws IOException {
        Files.writeString(dir.resolve("app.env"), "A=1\n");
        assertThat(check(envFile("app.env"))).isEmpty();
        assertThat(check(envFile("./sub/missing.env"))).isEmpty();
        assertThat(check(envFile("[.env, " + dir.resolve("app.env") + "]"))).isEmpty();
    }

    @Test
    void rejectsSymlinkedEnvFileLeavingTheDirectory() throws IOException {
        Files.createSymbolicLink(dir.resolve("link.env"), root.resolve("hostA/other/.env"));
        assertThat(check(envFile("link.env"))).hasSize(1);
        Files.createSymbolicLink(dir.resolve("linkdir"), root.resolve("hostA/other"));
        assertThat(check(envFile("linkdir/.env"))).hasSize(1);
    }

    /** {@code dir/link} points to {@code hostA/other/sub}: {@code link/../x} really resolves to {@code hostA/other/x}. */
    private void linkToSiblingOutsideTheDirectory() throws IOException {
        Files.createDirectories(root.resolve("hostA/other/sub"));
        Files.writeString(root.resolve("hostA/other/x.env"), "X=1\n");
        Files.writeString(root.resolve("hostA/other/compose.yaml"), "services: {}\n");
        Files.createSymbolicLink(dir.resolve("link"), root.resolve("hostA/other/sub"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"link/../x.env", "./link/../x.env"})
    void rejectsEnvFileSymlinkDotDotEscapeThatLexicallyStaysInside(String path) throws IOException {
        linkToSiblingOutsideTheDirectory();
        assertThat(check(envFile(path))).hasSize(1);
        assertThat(check("services:\n  x:\n    image: a\n    env_file:\n      - path: " + path + "\n        required: false\n"))
                .hasSize(1);
    }

    @Test
    void rejectsIncludeSymlinkDotDotEscapeThatLexicallyStaysInside() throws IOException {
        linkToSiblingOutsideTheDirectory();
        assertThat(check("include:\n  - link/../compose.yaml\nservices: {}\n")).isNotEmpty();
        assertThat(check("include:\n  - path: link/../compose.yaml\n    env_file: link/../x.env\nservices: {}\n")).hasSize(2);
    }

    @Test
    void rejectsExtendsFileSymlinkDotDotEscapeThatLexicallyStaysInside() throws IOException {
        linkToSiblingOutsideTheDirectory();
        assertThat(check("services:\n  x:\n    extends:\n      file: link/../compose.yaml\n      service: y\n")).isNotEmpty();
    }

    @Test
    void allowsSymlinkDotDotPathsThatResolveInsideTheDirectory() throws IOException {
        Files.createDirectories(dir.resolve("inner"));
        Files.writeString(dir.resolve("app.env"), "A=1\n");
        Files.createSymbolicLink(dir.resolve("link"), dir.resolve("inner"));
        assertThat(check(envFile("link/../app.env"))).isEmpty();
    }

    @Test
    void rejectsIncludeAndExtendsFilesOutsideTheDirectory() throws IOException {
        assertThat(check("include:\n  - ../other/compose.yaml\nservices: {}\n")).isNotEmpty();
        assertThat(check("include:\n  - path: ../other/compose.yaml\n    env_file: ../other/.env\nservices: {}\n")).hasSize(2);
        assertThat(check("include:\n  - path: [a.yaml, /etc/x.yaml]\nservices: {}\n")).isNotEmpty();
        assertThat(check("include:\n  - path: a.yaml\n    project_directory: ../other\nservices: {}\n")).isNotEmpty();
        assertThat(check("services:\n  x:\n    extends:\n      file: ../other/compose.yaml\n      service: y\n")).isNotEmpty();
        assertThat(check("include:\n  - git://github.com/x/y.git\nservices: {}\n")).isNotEmpty();
    }

    @Test
    void allowsExtendsWithinTheSameFileAndLocalIncludes() throws IOException {
        Files.writeString(dir.resolve("part.yaml"), "services:\n  y:\n    image: a\n");
        assertThat(check("include:\n  - part.yaml\nservices:\n  x:\n    extends:\n      service: y\n")).isEmpty();
    }

    @Test
    void followsIncludedFilesAndChecksTheirPathsRelativeToThem() throws IOException {
        Files.createDirectories(dir.resolve("sub"));
        Files.writeString(dir.resolve("sub/inc.yaml"), "services:\n  y:\n    image: a\n    env_file: ../../other/.env\n");
        assertThat(check("include:\n  - sub/inc.yaml\nservices: {}\n")).isNotEmpty();
        Files.writeString(dir.resolve("sub/inc.yaml"), "services:\n  y:\n    image: a\n    env_file: ../app.env\n");
        assertThat(check("include:\n  - sub/inc.yaml\nservices: {}\n")).isEmpty();
    }

    @Test
    void survivesIncludeCycles() throws IOException {
        Files.writeString(dir.resolve("a.yaml"), "include:\n  - compose.yaml\nservices: {}\n");
        assertThat(check("include:\n  - a.yaml\nservices: {}\n")).isEmpty();
    }

    @Test
    void relativeEnvFileOfAGitCheckoutResolvesAgainstTheComposeFilesDirectory() throws IOException {
        Path repo = Files.createDirectories(dir.resolve("repo/deploy"));
        Path file = repo.resolve("compose.yaml");
        Files.writeString(file, envFile("../../../other/.env"));
        assertThat(ComposeFilePolicy.violations(file, dir, true)).isNotEmpty();
        Files.writeString(file, envFile("../common.env"));
        assertThat(ComposeFilePolicy.violations(file, dir, true)).isEmpty();
    }

    @Test
    void unparsableYamlIsReportedInBothPasses() throws IOException {
        Files.writeString(compose, "services: [unclosed\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, true)).isNotEmpty();
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).singleElement()
                .satisfies(v -> assertThat(ComposeFileUnparseable.isUnparseable(v)).isTrue());
    }

    private static final String OUTSIDE_SERVICE = "services:\n  a:\n    image: x\n    env_file: /etc/passwd\n";

    /** compose-go loads every document of a file and merges them; Jackson fails on the trailing one. */
    @Test
    void lenientPassRefusesAMultiDocumentFileWithAnOutsideEnvFile() throws IOException {
        Files.writeString(compose, "services:\n  b:\n    image: y\n---\n" + OUTSIDE_SERVICE);
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).isNotEmpty();
    }

    @Test
    void lenientPassRefusesAMultiDocumentFileWithARemoteInclude() throws IOException {
        Files.writeString(compose, "services:\n  b:\n    image: y\n---\ninclude: [https://internal-host/x.yaml]\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).isNotEmpty();
    }

    /** Jackson's nesting limit (500) throws for a file go-yaml accepts. */
    @Test
    void lenientPassRefusesAFileNestedBeyondJacksonsLimitWithAnOutsideEnvFile() throws IOException {
        Files.writeString(compose, "x-a: " + "[".repeat(600) + "]".repeat(600) + "\n" + OUTSIDE_SERVICE);
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).isNotEmpty();
    }

    @Test
    void lenientPassRefusesAnIncludedFileThatCannotBeParsed() throws IOException {
        Files.writeString(dir.resolve("inc.yaml"), "services: [unclosed\n");
        Files.writeString(compose, "include: [inc.yaml]\nservices: {}\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).anyMatch(ComposeFileUnparseable::isUnparseable);
    }

    /** Refused by the policy's own event-level count, whatever Jackson does with trailing documents. */
    @Test
    void lenientPassRefusesAHarmlessSecondDocument() throws IOException {
        Files.writeString(compose, "services:\n  b:\n    image: y\n---\n{}\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).singleElement()
                .satisfies(v -> assertThat(ComposeFileUnparseable.isUnparseable(v)).isTrue());
        assertThat(ComposeFilePolicy.violations(compose, dir, true)).isNotEmpty();
    }

    /**
     * Verified with docker compose 5.x: the key {@code !!binary ZW52X2ZpbGU=} (base64 of env_file) is read by compose as
     * env_file and inlines the file, while Jackson sees another key. Explicitly tagged keys are therefore refused.
     */
    @Test
    void refusesABinaryTaggedKeyThatSpellsEnvFile() throws IOException {
        String yaml = "services:\n  a:\n    image: alpine\n    !!binary ZW52X2ZpbGU=: /etc/passwd\n";
        assertThat(check(yaml)).isNotEmpty();
        Files.writeString(compose, yaml);
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).isNotEmpty();
    }

    @Test
    void refusesATaggedValueOfAPathKey() throws IOException {
        assertThat(check("services:\n  a:\n    image: alpine\n    env_file: !!binary L2V0Yy9wYXNzd2Q=\n")).isNotEmpty();
    }

    private static final String SVC = "services:\n  a:\n    image: alpine\n";

    /** Verified with docker compose config: !override keeps the value and compose reads it, so the path is still checked. */
    @ParameterizedTest
    @ValueSource(strings = {"env_file: !override /etc/passwd\n", "env_file: !override [/etc/passwd]\n",
            "env_file: !override\n      - /etc/passwd\n", "env_file: !reset /etc/passwd\n", "env_file: !reset [/etc/passwd]\n",
            "env_file: !!str /etc/passwd\n"})
    void stillChecksPathsUnderComposeTags(String line) throws IOException {
        assertThat(check(SVC + "    " + line)).isNotEmpty();
    }

    @Test
    void stillChecksPathsBelowAResetOrOverrideParent() throws IOException {
        assertThat(check("services: !override\n  a:\n    image: alpine\n    env_file: /etc/passwd\n")).isNotEmpty();
        assertThat(check("services:\n  a: !reset\n    image: alpine\n    env_file: /etc/passwd\n")).isNotEmpty();
    }

    @Test
    void stillChecksAnOverriddenInclude() throws IOException {
        assertThat(check("include: !override [/etc/passwd]\nservices: {}\n")).isNotEmpty();
    }

    /** Both passes: a regression in the lenient pass must not go unnoticed. */
    private void assertAllowedInBothPasses(String yaml) throws IOException {
        Files.writeString(compose, yaml);
        assertThat(ComposeFilePolicy.violations(compose, dir, true)).isEmpty();
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).isEmpty();
    }

    @Test
    void allowsComposeTagsAndCoreScalarTagsOnValues() throws IOException {
        assertAllowedInBothPasses(SVC + "    env_file: !reset null\n");
        assertAllowedInBothPasses(SVC + "    env_file: !override [app.env]\n");
        assertAllowedInBothPasses(SVC + "    env_file: !override app.env\n");
        assertAllowedInBothPasses("services: {}\nsecrets: !reset null\n");
        assertAllowedInBothPasses("services: {}\nsecrets:\n  s:\n    external: !!bool true\n");
        assertAllowedInBothPasses("include: !reset null\nservices: {}\n");
    }

    @Test
    void refusesCustomHandleAndVerbatimBinaryTags() throws IOException {
        String handle = "%TAG ! tag:yaml.org,2002:\n---\n";
        assertThat(check(handle + SVC + "    !binary ZW52X2ZpbGU=: /etc/passwd\n")).isNotEmpty();
        assertThat(check(handle + SVC + "    env_file: !binary L2V0Yy9wYXNzd2Q=\n")).isNotEmpty();
        assertThat(check(SVC + "    !<tag:yaml.org,2002:binary> ZW52X2ZpbGU=: /etc/passwd\n")).isNotEmpty();
        assertThat(check(SVC + "    env_file: !<tag:yaml.org,2002:binary> L2V0Yy9wYXNzd2Q=\n")).isNotEmpty();
        assertThat(check(SVC + "    env_file: !custom /etc/passwd\n")).isNotEmpty();
    }

    @Test
    void refusesComposeTagsOnKeys() throws IOException {
        assertThat(check(SVC + "    !reset env_file: x\n")).isNotEmpty();
    }

    @Test
    void allowsAnExplicitStrTagOnAKey() throws IOException {
        assertAllowedInBothPasses("services:\n  a:\n    !!str image: alpine\n");
    }

    @Test
    void documentCountCountsDocumentsAtEventLevel() {
        assertThat(ComposeFilePolicy.documentCount("a: 1\n")).isEqualTo(1);
        assertThat(ComposeFilePolicy.documentCount("---\na: 1\n")).isEqualTo(1);
        assertThat(ComposeFilePolicy.documentCount("a: 1\n---\n")).isEqualTo(2);
        assertThat(ComposeFilePolicy.documentCount("a: 1\n---\nb: 2\n...\n---\nc: 3\n")).isEqualTo(3);
    }

    @Test
    void jsonOutputRejectsSecretAndConfigFilesOutsideTheDirectory() throws IOException {
        String json = "{\"name\":\"p\",\"secrets\":{\"s\":{\"file\":\"" + root.resolve("hostA/other/.env") + "\"}},"
                + "\"configs\":{\"c\":{\"file\":\"/etc/passwd\"}}}";
        List<String> violations = ComposeSecurityPolicy.violationsOf(
                tools.jackson.databind.json.JsonMapper.builder().build().readTree(json), dir);
        assertThat(violations).hasSize(2);
        String ok = "{\"name\":\"p\",\"secrets\":{\"s\":{\"file\":\"" + dir.resolve("s.txt") + "\"}}}";
        assertThat(ComposeSecurityPolicy.violationsOf(
                tools.jackson.databind.json.JsonMapper.builder().build().readTree(ok), dir)).isEmpty();
    }

    @Test
    void rejectsComposeFileThatIsASymlinkLeavingTheDirectory() throws IOException {
        Path outside = root.resolve("hostA/other/compose.yaml");
        Files.writeString(outside, "services:\n  x:\n    image: a\n    env_file: ../other/.env\n");
        Files.createSymbolicLink(dir.resolve("linked.yaml"), outside);
        assertThat(ComposeFilePolicy.violations(dir.resolve("linked.yaml"), dir, true)).isNotEmpty();
        // the content outside must not be read at all, so its own violations are not what is reported
        assertThat(ComposeFilePolicy.violations(dir.resolve("linked.yaml"), dir, true))
                .noneMatch(v -> v.contains("env_file"));
    }

    @Test
    void rejectsIncludeThatIsASymlinkToAFileOutsideTheDirectory() throws IOException {
        Path outside = root.resolve("hostA/other/compose.yaml");
        Files.writeString(outside, "services: {}\n");
        Files.createSymbolicLink(dir.resolve("inc.yaml"), outside);
        assertThat(check("include:\n  - inc.yaml\nservices: {}\n")).singleElement()
                .satisfies(v -> assertThat(v).contains("outside the deployment directory"));
        Files.createSymbolicLink(dir.resolve("base.yaml"), outside);
        assertThat(check("services:\n  x:\n    extends:\n      file: base.yaml\n      service: y\n")).singleElement()
                .satisfies(v -> assertThat(v).contains("outside the deployment directory"));
    }

    @Test
    void followsAnIncludeThroughASymlinkThatStaysInsideTheDirectory() throws IOException {
        Files.writeString(dir.resolve("real.yaml"), "services:\n  y:\n    image: a\n    env_file: /etc/passwd\n");
        Files.createSymbolicLink(dir.resolve("inc.yaml"), dir.resolve("real.yaml"));
        assertThat(check("include:\n  - inc.yaml\nservices: {}\n")).isNotEmpty();
    }

    @Test
    void reportsAnOversizedIncludeEvenWhenNotFailClosed() throws IOException {
        Files.writeString(dir.resolve("big.yaml"), "# " + "x".repeat(1024 * 1024 + 10) + "\nservices: {}\n");
        Files.writeString(compose, "include:\n  - big.yaml\nservices: {}\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).anyMatch(v -> v.contains("cannot be analysed"));
    }

    @Test
    void reportsAnIncludeWithPercentEncodingInItsNameEvenWhenNotFailClosed() throws IOException {
        Files.writeString(dir.resolve("a%41.yaml"), "services:\n  y:\n    image: a\n    env_file: /etc/passwd\n");
        Files.writeString(compose, "include:\n  - a%41.yaml\nservices: {}\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).anyMatch(v -> v.contains("cannot be analysed"));
    }

    @Test
    void reportsAnEntryComposeFileOutsideTheDirectoryEvenWhenNotFailClosed() throws IOException {
        Path outside = root.resolve("hostA/other/compose.yaml");
        Files.writeString(outside, "services: {}\n");
        Files.createSymbolicLink(dir.resolve("linked.yaml"), outside);
        assertThat(ComposeFilePolicy.violations(dir.resolve("linked.yaml"), dir, false))
                .anyMatch(v -> v.contains("outside the deployment directory"));
    }

    @Test
    void reportsADirectoryUsedAsIncludeEvenWhenNotFailClosed() throws IOException {
        Files.createDirectories(dir.resolve("inc.d"));
        Files.writeString(compose, "include:\n  - inc.d\nservices: {}\n");
        assertThat(ComposeFilePolicy.violations(compose, dir, false)).anyMatch(v -> v.contains("cannot be analysed"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x-p: &p {type: /bin/echo}\nservices:\n  a:\n    provider: *p\n",
            "x-svc: &svc\n  provider: {type: /bin/echo}\nservices:\n  a:\n    <<: *svc\n",
            "x-p: &p {type: /bin/echo}\nx-svc: &svc\n  provider: *p\nservices:\n  a:\n    <<: *svc\n",
            "x-a: &a {image: x}\nx-b: &b\n  provider: {type: /bin/echo}\nservices:\n  a:\n    <<: [*a, *b]\n",
            "x-p: &p {type: /bin/echo}\nx-q: &q\n  <<: *p\nservices:\n  a:\n    provider: *q\n",
            "x-p: &p {type: /bin/echo}\nx-q: &q [*p]\nx-r: &r\n  provider: *q\nservices:\n  a:\n    <<: *r\n"})
    void rejectsProviderServiceHiddenBehindAliasesAndMergeKeys(String yaml) throws IOException {
        assertThat(check(yaml)).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x-img: &img alpine\nx-svc: &svc {restart: always}\nservices:\n  a:\n    image: *img\n    <<: *svc\n",
            "x-provider: {a: b}\nservices:\n  a:\n    image: x\n    labels:\n      org.example: provider\n",
            "services:\n  a:\n    image: x\n    labels: [provider=x]\n"})
    void allowsAnchorsMergeKeysAndProviderLookalikesWithoutAProviderService(String yaml) throws IOException {
        assertThat(check(yaml)).isEmpty();
    }

    @Test
    void endsQuicklyOnAnAliasBombAndStillFlagsAProviderInIt() throws IOException {
        StringBuilder yaml = new StringBuilder("x-a0: &a0 [x, x, x, x, x, x, x, x, x]\n");
        for (int i = 1; i < 10; i++) {
            String prev = "*a" + (i - 1);
            yaml.append("x-a").append(i).append(": &a").append(i).append(" [")
                    .append((prev + ", ").repeat(8)).append(prev).append("]\n");
        }
        yaml.append("services:\n  a:\n    image: x\n    provider: *a9\n");
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> assertThat(check(yaml.toString())).isNotEmpty());
    }

    private List<ComposeFileViolation.Kind> kinds(String yaml) throws IOException {
        Files.writeString(compose, yaml);
        return ComposeFilePolicy.typedViolations(compose, dir, true).stream().map(ComposeFileViolation::kind).distinct().toList();
    }

    @Test
    void typesProviderAndAliasFindingsSeparately() throws IOException {
        assertThat(kinds("services:\n  p:\n    provider:\n      type: /bin/x\n")).containsExactly(ComposeFileViolation.Kind.PROVIDER);
        assertThat(kinds("x-p: &p\n  type: /bin/x\nservices:\n  p:\n    provider: *p\n"))
                .containsExactly(ComposeFileViolation.Kind.ALIAS);
    }

    @Test
    void onlyDataFileReferencesAreTolerableForStopAndDelete() throws IOException {
        assertThat(kinds(envFile("/etc/hostname"))).containsExactly(ComposeFileViolation.Kind.DATA_FILE_REFERENCE);
        assertThat(kinds("services:\n  x:\n    image: a\nsecrets:\n  s:\n    file: /etc/hostname\n"))
                .containsExactly(ComposeFileViolation.Kind.DATA_FILE_REFERENCE);
        assertThat(kinds("include:\n  - ../other/x.yaml\n")).containsExactly(ComposeFileViolation.Kind.SOURCE_REFERENCE);
        assertThat(kinds("services:\n  a:\n    extends:\n      file: ../other/x.yaml\n      service: b\n"))
                .containsExactly(ComposeFileViolation.Kind.SOURCE_REFERENCE);
        assertThat(kinds("include:\n  - oci://example.com/x\n")).containsExactly(ComposeFileViolation.Kind.REMOTE_SOURCE);
        for (ComposeFileViolation.Kind kind : ComposeFileViolation.Kind.values()) {
            assertThat(kind.makesComposeExecuteOrLoad()).isEqualTo(kind != ComposeFileViolation.Kind.DATA_FILE_REFERENCE);
        }
    }

    @Test
    void executionRisksIgnoreDataFilesButKeepEverythingElse() throws IOException {
        Files.writeString(compose, envFile("/etc/hostname"));
        assertThat(ComposeFileViolation.executionRisks(compose, dir)).isEmpty();
        Files.writeString(compose, envFile("/etc/hostname") + "  y:\n    provider:\n      type: /bin/x\n");
        assertThat(ComposeFileViolation.executionRisks(compose, dir)).extracting(ComposeFileViolation::kind)
                .containsExactly(ComposeFileViolation.Kind.PROVIDER);
    }
}
