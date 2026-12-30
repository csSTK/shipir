package dev.bethge.shipir;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DockerSupportTest {

    @Test
    void readsTheComposeVersionFromStdoutOnly() {
        String output = DockerSupport.stdoutOf(List.of("sh", "-c", "echo 'level=warning msg=obsolete' >&2; echo 5.8.1"));

        assertThat(output).isEqualTo("5.8.1");
    }

    @Test
    void reportsUnknownWhenTheCommandCannotBeStarted() {
        assertThat(DockerSupport.stdoutOf(List.of("/nonexistent/docker"))).isEqualTo("unknown");
    }

    @Test
    void comparesVersionsByNumberWithOrWithoutPrefix() {
        assertThat(DockerSupport.atLeast("5.8.1", "5.6.1")).isTrue();
        assertThat(DockerSupport.atLeast("v5.10.0", "5.9.0")).isTrue();
        assertThat(DockerSupport.atLeast("5.6.1", "5.6.1")).isTrue();
        assertThat(DockerSupport.atLeast("5.1.3", "5.6.1")).isFalse();
        assertThat(DockerSupport.atLeast("unknown", "5.6.1")).isFalse();
    }
}
