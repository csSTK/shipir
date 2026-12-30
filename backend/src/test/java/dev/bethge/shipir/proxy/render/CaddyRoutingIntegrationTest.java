package dev.bethge.shipir.proxy.render;

import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.proxy.BackendScheme;
import dev.bethge.shipir.proxy.CertMode;
import dev.bethge.shipir.proxy.ProxyRoute;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opt-in check against the pinned Caddy: a configured response header replaces the backend's own one and stays on the
 * responses Caddy generates itself. Skipped without Docker or the image locally (nothing is pulled).
 */
class CaddyRoutingIntegrationTest {

    /** The exact reference Shipir runs, read from the shipped compose file. */
    static final String IMAGE = pinnedImage();
    private static final String HOSTILE = "x\" ' # ; : % {} {env.HOME} } `tick` <b> end";

    @Test
    void configuredResponseHeadersReplaceTheBackendsAndStayOnCaddysOwnResponses() throws Exception {
        assumeTrue(imageAvailable(), IMAGE + " not available locally");
        String network = "shipir-caddy-route-" + UUID.randomUUID().toString().substring(0, 8);
        String caddy = network + "-proxy";
        String app = network + "-app";
        Path dir = Files.createTempDirectory("caddy-route-");
        try {
            Map<String, String> headers = Map.of("X-Frame-Options", "DENY", "Server", "configured",
                    "X-Hostile", HOSTILE);
            List<ProxyRoute> routes = List.of(
                    open("app.example.com", app, null, null, headers),
                    open("prefix.example.com", app, "/v1", null, headers),
                    open("auth.example.com", app, null, Map.of("alice", RenderFixtures.HASH), headers),
                    open("down.example.com", network + "-missing", null, null, headers));
            Files.writeString(dir.resolve("Caddyfile"), new CaddyConfigRenderer()
                    .render(RenderFixtures.instance(ProxyType.CADDY, null), routes, Map.of()).get(0).content());
            Files.writeString(dir.resolve("custom.caddy"), "");
            dir.toFile().setReadable(true, false);
            dir.toFile().setExecutable(true, false);
            run("docker", "network", "create", network);
            run("docker", "run", "-d", "--pull=never", "--name", app, "--network", network, IMAGE,
                    "caddy", "respond", "--listen", ":80", "--header", "X-Frame-Options: SAMEORIGIN",
                    "--header", "Server: backend", "--body", "app-backend");
            run("docker", "run", "-d", "--pull=never", "--name", caddy, "--network", network,
                    "-p", "127.0.0.1::80", "-v", dir + ":/c:ro", IMAGE,
                    "caddy", "run", "--config", "/c/Caddyfile", "--adapter", "caddyfile");
            String mapped = run("docker", "port", caddy, "80/tcp").lines().findFirst().orElseThrow();
            int port = Integer.parseInt(mapped.substring(mapped.lastIndexOf(':') + 1).trim());

            assertReplaced(get(port, "app.example.com", "/", "200"));
            assertReplaced(get(port, "prefix.example.com", "/v1/x", "200"));
            assertReplaced(get(port, "auth.example.com", "/", "401"));
            assertReplaced(get(port, "down.example.com", "/", "502"));
        } finally {
            run("docker", "rm", "-f", "-v", caddy, app);
            run("docker", "network", "rm", network);
            try (var files = Files.list(dir)) {
                for (Path f : files.toList()) {
                    Files.deleteIfExists(f);
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    private static void assertReplaced(List<String> response) {
        assertThat(values(response, "X-Frame-Options")).as(response.toString()).containsExactly("DENY");
        assertThat(values(response, "Server")).as(response.toString()).containsExactly("configured");
        assertThat(values(response, "X-Hostile")).as(response.toString()).containsExactly(HOSTILE);
    }

    private static List<String> values(List<String> response, String name) {
        String prefix = name.toLowerCase() + ":";
        return response.stream().filter(l -> l.toLowerCase().startsWith(prefix))
                .map(l -> l.substring(prefix.length()).strip()).toList();
    }

    /** Served on both schemes (no redirect) with Caddy's internal certificate. */
    private static ProxyRoute open(String hostname, String container, String path, Map<String, String> users,
                                   Map<String, String> headers) {
        return RenderFixtures.full(hostname, List.of(), container, 80, BackendScheme.HTTP, path, null,
                CertMode.INTERNAL, null, false, users, headers);
    }

    /** Status line and headers of a GET, retried while Caddy and the backend start. */
    private static List<String> get(int port, String host, String path, String status) throws Exception {
        List<String> head = new ArrayList<>();
        for (int attempt = 0; attempt < 40; attempt++) {
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                head = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1)
                        .lines().takeWhile(l -> !l.isEmpty()).toList();
                if (!head.isEmpty() && head.get(0).contains(" " + status + " ")) {
                    return head;
                }
            } catch (IOException e) {
                head = List.of(e.toString());
            }
            Thread.sleep(500);
        }
        throw new AssertionError(host + " never answered " + status + ": " + head);
    }

    private static String pinnedImage() {
        try (var in = CaddyRoutingIntegrationTest.class.getResourceAsStream("/templates/proxy/managed-caddy.yaml")) {
            Matcher m = Pattern.compile("image: (caddy:\\S+)")
                    .matcher(new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8));
            if (!m.find()) {
                throw new IllegalStateException("No Caddy image in the template");
            }
            return m.group(1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String run(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return out;
    }

    private static boolean imageAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "image", "inspect", IMAGE).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
