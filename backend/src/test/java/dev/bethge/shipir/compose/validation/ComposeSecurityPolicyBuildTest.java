package dev.bethge.shipir.compose.validation;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.compose.DeploymentProperties;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeOptions;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.execution.ComposeProperties;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.docker.DockerEndpoint;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Build settings that decide what the build tool reads, writes and runs with: cache, secrets, template expressions. */
class ComposeSecurityPolicyBuildTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private List<String> check(Map<String, Object> config) {
        return ComposeSecurityPolicy.violationsOf(JSON.readTree(JSON.writeValueAsString(config)), dir);
    }

    private List<String> checkBuild(String key, Object value) {
        return check(Map.of("services", Map.of("x", Map.of("build", Map.of("context", dir.toString(), key, value)))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"user/app:cache", "type=registry,ref=user/app:cache", "type=local,dest=/tmp/c", "type=inline"})
    void deniesEveryCacheDestination(String entry) {
        assertThat(checkBuild("cache_to", List.of(entry))).containsExactly("x: build cache_to");
    }

    @ParameterizedTest
    @ValueSource(strings = {"alpine", "user/app:cache", "registry.example.com:5000/team/app_x:v1.2",
            "ghcr.io/o/app@sha256:0123456789012345678901234567890123456789012345678901234567890123",
            "type=registry,ref=registry.example.com:5000/team/app:cache"})
    void allowsAnImageReferenceAsCacheSource(String entry) {
        assertThat(checkBuild("cache_from", List.of(entry))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"type=local,src=/tmp/c", "type=local,src=cache", "type=gha", "type=s3,bucket=b",
            "type=registry,ref=a/b,registry.insecure=true", "type=registry,ref=a,ref=b", "type=registry", "ref=a/b",
            "a/b,type=local", "\"type=local\",src=c", "TYPE=local,src=c", "type=registry,ref=a/b\nx", "a b", ""})
    void deniesAnyOtherCacheSource(String entry) {
        assertThat(checkBuild("cache_from", List.of("alpine", entry))).containsExactly("x: build cache_from " + entry);
    }

    @Test
    void deniesACacheSourceThatIsNotAList() {
        assertThat(checkBuild("cache_from", "type=local,src=c")).containsExactly("x: build cache_from type=local,src=c");
    }

    @Test
    void deniesTemplateExpressionsTheBuildToolWouldEvaluate() {
        assertThat(checkBuild("tags", List.of("a-$${lower(\"T\")}"))).containsExactly("x: build tags: template expression");
        assertThat(checkBuild("target", "%{if true}a%{endif}")).containsExactly("x: build target: template expression");
        assertThat(checkBuild("labels", Map.of("$${\"k\"}", "v"))).containsExactly("x: build labels: template expression");
        assertThat(checkBuild("extra_hosts", List.of("h=$${x}"))).containsExactly("x: build extra_hosts: template expression");
        assertThat(check(Map.of("services", Map.of("x", Map.of("image", "a-$${x}", "build", Map.of("context", dir.toString()))))))
                .containsExactly("x: build image: template expression");
    }

    @Test
    void deniesDirectivesInArgumentsAndTheInlineDockerfileToo() {
        assertThat(checkBuild("args", Map.of("A", "%{if true}y%{endif}"))).containsExactly("x: build args: template expression");
        assertThat(checkBuild("args", Map.of("%{if true}K%{endif}", "v"))).containsExactly("x: build args: template expression");
        assertThat(checkBuild("args", Map.of("K$${x}", "v"))).containsExactly("x: build args: template expression");
        assertThat(checkBuild("args", List.of("A=%{if true}y%{endif}"))).containsExactly("x: build args: template expression");
        assertThat(checkBuild("dockerfile_inline", "FROM alpine\nRUN curl -w '%{http_code}' x\n"))
                .containsExactly("x: build dockerfile_inline: template expression");
    }

    @Test
    void allowsTemplateLookalikesWhereTheyStayText() {
        assertThat(checkBuild("args", Map.of("A", "$${HOME}", "B", "100% {x}"))).isEmpty();
        assertThat(checkBuild("dockerfile_inline", "FROM alpine\nRUN echo $${HOME} $$$${x}\n")).isEmpty();
        assertThat(checkBuild("labels", Map.of("price", "5$ {x} 100%"))).isEmpty();
        assertThat(check(Map.of("services", Map.of("x", Map.of("image", "alpine", "command", "echo $${HOME}"))))).isEmpty();
    }

    private List<String> checkSecret(Map<String, Object> definition, Map<String, Object> use) {
        return check(Map.of("services", Map.of("x", Map.of("build", Map.of("context", dir.toString(), "secrets", List.of(use)))),
                "secrets", Map.of("s", definition)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BUILDX_CONFIG", "BUILDX_BAKE_ENTITLEMENTS_FS", "BUILDKIT_HOST", "buildkit_host", "DOCKER_CONFIG",
            "COMPOSE_BAKE", "EXPERIMENTAL_BUILDKIT_SOURCE_POLICY", "OTEL_EXPORTER_OTLP_ENDPOINT", "HOME", "PATH", "TMPDIR",
            "XDG_CONFIG_HOME", "LD_PRELOAD", "GODEBUG", "SSH_AUTH_SOCK", "https_proxy", "NO_PROXY", "SSL_CERT_FILE",
            "TOKEN,src=/tmp/c", "A=B", "GIT_SSH_COMMAND", "GITHUB_TOKEN", "ACTIONS_RUNTIME_TOKEN", "GRPC_TRACE",
            "KUBECONFIG"})
    void deniesABuildSecretFromAVariableThatSteersTheBuildTool(String variable) {
        assertThat(checkSecret(Map.of("environment", variable), Map.of("source", "s")))
                .containsExactly("x: build secret s: environment variable " + variable + " not allowed");
    }

    @Test
    void allowsBuildSecretsFromAnOrdinaryVariableOrAFileOfTheDeployment() throws IOException {
        Files.writeString(dir.resolve("token"), "t");
        assertThat(checkSecret(Map.of("environment", "NPM_TOKEN"), Map.of("source", "s", "target", "npm.token"))).isEmpty();
        assertThat(checkSecret(Map.of("file", dir.resolve("token").toString()), Map.of("source", "s"))).isEmpty();
    }

    @Test
    void deniesABuildSecretWhoseNameOrFileCarriesFurtherAttributes() {
        assertThat(checkSecret(Map.of("environment", "T"), Map.of("source", "s", "target", "a,src=/tmp/c")))
                .containsExactly("x: build secret s: name or file has a comma, quote or line break");
        assertThat(checkSecret(Map.of("file", dir + "/a,env=HOME"), Map.of("source", "s")))
                .containsExactly("x: build secret s: name or file has a comma, quote or line break");
    }

    private List<String> checkDockerfile(String dockerfile) {
        return checkBuild("dockerfile", dockerfile);
    }

    private static final String POLICY_FILE = "x: build: the build tool would load the policy file ";

    @ParameterizedTest
    @ValueSource(strings = {"file", "link", "broken link", "directory"})
    void deniesAPolicyFileBesideTheDockerfileWhateverItIs(String kind) throws IOException {
        Files.writeString(dir.resolve("Dockerfile"), "FROM alpine\n");
        Path policy = dir.resolve("Dockerfile.rego");
        switch (kind) {
            case "file" -> Files.writeString(policy, "package docker\n");
            case "link" -> Files.createSymbolicLink(policy, Files.writeString(dir.resolve("other"), "x"));
            case "broken link" -> Files.createSymbolicLink(policy, dir.resolve("missing"));
            default -> Files.createDirectory(policy);
        }
        assertThat(checkDockerfile("Dockerfile")).containsExactly(POLICY_FILE + "Dockerfile.rego");
        assertThat(check(Map.of("services", Map.of("x", Map.of("build", Map.of("context", dir.toString()))))))
                .containsExactly(POLICY_FILE + "Dockerfile.rego");
    }

    @Test
    void looksForThePolicyFileWhereTheDockerfileIs() throws IOException {
        Path context = Files.createDirectories(dir.resolve("app"));
        Path docker = Files.createDirectories(dir.resolve("docker"));
        Files.writeString(docker.resolve("web.Dockerfile.rego"), "p");
        Files.createSymbolicLink(context.resolve("linked"), docker);
        for (String dockerfile : List.of("../docker/web.Dockerfile", docker.resolve("web.Dockerfile").toString(), "linked/web.Dockerfile")) {
            assertThat(check(Map.of("services", Map.of("x", Map.of("build", Map.of("context", context.toString(), "dockerfile", dockerfile))))))
                    .containsExactly(POLICY_FILE + "web.Dockerfile.rego");
        }
    }

    @Test
    void followsTheLowerCaseDockerfileFallback() throws IOException {
        Files.writeString(dir.resolve("dockerfile"), "FROM alpine\n");
        Files.writeString(dir.resolve("dockerfile.rego"), "p");
        assertThat(checkDockerfile("Dockerfile")).containsExactly(POLICY_FILE + "dockerfile.rego");
    }

    @Test
    void allowsPolicyFilesTheBuildToolDoesNotLoad() throws IOException {
        Files.writeString(dir.resolve("Dockerfile"), "FROM alpine\n");
        Files.writeString(dir.resolve("dockerfile.rego"), "p"); // not used: Dockerfile exists
        Files.writeString(dir.resolve("other.rego"), "p");
        Path extra = Files.createDirectories(dir.resolve("extra"));
        Files.writeString(extra.resolve("Dockerfile.rego"), "p"); // additional contexts get no policy
        assertThat(checkBuild("additional_contexts", Map.of("e", extra.toString()))).isEmpty();
        Files.writeString(dir.resolve("Dockerfile.rego"), "p");
        assertThat(checkBuild("dockerfile_inline", "FROM alpine\n")).isEmpty();
    }

    /** Compose and buildx fold {@code ..} textually, the operating system after following a link: both must stay inside. */
    @Test
    void deniesPathsThatLeaveTheDirectoryOnceDotsAreFoldedAsText() throws IOException {
        Path deep = Files.createDirectories(dir.resolve("a/b/c"));
        Files.createSymbolicLink(dir.resolve("link"), deep);
        String dockerfile = "link/../../../other/Dockerfile";
        assertThat(checkDockerfile(dockerfile)).containsExactly("x: build dockerfile " + dockerfile);
        String context = dir + "/link/../../../other";
        assertThat(check(Map.of("services", Map.of("x", Map.of("build", Map.of("context", context))))))
                .containsExactly("x: build context " + context);
    }

    @Test
    void findsThePolicyFileOfBuildsThatComeFromExtendsAndInclude() throws IOException, InterruptedException {
        DockerSupport.assumeAvailable();
        DockerSupport.assumeComposeCli();
        var files = new ComposeFileRepository(new DeploymentProperties(dir.resolve("deployments")));
        var execution = new ComposeExecutionService(files, new ComposeProperties(Duration.ofMinutes(1), List.of()), List::of);
        UUID hostId = UUID.randomUUID();
        String name = "shipir-policy-" + UUID.randomUUID().toString().substring(0, 8);
        files.write(hostId, name, """
                include:
                  - inc/compose.yaml
                services:
                  extended:
                    extends: {file: ext/base.yaml, service: base}
                """, null);
        Path deploymentDir = files.deploymentDir(hostId, name);
        for (String folder : List.of("inc", "ext")) {
            Files.createDirectories(deploymentDir.resolve(folder));
            Files.writeString(deploymentDir.resolve(folder).resolve("Dockerfile.rego"), "p");
        }
        Files.writeString(deploymentDir.resolve("inc/compose.yaml"), "services: {included: {build: .}}\n");
        Files.writeString(deploymentDir.resolve("ext/base.yaml"), "services: {base: {build: .}}\n");

        List<String> out = new ArrayList<>();
        ComposeProcessResult result = execution.execute(hostId, name, ComposeCommand.CONFIG_JSON,
                new DockerEndpoint.Local(DockerSupport.socket()), out::add, null, null,
                ComposeOptions.ofProfiles(List.of(ComposeOptions.ALL_PROFILES)));
        assertThat(result.exitCode()).as(String.join("\n", out)).isZero();

        assertThat(ComposeSecurityPolicy.violationsOf(ComposeSecurityPolicy.parse(out), deploymentDir))
                .containsExactlyInAnyOrder("included: build: the build tool would load the policy file Dockerfile.rego",
                        "extended: build: the build tool would load the policy file Dockerfile.rego");
    }

    /** Pins what the template rule rests on: compose escapes {@code ${} in argument values, bake still evaluates {@code %{}. */
    @Test
    void composeEscapesDollarBracesButNotDirectivesForTheBuildTool() throws IOException, InterruptedException {
        DockerSupport.assumeComposeCli();
        Assumptions.assumeTrue(exitCode("docker", "buildx", "version") == 0, "docker buildx not available");
        Files.writeString(dir.resolve("Dockerfile"), "FROM scratch\n");
        Files.writeString(dir.resolve("compose.yaml"), """
                services:
                  x:
                    build:
                      context: .
                      args:
                        DOLLAR: "$${upper(\\"a\\")}"
                        PERCENT: "%{if true}y%{endif}"
                """);
        String definition = output(null, "docker", "compose", "-p", "shipir-print", "build", "--print");
        JsonNode args = JSON.readTree(output(definition, "docker", "buildx", "bake", "--file", "-", "--print"))
                .path("target").path("x").path("args");

        assertThat(args.path("DOLLAR").asString()).isEqualTo("$${upper(\"a\")}");
        assertThat(args.path("PERCENT").asString()).isEqualTo("y");
    }

    private int exitCode(String... command) throws IOException, InterruptedException {
        return new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    /** Standard output from the first brace on: both tools print progress or warnings elsewhere. */
    private String output(String input, String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).directory(dir.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var stdin = process.getOutputStream()) {
            if (input != null) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
        }
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).isZero();
        return out.substring(out.indexOf('{'));
    }

    /** The checks see the resolved configuration, so it does not matter where a setting was written. */
    @Test
    void seesCacheSettingsThatComeFromExtendsIncludeAndAnchors() throws IOException, InterruptedException {
        DockerSupport.assumeAvailable();
        DockerSupport.assumeComposeCli();
        var files = new ComposeFileRepository(new DeploymentProperties(dir.resolve("deployments")));
        var execution = new ComposeExecutionService(files, new ComposeProperties(Duration.ofMinutes(1), List.of()), List::of);
        UUID hostId = UUID.randomUUID();
        String name = "shipir-build-" + UUID.randomUUID().toString().substring(0, 8);
        files.write(hostId, name, """
                include:
                  - other.yaml
                x-cache: &cache
                  cache_to: ["user/app:cache"]
                services:
                  anchored:
                    build:
                      context: .
                      <<: *cache
                  extended:
                    extends: {file: base.yaml, service: base}
                """, null);
        Path deploymentDir = files.deploymentDir(hostId, name);
        Files.writeString(deploymentDir.resolve("base.yaml"), """
                services:
                  base:
                    build: {context: ., cache_from: ["type=local,src=c"]}
                """);
        Files.writeString(deploymentDir.resolve("other.yaml"), """
                services:
                  included:
                    build: {context: ., cache_to: ["type=local,dest=c"], tags: ["a-$${x}"]}
                """);

        List<String> out = new ArrayList<>();
        ComposeProcessResult result = execution.execute(hostId, name, ComposeCommand.CONFIG_JSON,
                new DockerEndpoint.Local(DockerSupport.socket()), out::add, null, null,
                ComposeOptions.ofProfiles(List.of(ComposeOptions.ALL_PROFILES)));
        assertThat(result.exitCode()).as(String.join("\n", out)).isZero();

        assertThat(ComposeSecurityPolicy.violationsOf(ComposeSecurityPolicy.parse(out), deploymentDir))
                .containsExactlyInAnyOrder("anchored: build cache_to", "extended: build cache_from type=local,src=c",
                        "included: build cache_to", "included: build tags: template expression");
    }
}
