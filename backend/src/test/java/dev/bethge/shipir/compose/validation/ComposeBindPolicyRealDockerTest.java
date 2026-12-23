package dev.bethge.shipir.compose.validation;

import dev.bethge.shipir.DockerSupport;
import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.compose.DeploymentProperties;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeProperties;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.DockerProperties;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ContainerServiceImpl;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeServiceImpl;
import dev.bethge.shipir.host.ProxyImageGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Real daemon, everything below a throwaway directory (skipped without Docker): a deployment that once had a bind mount
 * planted a symlink to another folder; neither a later run nor a restart may give a non-ADMIN that folder.
 */
class ComposeBindPolicyRealDockerTest {

    private static final String IMAGE = "alpine:3.20";

    @TempDir
    Path tmp;

    private final UUID hostId = UUID.randomUUID();
    private final String name = "shipir-bind-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<String> volumesToRemove = new ArrayList<>();
    private ComposeFileRepository files;
    private ComposeExecutionService execution;
    private DockerEndpoint endpoint;
    private DockerHostConnectionManager manager;
    private ContainerService containers;
    private ComposeSecurityPolicy policy;
    private boolean started;

    @BeforeEach
    void setUp() throws Exception {
        DockerSupport.assumeAvailable();
        DockerSupport.assumeComposeCli();
        files = new ComposeFileRepository(new DeploymentProperties(tmp.resolve("stacks")));
        execution = new ComposeExecutionService(files, new ComposeProperties(Duration.ofMinutes(2), List.of()), List::of);
        manager = new DockerHostConnectionManager(
                new DockerProperties(DockerSupport.socket(), Duration.ofSeconds(5), Duration.ofSeconds(20)));
        endpoint = manager.localEndpoint();
        containers = new ContainerServiceImpl(manager);
        policy = new ComposeSecurityPolicy(execution, files, new VolumeServiceImpl(manager), mock(NetworkService.class),
                containers, mock(ProxyImageGuard.class));
        var docker = DockerClientFactory.instance().client();
        try {
            docker.inspectImageCmd(IMAGE).exec();
        } catch (Exception notPresent) {
            docker.pullImageCmd(IMAGE).start().awaitCompletion();
        }
    }

    @AfterEach
    void tearDown() {
        if (started) {
            run(ComposeCommand.DOWN);
        }
        volumesToRemove.forEach(v -> DockerClientFactory.instance().client().removeVolumeCmd(v).exec());
        if (manager != null) {
            manager.evict(hostId);
        }
    }

    private void compose(String yaml) {
        files.write(hostId, name, yaml, null);
    }

    private void run(ComposeCommand command) {
        List<String> out = new ArrayList<>();
        var result = execution.execute(hostId, name, command, endpoint, out::add, null, null);
        assertThat(result.success()).as(String.join("\n", out)).isTrue();
    }

    private List<String> violations() {
        return policy.violations(hostId, name, endpoint, null);
    }

    @Test
    void plantedSymlinkCannotBeReachedByALaterRunOrARestart() throws IOException, InterruptedException {
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        Files.writeString(outside.resolve("marker"), "secret");
        String planting = "services:\n  a:\n    image: %s\n    command: [sh, -c, 'ln -s %s /w/x; sleep 300']\n    volumes: ['.:/w']\n"
                .formatted(IMAGE, outside);
        compose(planting);
        // the deployment that would plant the symlink is refused in the first place ...
        assertThat(violations()).singleElement().asString().contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER);

        // ... but one deployed before this rule (or by an ADMIN) may already exist
        run(ComposeCommand.UP);
        started = true;
        Path dir = files.deploymentDir(hostId, name);
        for (int i = 0; i < 100 && !Files.isSymbolicLink(dir.resolve("x")); i++) {
            Thread.sleep(100);
        }
        assertThat(Files.isSymbolicLink(dir.resolve("x"))).isTrue();

        compose("services:\n  b:\n    image: " + IMAGE + "\n    command: sleep 300\n    volumes: ['./x:/h']\n");
        assertThat(violations()).isNotEmpty().allMatch(v -> v.contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER));

        // a file without binds: compose could still carry the old container's mount over
        compose("services:\n  a:\n    image: " + IMAGE + "\n    command: sleep 300\n");
        assertThatThrownBy(this::violations).isInstanceOfSatisfying(DeploymentException.class,
                e -> assertThat(e.getMessage()).contains("stop it first"));

        // a restart resolves the source again, so it is judged by what the container mounts
        String id = containers.listContainers(hostId, endpoint).stream().filter(c -> name.equals(c.composeProject()))
                .findFirst().orElseThrow().id();
        assertThat(containers.bindSources(hostId, endpoint, id))
                .isNotEmpty().allMatch(s -> Path.of(s).startsWith(dir));

        run(ComposeCommand.DOWN);
        started = false;
        assertThat(violations()).isEmpty();
    }

    /** A tmpfs-less, non-bind host-access volume (a block filesystem option) is inherited just like a bind. */
    @Test
    void hostAccessVolumeOfAnOldContainerIsRefusedAfterTheFileDropsIt() throws IOException {
        Path lower = Files.createDirectory(tmp.resolve("lower"));
        Path other = Files.createDirectory(tmp.resolve("other"));
        var docker = DockerClientFactory.instance().client();
        docker.createVolumeCmd().withName(name + "_over").withLabels(Map.of("com.docker.compose.project", name))
                .withDriverOpts(Map.of("type", "overlay", "o", "lowerdir=" + lower + ":" + other, "device", "overlay")).exec();
        volumesToRemove.add(name + "_over");
        compose("services:\n  a:\n    image: " + IMAGE + "\n    command: sleep 300\n    volumes: [over:/d]\nvolumes:\n  over: {}\n");
        run(ComposeCommand.UP);
        started = true;

        compose("services:\n  a:\n    image: " + IMAGE + "\n    command: sleep 300\n");
        assertThatThrownBy(this::violations).isInstanceOfSatisfying(DeploymentException.class,
                e -> assertThat(e.details()).singleElement().asString().contains("still mounts", "volume " + name + "_over"));
    }

    @Test
    void existingVolumeOfTheDeploymentThatBindsAFolderIsRefused() throws IOException {
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        var docker = DockerClientFactory.instance().client();
        docker.createVolumeCmd().withName(name + "_data").withLabels(Map.of("com.docker.compose.project", name))
                .withDriverOpts(Map.of("type", "none", "o", "bind", "device", outside.toString())).exec();
        volumesToRemove.add(name + "_data");
        docker.createVolumeCmd().withName(name + "_plain").withLabels(Map.of("com.docker.compose.project", name)).exec();
        volumesToRemove.add(name + "_plain");
        compose("services:\n  a:\n    image: " + IMAGE + "\n    volumes: [data:/d, plain:/p, later:/l]\n"
                + "volumes:\n  data: {}\n  plain: {}\n  later: {}\n");

        assertThat(violations()).singleElement().asString().startsWith("volume data: ").contains(name + "_data");
    }
}
