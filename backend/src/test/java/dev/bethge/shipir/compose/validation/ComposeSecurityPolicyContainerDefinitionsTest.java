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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code pre_start} hooks and top-level {@code jobs} are container definitions of their own (image, volumes, privileged,
 * ...). They are not analysed: a non-ADMIN may not use them at all. Service {@code annotations} are refused as well: the
 * container runtime reads them on the host.
 */
class ComposeSecurityPolicyContainerDefinitionsTest {

    @TempDir
    Path tmp;

    private List<String> check(String json) {
        return ComposeSecurityPolicy.violationsOf(JsonMapper.builder().build().readTree(json), tmp);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"command\":[\"id\"]}",
            "{\"image\":\"busybox\",\"volumes\":[{\"type\":\"bind\",\"source\":\"/\",\"target\":\"/h\"}]}",
            "{\"image\":\"busybox\",\"privileged\":true}"})
    void deniesEveryPreStartHook(String hook) {
        assertThat(check("{\"services\":{\"x\":{\"image\":\"a\",\"pre_start\":[" + hook + "]}}}"))
                .containsExactly("x: pre_start");
    }

    @Test
    void deniesEveryJobAndNamesThem() {
        assertThat(check("{\"services\":{},\"jobs\":{\"a\":{\"image\":\"a\",\"triggers\":{\"manual\":true}},"
                + "\"b\":{\"image\":\"b\",\"profiles\":[\"p\"],\"triggers\":{\"manual\":true}}}}"))
                .containsExactly("jobs: a, b");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"services\":{\"x\":{\"image\":\"a\",\"pre_start\":[]}}}",
            "{\"services\":{\"x\":{\"image\":\"a\",\"pre_start\":null}}}",
            "{\"services\":{},\"jobs\":{}}",
            "{\"services\":{},\"jobs\":null}"})
    void allowsEmptyPreStartAndJobs(String json) {
        assertThat(check(json)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"org.systemd.property.Description\":\"'x'\"}",
            "{\"com.example.key\":\"v\"}",
            "[\"com.example.key=v\"]"})
    void deniesEveryAnnotationInMapAndListForm(String annotations) {
        assertThat(check("{\"services\":{\"x\":{\"image\":\"a\",\"annotations\":" + annotations + "}}}"))
                .containsExactly("x: annotations");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "null"})
    void allowsEmptyAnnotations(String annotations) {
        assertThat(check("{\"services\":{\"x\":{\"image\":\"a\",\"annotations\":" + annotations + "}}}")).isEmpty();
    }

    /** Runs the real {@code docker compose config} on a deployment of the given files and evaluates its output. */
    private List<String> checkWithRealCompose(String compose, Map<String, String> others) throws IOException {
        var files = new ComposeFileRepository(new DeploymentProperties(tmp.resolve("deployments")));
        var execution = new ComposeExecutionService(files, new ComposeProperties(Duration.ofMinutes(1), List.of()), List::of);
        UUID hostId = UUID.randomUUID();
        files.write(hostId, "web", compose, null);
        Path dir = files.deploymentDir(hostId, "web");
        for (var other : others.entrySet()) {
            Files.writeString(dir.resolve(other.getKey()), other.getValue());
        }
        ComposeProcessResult r = execution.execute(hostId, "web", ComposeCommand.CONFIG_JSON,
                new DockerEndpoint.Local(DockerSupport.socket()), line -> { }, null, null,
                ComposeOptions.ofProfiles(List.of(ComposeOptions.ALL_PROFILES)));
        assertThat(r.success()).as(String.join("\n", r.output())).isTrue();
        return ComposeSecurityPolicy.violationsOf(ComposeSecurityPolicy.parse(r.output()), dir);
    }

    /** The policy reads compose's resolved output, so the real CLI must show annotations however they arrive. */
    @Test
    void annotationsArrivingThroughExtendsIncludeAndMergeKeysAreRefused() throws IOException {
        DockerSupport.assumeAvailable();
        DockerSupport.assumeComposeCli();

        assertThat(checkWithRealCompose("""
                include: [inc.yaml]
                x-a: &a
                  annotations: {com.example.merged: v}
                services:
                  extended:
                    extends: {file: base.yaml, service: b}
                  merged:
                    <<: *a
                    image: busybox:1.36
                  listed:
                    image: busybox:1.36
                    annotations: [com.example.list=v]
                  empty:
                    image: busybox:1.36
                    annotations: {}
                """, Map.of(
                "base.yaml", "services:\n  b:\n    image: busybox:1.36\n    annotations: {com.example.base: v}\n",
                "inc.yaml", "services:\n  included:\n    image: busybox:1.36\n    annotations: {com.example.inc: v}\n")))
                .containsExactlyInAnyOrder("extended: annotations", "merged: annotations", "included: annotations",
                        "listed: annotations");
    }

    @Test
    void hooksAndJobsArrivingThroughExtendsIncludeAndMergeKeysAreRefused() throws IOException {
        DockerSupport.assumeAvailable();
        DockerSupport.assumeComposeCli();
        DockerSupport.assumeComposeAtLeast("5.6.1", "older compose versions reject pre_start and jobs in their schema");

        assertThat(checkWithRealCompose("""
                include: [inc.yaml]
                x-hook: &hook
                  pre_start: [{command: [id]}]
                services:
                  extended:
                    extends: {file: base.yaml, service: b}
                  merged:
                    <<: *hook
                    image: busybox:1.36
                  profiled:
                    image: busybox:1.36
                    profiles: [p]
                    pre_start: [{command: [id]}]
                jobs:
                  direct:
                    image: busybox:1.36
                    profiles: [q]
                    triggers: {schedule: ["0 * * * *"]}
                """, Map.of(
                "base.yaml",
                "services:\n  b:\n    image: busybox:1.36\n    pre_start: [{command: [id], volumes: [\"/srv:/h\"]}]\n",
                "inc.yaml", """
                services:
                  included:
                    image: busybox:1.36
                    pre_start: [{command: [id], privileged: true}]
                jobs:
                  includedjob:
                    image: busybox:1.36
                    triggers: {manual: true}
                """)))
                .containsExactlyInAnyOrder("extended: pre_start", "merged: pre_start", "included: pre_start",
                        "profiled: pre_start", "jobs: direct, includedjob");
    }
}
