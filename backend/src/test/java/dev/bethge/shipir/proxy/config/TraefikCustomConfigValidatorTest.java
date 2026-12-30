package dev.bethge.shipir.proxy.config;

import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerFileService;
import dev.bethge.shipir.docker.dto.ContainerFileWrite;
import dev.bethge.shipir.proxy.ProxyException;
import dev.bethge.shipir.proxy.ProxyHostAccess;
import dev.bethge.shipir.proxy.ProxySyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TraefikCustomConfigValidatorTest {

    private final ProxySyncService sync = mock(ProxySyncService.class);
    private final ContainerFileService files = mock(ContainerFileService.class);
    private final TraefikCustomConfigValidator validator =
            new TraefikCustomConfigValidator(sync, files, mock(ProxyHostAccess.class));

    @BeforeEach
    void traefikLoadsEverything() {
        probeAnswers(0, "");
    }

    private void probeAnswers(int exit, String output) {
        when(sync.execInProxy(any(), eq(ProxyType.TRAEFIK), any()))
                .thenReturn(new ProxySyncService.ExecOutcome(exit, output));
    }

    private void validate(String content) {
        validator.validate(UUID.randomUUID(), content, List.of());
    }

    private void assertInvalid(String content, String messagePart) {
        assertThatThrownBy(() -> validate(content)).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("INVALID_PROXY_CONFIG");
            assertThat(e.status().value()).isEqualTo(400);
            assertThat(e.getMessage()).contains(messagePart);
        });
    }

    @Test
    void emptyAndCommentOnlyContentIsValid() {
        assertThatCode(() -> validate("")).doesNotThrowAnyException();
        assertThatCode(() -> validate("# nothing here\n")).doesNotThrowAnyException();
    }

    @Test
    void allowsHttpTcpUdpAndTlsSections() {
        assertThatCode(() -> validate("""
                http:
                  middlewares:
                    sec:
                      headers:
                        frameDeny: true
                tcp:
                  routers: {}
                udp:
                  routers: {}
                tls:
                  options: {}
                """)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"entryPoints", "providers", "api", "log", "certificatesResolvers", "experimental"})
    void staticConfigurationSectionsAreRejected(String key) {
        assertInvalid(key + ":\n  x: 1\n", "\"" + key + "\"");
    }

    @Test
    void invalidYamlIsRejectedWithTheParserMessage() {
        assertInvalid("http: [unclosed\n", "not valid YAML");
    }

    @Test
    void rootMustBeAMapping() {
        assertInvalid("- http\n- tcp\n", "mapping");
        assertInvalid("just a string\n", "mapping");
    }

    @Test
    void duplicateKeysAreRejected() {
        assertInvalid("http: {}\nhttp: {}\n", "not valid YAML");
    }

    @Test
    void goTemplatesAreRejectedBecauseTraefikEvaluatesThem() {
        assertInvalid("http:\n  middlewares:\n    x:\n      headers:\n        customRequestHeaders:\n"
                + "          X: '{{ env \"SECRET\" }}'\n", "{{");
    }

    @Test
    void oversizedContentIsRejected() {
        String big = "http:\n  # " + "a".repeat(CustomConfigValidator.MAX_BYTES) + "\n";
        assertInvalid(big, "too large");
    }

    @Test
    void yamlAliasBombsAreRejected() {
        StringBuilder sb = new StringBuilder("tls:\n  a: &a [x,x,x,x,x,x,x,x,x]\n");
        String prev = "a";
        for (char c = 'b'; c <= 'j'; c++) {
            sb.append("  ").append(c).append(": &").append(c).append(" [*").append(prev).append(",*").append(prev)
                    .append(",*").append(prev).append(",*").append(prev).append("]\n");
            prev = String.valueOf(c);
        }
        assertInvalid(sb.toString(), "alias");
    }

    @Test
    void refusesAConfigTraefikCannotLoadWithItsMessageAndWithoutInternalPaths() {
        when(sync.execInProxy(any(), eq(ProxyType.TRAEFIK), any())).thenAnswer(inv -> {
            List<String> command = inv.getArgument(2);
            String dir = command.get(command.size() - 1);
            return new ProxySyncService.ExecOutcome(3,
                    command.get(0).equals("rm") ? "" : dir + "/conf/custom.yml: field not found, node: rules");
        });

        assertInvalid("http:\n  routers:\n    blog:\n      rules: x\n",
                "Traefik cannot load the configuration: custom.yml: field not found, node: rules");
    }

    @Test
    void triesTheCandidateOutsideTheWatchedDirectoryAndRemovesIt() {
        validate("tls: {}\n");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ContainerFileWrite>> writes = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> directory = ArgumentCaptor.forClass(String.class);
        verify(files).writeFiles(any(), any(), any(), directory.capture(), writes.capture(), anyLong());
        assertThat(directory.getValue()).isEqualTo("/tmp");
        assertThat(writes.getValue()).anySatisfy(w -> {
            assertThat(w.path()).matches("shipir-validate-[0-9a-f-]{36}/conf/custom\\.yml");
            assertThat(new String(w.content(), StandardCharsets.UTF_8)).isEqualTo("tls: {}\n");
        });

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> commands = ArgumentCaptor.forClass(List.class);
        verify(sync, org.mockito.Mockito.times(2)).execInProxy(any(), any(), commands.capture());
        assertThat(commands.getAllValues().get(0)).noneMatch(a -> a.contains("tls: {}"));
        assertThat(commands.getAllValues().get(1)).startsWith("rm", "-rf", "--")
                .last().asString().startsWith("/tmp/shipir-validate-");
    }

    @Test
    void failsWhenTraefikGivesNoAnswer() {
        probeAnswers(4, "");

        assertThatThrownBy(() -> validate("tls: {}\n")).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED");
            assertThat(e.status().value()).isEqualTo(502);
        });
    }

    @Test
    void anUnreachableDaemonIsASyncFailure() {
        org.mockito.Mockito.doThrow(new DockerConnectionException(DockerErrorCode.TIMEOUT, "secret detail", null))
                .when(files).writeFiles(any(), any(), any(), any(), any(), anyLong());

        assertThatThrownBy(() -> validate("tls: {}\n")).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED");
            assertThat(e.getMessage()).doesNotContain("secret detail");
        });
    }

    @Test
    void blankContentAndStaticallyRefusedContentNeverReachTheProxy() {
        validate("");
        assertInvalid("entryPoints:\n  x: 1\n", "entryPoints");

        verifyNoInteractions(files);
        verify(sync, never()).execInProxy(any(), any(), any());
    }

    @Test
    void commentOnlyContentIsTriedBecauseTraefikSeesMoreLineBreaks() {
        probeAnswers(3, "field not found, node: rules");

        assertInvalid("# x\u2028http: {}\n", "field not found");
    }
}
