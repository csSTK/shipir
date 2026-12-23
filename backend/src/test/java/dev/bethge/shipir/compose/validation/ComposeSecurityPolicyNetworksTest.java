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
        policy = new ComposeSecurityPolicy(execution, files, mock(VolumeService.class), networks, mock(dev.bethge.shipir.docker.client.ContainerService.class), mock(dev.bethge.shipir.host.ProxyImageGuard.class));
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
    void allowsNetworkModeOfOwnNetworkBridgeNoneAndService() {
        when(networks.list(host, endpoint)).thenReturn(List.of(net("web_default", "bridge", "web")));
        for (String mode : List.of("web_default", "bridge", "none", "service:b")) {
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
    void allowsTheExternalBridgeNetworkWithoutALookup() {
        config("{\"b\":{\"name\":\"bridge\",\"external\":true}}");
        assertThat(run()).isEmpty();
        verify(networks, never()).list(any(), any());
    }

    /** shipr-kqbc.90: only Shipir's managed proxy path attaches to shipir-proxy; the refusal needs no host lookup (fails closed). */
    @Test
    void deniesTheShipirProxyNetworkInEveryFormWithoutAskingTheHost() {
        for (String net : List.of("{\"p\":{\"name\":\"shipir-proxy\",\"external\":true}}",
                "{\"p\":{\"name\":\"shipir-proxy\"}}", "{\"shipir-proxy\":{\"external\":true}}")) {
            config(net);
            assertThat(run()).as(net).hasSize(1).allSatisfy(v -> assertThat(v)
                    .contains("shipir-proxy").contains("managed by Shipir").contains("Domains"));
        }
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

    @Test
    void deniesExistingOwnNetworkWhoseRealDriverIsNotBridge() {
        config("{\"n\":{\"name\":\"web_lan\"},\"e\":{\"name\":\"web_ext\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("web_lan", "macvlan", "web"), net("web_ext", "ipvlan", "web")));
        assertThat(run()).containsExactly("network n: network web_lan uses driver macvlan (only bridge)",
                "network e: network web_ext uses driver ipvlan (only bridge)");
    }

    @Test
    void allowsExistingAdminCreatedNetworkOfAnyDriverLikeNetworkMode() {
        config("{\"e\":{\"name\":\"admin_lan\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(
                new NetworkDto("1", "admin_lan", "macvlan", "local", null, false, 0, null, "admin-created")));
        assertThat(run()).isEmpty();
    }

    @Test
    void deniesBridgeDriverOptionsAndIpamOptions() {
        config("{\"a\":{\"name\":\"web_a\",\"driver\":\"bridge\",\"driver_opts\":{\"com.docker.network.bridge.name\":\"docker0\"}},"
                + "\"b\":{\"name\":\"web_b\",\"ipam\":{\"driver\":\"custom\"}},"
                + "\"c\":{\"name\":\"web_c\",\"ipam\":{\"options\":{\"k\":\"v\"}}}}");
        assertThat(run()).containsExactly("network a: driver_opts not allowed",
                "network b: ipam driver custom not allowed", "network c: ipam options not allowed");
    }

    @Test
    void allowsEmptyIpamDefaultIpamDriverAndSubnetConfig() {
        config("{\"a\":{\"name\":\"web_a\",\"ipam\":{}},\"b\":{\"name\":\"web_b\",\"driver_opts\":{},"
                + "\"ipam\":{\"driver\":\"default\",\"config\":[{\"subnet\":\"10.9.0.0/24\"}]}}}");
        assertThat(run()).isEmpty();
    }

    @Test
    void deniesNetworkNameThatIsAnIdOrIdPrefixOfAnotherNetwork() {
        String id = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2";
        config("{\"f\":{\"name\":\"" + id + "\",\"external\":true},\"p\":{\"name\":\"a1b2c3d4\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(new NetworkDto(id, "foreign", "bridge", "local", null, false, 0, "other")));
        assertThat(run()).containsExactly("network f: name " + id + " is the id of another network",
                "network p: name a1b2c3d4 is the id of another network");
        configWithMode(id);
        assertThat(run()).containsExactly("a: network_mode " + id + " is the id of another network");
    }

    private static final String OTHER_ID = "cafe00112233445566778899aabbccddeeff00112233445566778899aabbccdd";

    @Test
    void allowsHexLookingNameOfAnExistingNetworkEvenIfAnotherIdStartsWithIt() {
        config("{\"n\":{\"name\":\"cafe\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(
                new NetworkDto("1", "cafe", "bridge", "local", null, false, 0, "web"),
                new NetworkDto(OTHER_ID, "foreign", "bridge", "local", null, false, 0, "other")));
        assertThat(run()).isEmpty();
    }

    @Test
    void allowsDeclaredNewNetworkWithHexLookingNameEvenIfAnotherIdStartsWithIt() {
        config("{\"n\":{\"name\":\"cafe\"}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(new NetworkDto(OTHER_ID, "foreign", "bridge", "local", null, false, 0, "other")));
        assertThat(run()).isEmpty();
    }

    @Test
    void deniesExternalOrNetworkModeNameThatExistsOnlyAsAnIdPrefix() {
        config("{\"n\":{\"name\":\"cafe\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(new NetworkDto(OTHER_ID, "foreign", "bridge", "local", null, false, 0, "other")));
        assertThat(run()).containsExactly("network n: name cafe is the id of another network");
        configWithMode("cafe");
        assertThat(run()).containsExactly("a: network_mode cafe is the id of another network");
    }

    @Test
    void deniesFullIdOfAnotherNetworkEvenWhenSomeNetworkHasThatName() {
        config("{\"n\":{\"name\":\"" + OTHER_ID + "\"}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(
                new NetworkDto(OTHER_ID, "foreign", "bridge", "local", null, false, 0, "other"),
                new NetworkDto("2", OTHER_ID, "bridge", "local", null, false, 0, "web")));
        assertThat(run()).containsExactly("network n: name " + OTHER_ID + " is the id of another network");
    }

    @Test
    void deniesExistingNetworkWithUnknownDriverFailClosed() {
        config("{\"n\":{\"name\":\"web_x\"},\"e\":{\"name\":\"web_y\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("web_x", null, "web"), net("web_y", "", "web")));
        assertThat(run()).containsExactly("network n: the driver of network web_x is unknown (only bridge networks are allowed)",
                "network e: the driver of network web_y is unknown (only bridge networks are allowed)");
        configWithMode("web_x");
        assertThat(run()).containsExactly("a: the driver of network web_x is unknown (only bridge networks are allowed)");
    }

    @Test
    void deniesNetworkModeShipirProxyWithoutAskingTheHost() {
        configWithMode("shipir-proxy");
        assertThat(run()).hasSize(1).allSatisfy(v -> assertThat(v).startsWith("a: network_mode shipir-proxy")
                .contains("managed by Shipir").contains("Domains"));
        verify(networks, never()).list(any(), any());
    }

    @Test
    void allowsNamesThatOnlyContainShipirProxy() {
        config("{\"n\":{\"name\":\"web_shipir-proxy\"},\"m\":{\"name\":\"shipir-proxy2\",\"external\":true}}");
        when(networks.list(host, endpoint)).thenReturn(List.of(net("web_shipir-proxy", "bridge", "web"), net("shipir-proxy2", "bridge", "web")));
        assertThat(run()).isEmpty();
    }
}
