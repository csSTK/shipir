package dev.bethge.shipir.compose.generator;

import dev.bethge.shipir.compose.generator.model.ComposeSpec;
import dev.bethge.shipir.compose.generator.model.ServiceSpec;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integration: the generated YAML is accepted by {@code docker compose config} (the same check
 * ComposeValidationService will run). Skipped when the docker CLI with the compose plugin is missing.
 */
class ComposeGeneratorConfigCheckTest {

    @Test
    void generatedYamlPassesDockerComposeConfig() throws Exception {
        assumeTrue(composeAvailable(), "docker compose CLI not available");
        String yaml = new ComposeGeneratorService().generate(ComposeGeneratorServiceTest.example());
        Path dir = Files.createTempDirectory("compose-gen");
        try {
            Files.writeString(dir.resolve("compose.yaml"), yaml);
            Files.writeString(dir.resolve(".env"), "DB_PASSWORD=secret\n");
            Process p = new ProcessBuilder("docker", "compose", "-p", "gentest", "-f", "compose.yaml", "config", "-q")
                    .directory(dir.toFile()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(out).isZero();
        } finally {
            Files.deleteIfExists(dir.resolve("compose.yaml"));
            Files.deleteIfExists(dir.resolve(".env"));
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void ambiguousValuesReachComposeUnchanged() throws Exception {
        assumeTrue(composeAvailable(), "docker compose CLI not available");
        ComposeGeneratorService generator = new ComposeGeneratorService();
        List<String> values = ComposeGeneratorServiceTest.AMBIGUOUS_VALUES;
        List<ServiceSpec> services = IntStream.range(0, values.size())
                .mapToObj(i -> ComposeGeneratorServiceTest.valueSpec("s" + i, values.get(i)).services().getFirst())
                .toList();
        Path dir = Files.createTempDirectory("compose-gen");
        try {
            Files.writeString(dir.resolve("compose.yaml"),
                    generator.generate(new ComposeSpec(services, null, null)));
            Process p = new ProcessBuilder("docker", "compose", "-p", "gentest", "-f", "compose.yaml",
                    "config", "--format", "json")
                    .directory(dir.toFile()).redirectError(dir.resolve("stderr.log").toFile()).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(Files.readString(dir.resolve("stderr.log"))).isZero();

            JsonNode resolved = JsonMapper.builder().build().readTree(out).get("services");
            SoftAssertions.assertSoftly(softly -> {
                for (int i = 0; i < values.size(); i++) {
                    JsonNode service = resolved.get("s" + i);
                    String value = values.get(i);
                    softly.assertThat(service.get("environment").get("VALUE").asString()).isEqualTo(value);
                    softly.assertThat(service.get("labels").get("value").asString()).isEqualTo(value);
                    softly.assertThat(service.get("command").get(1).asString()).isEqualTo(value);
                }
            });
        } finally {
            Files.deleteIfExists(dir.resolve("compose.yaml"));
            Files.deleteIfExists(dir.resolve("stderr.log"));
            Files.deleteIfExists(dir);
        }
    }

    private static boolean composeAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "compose", "version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
