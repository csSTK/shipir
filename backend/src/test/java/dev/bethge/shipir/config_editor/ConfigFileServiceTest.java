package dev.bethge.shipir.config_editor;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shipir's temporary image-rollback override {@code compose.rollback.yaml} is not hashed into the deploy fingerprint, so
 * the config editor must never let a user read, write, delete or restore it or list it (shipr-miho.4).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration.class)
class ConfigFileServiceTest {

    private static final String PASSWORD = "A-test-Passw0rd-for-config-files!";
    private static final String YAML = "services:\n  web:\n    image: nginx\n";
    private static final String ROLLBACK = "services:\n  web:\n    image: evil\n    privileged: true\n";
    private static final Path BASE_DIR = createBaseDir();

    private static Path createBaseDir() {
        try {
            return Files.createTempDirectory("shipir-config-service-test-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void baseDir(DynamicPropertyRegistry registry) {
        registry.add("shipir.stacks.base-dir", BASE_DIR::toString);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired ComposeFileRepository files;
    @MockitoBean ComposeExecutionService execution;

    UUID hostId;
    String deploymentId;
    Path dir;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM deployments");
        jdbc.update("DELETE FROM docker_hosts");
        for (Role role : Role.values()) {
            String name = role.name().toLowerCase();
            User u = users.findByUsername(name).orElseGet(() -> new User(name, "x", role));
            u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
            users.save(u);
        }
        jdbc.update("INSERT INTO docker_hosts (name, connection_type, owner_user_id) "
                + "SELECT 'Config host', 'LOCAL', id FROM users WHERE username = 'admin'");
        hostId = jdbc.queryForObject("SELECT id FROM docker_hosts", UUID.class);
        jdbc.update("INSERT INTO permissions (user_id, host_id, level) SELECT id, ?, 'OPERATE' FROM users WHERE username = 'operator'",
                hostId);
        doReturn(new ComposeProcessResult(0, false, List.of())).when(execution).execute(any(), any(), any(), any(), any());
        doReturn(new ComposeProcessResult(0, false, List.of())).when(execution).execute(any(), any(), any(), any(), any(), any());
        doReturn(new ComposeProcessResult(0, false, List.of())).when(execution)
                .execute(any(), any(), any(), any(), any(), any(), any(), any());
        Login admin = login("admin");
        String body = mvc.perform(admin.write(post("/api/hosts/" + hostId + "/managed-deployments"))
                        .contentType(APPLICATION_JSON)
                        .content("{\"name\":\"web\",\"yaml\":\"" + YAML.replace("\n", "\\n") + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        deploymentId = JsonPath.read(body, "$.id");
        dir = files.deploymentDir(hostId, "web");
        Files.writeString(dir.resolve(ComposeFileRepository.ROLLBACK_OVERRIDE_FILE), ROLLBACK);
    }

    record Login(MockHttpSession session, Cookie csrf) {
        MockHttpServletRequestBuilder write(MockHttpServletRequestBuilder b) {
            return b.session(session).cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue());
        }
    }

    Login login(String username) throws Exception {
        Cookie anon = mvc.perform(get("/api/auth/me")).andReturn().getResponse().getCookie("XSRF-TOKEN");
        MvcResult r = mvc.perform(post("/api/auth/login").cookie(anon).header("X-XSRF-TOKEN", anon.getValue())
                .contentType(APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, PASSWORD))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return new Login((MockHttpSession) r.getRequest().getSession(false), anon);
    }

    String url() {
        return "/api/hosts/" + hostId + "/managed-deployments/" + deploymentId + "/files";
    }

    @ParameterizedTest
    @ValueSource(strings = {"compose.rollback.yaml", "Compose.Rollback.YAML", "./compose.rollback.yaml"})
    void readIsRefused(String path) throws Exception {
        mvc.perform(get(url()).session(login("operator").session()).param("path", path))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EXCLUDED_PATH"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"compose.rollback.yaml", "Compose.Rollback.YAML", "./compose.rollback.yaml"})
    void writeIsRefusedAndLeavesTheFileUntouched(String path) throws Exception {
        mvc.perform(login("operator").write(put(url())).param("path", path).contentType(APPLICATION_JSON)
                        .content("{\"content\":\"services: {}\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EXCLUDED_PATH"));
        assertThat(Files.readString(dir.resolve(ComposeFileRepository.ROLLBACK_OVERRIDE_FILE))).isEqualTo(ROLLBACK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"compose.rollback.yaml", "Compose.Rollback.YAML", "./compose.rollback.yaml"})
    void deleteIsRefusedAndLeavesTheFileInPlace(String path) throws Exception {
        mvc.perform(login("operator").write(delete(url())).param("path", path))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EXCLUDED_PATH"));
        assertThat(dir.resolve(ComposeFileRepository.ROLLBACK_OVERRIDE_FILE)).exists();
    }

    @ParameterizedTest
    @ValueSource(strings = {"compose.rollback.yaml", "Compose.Rollback.YAML", "./compose.rollback.yaml"})
    void restoreIsRefused(String path) throws Exception {
        mvc.perform(login("operator").write(post(url() + "/restore")).param("path", path).contentType(APPLICATION_JSON)
                        .content("{\"backupId\":\"20260101T000000Z\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EXCLUDED_PATH"));
        assertThat(Files.readString(dir.resolve(ComposeFileRepository.ROLLBACK_OVERRIDE_FILE))).isEqualTo(ROLLBACK);
    }

    @Test
    void treeDoesNotListTheRollbackOverride() throws Exception {
        Login operator = login("operator");
        mvc.perform(operator.write(put(url())).param("path", "app.conf").contentType(APPLICATION_JSON)
                .content("{\"content\":\"a=1\"}")).andExpect(status().isOk());
        String json = mvc.perform(get(url()).session(operator.session())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<String> paths = JsonPath.read(json, "$[*].path");
        assertThat(paths).containsExactly("app.conf");
    }

    @Test
    void nestedFileWithTheSameNameStaysEditable() throws Exception {
        Login operator = login("operator");
        mvc.perform(operator.write(put(url())).param("path", "sub/compose.rollback.yaml").contentType(APPLICATION_JSON)
                .content("{\"content\":\"a: 1\"}")).andExpect(status().isOk());
    }
}
