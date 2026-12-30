package dev.bethge.shipir.docker.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.List;

/**
 * One container (any state). {@code health} is {@code healthy}, {@code unhealthy}, {@code starting} or null
 * without healthcheck; {@code ports} look like {@code 8080:80/tcp} or {@code 80/tcp}; the compose fields
 * are null for containers not started by Compose. {@code imageId} is the ID of the image the container was created
 * from (may be null); when its tag has since moved to another image, Docker reports {@code image} as that ID.
 * {@code role} is the value of the {@link OneShotSpec#ROLE_LABEL} label, set only on Shipir's own one-shot helper
 * containers (e.g. the vulnerability scanner), null on every other container. {@code networkMode} is the daemon's
 * value ({@code bridge}, {@code host}, {@code none}, {@code container:<id>} or a network name; null if unknown); it is
 * for server-side checks and not part of the JSON.
 */
public record ContainerDto(
        String id,
        String name,
        String image,
        String state,
        String status,
        String health,
        Instant created,
        List<String> ports,
        String composeProject,
        String composeService,
        String imageId,
        String role,
        @JsonIgnore String networkMode) {

    public ContainerDto(String id, String name, String image, String state, String status, String health,
                        Instant created, List<String> ports, String composeProject, String composeService,
                        String imageId, String role) {
        this(id, name, image, state, status, health, created, ports, composeProject, composeService, imageId, role,
                null);
    }

    public ContainerDto(String id, String name, String image, String state, String status, String health,
                        Instant created, List<String> ports, String composeProject, String composeService,
                        String imageId) {
        this(id, name, image, state, status, health, created, ports, composeProject, composeService, imageId, null);
    }

    public ContainerDto(String id, String name, String image, String state, String status, String health,
                        Instant created, List<String> ports, String composeProject, String composeService) {
        this(id, name, image, state, status, health, created, ports, composeProject, composeService, null, null);
    }

    /** True when the container no longer runs the image its tag points to: Docker then shows the image ID instead. */
    public boolean runsUntaggedImage() {
        if (imageId == null || image == null || image.isBlank()) {
            return false;
        }
        String id = imageId.startsWith("sha256:") ? imageId.substring(7) : imageId;
        String shown = image.startsWith("sha256:") ? image.substring(7) : image;
        return shown.length() >= 12 && id.startsWith(shown);
    }
}
