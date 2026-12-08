package dev.bethge.shipir.docker.client;

import dev.bethge.shipir.docker.dto.OneShotSpec;
import com.github.dockerjava.api.DockerClient;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.Mockito;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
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

    private static OneShotSpec withVolume(String name, String target) {
        return new OneShotSpec("busybox@" + DIGEST, List.of("true"), false, 1024, 64, Duration.ofSeconds(1), 10, "r", Map.of(),
                new OneShotSpec.NamedVolume(name, target));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"Cache", "a/b", "..", "../x", "-cache", ".cache", "_cache", "/var/lib/docker", "/host/path", "a b",
            "a:b", "cache\n", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void rejectsInvalidVolumeNames(String name) {
        assertThatThrownBy(() -> withVolume(name, "/cache")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"cache", "./cache", "/cache/../etc", "/..", "/a/../b", "/cache/..", "/a b", "/a:b", "/a\n", "//x/.."})
    void rejectsInvalidVolumeTargets(String target) {
        assertThatThrownBy(() -> withVolume("shipir-trivy-cache", target)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsAValidNamedVolume() {
        assertThatCode(() -> withVolume("shipir-trivy-cache", "/root/.cache/trivy")).doesNotThrowAnyException();
        assertThatCode(() -> withVolume("a".repeat(63), "/cache")).doesNotThrowAnyException();
        assertThat(withVolume("v", "/cache").volume()).isEqualTo(new OneShotSpec.NamedVolume("v", "/cache"));
        assertThat(spec("busybox@" + DIGEST).volume()).isNull();
    }

    @Test
    void refusesAnExistingVolumeThatCarriesNoRoleLabelBeforeAnyContainerIsCreated() {
        for (Map<String, String> labels : java.util.Arrays.<Map<String, String>>asList(
                null, Map.of(), Map.of(OneShotSpec.ROLE_LABEL, "someone-else"))) {
            DockerHostConnectionManager manager = Mockito.mock(DockerHostConnectionManager.class);
            DockerClient client = Mockito.mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
            Mockito.when(manager.readTimeout()).thenReturn(Duration.ofSeconds(5));
            Mockito.when(manager.client(Mockito.any(), Mockito.any())).thenReturn(client);
            Mockito.when(client.inspectVolumeCmd("shipir-trivy-cache").exec().getLabels()).thenReturn(labels);
            OneShotContainerServiceImpl service = new OneShotContainerServiceImpl(manager, Mockito.mock(ImageService.class));

            assertThatThrownBy(() -> service.run(java.util.UUID.randomUUID(), new DockerEndpoint.Local("unix:///x.sock"),
                    withVolume("shipir-trivy-cache", "/cache")))
                    .isInstanceOfSatisfying(DockerConnectionException.class,
                            e -> assertThat(e.getCode()).isEqualTo(DockerErrorCode.VOLUME_NOT_OWNED));
            Mockito.verify(client, Mockito.never()).createContainerCmd(Mockito.anyString());
        }
    }
}
