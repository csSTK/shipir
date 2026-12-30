package dev.bethge.shipir.compose;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.compose.dto.EnvEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** shipr-kqbc.64: parse also understands the forms of a hand-written or Git-supplied .env. */
class EnvFileTest {

    private static List<String> pairs(String text) {
        return EnvFile.parse(text).stream().map(e -> e.key() + "=" + e.value()).toList();
    }

    @Test
    void parsesExportPrefix() {
        assertThat(pairs("export KEY=value\nexport   OTHER='a b'\n")).containsExactly("KEY=value", "OTHER=a b");
    }

    @Test
    void stripsInlineCommentFromUnquotedValue() {
        assertThat(pairs("KEY=value # a comment\nB=x\t# tab comment\n")).containsExactly("KEY=value", "B=x");
    }

    @Test
    void keepsHashInsideQuotesAndWithoutLeadingSpace() {
        assertThat(pairs("A='x # y'\nB=\"p # q\"\nC=a#b\nD='x' # trailing\n"))
                .containsExactly("A=x # y", "B=p # q", "C=a#b", "D=x");
    }

    @Test
    void handlesCrlfLineEndings() {
        assertThat(pairs("KEY=value\r\nB='q'\r\n# c\r\nC=\r\n")).containsExactly("KEY=value", "B=q", "C=");
    }

    @Test
    void trimsSpacesAroundKey() {
        assertThat(pairs("  KEY =value\n")).containsExactly("KEY=value");
    }

    @Test
    void roundTripsRenderedValues() {
        List<EnvEntry> in = List.of(new EnvEntry("A", "plain"), new EnvEntry("B", "with space # hash"),
                new EnvEntry("C", "it's $x"), new EnvEntry("D", ""));
        assertThat(EnvFile.parse(EnvFile.render(in))).containsExactlyElementsOf(in);
    }

    /** Values ending in one or two backslashes, alone and combined with characters that matter to dotenv quoting. */
    private static List<EnvEntry> trailingBackslashValues() {
        List<String> prefixes = List.of("", "C:\\path\\", "with space", "a # b", "a$b", "${X}", "$$", "say \"x\"",
                "two\\nchars", "it's", "it's $x ${X} \"q\" # \\n");
        List<EnvEntry> entries = new ArrayList<>();
        for (String prefix : prefixes) {
            for (String backslashes : List.of("\\", "\\\\")) {
                entries.add(new EnvEntry("V" + entries.size(), prefix + backslashes));
            }
        }
        return entries;
    }

    @Test
    void roundTripsValuesEndingInBackslashes() {
        List<EnvEntry> in = trailingBackslashValues();
        assertThat(EnvFile.parse(EnvFile.render(in))).containsExactlyElementsOf(in);
    }

    /** Needs the compose CLI, not a daemon. */
    @Test
    void composeReadsValuesEndingInBackslashesAsRendered(@TempDir Path dir) throws IOException, InterruptedException {
        DockerSupport.assumeComposeCli();
        List<EnvEntry> in = trailingBackslashValues();
        Path envFile = Files.writeString(dir.resolve(".env"), "X=expanded\n" + EnvFile.render(in));
        StringBuilder yaml = new StringBuilder("services:\n  web:\n    image: busybox\n    environment:\n");
        in.forEach(e -> yaml.append("      ").append(e.key()).append(": ${").append(e.key()).append("}\n"));
        Path composeFile = Files.writeString(dir.resolve("compose.yaml"), yaml);

        Process process = new ProcessBuilder("docker", "compose", "-f", composeFile.toString(), "--env-file",
                envFile.toString(), "config", "--format", "json").redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();

        JsonNode environment = new ObjectMapper().readTree(output).path("services").path("web").path("environment");
        // config output writes a literal $ as $$
        assertThat(in).allSatisfy(e -> assertThat(environment.path(e.key()).asString().replace("$$", "$"))
                .isEqualTo(e.value()));
    }

    @Test
    void renderRefusesComposeAndDockerKeysCaseInsensitivelyNamingTheKeyNotTheValue() {
        for (String key : List.of("COMPOSE_ENV_FILES", "compose_profiles", "Docker_Host", "DOCKER_CONFIG")) {
            assertThatThrownBy(() -> EnvFile.render(List.of(new EnvEntry(key, "top-secret-value"))))
                    .isInstanceOfSatisfying(DeploymentException.class, e -> {
                        assertThat(e.code()).isEqualTo("INVALID_ENV");
                        assertThat(e.status().value()).isEqualTo(400);
                        assertThat(e.getMessage()).contains(key).doesNotContain("top-secret-value");
                    });
        }
    }

    @Test
    void renderAllowsKeysThatOnlyContainTheReservedWords() {
        assertThat(EnvFile.render(List.of(new EnvEntry("MY_COMPOSE_X", "1"), new EnvEntry("DOCKERISH", "2"))))
                .isEqualTo("MY_COMPOSE_X=1\nDOCKERISH=2\n");
    }

    @Test
    void requireNoReservedKeysNamesEveryReservedKeyOfFileBorneText() {
        String text = "A=1\nexport COMPOSE_ENV_FILES=/x/.env\r\ndocker_host='tcp://h'\nCOMPOSE_ENV_FILES=/y\n";
        assertThatThrownBy(() -> EnvFile.requireNoReservedKeys(text))
                .isInstanceOfSatisfying(DeploymentException.class, e -> {
                    assertThat(e.code()).isEqualTo("INVALID_ENV");
                    assertThat(e.details()).containsExactly("COMPOSE_ENV_FILES", "docker_host");
                    assertThat(e.getMessage()).doesNotContain("/x/.env").doesNotContain("tcp://h");
                });
    }

    @Test
    void requireNoReservedKeysPassesCleanOrMissingText() {
        EnvFile.requireNoReservedKeys(null);
        EnvFile.requireNoReservedKeys("A=1\n# COMPOSE_X=1\n");
    }

    @Test
    void parseAndGuardSplitOnLoneCarriageReturnToo() {
        assertThat(pairs("A=1\rB=2\n")).containsExactly("A=1", "B=2");
        assertThatThrownBy(() -> EnvFile.requireNoReservedKeys("A=1\rCOMPOSE_ENV_FILES=/x"))
                .isInstanceOfSatisfying(DeploymentException.class, e -> assertThat(e.details()).containsExactly("COMPOSE_ENV_FILES"));
    }

    @Test
    void guardRefusesTheFormsComposeDotenvMayStillAccept() {
        for (String text : List.of(
                "COMPOSE_FILE: /x",                    // YAML-style separator
                "compose_file : /x",
                "\uFEFFCOMPOSE_FILE=/x",               // BOM before the key
                "\u0085COMPOSE_FILE=/x",               // NEL before the key
                "\"COMPOSE_FILE\"=/x",                 // quoted key
                "'DOCKER_HOST'=tcp://h",
                "export COMPOSE_FILE=/x",
                "export\tDOCKER_HOST=tcp://h",
                "A=\"first\nCOMPOSE_FILE=/x\"",        // after a multi-line quoted value
                "A=1\u0085COMPOSE_FILE=/x",            // NEL as line break
                "A=1 DOCKER_HOST=x")) {
            assertThatThrownBy(() -> EnvFile.requireNoReservedKeys(text))
                    .as(text).isInstanceOf(DeploymentException.class);
        }
    }

    @Test
    void guardStillIgnoresCommentsAndNonReservedLookalikes() {
        EnvFile.requireNoReservedKeys("# COMPOSE_FILE=/x\n\uFEFF# DOCKER_HOST=x\nMY_COMPOSE_FILE=1\nexport A=1\nDOCKERISH: 2\n");
    }
}
