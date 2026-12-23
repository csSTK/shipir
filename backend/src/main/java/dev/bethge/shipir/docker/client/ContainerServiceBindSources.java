package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The places of the host's filesystem a container mounts, see {@link ContainerService#bindSources}. The requested paths
 * and those the daemon shows are both listed: some daemons (Docker Desktop) show a translated path.
 */
final class ContainerServiceBindSources {

    private ContainerServiceBindSources() {
    }

    static List<String> find(DockerClient client, InspectContainerResponse container) {
        Set<String> sources = new LinkedHashSet<>();
        HostConfig host = container.getHostConfig();
        if (host != null && host.getBinds() != null) {
            for (Bind bind : host.getBinds()) {
                if (bind.getPath().startsWith("/")) { // anything else is a volume name, seen in the mounts below
                    sources.add(bind.getPath());
                }
            }
        }
        if (host != null && host.getMounts() != null) {
            for (Mount mount : host.getMounts()) {
                if (mount.getType() == MountType.BIND) {
                    sources.add(mount.getSource() == null ? "" : mount.getSource());
                }
            }
        }
        if (container.getMounts() != null) {
            for (InspectContainerResponse.Mount mount : container.getMounts()) {
                if (mount.getName() != null && !mount.getName().isEmpty()) {
                    VolumeServiceHostAccess.boundHostPath(client.inspectVolumeCmd(mount.getName()).exec())
                            .ifPresent(sources::add);
                } else if (mount.getSource() != null && !mount.getSource().isEmpty()) { // tmpfs has neither
                    sources.add(mount.getSource());
                }
            }
        }
        return List.copyOf(sources);
    }
}
