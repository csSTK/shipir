package dev.bethge.shipir.docker.client;

import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.dto.CreatedResourceDto;
import dev.bethge.shipir.docker.dto.PruneCandidateDto;
import dev.bethge.shipir.docker.dto.VolumeCreateSpec;
import dev.bethge.shipir.docker.dto.VolumeDto;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface VolumeService {

    /** All volumes of the host with usage derived from the container list. Throws {@code DockerConnectionException}. */
    List<VolumeDto> list(UUID hostId, DockerEndpoint endpoint);

    /** Removes a volume, never forced. Throws {@code DockerConnectionException} with NOT_FOUND or IN_USE. */
    void removeVolume(UUID hostId, DockerEndpoint endpoint, String name);

    /** Creates a volume; NAME_TAKEN if one with that name exists (Docker itself would silently reuse it). */
    CreatedResourceDto createVolume(UUID hostId, DockerEndpoint endpoint, VolumeCreateSpec spec);

    /**
     * True when mounting the volume gives more than plain volume storage: a driver other than {@code local}, or local
     * driver options that bind a path or mount a filesystem other than tmpfs (same rule as for Compose files). False for
     * a volume that does not exist. Throws {@code DockerConnectionException} when it cannot be inspected.
     */
    boolean grantsHostAccess(UUID hostId, DockerEndpoint endpoint, String name);

    /**
     * Names of the host's volumes for which {@link #grantsHostAccess} is true, from one volume listing. Throws
     * {@code DockerConnectionException}.
     */
    Set<String> listHostAccessVolumes(UUID hostId, DockerEndpoint endpoint);

    /** Volumes a prune removes: not mounted by any container (any state). {@code composeProject} is the Compose label. */
    List<PruneCandidateDto> listPrunable(UUID hostId, DockerEndpoint endpoint);
}
