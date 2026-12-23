package dev.bethge.shipir.streaming;

import dev.bethge.shipir.PostgresTestConfiguration;
import dev.bethge.shipir.auth.PasswordResetCodeSender;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ExecHandle;
import dev.bethge.shipir.docker.client.ExecService;
import dev.bethge.shipir.docker.dto.LogLine;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.converter.AbstractMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.io.Closeable;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real server and STOMP clients: revoking a user's HTTP sessions ends the consoles, subscriptions and WebSocket
 * connections bound to them at once, without any further request from their browser.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestConfiguration.class)
class SessionRevocationTest {

    static final String PASSWORD = "A-test-Passw0rd-for-revocation!";
    static final String NEW_PASSWORD = "Another-test-Passw0rd-after-change!";

    @LocalServerPort
    int port;
    @Autowired
    UserRepository users;
    @Autowired
    DockerHostRepository hosts;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    LogStreamHandler logStreams;
    @Autowired
    org.springframework.context.ApplicationContext context;
    @MockitoBean
    ExecService execService;
    @MockitoBean
    ContainerService containerService;
    @MockitoBean
    ContainerLogService logService;
    @MockitoBean
    PasswordResetCodeSender codeSender;

    private final Map<String, ExecHandle> consoles = new ConcurrentHashMap<>();
    private final Map<String, Consumer<LogLine>> logLines = new ConcurrentHashMap<>();
    private final List<StompSession> opened = new ArrayList<>();
    private UUID hostId;
    private Browser admin;
    private String target;

    /** One signed-in browser: its own cookie jar, hence its own HTTP session. */
    private final class Browser {
        final HttpClient http = HttpClient.newHttpClient();
        final Map<String, String> jar = new HashMap<>();

        Browser(String username, String password) throws Exception {
            RealServerLogin.login(http, jar, port, username, password);
        }

        HttpResponse<String> send(String method, String path, String body) throws Exception {
            return RealServerLogin.call(http, jar, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/json").header("X-XSRF-TOKEN", jar.get("XSRF-TOKEN"))
                    .method(method, HttpRequest.BodyPublishers.ofString(body)));
        }

        StompSession connect() throws Exception {
            WebSocketStompClient c = new WebSocketStompClient(new StandardWebSocketClient());
            c.setMessageConverter(new AnyBytesConverter());
            WebSocketHttpHeaders h = new WebSocketHttpHeaders();
            h.add("Cookie", "JSESSIONID=" + jar.get("JSESSIONID") + "; XSRF-TOKEN=" + jar.get("XSRF-TOKEN"));
            StompHeaders connect = new StompHeaders();
            connect.add("X-XSRF-TOKEN", jar.get("XSRF-TOKEN"));
            StompSession s = c.connectAsync("ws://127.0.0.1:" + port + "/ws", h, connect,
                    new StompSessionHandlerAdapter() {
                    }).get(5, TimeUnit.SECONDS);
            opened.add(s);
            return s;
        }
    }

    /** A browser tab with an open, subscribed console and a subscribed container log. */
    private final class Tab {
        final StompSession socket;
        final String consoleId;
        final String container;
        final BlockingQueue<String> console;
        final BlockingQueue<String> log;

        Tab(Browser browser, String container) throws Exception {
            this.container = container;
            var created = browser.send("POST", "/api/hosts/" + hostId + "/containers/" + container + "/exec", "{}");
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            var m = java.util.regex.Pattern.compile("\"sessionId\":\"([^\"]*)\"").matcher(created.body());
            assertThat(m.find()).isTrue();
            consoleId = m.group(1);
            socket = browser.connect();
            console = subscribe(socket, "/topic/exec/" + consoleId);
            log = subscribe(socket, logTopic());
            await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> logSubscribers() == 1 && logLines.containsKey(container));
            type("hello");
            verify(consoles.get(container), timeout(5000)).write("hello".getBytes(StandardCharsets.UTF_8));
        }

        private String logTopic() {
            return "/topic/hosts/" + hostId + "/containers/" + container + "/logs";
        }

        int logSubscribers() {
            return logStreams.subscriberCount(LogStreamHandler.parse(logTopic()));
        }

        void type(String text) {
            socket.send("/app/exec/" + consoleId + "/input", text.getBytes(StandardCharsets.UTF_8));
        }

        void assertEnded() throws Exception {
            assertEnded("ACCESS_REVOKED");
        }

        void assertEnded(String reason) throws Exception {
            assertThat(console.poll(5, TimeUnit.SECONDS)).contains(reason);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !socket.isConnected());
            verify(consoles.get(container), timeout(5000)).close();
            assertThat(logSubscribers()).isZero();
        }

        /** Console input arrives, and a log line published now does: nothing ahead of it closed the socket. */
        void assertAlive(String marker) throws Exception {
            type(marker);
            verify(consoles.get(container), timeout(5000)).write(marker.getBytes(StandardCharsets.UTF_8));
            logLines.get(container).accept(new LogLine(LogLine.Stream.STDOUT, marker, null));
            assertThat(log.poll(5, TimeUnit.SECONDS)).contains(marker);
            assertThat(socket.isConnected()).isTrue();
            verify(consoles.get(container), never()).close();
        }
    }

    /** Hands over the frame body as it is, whatever its content type. */
    private static final class AnyBytesConverter extends AbstractMessageConverter {
        AnyBytesConverter() {
            super(MimeTypeUtils.ALL);
        }

        @Override
        protected boolean supports(Class<?> clazz) {
            return clazz == byte[].class;
        }

        @Override
        protected Object convertFromInternal(Message<?> message, Class<?> targetClass, Object hint) {
            return message.getPayload();
        }

        @Override
        protected Object convertToInternal(Object payload, MessageHeaders headers, Object hint) {
            return payload;
        }
    }

    private static BlockingQueue<String> subscribe(StompSession s, String destination) {
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        s.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return byte[].class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                q.add(new String((byte[]) payload, StandardCharsets.UTF_8));
            }
        });
        return q;
    }

    private User account(String name) {
        User u = new User(name, "x", Role.ADMIN);
        u.changePasswordHash(encoder.encode(PASSWORD), Instant.now());
        return users.save(u);
    }

    @BeforeEach
    void setUp() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User acting = account("revoker-" + suffix);
        target = "revoked-" + suffix;
        account(target);
        hostId = hosts.save(DockerHost.local("revoke-" + suffix, acting.getId())).getId();
        when(execService.open(any(), any(DockerEndpoint.class), anyString(), anyList(), anyInt(), anyInt(), any(), any()))
                .thenAnswer(inv -> consoles.computeIfAbsent(inv.getArgument(2), k -> mock(ExecHandle.class)));
        when(logService.follow(any(), any(DockerEndpoint.class), any(), anyInt(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    logLines.put(inv.getArgument(2), inv.getArgument(5));
                    return mock(Closeable.class);
                });
        when(codeSender.deliversCodes()).thenReturn(true);
        admin = new Browser("revoker-" + suffix, PASSWORD);
    }

    @AfterEach
    void cleanUp() {
        opened.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
        hosts.deleteById(hostId);
    }

    private UUID targetId() {
        return users.findByUsername(target).orElseThrow().getId();
    }

    @Test
    void selfServicePasswordChangeEndsTheOtherSessionAndKeepsTheCurrentOne() throws Exception {
        Browser current = new Browser(target, PASSWORD);
        Browser stolen = new Browser(target, PASSWORD);
        Tab mine = new Tab(current, "mine");
        Tab theirs = new Tab(stolen, "theirs");
        String before = current.jar.get("JSESSIONID");

        var changed = current.send("POST", "/api/auth/password",
                "{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}");
        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(204);

        theirs.assertEnded();
        mine.assertAlive("after-change");
        assertThat(current.jar.get("JSESSIONID")).isNotEqualTo(before);

        // the kept session's id was rotated: a second change from it must still recognise its console and socket
        current.send("GET", "/api/auth/me", "");
        var again = current.send("POST", "/api/auth/password",
                "{\"currentPassword\":\"" + NEW_PASSWORD + "\",\"newPassword\":\"" + PASSWORD + "\"}");
        assertThat(again.statusCode()).as(again.body()).isEqualTo(204);
        mine.assertAlive("after-second-change");
    }

    @Test
    void adminPasswordResetEndsConsoleAndSocketWithoutAnyFurtherRequest() throws Exception {
        Tab first = new Tab(new Browser(target, PASSWORD), "first");
        Tab second = new Tab(new Browser(target, PASSWORD), "second");

        var r = admin.send("POST", "/api/users/" + targetId() + "/reset-password", "");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);

        first.assertEnded();
        second.assertEnded();
    }

    @Test
    void twoFactorResetEndsConsoleAndSocket() throws Exception {
        Tab tab = new Tab(new Browser(target, PASSWORD), "mfa");

        var r = admin.send("POST", "/api/users/" + targetId() + "/reset-2fa", "");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(204);

        tab.assertEnded();
    }

    @Test
    void resetCodeEndsConsoleAndSocket() throws Exception {
        Tab tab = new Tab(new Browser(target, PASSWORD), "code");
        HttpClient anonymous = HttpClient.newHttpClient();
        Map<String, String> jar = new HashMap<>();
        RealServerLogin.call(anonymous, jar,
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/me")));

        post(anonymous, jar, "/api/auth/password-reset/request", "{\"username\":\"" + target + "\"}");
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(codeSender, timeout(5000)).send(any(), code.capture());
        var r = post(anonymous, jar, "/api/auth/password-reset/confirm", "{\"username\":\"" + target
                + "\",\"code\":\"" + code.getValue() + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(204);

        tab.assertEnded();
    }

    private HttpResponse<String> post(HttpClient http, Map<String, String> jar, String path, String body)
            throws Exception {
        return RealServerLogin.call(http, jar, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").header("X-XSRF-TOKEN", jar.get("XSRF-TOKEN"))
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    @Test
    void identityUnlinkEndsConsoleAndSocket() throws Exception {
        Tab tab = new Tab(new Browser(target, PASSWORD), "sso");
        jdbc.update("UPDATE users SET external_issuer = 'https://idp.example', external_subject = ? WHERE id = ?",
                target, targetId());

        var r = admin.send("DELETE", "/api/users/" + targetId() + "/external-identity", "");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);

        tab.assertEnded();
    }

    @Test
    void logoutEndsConsoleLogAndSocketOfThatSessionOnly() throws Exception {
        Browser leaving = new Browser(target, PASSWORD);
        Tab first = new Tab(leaving, "leaving-1");
        Tab second = new Tab(leaving, "leaving-2");
        Tab other = new Tab(new Browser(target, PASSWORD), "staying");

        var r = leaving.send("POST", "/api/auth/logout", "");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(204);

        first.assertEnded("LOGOUT");
        second.assertEnded("LOGOUT");
        other.assertAlive("after-logout");
    }

    /** What an idle timeout publishes; no request, and no help from the servlet container closing the socket. */
    @Test
    void aDestroyedHttpSessionEndsConsoleLogAndSocket() throws Exception {
        Browser timedOut = new Browser(target, PASSWORD);
        Tab tab = new Tab(timedOut, "timeout");
        Tab other = new Tab(new Browser(target, PASSWORD), "fresh");
        var httpSession = mock(jakarta.servlet.http.HttpSession.class);
        when(httpSession.getId()).thenReturn(timedOut.jar.get("JSESSIONID"));
        when(httpSession.getAttributeNames()).thenReturn(java.util.Collections.emptyEnumeration());

        context.publishEvent(new org.springframework.security.web.session.HttpSessionDestroyedEvent(httpSession));

        tab.assertEnded("LOGOUT");
        other.assertAlive("after-timeout");
    }

    @Test
    void disablingAUserEndsConsoleAndSocket() throws Exception {
        Tab tab = new Tab(new Browser(target, PASSWORD), "disabled");

        var r = admin.send("POST", "/api/users/" + targetId() + "/disable", "");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);

        tab.assertEnded();
    }

    private String other(String suffix) {
        String name = suffix + "-" + UUID.randomUUID().toString().substring(0, 8);
        account(name);
        return name;
    }

    private HttpResponse<String> passwordStep(Browser browser, String username) throws Exception {
        var r = browser.send("POST", "/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return r;
    }

    private void enableTwoFactor(String username) {
        jdbc.update("UPDATE users SET totp_enabled_at = now(), totp_secret_ciphertext = '\\x00'::bytea WHERE username = ?", username);
    }

    @Test
    void signingInAsAnotherUserEndsTheFirstUsersConsoleAndSocketAndTheSecondCanConnect() throws Exception {
        String second = other("second");
        Browser shared = new Browser(target, PASSWORD);
        Tab first = new Tab(shared, "first-user");

        RealServerLogin.login(shared.http, shared.jar, port, second, PASSWORD);

        first.assertEnded();
        new Tab(shared, "second-user").assertAlive("after-takeover");
    }

    @Test
    void thePasswordStepOfAnotherTwoFactorUserEndsTheFirstUsersConsoleAndSocket() throws Exception {
        String second = other("second-mfa");
        enableTwoFactor(second);
        Browser shared = new Browser(target, PASSWORD);
        Tab first = new Tab(shared, "before-mfa");

        assertThat(passwordStep(shared, second).body()).contains("mfaRequired");

        first.assertEnded();
    }

    @Test
    void signingInAgainAsTheSameUserKeepsConsoleAndSocket() throws Exception {
        Browser browser = new Browser(target, PASSWORD);
        Tab tab = new Tab(browser, "same-user");

        RealServerLogin.login(browser.http, browser.jar, port, target, PASSWORD);
        tab.assertAlive("after-relogin");

        enableTwoFactor(target);
        assertThat(passwordStep(browser, target).body()).contains("mfaRequired");
        tab.assertAlive("during-second-factor");
    }

}
