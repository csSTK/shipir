package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Capability;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.DockerProperties;
import dev.bethge.shipir.docker.dto.OneShotResult;
import dev.bethge.shipir.docker.dto.OneShotSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** One-shot containers against a digest-pinned busybox on the local Docker daemon. */
class OneShotContainerServiceIntegrationTest {

    private static final String IMAGE = "busybox@sha256:73aaf090f3d85aa34ee199857f03fa3a95c8ede2ffd4cc2cdb5b94e566b11662";
    private static final String ROLE = "it-" + UUID.randomUUID().toString().substring(0, 8);

    private final UUID hostId = UUID.randomUUID();
    private DockerHostConnectionManager manager;
    private DockerEndpoint endpoint;
    private DockerClient docker;
    private OneShotContainerServiceImpl service;

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "No Docker daemon available, skipping Docker integration test");
        String socket = "unix://" + DockerClientFactory.instance().getRemoteDockerUnixSocketPath();
        manager = new DockerHostConnectionManager(new DockerProperties(socket, Duration.ofSeconds(3), Duration.ofSeconds(20)));
        endpoint = manager.localEndpoint();
        docker = DockerClientFactory.instance().client();
        service = new OneShotContainerServiceImpl(manager, new ImageServiceImpl(manager));
    }

    @AfterEach
    void tearDown() {
        if (docker != null) {
            docker.listContainersCmd().withShowAll(true).withLabelFilter(List.of(OneShotSpec.ROLE_LABEL + "=" + ROLE)).exec()
                    .forEach(c -> docker.removeContainerCmd(c.getId()).withForce(true).exec());
        }
        if (docker != null) {
            docker.listVolumesCmd().withFilter("label", List.of(OneShotSpec.ROLE_LABEL + "=" + ROLE)).exec().getVolumes()
                    .forEach(v -> docker.removeVolumeCmd(v.getName()).exec());
        }
        if (manager != null) manager.evict(hostId);
    }

    private OneShotSpec spec(boolean socket, Duration timeout, long maxStdout, String... cmd) {
        return new OneShotSpec(IMAGE, List.of(cmd), socket, 64L * 1024 * 1024, 64, timeout, maxStdout, ROLE, Map.of());
    }

    private void assertNoContainerLeft() {
        assertThat(docker.listContainersCmd().withShowAll(true).withLabelFilter(List.of(OneShotSpec.ROLE_LABEL + "=" + ROLE))
                .exec()).isEmpty();
    }

    @Test
    void capturesStdoutAndStderrSeparately() {
        OneShotResult result = service.run(hostId, endpoint,
                spec(false, Duration.ofSeconds(30), 1024, "sh", "-c", "echo out; echo err >&2"));

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("out\n");
        assertThat(result.stderrTail()).isEqualTo("err\n");
        assertThat(result.stdoutTruncated()).isFalse();
        assertThat(result.timedOut()).isFalse();
        assertNoContainerLeft();
    }

    @Test
    void reportsNonZeroExitCode() {
        OneShotResult result = service.run(hostId, endpoint,
                spec(false, Duration.ofSeconds(30), 1024, "sh", "-c", "echo boom >&2; exit 7"));

        assertThat(result.exitCode()).isEqualTo(7);
        assertThat(result.timedOut()).isFalse();
        assertThat(result.stderrTail()).contains("boom");
        assertNoContainerLeft();
    }

    @Test
    void killsContainerThatExceedsTimeout() {
        long start = System.nanoTime();
        OneShotResult result = service.run(hostId, endpoint, spec(false, Duration.ofSeconds(2), 1024, "sleep", "60"));

        assertThat(result.timedOut()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(30));
        assertNoContainerLeft();
    }

    @Test
    void capsStdoutAndFlagsTruncation() {
        OneShotResult result = service.run(hostId, endpoint,
                spec(false, Duration.ofSeconds(30), 100, "sh", "-c", "yes x | head -c 5000"));

        assertThat(result.stdoutTruncated()).isTrue();
        assertThat(result.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(100);
        assertThat(result.exitCode()).isZero();
        assertNoContainerLeft();
    }

    @Test
    void dropsAllCapabilitiesAndSetsRoleLabelAndSecurityOptions() {
        AtomicReference<InspectContainerResponse> inspected = new AtomicReference<>();
        // the container exists while it runs: inspect it from another thread via the label
        Thread watcher = Thread.ofVirtual().start(() -> {
            long deadline = System.currentTimeMillis() + 20_000;
            while (inspected.get() == null && System.currentTimeMillis() < deadline) {
                docker.listContainersCmd().withLabelFilter(List.of(OneShotSpec.ROLE_LABEL + "=" + ROLE)).exec().stream()
                        .findFirst().ifPresent(c -> inspected.set(docker.inspectContainerCmd(c.getId()).exec()));
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        service.run(hostId, endpoint, spec(true, Duration.ofSeconds(30), 1024, "sleep", "2"));
        watcher.interrupt();

        InspectContainerResponse container = inspected.get();
        assertThat(container).isNotNull();
        assertThat(container.getConfig().getLabels()).containsEntry(OneShotSpec.ROLE_LABEL, ROLE);
        assertThat(container.getHostConfig().getCapDrop()).containsExactly(Capability.ALL);
        assertThat(container.getHostConfig().getSecurityOpts()).contains("no-new-privileges");
        assertThat(container.getHostConfig().getPidsLimit()).isEqualTo(64L);
        assertThat(container.getHostConfig().getMemory()).isEqualTo(64L * 1024 * 1024);
        assertThat(container.getHostConfig().getBinds()).hasSize(1);
        assertThat(container.getHostConfig().getBinds()[0].getVolume().getPath()).isEqualTo("/var/run/docker.sock");
        assertThat(container.getHostConfig().getBinds()[0].getAccessMode().toString()).isEqualTo("ro");
        assertNoContainerLeft();
    }

    @Test
    void mountsNoSocketUnlessRequested() {
        OneShotResult result = service.run(hostId, endpoint,
                spec(false, Duration.ofSeconds(30), 1024, "sh", "-c", "ls /var/run/docker.sock"));

        assertThat(result.exitCode()).isNotZero();
        assertNoContainerLeft();
    }

    @Test
    void removesContainerWhenStartFails() {
        OneShotSpec bad = spec(false, Duration.ofSeconds(30), 1024, "/no/such/binary");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.run(hostId, endpoint, bad))
                .isInstanceOf(dev.bethge.shipir.docker.DockerConnectionException.class);
        assertNoContainerLeft();
    }

    @Test
    void aNamedVolumeSurvivesBetweenRunsAndCarriesTheRoleLabel() {
        String name = "shipir-it-" + UUID.randomUUID().toString().substring(0, 8);
        OneShotSpec.NamedVolume volume = new OneShotSpec.NamedVolume(name, "/cache");
        OneShotSpec write = new OneShotSpec(IMAGE, List.of("sh", "-c", "echo kept > /cache/f"), false, 64L * 1024 * 1024, 64,
                Duration.ofSeconds(30), 1024, ROLE, Map.of(), volume);
        OneShotSpec read = new OneShotSpec(IMAGE, List.of("cat", "/cache/f"), false, 64L * 1024 * 1024, 64,
                Duration.ofSeconds(30), 1024, ROLE, Map.of(), volume);

        OneShotResult first = service.run(hostId, endpoint, write);
        OneShotResult second = service.run(hostId, endpoint, read);

        assertThat(first.exitCode()).isZero();
        assertThat(second.stdout()).isEqualTo("kept\n");
        assertThat(docker.inspectVolumeCmd(name).exec().getLabels()).containsEntry(OneShotSpec.ROLE_LABEL, ROLE);
        assertNoContainerLeft();
    }

    @Test
    void refusesAVolumeThatWasCreatedWithoutTheRoleLabel() {
        String name = "shipir-it-" + UUID.randomUUID().toString().substring(0, 8);
        docker.createVolumeCmd().withName(name).exec();
        try {
            OneShotSpec spec = new OneShotSpec(IMAGE, List.of("true"), false, 64L * 1024 * 1024, 64, Duration.ofSeconds(30), 1024,
                    ROLE, Map.of(), new OneShotSpec.NamedVolume(name, "/cache"));

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.run(hostId, endpoint, spec))
                    .isInstanceOfSatisfying(dev.bethge.shipir.docker.DockerConnectionException.class,
                            e -> assertThat(e.getCode()).isEqualTo(dev.bethge.shipir.docker.DockerErrorCode.VOLUME_NOT_OWNED));
            assertNoContainerLeft();
        } finally {
            docker.removeVolumeCmd(name).exec();
        }
    }
}
