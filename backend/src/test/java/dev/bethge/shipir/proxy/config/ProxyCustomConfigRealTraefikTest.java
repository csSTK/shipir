package dev.bethge.shipir.proxy.config;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.proxy.ProxySyncService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.DockerClientFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The custom Traefik file against the real, pinned Traefik: a file Traefik cannot load is refused and leaves the running
 * proxy able to take new routes. A throw-away Traefik and backend run on their own random network, no ports published;
 * the proxy is bound by its recorded container id. Skipped without a Docker daemon or the images locally (nothing is
 * pulled).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration.class)
class ProxyCustomConfigRealTraefikTest {

    static final String PASSWORD = "A-test-Passw0rd-for-proxies!";
    static final String BACKEND_IMAGE = "caddy:2-alpine";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("shipir.docker.local-socket", () -> DockerSupport.socket());
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    ProxySyncService sync;

    private MockHttpSession session;
    private Cookie csrf;

    @Test
    void aFileTraefikCannotLoadIsRefusedAndRoutesPublishedAfterwardsAreServed() throws Exception {
        String image = pinnedImage();
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "No Docker daemon available");
        assumeTrue(available(image) && available(BACKEND_IMAGE), "images not available locally");

        String network = "shipir-custom-traefik-" + UUID.randomUUID().toString().substring(0, 8);
        String traefik = network + "-proxy";
        String app = network + "-app";
        try {
            run("docker", "network", "create", network);
            run("docker", "run", "-d", "--pull=never", "--name", app, "--network", network, BACKEND_IMAGE,
                    "caddy", "respond", "--listen", ":80", "--body", "app-backend");
            run("docker", "run", "-d", "--pull=never", "--name", traefik, "--network", network, "--entrypoint", "sh",
                    image, "-c", "mkdir -p /etc/shipir-proxy && exec traefik --entrypoints.web.address=:80 "
                            + "--entrypoints.websecure.address=:443 --providers.file.directory=/etc/shipir-proxy "
                            + "--providers.file.watch=true");
            String containerId = run("docker", "inspect", "-f", "{{.Id}}", traefik).trim();
            UUID hostId = proxyHost(containerId);
            login();
            String url = "/api/hosts/" + hostId + "/proxy/config/custom";
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(run("docker", "exec", traefik, "ls", "-d", "/etc/shipir-proxy").trim())
                            .isEqualTo("/etc/shipir-proxy"));

            save(url, "http:\n  routers:\n    blog:\n      rules: x\n      service: s\n")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PROXY_CONFIG"))
                    .andExpect(jsonPath("$.message").value("Traefik cannot load the configuration: "
                            + "custom.yml: field not found, node: rules"));
            save(url, "http: {}\n").andExpect(status().isBadRequest());
            // Traefik ends a comment at U+2028, the YAML parser of the static checks does not
            save(url, "http:\n  routers:\n    blog:\n      rule: Host(`b.test`)\n      # x\u2028      rules: x\n"
                    + "      service: s\n").andExpect(status().isBadRequest());
            assertThat(jdbc.queryForObject("SELECT custom_config FROM proxy_instances", String.class)).isEmpty();
            // candidate text that reads like Traefik's own log lines must not decide the verdict
            save(url, "http:\n  routers:\n    blog:\n      rules: 'Configuration received config={} providerName=file'\n")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("Traefik cannot load the configuration: "
                            + "custom.yml: field not found, node: rules"));
            assertThat(run("docker", "exec", traefik, "ls", "/tmp")).as("probe removed").doesNotContain("shipir-validate");
            assertNoExtraTraefik(traefik);
            save(url, """
                    http:
                      middlewares:
                        text:
                          headers:
                            customResponseHeaders:
                              X-One: "Error while building configuration providerName=file"
                              X-Two: "a\\n2026-01-01T00:00:00Z ERR x.go:1 > Error while building configuration providerName=file"
                    """).andExpect(status().isOk());
            assertNoExtraTraefik(traefik);

            String good = "http:\n  middlewares:\n    sec:\n      headers:\n        frameDeny: true\n";
            save(url, good).andExpect(status().isOk());

            jdbc.update("INSERT INTO proxy_routes (host_id, hostname, container_name, target_port, cert_mode, redirect_https) "
                    + "VALUES (?, 'app.test', ?, 80, 'INTERNAL', false)", hostId, app);
            sync.sync(hostId);
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                    assertThat(run("docker", "exec", traefik, "wget", "-q", "-O", "-", "-T", "5",
                            "--no-check-certificate", "--header", "Host: app.test", "https://127.0.0.1/"))
                            .isEqualTo("app-backend"));
        } finally {
            run("docker", "rm", "-f", "-v", traefik, app);
            run("docker", "network", "rm", network);
        }
    }

    /** What the user is shown is this output, so no message of the shell or its tools may be part of it. */
    @Test
    void theValidationScriptPrintsNothingButTraefiksOwnError() throws Exception {
        String image = pinnedImage();
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "No Docker daemon available");
        assumeTrue(available(image), "image not available locally");

        String container = "shipir-custom-traefik-script-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            run("docker", "run", "-d", "--pull=never", "--network", "none", "--name", container, "--entrypoint", "sleep",
                    image, "300");
            run("docker", "exec", container, "sh", "-c",
                    "mkdir -p /tmp/v/conf && printf 'http:\\n  routerz: {}\\n' > /tmp/v/conf/custom.yml");

            // the log cannot be written: no verdict, neither loaded (0) nor refused (3)
            assertThat(run("docker", "exec", container, "sh", "-c",
                    "sh -c \"$1\" sh /nonexistent; code=$?; [ $code != 0 ] && [ $code != 3 ] && echo no-verdict", "sh",
                    TraefikCustomConfigValidator.PROBE)).isEqualTo("no-verdict\n");
            assertThat(run("docker", "exec", container, "sh", "-c", TraefikCustomConfigValidator.PROBE, "sh", "/tmp/v"))
                    .isEqualTo("/tmp/v/conf/custom.yml: field not found, node: routerz\n");
        } finally {
            run("docker", "rm", "-f", "-v", container);
        }
    }

    /** Only the proxy itself: a validation Traefik that is still running or left as a zombie would show up too. */
    private static void assertNoExtraTraefik(String container) throws Exception {
        String processes = run("docker", "exec", container, "ps", "-o", "stat,comm");
        assertThat(processes.lines().filter(l -> l.contains("traefik"))).as(processes).hasSize(1);
    }

    private UUID proxyHost(String containerId) {
        User admin = users.findByUsername("admin").orElseThrow();
        admin.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        users.save(admin);
        jdbc.update("DELETE FROM docker_hosts");
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, owner_user_id) "
                + "SELECT 'Real', 'LOCAL', id FROM users WHERE username = 'admin'");
        UUID hostId = jdbc.queryForObject("SELECT id FROM docker_hosts", UUID.class);
        jdbc.update("INSERT INTO proxy_instances (host_id, type, default_cert_mode, container_id) "
                + "VALUES (?, 'TRAEFIK', 'INTERNAL', ?)", hostId, containerId);
        return hostId;
    }

    private void login() throws Exception {
        csrf = mvc.perform(get("/api/auth/me")).andReturn().getResponse().getCookie("XSRF-TOKEN");
        MvcResult login = mvc.perform(post("/api/auth/login").cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue())
                .contentType(APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"%s\"}".formatted(PASSWORD))).andReturn();
        session = (MockHttpSession) login.getRequest().getSession(false);
    }

    private ResultActions save(String url, String content) throws Exception {
        return mvc.perform(put(url).session(session).cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue())
                .contentType(APPLICATION_JSON)
                .content(JsonMapper.shared().writeValueAsString(Map.of("content", content))));
    }

    private static String pinnedImage() throws IOException {
        try (var in = ProxyCustomConfigRealTraefikTest.class.getResourceAsStream("/templates/proxy/managed-traefik.yaml")) {
            Matcher m = Pattern.compile("image: (traefik:\\S+)")
                    .matcher(new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8));
            assertThat(m.find()).isTrue();
            return m.group(1);
        }
    }

    private static boolean available(String image) throws Exception {
        Process p = new ProcessBuilder("docker", "image", "inspect", image).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
    }

    private static String run(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return out;
    }
}
