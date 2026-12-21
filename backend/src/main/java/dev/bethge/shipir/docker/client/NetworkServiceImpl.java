package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.dto.CreatedResourceDto;
import dev.bethge.shipir.docker.dto.NetworkCreateSpec;
import dev.bethge.shipir.docker.dto.PruneCandidateDto;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.dto.NetworkDto;
import dev.bethge.shipir.docker.dto.OneShotSpec;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class NetworkServiceImpl implements NetworkService {

    private static final Set<String> BUILTIN = Set.of("bridge", "host", "none");

    private final DockerCallSupport calls;

    public NetworkServiceImpl(DockerHostConnectionManager manager) {
        this.calls = new DockerCallSupport(manager);
    }

    @Override
    public List<NetworkDto> list(UUID hostId, DockerEndpoint endpoint) {
        return calls.call(hostId, endpoint, client -> {
            Map<String, Integer> attached = new HashMap<>();
            for (Container c : client.listContainersCmd().withShowAll(true).exec()) {
                if (c.getNetworkSettings() == null || c.getNetworkSettings().getNetworks() == null) continue;
                c.getNetworkSettings().getNetworks().keySet().forEach(name -> attached.merge(name, 1, Integer::sum));
            }
            return client.listNetworksCmd().exec().stream()
                    .map(n -> toDto(n, attached.getOrDefault(n.getName(), 0)))
                    .toList();
        });
    }

    private static NetworkDto toDto(Network n, int containerCount) {
        return new NetworkDto(n.getId(), n.getName(), n.getDriver(), n.getScope(), subnet(n),
                Boolean.TRUE.equals(n.getInternal()), containerCount,
                n.getLabels() == null ? null : n.getLabels().get("com.docker.compose.project"),
                n.getLabels() == null ? null : n.getLabels().get(OneShotSpec.ROLE_LABEL));
    }

    private static String subnet(Network n) {
        if (n.getIpam() == null || n.getIpam().getConfig() == null) return null;
        return n.getIpam().getConfig().stream()
                .map(Network.Ipam.Config::getSubnet)
                .filter(s -> s != null && !s.isBlank())
                .findFirst().orElse(null);
    }

    @Override
    public void removeNetwork(UUID hostId, DockerEndpoint endpoint, String id) {
        calls.call(hostId, endpoint, client -> {
            String name = client.inspectNetworkCmd().withNetworkId(id).exec().getName();
            if (name != null && BUILTIN.contains(name)) {
                throw new DockerConnectionException(DockerErrorCode.BUILTIN_NETWORK,
                        "Built-in networks cannot be removed.", null);
            }
            try {
                client.removeNetworkCmd(id).exec();
            } catch (DockerException e) {
                // Docker answers 403 (not 409) when containers are still attached to the network.
                if (e.getHttpStatus() == 403) {
                    throw new DockerConnectionException(DockerErrorCode.IN_USE, "The network is in use.", e);
                }
                throw e;
            }
            return null;
        });
    }

    @Override
    public CreatedResourceDto createNetwork(UUID hostId, DockerEndpoint endpoint, NetworkCreateSpec spec) {
        return calls.call(hostId, endpoint, client -> {
            boolean exists = client.listNetworksCmd().withNameFilter(spec.name()).exec().stream()
                    .anyMatch(n -> spec.name().equals(n.getName()));
            if (exists) {
                throw new DockerConnectionException(DockerErrorCode.NAME_TAKEN, "The network name is taken.", null);
            }
            var cmd = client.createNetworkCmd().withName(spec.name()).withInternal(spec.internal());
            if (spec.driver() != null) {
                cmd.withDriver(spec.driver());
            }
            if (spec.role() != null) {
                cmd.withLabels(java.util.Map.of(OneShotSpec.ROLE_LABEL, spec.role()));
            }
            if (spec.subnet() != null) {
                cmd.withIpam(new Network.Ipam().withConfig(new Network.Ipam.Config().withSubnet(spec.subnet())));
            }
            try {
                return new CreatedResourceDto(cmd.exec().getId(), spec.name());
            } catch (ConflictException e) {
                throw new DockerConnectionException(DockerErrorCode.NAME_TAKEN, "The network name is taken.", e);
            }
        });
    }

    @Override
    public List<PruneCandidateDto> listPrunable(UUID hostId, DockerEndpoint endpoint) {
        return list(hostId, endpoint).stream()
                .filter(n -> n.containerCount() == 0 && !BUILTIN.contains(n.name()))
                .map(n -> new PruneCandidateDto(n.id(), n.name(), null, null))
                .toList();
    }

    @Override
    public void connectContainer(UUID hostId, DockerEndpoint endpoint, String networkId, String containerId) {
        calls.call(hostId, endpoint, client -> {
            Network network = client.inspectNetworkCmd().withNetworkId(networkId).exec();
            if (!isAttached(client, containerId, network.getName())) {
                try {
                    client.connectToNetworkCmd().withNetworkId(network.getId()).withContainerId(containerId).exec();
                } catch (DockerException e) {
                    // lost a race with another connect: the end state is what the caller asked for
                    if (!isAttached(client, containerId, network.getName())) throw e;
                }
            }
            return null;
        });
    }

    @Override
    public void disconnectContainer(UUID hostId, DockerEndpoint endpoint, String networkId, String containerId) {
        calls.call(hostId, endpoint, client -> {
            Network network = client.inspectNetworkCmd().withNetworkId(networkId).exec();
            if (isAttached(client, containerId, network.getName())) {
                try {
                    client.disconnectFromNetworkCmd().withNetworkId(network.getId()).withContainerId(containerId).exec();
                } catch (DockerException e) {
                    if (isAttached(client, containerId, network.getName())) throw e;
                }
            }
            return null;
        });
    }

    /**
     * Decided from the container's own inspect (keyed by network name), not from the network's container list,
     * which only shows running containers.
     */
    private static boolean isAttached(DockerClient client, String containerId, String networkName) {
        var settings = client.inspectContainerCmd(containerId).exec().getNetworkSettings();
        return settings != null && settings.getNetworks() != null && settings.getNetworks().containsKey(networkName);
    }
}
