package dev.bethge.shipir.docker.client;

import dev.bethge.shipir.DockerSupport;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import dev.bethge.shipir.docker.dto.ContainerCreateSpec;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.DockerProperties;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Inspect against the local Docker daemon (skipped without Docker). */
class ContainerInspectIntegrationTest {

    private static final String IMAGE = "alpine:3.20";

    private final UUID hostId = UUID.randomUUID();
    private DockerHostConnectionManager manager;
    private DockerEndpoint endpoint;
    private DockerClient docker;
    private ContainerServiceImpl service;
    private String id;
    private final List<String> extra = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "No Docker daemon available, skipping Docker integration test");
        String socket = DockerSupport.socket();
        manager = new DockerHostConnectionManager(new DockerProperties(socket, Duration.ofSeconds(3), Duration.ofSeconds(5)));
        endpoint = manager.localEndpoint();
        docker = DockerClientFactory.instance().client();
        try {
            docker.inspectImageCmd(IMAGE).exec();
        } catch (Exception notPresent) {
            docker.pullImageCmd(IMAGE).start().awaitCompletion();
        }
        service = new ContainerServiceImpl(manager);
        id = docker.createContainerCmd(IMAGE).withName("shipir-it-inspect-" + UUID.randomUUID().toString().substring(0, 8))
                .withEnv("FOO=bar").withLabels(java.util.Map.of("shipir.test", "1"))
                .withHostConfig(com.github.dockerjava.api.model.HostConfig.newHostConfig()
                        .withRestartPolicy(com.github.dockerjava.api.model.RestartPolicy.onFailureRestart(3)))
                .withCmd("sleep", "300").exec().getId();
        docker.startContainerCmd(id).exec();
    }

    @AfterEach
    void tearDown() {
        if (id != null) docker.removeContainerCmd(id).withForce(true).exec();
        for (String container : extra) {
            try {
                docker.removeContainerCmd(container).withForce(true).exec();
            } catch (NotFoundException replacedByRecreate) {
                // nothing to remove
            }
        }
        if (manager != null) manager.evict(hostId);
    }

    @Test
    void inspectReturnsRealContainerDetails() {
        ContainerDetailsDto d = service.inspect(hostId, endpoint, id);

        assertThat(d.id()).isEqualTo(id);
        assertThat(d.state()).isEqualTo("running");
        assertThat(d.image()).isEqualTo(IMAGE);
        assertThat(d.env()).contains(new ContainerDetailsDto.EnvVar("FOO", "bar"));
        assertThat(d.labels()).containsEntry("shipir.test", "1");
        assertThat(d.restartPolicy()).isEqualTo(new ContainerDetailsDto.RestartPolicy("on-failure", 3));
        assertThat(d.command()).containsExactly("sleep", "300");
        assertThat(d.startedAt()).isNotNull();
        assertThat(d.networks()).isNotEmpty();
        assertThat(d.health()).isNull();
    }

    @Test
    void unknownContainerIsNotFound() {
        assertThatThrownBy(() -> service.inspect(hostId, endpoint, "doesnotexist1")).isInstanceOfSatisfying(
                DockerConnectionException.class, e -> assertThat(e.getCode()).isEqualTo(DockerErrorCode.NOT_FOUND));
    }

    /** What the edit form sends back: the published ports of the details, a dynamic one without a host port. */
    private static ContainerCreateSpec editSpec(ContainerDetailsDto d, boolean start) {
        List<ContainerCreateSpec.Port> ports = d.ports().stream()
                .filter(p -> p.hostPort() != null || p.dynamic())
                .map(p -> new ContainerCreateSpec.Port(p.dynamic() ? null : p.hostPort(), p.containerPort(), p.protocol(),
                        p.hostIp() == null ? "" : p.hostIp()))
                .toList();
        return new ContainerCreateSpec(d.name(), IMAGE, d.cmd(), Map.of("FOO", "changed"), ports, List.of(), List.of(),
                null, false, false, start);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private String createWithBindings(Ports bindings) {
        String name = "shipir-it-ports-" + UUID.randomUUID().toString().substring(0, 8);
        List<ExposedPort> exposed = List.copyOf(bindings.getBindings().keySet());
        String created = docker.createContainerCmd(IMAGE).withName(name).withExposedPorts(exposed)
                .withHostConfig(HostConfig.newHostConfig().withPortBindings(bindings)).withCmd("sleep", "300")
                .exec().getId();
        extra.add(created);
        return created;
    }

    private Map<String, List<String>> configuredBindings(String container) {
        Map<String, List<String>> result = new TreeMap<>();
        docker.inspectContainerCmd(container).exec().getHostConfig().getPortBindings().getBindings()
                .forEach((port, list) -> result.put(port.toString(), Arrays.stream(list)
                        .map(b -> Objects.toString(b.getHostIp(), "") + "|" + Objects.toString(b.getHostPortSpec(), ""))
                        .sorted().toList()));
        return result;
    }

    @Test
    void recreatingAStoppedContainerFromItsDetailsKeepsThePublishedPorts() throws Exception {
        int fixed = freePort();
        int loopback = freePort();
        int udp = freePort();
        Ports bindings = new Ports();
        bindings.bind(ExposedPort.tcp(80), Ports.Binding.bindPort(fixed));
        bindings.bind(ExposedPort.tcp(80), Ports.Binding.bindIpAndPort("127.0.0.1", loopback));
        bindings.bind(ExposedPort.udp(53), Ports.Binding.bindPort(udp));
        bindings.bind(ExposedPort.tcp(81), Ports.Binding.empty());
        String old = createWithBindings(bindings);
        docker.startContainerCmd(old).exec();
        docker.stopContainerCmd(old).withTimeout(0).exec();
        Map<String, List<String>> before = configuredBindings(old);

        ContainerDetailsDto d = service.inspect(hostId, endpoint, old);

        assertThat(d.ports()).containsExactlyInAnyOrder(
                new ContainerDetailsDto.Port(53, "udp", null, udp),
                new ContainerDetailsDto.Port(80, "tcp", null, fixed),
                new ContainerDetailsDto.Port(80, "tcp", "127.0.0.1", loopback),
                new ContainerDetailsDto.Port(81, "tcp", null, null, true));

        String recreated = service.recreateContainer(hostId, endpoint, old, editSpec(d, false)).id();
        extra.add(recreated);

        assertThat(configuredBindings(recreated)).isEqualTo(before);
        docker.startContainerCmd(recreated).exec();
        assertThat(service.inspect(hostId, endpoint, recreated).ports())
                .filteredOn(p -> p.containerPort() == 81)
                .isNotEmpty().allSatisfy(p -> {
                    assertThat(p.dynamic()).isTrue();
                    assertThat(p.hostPort()).isPositive();
                });
    }

    @Test
    void recreateOfAStoppedContainerOntoATakenPortFailsAndKeepsTheContainer() throws Exception {
        int port = freePort();
        Ports bindings = new Ports();
        bindings.bind(ExposedPort.tcp(80), Ports.Binding.bindPort(port));
        String old = createWithBindings(bindings);
        docker.startContainerCmd(createWithBindings(bindings)).exec();
        ContainerDetailsDto d = service.inspect(hostId, endpoint, old);
        ContainerCreateSpec spec = editSpec(d, false);

        String recreated = service.recreateContainer(hostId, endpoint, old, spec).id();
        extra.add(recreated);

        assertThatThrownBy(() -> service.startContainer(hostId, endpoint, recreated))
                .isInstanceOf(DockerConnectionException.class);
        assertThat(configuredBindings(recreated)).containsEntry("80/tcp", List.of("|" + port));
    }
}
