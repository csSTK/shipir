package dev.bethge.shipir.auth;

import dev.bethge.shipir.PostgresTestConfiguration;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** With only the default no-op sender nobody can receive a code, so the endpoints must not work. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfiguration.class)
class PasswordResetUnavailableTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private UserRepository users;
    @Autowired
    private PasswordEncoder encoder;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PasswordResetService service;

    private String username;
    private Cookie csrf;

    @BeforeEach
    void setUp() throws Exception {
        username = "user-" + UUID.randomUUID().toString().substring(0, 8);
        users.save(new User(username, encoder.encode("Old-Passw0rd-for-tests!"), Role.OPERATOR));
        csrf = mvc.perform(get("/api/auth/me")).andReturn().getResponse().getCookie("XSRF-TOKEN");
    }

    private int postJson(String path, String json) throws Exception {
        return mvc.perform(post(path).cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue())
                .contentType(APPLICATION_JSON).content(json)).andReturn().getResponse().getStatus();
    }

    private int storedCodes() {
        return jdbc.queryForObject("SELECT count(*) FROM password_reset_codes c JOIN users u ON u.id = c.user_id "
                + "WHERE u.username = ?", Integer.class, username);
    }

    @Test
    void requestAnswers404AndStoresNothing() throws Exception {
        assertThat(postJson("/api/auth/password-reset/request", "{\"username\":\"%s\"}".formatted(username)))
                .isEqualTo(404);
        assertThat(storedCodes()).isZero();
    }

    @Test
    void confirmAnswers404AndNeverChangesThePassword() throws Exception {
        String hash = users.findByUsername(username).orElseThrow().getPasswordHash();

        assertThat(postJson("/api/auth/password-reset/confirm",
                "{\"username\":\"%s\",\"code\":\"123456\",\"newPassword\":\"A-brand-new-Passw0rd!\"}"
                        .formatted(username))).isEqualTo(404);
        assertThat(users.findByUsername(username).orElseThrow().getPasswordHash()).isEqualTo(hash);
    }

    @Test
    void unavailableEndpointsDoNotTouchTheThrottle() throws Exception {
        // more than the 5 admitted attempts: still 404, never 429
        for (int i = 0; i < 8; i++) {
            assertThat(postJson("/api/auth/password-reset/request", "{\"username\":\"%s\"}".formatted(username)))
                    .isEqualTo(404);
        }
    }

    @Test
    void serviceStoresNothingWithoutADeliveringSender() {
        service.requestReset(username);

        assertThat(storedCodes()).isZero();
    }

    @Test
    void availabilityIsFalseAndPublicWithoutASession() throws Exception {
        mvc.perform(get("/api/auth/password-reset"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"available\":false}", true));
    }
}
