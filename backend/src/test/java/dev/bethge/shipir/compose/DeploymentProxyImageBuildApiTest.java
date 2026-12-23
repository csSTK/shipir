package dev.bethge.shipir.compose;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A Compose build may not store its result under an image reference the managed proxy runs, unless the user is ADMIN. */
class DeploymentProxyImageBuildApiTest extends DeploymentTestBase {

    @AfterEach
    void removeProxyFiles() {
        files.delete(hostId, "shipir-proxy");
    }

    private void installProxy(String image) {
        jdbc.update("INSERT INTO deployments (name, host_id, compose_file_path, created_by, system_managed) "
                + "SELECT 'shipir-proxy', ?, 'x', id, TRUE FROM users WHERE username = 'admin'", hostId);
        files.write(hostId, "shipir-proxy", "services:\n  proxy:\n    image: " + image + "\n", "");
    }

    private org.springframework.test.web.servlet.ResultActions create(String who, String service) throws Exception {
        String yaml = "services:\n  x:\n    " + service + "\n";
        return mvc.perform(login(who).write(post(url()).contentType(APPLICATION_JSON)
                .content(JsonMapper.builder().build().writeValueAsString(Map.of("name", "built", "yaml", yaml)))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "false|build: {}\\nimage: traefik:v3.5.3",
            "false|build: {}\\nimage: docker.io/library/traefik:v3.5.3",
            "false|build: {}\\nimage: caddy:2.10.2-alpine",
            "false|build: {tags: ['traefik:v3.5.3']}\\nimage: mine:1",
            "false|build: {tags: ['index.docker.io/library/caddy:2.10.2-alpine']}",
            "true|build: {}\\nimage: traefik:v3.5.3",
            "true|build: {tags: ['caddy:2.10.2-alpine']}"})
    void operatorCannotBuildOverAProxyImage(boolean proxyInstalled, String service) throws Exception {
        if (proxyInstalled) {
            installProxy("traefik:v3.5.3");
        }
        create("operator", service.replace("\\n", "\n    "))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    @Test
    void operatorCannotBuildOverTheImageOfTheStoredProxyComposeFile() throws Exception {
        installProxy("reg.example/own/proxy:7");
        create("operator", "build: {}\n    image: reg.example/own/proxy:7")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    @Test
    void operatorIsRefusedWhenTheStoredProxyImageCannotBeResolved() throws Exception {
        installProxy("${UNKNOWN_IMG}");
        create("operator", "build: {}\n    image: mine:1")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_REQUIRED"));
    }

    @Test
    void adminMayBuildOverAProxyImage() throws Exception {
        create("admin", "build: {}\n    image: traefik:v3.5.3").andExpect(status().isCreated());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "image: traefik:v3.5.3",
            "build: {}\\nimage: mine:1",
            "build: {tags: ['myorg/traefik:v3.5.3']}\\nimage: traefik:v9"})
    void operatorMayUseTheGenuineImageAndBuildUnderOtherNames(String service) throws Exception {
        installProxy("traefik:v3.5.3");
        create("operator", service.replace("\\n", "\n    ")).andExpect(status().isCreated());
    }
}
