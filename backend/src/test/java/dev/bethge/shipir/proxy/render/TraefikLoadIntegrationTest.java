package dev.bethge.shipir.proxy.render;

import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.proxy.BackendScheme;
import dev.bethge.shipir.proxy.CertMode;
import dev.bethge.shipir.proxy.ProxyRoute;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * Opt-in checks against a real Traefik: it loads the generated dynamic config, and it routes a name covered by a
 * wildcard to its own backend. Starts the pinned image (the one in {@code managed-traefik.yaml}) on a directory with each golden {@code managed.yml} plus an empty {@code custom.yml}
 * and fails on configuration errors in its log. Skipped without Docker or the image locally (nothing is pulled).
 * ACME errors are expected (the names do not resolve to this machine) and ignored; the custom-certificate golden is
 * left out because it needs certificate files.
 */
class TraefikLoadIntegrationTest {

    private static final String IMAGE = pinnedImage();
    private static final String BACKEND_IMAGE = "caddy:2-alpine";
    private static final List<String> ERROR_MARKERS = List.of("error while building configuration", "cannot ",
            "unmarshal", "unknown ", "invalid", "does not exist", "doesn't exist", "yaml:");

    @Test
    void traefikLoadsEveryGoldenManagedFile() throws Exception {
        assumeTrue(imageAvailable(IMAGE), IMAGE + " not available locally");
        for (String name : List.of("minimal", "advanced", "internal", "wildcard-dns", "ordering", "overlap")) {
            Path dir = Files.createTempDirectory("traefik-load-");
            String container = "shipir-traefik-load-" + UUID.randomUUID().toString().substring(0, 8);
            try {
                Files.writeString(dir.resolve("managed.yml"), RenderFixtures.golden("traefik/" + name + ".yml"));
                Files.writeString(dir.resolve("custom.yml"), "");
                makeReadable(dir);
                run("docker", "run", "-d", "--pull=never", "--name", container, "-v", dir + ":/etc/shipir-proxy:ro", IMAGE,
                        "--log.level=DEBUG",
                        "--entrypoints.web.address=:80", "--entrypoints.websecure.address=:443",
                        "--entrypoints.custom.address=:8443",
                        "--providers.file.directory=/etc/shipir-proxy", "--providers.file.watch=true",
                        "--certificatesresolvers.letsencrypt-http.acme.email=ops@example.com",
                        "--certificatesresolvers.letsencrypt-http.acme.storage=/tmp/acme-http.json",
                        "--certificatesresolvers.letsencrypt-http.acme.tlschallenge=true",
                        "--certificatesresolvers.letsencrypt-dns.acme.email=ops@example.com",
                        "--certificatesresolvers.letsencrypt-dns.acme.storage=/tmp/acme-dns.json",
                        "--certificatesresolvers.letsencrypt-dns.acme.dnschallenge=true",
                        "--certificatesresolvers.letsencrypt-dns.acme.dnschallenge.provider=manual");
                Thread.sleep(6000);
                String logs = run("docker", "logs", container);
                List<String> bad = logs.lines()
                        .filter(l -> l.toLowerCase().contains("level=error") || l.contains(" ERR "))
                        .filter(l -> !l.toLowerCase().contains("acme"))
                        .filter(l -> ERROR_MARKERS.stream().anyMatch(m -> l.toLowerCase().contains(m)))
                        .toList();
                assertThat(bad).as(name + " log").isEmpty();
            } finally {
                run("docker", "rm", "-f", container);
                delete(dir);
            }
        }
    }

    @Test
    void aHostCoveredByAWildcardReachesItsOwnBackend() throws Exception {
        assumeTrue(imageAvailable(IMAGE) && imageAvailable(BACKEND_IMAGE), "images not available locally");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String network = "shipir-traefik-route-" + suffix;
        String traefik = network + "-proxy";
        String app = network + "-app";
        String wild = network + "-wild";
        Path dir = Files.createTempDirectory("traefik-route-");
        try {
            List<ProxyRoute> routes = List.of(open("*.example.com", wild), open("app.example.com", app));
            Files.writeString(dir.resolve("managed.yml"), new TraefikConfigRenderer()
                    .render(RenderFixtures.instance(ProxyType.TRAEFIK, null), routes, Map.of()).get(0).content());
            makeReadable(dir);
            run("docker", "network", "create", network);
            run("docker", "run", "-d", "--pull=never", "--name", app, "--network", network, BACKEND_IMAGE,
                    "caddy", "respond", "--listen", ":80", "--body", "app-backend");
            run("docker", "run", "-d", "--pull=never", "--name", wild, "--network", network, BACKEND_IMAGE,
                    "caddy", "respond", "--listen", ":80", "--body", "wildcard-backend");
            run("docker", "run", "-d", "--pull=never", "--name", traefik, "--network", network,
                    "-v", dir + ":/etc/shipir-proxy:ro", IMAGE,
                    "--entrypoints.web.address=:80", "--entrypoints.websecure.address=:443",
                    "--providers.file.directory=/etc/shipir-proxy");

            for (String base : List.of("http://127.0.0.1/", "https://127.0.0.1/")) {
                assertThat(fetch(traefik, base, "app.example.com")).as(base).isEqualTo("app-backend");
                assertThat(fetch(traefik, base, "other.example.com")).as(base).isEqualTo("wildcard-backend");
            }
        } finally {
            run("docker", "rm", "-f", "-v", traefik, app, wild);
            run("docker", "network", "rm", network);
            delete(dir);
        }
    }

    /** Served on both entrypoints (no redirect) with Traefik's default certificate. */
    private static ProxyRoute open(String hostname, String container) {
        return RenderFixtures.full(hostname, List.of(), container, 80, BackendScheme.HTTP, null, null,
                CertMode.INTERNAL, null, false, null, null);
    }

    /** Body of a GET from inside the Traefik container, retried while Traefik and the backends start. */
    private static String fetch(String traefik, String url, String host) throws Exception {
        String body = "";
        for (int attempt = 0; attempt < 40; attempt++) {
            body = run("docker", "exec", traefik, "wget", "-q", "-O", "-", "-T", "5", "--no-check-certificate",
                    "--header", "Host: " + host, url);
            if (body.endsWith("-backend")) {
                break;
            }
            Thread.sleep(500);
        }
        return body;
    }

    private static void makeReadable(Path dir) throws IOException {
        dir.toFile().setReadable(true, false);
        dir.toFile().setExecutable(true, false);
        try (var files = Files.list(dir)) {
            files.forEach(f -> f.toFile().setReadable(true, false));
        }
    }

    private static void delete(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            for (Path f : files.toList()) {
                Files.deleteIfExists(f);
            }
        }
        Files.deleteIfExists(dir);
    }

    private static String pinnedImage() {
        try (var in = TraefikLoadIntegrationTest.class.getResourceAsStream("/templates/proxy/managed-traefik.yaml")) {
            Matcher m = Pattern.compile("image: (traefik:\\S+)")
                    .matcher(new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8));
            if (!m.find()) {
                throw new IllegalStateException("No Traefik image in the template");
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

    private static boolean imageAvailable(String image) {
        try {
            Process p = new ProcessBuilder("docker", "image", "inspect", image).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
