package dev.bethge.shipir.compose.execution;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.compose.DeploymentProperties;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.docker.DockerEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * shipr-miho.8: reproduces with the real {@code docker compose} CLI (needs the binary, not a daemon; skipped without it)
 * whether {@code COMPOSE_ENV_FILES} in a deployment's {@code .env} makes {@code ${VAR}} resolve from a file outside the
 * deployment, then proves the hardening. The raw run only reports (its outcome depends on the compose version); the
 * assertions are on what Shipir does.
 */
class ComposeEnvFilesRealDockerTest {

    private static final String YAML = "services:\n  web:\n    image: busybox\n    environment:\n      LEAK: ${SECRET:-unset}\n";

    @TempDir
    Path tmp;

    private String rawConfig(Path dir) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("docker", "compose", "--project-directory", dir.toString(),
                "-f", dir.resolve("compose.yaml").toString(), "config").directory(dir.toFile())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return out;
    }

    @Test
    void composeEnvFilesInDotEnvIsRefusedBeforeComposeRunsAndNothingOutsideIsInterpolated() throws Exception {
        DockerSupport.assumeComposeCli();
        Path other = Files.writeString(tmp.resolve("other.env"), "SECRET=leaked-value\n");
        var files = new ComposeFileRepository(new DeploymentProperties(tmp.resolve("deployments")));
        UUID hostId = UUID.randomUUID();
        files.write(hostId, "web", YAML, "COMPOSE_ENV_FILES=" + other + "\n");
        Path dir = files.deploymentDir(hostId, "web");

        // reproduction: what plain compose does with the poisoned .env (reported in the assertion message of the control below)
        String raw = rawConfig(dir);
        System.out.println("shipr-miho.8 reproduction, plain `docker compose config` with COMPOSE_ENV_FILES in .env resolves "
                + "SECRET from the outside file: " + raw.contains("leaked-value"));

        var service = new ComposeExecutionService(files, new ComposeProperties(Duration.ofMinutes(1), List.of()), List::of);
        var endpoint = new DockerEndpoint.Local(DockerSupport.socket());
        List<String> lines = new ArrayList<>();
        assertThatThrownBy(() -> service.execute(hostId, "web", ComposeCommand.CONFIG_JSON, endpoint, lines::add))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("COMPOSE_ENV_FILES")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("other.env"));
        assertThat(lines).isEmpty();

        // the YAML-style colon form is whatever compose's dotenv reader may accept, so the guard refuses it as well
        files.write(hostId, "web", YAML, "COMPOSE_ENV_FILES: " + other + "\n");
        assertThatThrownBy(() -> service.execute(hostId, "web", ComposeCommand.CONFIG_JSON, endpoint, lines::add))
                .isInstanceOf(DeploymentException.class);
        assertThat(lines).isEmpty();

        // with the key removed, the explicit --env-file is the only env source and the outside file stays unread
        files.write(hostId, "web", YAML, "OTHER=1\n");
        ComposeProcessResult clean = service.execute(hostId, "web", ComposeCommand.CONFIG_JSON, endpoint, lines::add);
        assertThat(clean.exitCode()).as(String.join("\n", lines)).isZero();
        assertThat(String.join("\n", lines)).contains("unset").doesNotContain("leaked-value");
    }
}
