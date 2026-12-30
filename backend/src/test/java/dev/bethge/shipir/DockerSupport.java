package dev.bethge.shipir;

import java.io.IOException;
import java.lang.module.ModuleDescriptor.Version;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;

/**
 * Docker availability for tests that talk to the real daemon or the {@code docker} binary. Where there is no Docker
 * (the Taskpod sandbox) such tests are skipped with a JUnit assumption instead of failing; CI has Docker and runs them.
 */
public final class DockerSupport {

    private static final String DEFAULT_SOCKET = "unix:///var/run/docker.sock";

    /**
     * The Compose version the Compose file checks are verified against. The backend image and CI use exactly this one
     * ({@code scripts/ci/check-compose-version.sh}); change it only after verifying the checks against the new version.
     */
    public static final String VERIFIED_COMPOSE_VERSION = "5.8.1";

    private static final Pattern VERSION = Pattern.compile("v?(\\d+\\.\\d+\\.\\d+).*");

    private DockerSupport() {
    }

    /** True if a Docker daemon is reachable (Testcontainers' discovery, which is cached after the first call). */
    public static boolean available() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Skips the current test unless the {@code docker compose} CLI runs (it needs the binary, not a daemon). */
    public static void assumeComposeCli() {
        boolean ok;
        try {
            Process p = new ProcessBuilder("docker", "compose", "version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            ok = p.waitFor() == 0;
        } catch (IOException e) {
            ok = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ok = false;
        }
        Assumptions.assumeTrue(ok, "docker compose CLI not available");
    }

    /**
     * Skips the current test unless the {@code docker compose} CLI reports at least {@code version} (major.minor.patch).
     * Decided by the reported version only, never by whether the command under test works.
     */
    public static void assumeComposeAtLeast(String version, String why) {
        String found = stdoutOf(List.of("docker", "compose", "version", "--short"));
        Assumptions.assumeTrue(atLeast(found, version),
                "docker compose " + version + " or newer needed, found " + found + ": " + why);
    }

    /** The command's stripped standard output, without stderr (warnings); "unknown" if it cannot be run. */
    static String stdoutOf(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            p.waitFor();
            return out;
        } catch (IOException e) {
            return "unknown";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "unknown";
        }
    }

    /** True if {@code found} starts with a major.minor.patch (optionally "v") that is at least {@code required}. */
    static boolean atLeast(String found, String required) {
        Matcher m = VERSION.matcher(found);
        return m.matches() && Version.parse(m.group(1)).compareTo(Version.parse(required)) >= 0;
    }

    /** Skips the current test or class setup unless a Docker daemon is reachable. */
    public static void assumeAvailable() {
        Assumptions.assumeTrue(available(), "No Docker daemon available");
    }

    /**
     * The daemon's socket for {@code shipir.docker.local-socket}. Without Docker a default path is returned so the
     * Spring context still starts for tests that never use the daemon; tests that do must call {@link #assumeAvailable()}.
     */
    public static String socket() {
        return available() ? "unix://" + DockerClientFactory.instance().getRemoteDockerUnixSocketPath() : DEFAULT_SOCKET;
    }
}
