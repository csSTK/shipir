package dev.bethge.shipir.compose.validation;

import dev.bethge.shipir.compose.DeploymentProperties;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeExecutionException;
import dev.bethge.shipir.compose.execution.ComposeExecutionService;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.NetworkService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.NetworkDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Top-level networks (shipr-miho.5): no host/none, no macvlan/ipvlan, external or named networks must belong to the project. */
class ComposeSecurityPolicyNetworksTest {

    @TempDir
    Path tmp;

    private final UUID host = UUID.randomUUID();
    private final DockerEndpoint endpoint = new DockerEndpoint.Local("unix:///var/run/docker.sock");
    private ComposeExecutionService execution;
    private NetworkService networks;
    private ComposeSecurityPolicy policy;

    @BeforeEach
    void setUp() {
        ComposeFileRepository files = new ComposeFileRepository(new DeploymentProperties(tmp));
        files.write(host, "web", "services: {}\n", null);
        execution = mock(ComposeExecutionService.class);
        networks = mock(NetworkService.class);
        policy = new ComposeSecurityPolicy(execution, files, mock(VolumeService.class), networks);
    }

    private void config(String networksJson) {
        when(execution.execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any(), any(), any()))
                .thenReturn(new ComposeProcessResult(0, false, List.of("{\"name\":\"web\","
                        + "\"services\":{\"a\":{\"image\":\"alpine\",\"networks\":{\"n\":null}}},\"networks\":" + networksJson + "}")));
    }

    private static NetworkDto net(String name, String driver, String project) {
        return new NetworkDto("id-" + name, name, driver, "local", null, false, 0, project);
    }

    private List<String> run() {
        return policy.violations(host, "web", endpoint, null);
    }

    @Test
    void deniesExternalHostNetwork() {
        config("{\"n\":{\"name\":\"host\",\"external\":true}}");
        assertThat(run()).containsExactly("network n: predefined network host not allowed");
        verify(networks, never()).list(any(), any());
    }

    @Test
    void deniesExternalNoneNetwork() {
        config("{\"n\":{\"name\":\"none\",\"external\":true}}");
        assertThat(run()).containsExactly("network n: predefined network none not allowed");
    }

    @Test
    void deniesHostNameEvenWhenNotExternal() {
        config("{\"n\":{\"name\":\"host\"}}");
        assertThat(run()).containsExactly("network n: predefined network host not allowed");
    }

    @Test
    void deniesMacvlanAndIpvlanAndOverlayDrivers() {
        config("{\"a\":{\"name\":\"web_a\",\"driver\":\"macvlan\",\"driver_opts\":{\"parent\":\"eth0\"}},"
                + "\"b\":{\"name\":\"web_b\",\"driver\":\"ipvlan\"},\"c\":{\"name\":\"web_c\",\"driver\":\"overlay\"}}");
        assertThat(run()).containsExactly("network a: driver macvlan not allowed (only bridge)",
                "network b: driver ipvlan not allowed (only bridge)", "network c: driver overlay not allowed (only bridge)");
    }

    @Test
    void deniesExternalNetworkOfAnotherProject() {
        config("{\"n\":{\"name\":\"other_default\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("other_default", "bridge", "other")));
        assertThat(run()).containsExactly("network n: external network other_default does not belong to this deployment");
    }

    @Test
    void deniesExternalNetworkWithoutProjectLabelAndMissingNetwork() {
        config("{\"a\":{\"name\":\"plain\",\"external\":true},\"b\":{\"name\":\"ghost\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("plain", "bridge", null)));
        assertThat(run()).containsExactly("network a: external network plain does not belong to this deployment",
                "network b: external network ghost does not belong to this deployment");
    }


    @Test
    void allowsExternalNetworkWithShipirRoleLabelButNotAnUnlabelledOne() {
        config("{\"r\":{\"name\":\"admin_net\",\"external\":true},\"h\":{\"name\":\"hand_made\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(
                new NetworkDto("1", "admin_net", "bridge", "local", null, false, 0, null, "admin-created"),
                net("hand_made", "bridge", null)));
        assertThat(run()).containsExactly("network h: external network hand_made does not belong to this deployment");
    }

    @Test
    void roleLabelDoesNotExcuseDriverOrPredefinedNetworkChecks() {
        config("{\"r\":{\"name\":\"admin_net\",\"external\":true,\"driver\":\"macvlan\"},\"h\":{\"name\":\"host\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(
                new NetworkDto("1", "admin_net", "macvlan", "local", null, false, 0, null, "admin-created")));
        assertThat(run()).containsExactly("network r: driver macvlan not allowed (only bridge)",
                "network h: predefined network host not allowed");
    }

    private void configWithMode(String mode) {
        when(execution.execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any(), any(), any()))
                .thenReturn(new ComposeProcessResult(0, false, List.of(
                        "{\"name\":\"web\",\"services\":{\"a\":{\"image\":\"alpine\",\"network_mode\":\"" + mode + "\"}}}")));
    }

    @Test
    void deniesPlainNameNetworkModeOfForeignMacvlanOrMissingNetwork() {
        when(networks.list(host, endpoint)).thenReturn(List.of(net("other_default", "bridge", "other"), net("web_lan", "macvlan", "web")));
        configWithMode("other_default");
        assertThat(run()).containsExactly("a: network_mode other_default does not belong to this deployment");
        configWithMode("web_lan");
        assertThat(run()).containsExactly("a: network_mode web_lan uses driver macvlan (only bridge)");
        configWithMode("ghost");
        assertThat(run()).containsExactly("a: network_mode ghost does not belong to this deployment");
    }

    @Test
    void allowsNetworkModeOfOwnNetworkBridgeNoneServiceAndProxy() {
        when(networks.list(host, endpoint)).thenReturn(List.of(net("web_default", "bridge", "web")));
        for (String mode : List.of("web_default", "bridge", "none", "service:b", "shipir-proxy")) {
            configWithMode(mode);
            assertThat(run()).as(mode).isEmpty();
        }
    }

    @Test
    void deniesRoleLabelWithAnotherValue() {
        config("{\"n\":{\"name\":\"odd\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(
                new NetworkDto("1", "odd", "bridge", "local", null, false, 0, null, "vulnerability-scan")));
        assertThat(run()).containsExactly("network n: external network odd does not belong to this deployment");
    }

    @Test
    void deniesServiceLevelNetworkEntryWithAliasThatResolvesToForeignOrHostNetwork() {
        when(execution.execute(any(), any(), eq(ComposeCommand.CONFIG_JSON), any(), any(), any(), any(), any()))
                .thenReturn(new ComposeProcessResult(0, false, List.of("{\"name\":\"web\",\"services\":{\"a\":{\"image\":\"alpine\","
                        + "\"networks\":{\"f\":{\"aliases\":[\"x\"],\"ipv4_address\":\"10.0.0.5\"},\"h\":{\"aliases\":[\"y\"]}}}},"
                        + "\"networks\":{\"f\":{\"name\":\"other_default\",\"external\":true},\"h\":{\"name\":\"host\",\"external\":true}}}")));
        when(networks.list(host, endpoint)).thenReturn(List.of(net("other_default", "bridge", "other")));
        assertThat(run()).containsExactly("network h: predefined network host not allowed",
                "network f: external network other_default does not belong to this deployment");
    }
    @Test
    void deniesNamedNetworkThatIsAnotherProjectsNetwork() {
        config("{\"n\":{\"name\":\"other_default\"}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("other_default", "bridge", "other")));
        assertThat(run()).containsExactly("network n: network other_default belongs to another deployment or is not managed by Compose");
    }

    @Test
    void allowsOwnDefaultNetworkExternalNetworkWithOwnLabelAndNewNames() {
        config("{\"n\":{\"name\":\"web_default\"},\"e\":{\"name\":\"web_shared\",\"external\":true},\"f\":{\"name\":\"fresh\"}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("web_default", "bridge", "web"), net("web_shared", "bridge", "web")));
        assertThat(run()).isEmpty();
    }

    @Test
    void allowsTheExternalShipirProxyNetworkAndBridge() {
        config("{\"p\":{\"name\":\"shipir-proxy\",\"external\":true},\"b\":{\"name\":\"bridge\",\"external\":true}}");
        assertThat(run()).isEmpty();
        verify(networks, never()).list(any(), any());
    }

    @Test
    void failsClosedWhenTheHostCannotBeAsked() {
        config("{\"n\":{\"name\":\"web_shared\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "down", null));
        assertThatThrownBy(this::run).isInstanceOf(ComposeExecutionException.class);
    }

    @Test
    void doesNotAskDockerWithoutTopLevelNetworks() {
        config("{}");
        assertThat(run()).isEmpty();
        verify(networks, never()).list(any(), any());
    }
}
