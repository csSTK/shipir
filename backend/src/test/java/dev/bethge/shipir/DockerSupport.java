package dev.bethge.shipir;

import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;

/**
 * Docker availability for tests that talk to the real daemon or the {@code docker} binary. Where there is no Docker
 * (the Taskpod sandbox) such tests are skipped with a JUnit assumption instead of failing; CI has Docker and runs them.
 */
public final class DockerSupport {

    private static final String DEFAULT_SOCKET = "unix:///var/run/docker.sock";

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
        } catch (java.io.IOException e) {
            ok = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ok = false;
        }
        Assumptions.assumeTrue(ok, "docker compose CLI not available");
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
