package dev.bethge.shipir.docker.dto;

/**
 * Outcome of a one-shot container. {@code stdout} holds at most the requested number of bytes
 * ({@code stdoutTruncated} says more was produced); {@code stderrTail} only the last bytes of stderr.
 * When {@code timedOut} the container was killed and {@code exitCode} is whatever the kill left behind.
 */
public record OneShotResult(int exitCode, String stdout, boolean stdoutTruncated, boolean timedOut, String stderrTail) {
}
