package dev.bethge.shipir.docker.client;

import dev.bethge.shipir.docker.dto.OneShotSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The request of a one-shot container is validated while it is built, so a bad one never reaches Docker. */
class OneShotContainerServiceTest {

    private static final String DIGEST = "sha256:" + "a".repeat(64);

    private static OneShotSpec spec(String image) {
        return new OneShotSpec(image, List.of("true"), false, 64L * 1024 * 1024, 64, Duration.ofSeconds(5), 1024,
                "scanner", Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "busybox",
            "busybox:1.36",
            "busybox:latest",
            "registry.example.com:5000/team/app:1.0",
            "busybox@sha256:abc",
            "busybox@sha256:ZZZZ000000000000000000000000000000000000000000000000000000000000",
            "busybox@sha512:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "busybox@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "bad name@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "-v/host:/x@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "BusyBox@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "a@b@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            " busybox@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "busybox@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa ",
            "busybox@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n",
            "busy\nbox@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "busy\0box@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "busybox@sha256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "busybox@sha256:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "busybox:1.36@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "busybox:1@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            ""})
    void rejectsImageNotPinnedByDigest(String image) {
        assertThatThrownBy(() -> spec(image)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNullImage() {
        assertThatThrownBy(() -> spec(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsDigestPinnedImages() {
        assertThatCode(() -> spec("busybox@" + DIGEST)).doesNotThrowAnyException();
        assertThatCode(() -> spec("ghcr.io/aquasecurity/trivy@" + DIGEST)).doesNotThrowAnyException();
        assertThatCode(() -> spec("registry.example.com:5000/team/app@" + DIGEST)).doesNotThrowAnyException();
    }

    @Test
    void socketBindIsAFlagNeverAPath() throws Exception {
        assertThat(OneShotSpec.class.getRecordComponents())
                .filteredOn(c -> c.getName().toLowerCase().contains("socket"))
                .singleElement()
                .satisfies(c -> assertThat(c.getType()).isEqualTo(boolean.class));
    }

    @Test
    void rejectsNonPositiveLimitsAndBlankRole() {
        String image = "busybox@" + DIGEST;
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 0, 64, Duration.ofSeconds(1), 10, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, 0, Duration.ofSeconds(1), 10, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, 64, Duration.ZERO, 10, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, 64, Duration.ofSeconds(1), 0, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, 64, Duration.ofSeconds(1), 10, " ", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsLimitsAboveTheCeilings() {
        String image = "busybox@" + DIGEST;
        Duration t = Duration.ofSeconds(1);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, OneShotSpec.MAX_MEMORY_BYTES + 1, 64, t, 10, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, OneShotSpec.MAX_PIDS + 1, t, 10, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, 64, t, OneShotSpec.MAX_STDOUT_BYTES + 1, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneShotSpec(image, List.of(), false, 1024, 64, OneShotSpec.MAX_TIMEOUT.plusSeconds(1), 10, "r", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new OneShotSpec(image, List.of(), false, OneShotSpec.MAX_MEMORY_BYTES, OneShotSpec.MAX_PIDS,
                OneShotSpec.MAX_TIMEOUT, OneShotSpec.MAX_STDOUT_BYTES, "r", Map.of())).doesNotThrowAnyException();
    }

    @Test
    void roleLabelCannotBeOverriddenByCallerLabels() {
        OneShotSpec spec = new OneShotSpec("busybox@" + DIGEST, List.of(), false, 1024, 64, Duration.ofSeconds(1), 10,
                "scanner", Map.of(OneShotSpec.ROLE_LABEL, "evil", "a", "b"));
        assertThat(spec.labels()).containsEntry(OneShotSpec.ROLE_LABEL, "scanner").containsEntry("a", "b");
        assertThat(OneShotSpec.ROLE_LABEL).isEqualTo("dev.bethge.shipir.role");
    }
}
