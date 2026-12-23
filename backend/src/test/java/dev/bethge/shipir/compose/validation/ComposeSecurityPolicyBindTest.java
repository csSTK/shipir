package dev.bethge.shipir.compose.validation;

import dev.bethge.shipir.compose.DeploymentException;
import dev.bethge.shipir.compose.DeploymentProperties;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionException;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.host.ProxyImageGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Bind mounts need the ADMIN role on every host, local or remote: the Docker daemon resolves the source again at every
 * container start, so no check of a path can keep it inside the deployment directory.
 */
class ComposeSecurityPolicyBindTest {

    @TempDir
    Path tmp;

    private final UUID host = UUID.randomUUID();
    private final DockerEndpoint local = new DockerEndpoint.Local("unix:///var/run/docker.sock");
    private final DockerEndpoint tcp = new DockerEndpoint.Tcp("remote.example", 2376, null);
    private ComposeExecutionService execution;
    private ContainerService containers;
    private VolumeService volumes;
    private ComposeSecurityPolicy policy;
    private Path dir;

    @BeforeEach
    void setUp() {
        ComposeFileRepository files = new ComposeFileRepository(new DeploymentProperties(tmp));
        files.write(host, "web", "services: {}\n", null);
        dir = files.deploymentDir(host, "web");
        execution = mock(ComposeExecutionService.class);
        containers = mock(ContainerService.class);
        volumes = mock(VolumeService.class);
        policy = new ComposeSecurityPolicy(execution, files, volumes, mock(NetworkService.class),
                containers, mock(ProxyImageGuard.class));
    }

    private List<String> check(String json) {
        return ComposeSecurityPolicy.violationsOf(JsonMapper.builder().build().readTree(json), dir);
    }

    private String service(String volumes) {
        return "{\"services\":{\"x\":{\"image\":\"alpine\",\"volumes\":" + volumes + "}}}";
    }

    private String bind(String source) {
        return service("[{\"type\":\"bind\",\"source\":\"" + source + "\",\"target\":\"/d\"}]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/srv/data", "/etc", "/var/run/docker.sock", "./x", "."})
    void deniesEveryBind(String source) {
        assertThat(check(bind(source))).singleElement().asString()
                .startsWith("x: ").contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER).endsWith(source);
    }

    /** Also a Git checkout's working tree and its metadata ({@code <dir>/repo(/.git)}). */
    @ParameterizedTest
    @ValueSource(strings = {"", "/data", "/repo", "/repo/.git"})
    void deniesBindInsideTheDeploymentDirectory(String inside) {
        assertThat(check(bind(dir + inside))).singleElement().asString().contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"none\",\"o\":\"bind\",\"device\":\"DIR/data\"}",
            "{\"type\":\"bind\",\"o\":\"rbind\",\"device\":\"DIR\"}",
            "{\"o\":\"bind\",\"device\":\"DIR/data\"}",
            "{\"type\":\"none\",\"device\":\"DIR/data\"}",
            "{\"type\":\"ext4\",\"o\":\"bind\",\"device\":\"DIR/data\"}"})
    void deniesBindViaVolumeDriverOpts(String opts) {
        String json = "{\"volumes\":{\"v\":{\"driver_opts\":" + opts.replace("DIR", dir.toString()) + "}}}";
        assertThat(check(json)).singleElement().asString()
                .startsWith("volume v: ").contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER);
    }

    @Test
    void allowsNamedVolumesAndTmpfs() {
        assertThat(check(service("[{\"type\":\"volume\",\"source\":\"data\",\"target\":\"/d\"},"
                + "{\"type\":\"tmpfs\",\"target\":\"/t\"}]"))).isEmpty();
    }

    /** Compose bind-mounts a file-backed secret or config too, so the daemon follows a swapped symlink there as well. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"secrets|secret k|use environment: or ask an admin",
            "configs|config k|use content: or environment:, or ask an admin"})
    void deniesFileBackedSecretOrConfigMountedByAService(String section, String subject, String advice) {
        String json = "{\"services\":{\"x\":{\"image\":\"a\",\"" + section + "\":[{\"source\":\"k\"}]}},\""
                + section + "\":{\"k\":{\"name\":\"web_k\",\"file\":\"" + dir + "/k.txt\"}}}";
        assertThat(check(json)).containsExactly(
                "x: " + subject + " from a file needs the ADMIN role (" + advice + "): " + dir + "/k.txt");
    }

    @Test
    void allowsSecretsAndConfigsThatAreNotMountedFromAFile() {
        String json = "{\"services\":{\"x\":{\"image\":\"a\",\"secrets\":[{\"source\":\"e\"}],\"configs\":[{\"source\":\"c\"}]}},"
                + "\"secrets\":{\"e\":{\"environment\":\"TOKEN\"},\"onlyBuild\":{\"file\":\"" + dir + "/b.txt\"}},"
                + "\"configs\":{\"c\":{\"content\":\"a=1\"}}}";
        assertThat(check(json)).isEmpty();
    }

    private void config(String json) {
        when(execution.execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any(), any(), any()))
                .thenReturn(new ComposeProcessResult(0, false, List.of(json)));
    }

    private static final String PLAIN = "{\"name\":\"web\",\"services\":{\"x\":{\"image\":\"alpine\"}}}";

    private static ContainerDto container(String id, String project) {
        return new ContainerDto(id, id, "alpine", "running", "up", null, null, List.of(), project, "x", null, null);
    }

    @Test
    void theRuleIsTheSameOnLocalAndRemoteHosts() {
        config("{\"name\":\"web\",\"services\":{\"x\":{\"image\":\"alpine\",\"volumes\":[{\"type\":\"bind\",\"source\":\""
                + dir + "/data\",\"target\":\"/d\"}]}}}");
        for (DockerEndpoint endpoint : List.of(local, tcp)) {
            assertThat(policy.violations(host, "web", endpoint, null)).singleElement().asString()
                    .contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER);
        }
    }

    private static ContainerDetailsDto mounting(String... volumes) {
        return new ContainerDetailsDto("old", "old", "alpine", "running", null, null, 0, null, List.of(), List.of(),
                false, false, List.of(), Arrays.stream(volumes)
                .map(v -> new ContainerDetailsDto.Mount("volume", v, "/var/lib/docker/volumes/" + v, "/" + v, false)).toList(),
                Map.of(), List.of(), List.of(), null, "web", "x");
    }

    private void oldContainer(List<String> bindSources, String... volumes) {
        config(PLAIN);
        when(containers.listContainers(host, local)).thenReturn(List.of(container("old", "web"), container("other", "blog")));
        when(containers.bindSources(host, local, "old")).thenReturn(bindSources);
        when(containers.inspect(host, local, "old")).thenReturn(mounting(volumes));
    }

    private void assertStillMounted(String... details) {
        assertThatThrownBy(() -> policy.violations(host, "web", local, null))
                .isInstanceOfSatisfying(DeploymentException.class, e -> {
                    assertThat(e.code()).isEqualTo("REMOTE_BIND_MOUNT_DENIED");
                    assertThat(e.getMessage()).contains("stop it first, then save and deploy again").doesNotContain("named volume");
                    assertThat(e.details()).containsExactly(details);
                });
    }

    /** Compose carries mounts of the old container into the new one when the image declares a volume at that path. */
    @Test
    void refusesARunWhileAContainerOfTheProjectStillHasAFolderMounted() {
        oldContainer(List.of("/srv/data"));
        assertStillMounted("container old: still mounts files of the server: /srv/data");
    }

    /** An overlay, block device, network or plugin volume is no bind, yet carries over the same way. */
    @Test
    void refusesARunWhileAContainerOfTheProjectStillHasAHostAccessVolumeMounted() {
        oldContainer(List.of(), "plain", "overlaid");
        when(volumes.grantsHostAccess(host, local, "overlaid")).thenReturn(true);
        assertStillMounted("container old: still mounts files of the server: volume overlaid");
    }

    @Test
    void plainVolumesOfAnExistingContainerDoNotBlockTheRun() {
        oldContainer(List.of(), "plain");
        assertThat(policy.violations(host, "web", local, null)).isEmpty();
    }

    @Test
    void refusesTheRunWhenAMountedVolumeCannotBeInspected() {
        oldContainer(List.of(), "plain");
        when(volumes.grantsHostAccess(host, local, "plain"))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "gone", null));
        assertThatThrownBy(() -> policy.violations(host, "web", local, null)).isInstanceOf(ComposeExecutionException.class);
    }

    /** A file that still names a mount gets the ordinary refusal, which says what to change. */
    @Test
    void reportsTheViolationsOfTheFileBeforeTheOldContainers() {
        oldContainer(List.of("/srv/data"));
        config("{\"name\":\"web\",\"services\":{\"x\":{\"privileged\":true}}}");
        assertThat(policy.violations(host, "web", local, null)).containsExactly("x: privileged");
    }

    @Test
    void refusesTheRunWhenExistingContainersCannotBeChecked() {
        config(PLAIN);
        when(containers.listContainers(host, local))
                .thenThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null));
        assertThatThrownBy(() -> policy.violations(host, "web", local, null)).isInstanceOf(ComposeExecutionException.class);
    }

    @Test
    void aContainerThatVanishedMeanwhileDoesNotBlockTheRun() {
        config(PLAIN);
        when(containers.listContainers(host, local)).thenReturn(List.of(container("gone", "web")));
        when(containers.bindSources(host, local, "gone"))
                .thenThrow(new DockerConnectionException(DockerErrorCode.NOT_FOUND, "gone", null));
        assertThat(policy.violations(host, "web", local, null)).isEmpty();
    }

    @Test
    void symlinkPlantedInTheDeploymentDirectoryIsNotFollowedByAnyRule() throws IOException {
        Files.createSymbolicLink(dir.resolve("x"), Path.of("/"));
        assertThat(check(bind(dir + "/x"))).singleElement().asString().contains(ComposeSecurityPolicy.REMOTE_BIND_MARKER);
    }
}
