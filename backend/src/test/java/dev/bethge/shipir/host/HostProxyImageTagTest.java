package dev.bethge.shipir.host;

import dev.bethge.shipir.SetupGateFixture;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.streaming.ComposeOutputStreamService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.UUID;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A non-ADMIN may not put a local image under the managed proxy's image reference: the next proxy deploy would run it. */
class HostProxyImageTagTest extends HostApiTestBase {

    @MockitoBean ImageService images;
    @MockitoBean ComposeOutputStreamService streams;
    @Autowired ComposeFileRepository composeFiles;

    private UUID hostId;

    @BeforeEach
    void setUp() {
        SetupGateFixture.resetWithAdminHost(jdbc, "local");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts WHERE name = 'local'", UUID.class);
        when(streams.start(any())).thenReturn((Consumer<String>) line -> { });
    }

    @AfterEach
    void cleanUp() {
        composeFiles.delete(hostId, "shipir-proxy");
    }

    private void installProxy(String image) {
        jdbc.update("INSERT INTO deployments (name, host_id, compose_file_path, created_by, system_managed) "
                + "SELECT 'shipir-proxy', ?, 'x', id, TRUE FROM users WHERE username = 'admin'", hostId);
        composeFiles.write(hostId, "shipir-proxy", "services:\n  proxy:\n    image: " + image + "\n", "");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder tag(String repo, String tag) {
        return post("/api/hosts/{h}/images/{i}/tag", hostId, "sha256:abc123").contentType("application/json")
                .content("{\"repository\":\"%s\",\"tag\":\"%s\"}".formatted(repo, tag));
    }

    private void assertRefused(String repo, String tag) throws Exception {
        mvc.perform(login("operator").write(tag(repo, tag)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        verify(images, never()).tag(any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"traefik,v3.5.3", "library/traefik,v3.5.3", "docker.io/traefik,v3.5.3", "docker.io/library/traefik,v3.5.3",
            "index.docker.io/library/traefik,v3.5.3", "Docker.IO/library/traefik,v3.5.3", "caddy,2.10.2-alpine",
            "docker.io/library/caddy,2.10.2-alpine"})
    void operatorCanNotTagTheTemplateImageBeforeAnyProxyExists(String repo, String tag) throws Exception {
        assertRefused(repo, tag);
    }

    @ParameterizedTest
    @CsvSource({"traefik,v3.5.3", "caddy,2.10.2-alpine"})
    void operatorCanNotTagTheTemplateImageWithAProxyInstalled(String repo, String tag) throws Exception {
        installProxy("traefik:v3.5.3");
        assertRefused(repo, tag);
    }

    @ParameterizedTest
    @CsvSource({"reg.example/own/proxy, reg.example/own/proxy,latest",
            "docker.io/library/custom:2, custom,2",
            "custom:2@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, custom,2",
            "my__proxy:1, my__proxy,1"})
    void operatorCanNotTagTheStoredComposeImage(String stored, String repo, String tag) throws Exception {
        installProxy(stored);
        assertRefused(repo, tag);
    }

    /** Docker Hub shorthands expand for every path separator Docker accepts, in both directions. */
    @ParameterizedTest
    @CsvSource({"my__proxy:1, docker.io/library/my__proxy,1", "docker.io/library/my__proxy:1, my__proxy,1",
            "org/caddy--dns:2, docker.io/org/caddy--dns,2", "docker.io/org/caddy--dns:2, org/caddy--dns,2",
            "caddy---dns:2, index.docker.io/library/caddy---dns,2", "docker.io/library/caddy---dns:2, caddy---dns,2"})
    void operatorCanNotTagAnotherSpellingOfAStoredImage(String stored, String repo, String tag) throws Exception {
        installProxy(stored);
        assertRefused(repo, tag);
    }

    @Test
    void aTargetReferenceThatCannotBeParsedIsRefused() throws Exception {
        assertRefused("reg..example/app", "v1");
    }

    @Test
    void aStoredReferenceThatCannotBeParsedFailsClosed() throws Exception {
        installProxy("reg..example/proxy:1");
        mvc.perform(login("operator").write(tag("app", "v1")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROXY_IMAGE_UNRESOLVED"));
        verify(images, never()).tag(any(), any(), any(), any(), any());
    }

    /** No tag can take a digest-pinned reference, so it does not block tagging. */
    @Test
    void aStoredDigestOnlyReferenceDoesNotBlockUnrelatedTags() throws Exception {
        installProxy("traefik@sha256:" + "a".repeat(64));
        mvc.perform(login("operator").write(tag("app", "v1"))).andExpect(status().isNoContent());
    }

    @Test
    void anUnresolvedStoredImageReferenceFailsClosed() throws Exception {
        installProxy("${UNKNOWN_IMG}");
        mvc.perform(login("operator").write(tag("app", "v1")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROXY_IMAGE_UNRESOLVED"));
        verify(images, never()).tag(any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"myorg/app,v2", "traefik,v3.5.4", "ghcr.io/library/traefik,v3.5.3", "myorg/traefik,v3.5.3"})
    void operatorStillTagsUnrelatedReferences(String repo, String tag) throws Exception {
        mvc.perform(login("operator").write(tag(repo, tag))).andExpect(status().isNoContent());
        verify(images).tag(any(), any(), eq("sha256:abc123"), eq(repo), eq(tag));
    }

    @Test
    void adminMayTagTheProxyReference() throws Exception {
        installProxy("traefik:v3.5.3");
        mvc.perform(login("admin").write(tag("traefik", "v3.5.3"))).andExpect(status().isNoContent());
        verify(images).tag(any(), any(), eq("sha256:abc123"), eq("traefik"), eq("v3.5.3"));
    }

    @Test
    void operatorStillPullsTheGenuineProxyImage() throws Exception {
        mvc.perform(login("operator").write(post("/api/hosts/{h}/images/pull", hostId).contentType("application/json")
                .content("{\"reference\":\"traefik:v3.5.3\"}"))).andExpect(status().is2xxSuccessful());
        verify(images, timeout(5000)).pull(any(), any(), eq("traefik:v3.5.3"), any(), any());
    }

    @Test
    void operatorCanNotBuildOverTheProxyReference() throws Exception {
        mvc.perform(login("operator").write(post("/api/hosts/{h}/images/build", hostId)
                .param("tag", "traefik:v3.5.3"))).andExpect(status().isForbidden());
        verify(images, never()).build(any(), any(), any(), any(), any(), any());
    }
}
