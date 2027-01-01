package dev.bethge.shipir.backup;

import dev.bethge.shipir.audit.AuditService;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.compose.DeploymentProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Against a real servlet container (MockMvc has no async timeout and no transport). The async request timeout is
 * lowered to 1 s: an export that runs longer must still arrive complete, and a failure after the response started
 * must reach the client as a transport error, never as a complete 200 without the HMAC trailer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.mvc.async.request-timeout=1000")
@Import(BackupRealServerTest.Wrapped.class)
class BackupRealServerTest extends BackupTestBase {

    /** Decorates the export body (no Mockito); the identity by default. */
    static volatile UnaryOperator<StreamingResponseBody> wrap = b -> b;

    @TestConfiguration
    static class Wrapped {
        @Bean
        @Primary
        BackupService wrappedBackupService(DataSource ds, DeploymentProperties stacks, Clock clock, AuditService audit,
                                           UserRepository users) {
            return new BackupService(ds, stacks, clock, audit, users) {
                @Override
                public StreamingResponseBody export(char[] passphrase) {
                    return wrap.apply(super.export(passphrase));
                }
            };
        }
    }

    @LocalServerPort int port;

    @AfterEach
    void resetWrap() {
        wrap = b -> b;
    }

    @Test
    void exportSlowerThanTheAsyncTimeoutArrivesCompleteAndVerifies() throws Exception {
        wrap = real -> out -> {
            java.util.concurrent.locks.LockSupport.parkNanos(2_500_000_000L); // well past the 1 s async timeout
            real.writeTo(out);
        };

        HttpResponse<byte[]> r = post(HttpResponse.BodyHandlers.ofByteArray());

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(decryptAndUntar(r.body(), PASSPHRASE)).containsKey("manifest.json");
    }

    @Test
    void failureAfterTheResponseStartedIsATransportErrorNotACleanEnd() throws Exception {
        wrap = real -> out -> {
            out.write(new byte[64 * 1024]);
            out.flush();
            throw new IOException("export broke midway");
        };

        HttpResponse<InputStream> r = post(HttpResponse.BodyHandlers.ofInputStream());

        assertThat(r.statusCode()).isEqualTo(200);
        try (InputStream in = r.body()) {
            assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class);
        }
    }

    /** Logs in and posts the export; cookies are tracked by hand (name=value of every Set-Cookie). */
    private <T> HttpResponse<T> post(HttpResponse.BodyHandler<T> handler) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        URI base = URI.create("http://localhost:" + port);
        Map<String, String> jar = new LinkedHashMap<>();
        remember(jar, client.send(HttpRequest.newBuilder(base.resolve("/api/auth/me")).build(),
                HttpResponse.BodyHandlers.discarding()));
        HttpResponse<String> login = client.send(json(base, "/api/auth/login", jar,
                "{\"username\":\"admin\",\"password\":\"%s\"}".formatted(PASSWORD)), HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        remember(jar, login);
        // the rotated CSRF token is only handed out by the next response
        remember(jar, client.send(HttpRequest.newBuilder(base.resolve("/api/auth/me")).header("Cookie", cookieHeader(jar)).build(),
                HttpResponse.BodyHandlers.discarding()));
        return client.send(json(base, "/api/backup", jar,
                "{\"passphrase\":\"%s\",\"stepUp\":{\"password\":\"%s\"}}".formatted(PASSPHRASE, PASSWORD)), handler);
    }

    private static void remember(Map<String, String> jar, HttpResponse<?> response) {
        for (String header : response.headers().allValues("Set-Cookie")) {
            String pair = header.split(";", 2)[0];
            int eq = pair.indexOf('=');
            jar.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
    }

    private static HttpRequest json(URI base, String path, Map<String, String> jar, String body) {
        String cookie = cookieHeader(jar);
        return HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json")
                .header("Cookie", cookie).header("X-XSRF-TOKEN", jar.get("XSRF-TOKEN"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String cookieHeader(Map<String, String> jar) {
        return jar.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining("; "));
    }
}
