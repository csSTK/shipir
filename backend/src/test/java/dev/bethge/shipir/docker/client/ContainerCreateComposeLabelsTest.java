package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.HostConfig;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import dev.bethge.shipir.docker.dto.ContainerCreateSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Answers;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import dev.bethge.shipir.docker.DockerConnectionException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A manually created container is never a Compose container: the {@code com.docker.compose.*} labels an image may
 * carry are overridden with blanks, so the container cannot pose as part of a (system-managed) deployment
 * (shipr-miho.12). Docker merges container labels over image labels, so blank values win.
 */
class ContainerCreateComposeLabelsTest {

    private final DockerEndpoint endpoint = new DockerEndpoint.Local("unix:///x.sock");
    private DockerHostConnectionManager manager;
    private DockerClient client;
    private CreateContainerCmd create;

    @BeforeEach
    void setUp() {
        manager = mock(DockerHostConnectionManager.class);
        client = mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
        // The call deadline is not under test here; a short one makes the mocks race the clock under CPU load.
        when(manager.readTimeout()).thenReturn(Duration.ofMinutes(1));
        DockerClientStubs.stubClient(manager, client);
        CreateContainerResponse created = mock(CreateContainerResponse.class);
        when(created.getId()).thenReturn("new1");
        create = mock(CreateContainerCmd.class, invocation ->
                invocation.getMethod().getName().equals("exec") ? created
                        : CreateContainerCmd.class.isAssignableFrom(invocation.getMethod().getReturnType())
                        ? invocation.getMock() : null);
        when(client.createContainerCmd(any())).thenReturn(create);
        when(client.inspectImageCmd(any()).exec().getId()).thenReturn("sha256:A");
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn("sha256:A");
    }

    private static ContainerCreateSpec spec() {
        return new ContainerCreateSpec("web", "evil/image:1", List.of(), Map.of(), List.of(), List.of(), List.of(),
                null, false, false, false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> sentLabels() {
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(create).withLabels(labels.capture());
        return labels.getValue();
    }

    @Test
    void createBlanksTheComposeIdentityLabelsAnImageCouldProvide() {
        new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec());

        assertThat(sentLabels()).containsEntry("com.docker.compose.project", "")
                .containsEntry("com.docker.compose.service", "")
                .containsEntry("com.docker.compose.project.working_dir", "");
    }

    @Test
    void recreateKeepsOtherLabelsButBlanksComposeIdentityEvenIfTheOldContainerHadThem() {
        InspectContainerResponse old = mock(InspectContainerResponse.class, Answers.RETURNS_DEEP_STUBS);
        when(old.getName()).thenReturn("/web");
        when(old.getState().getRunning()).thenReturn(false);
        when(old.getConfig().getImage()).thenReturn("evil/image:1");
        Map<String, String> oldLabels = new HashMap<>();
        oldLabels.put("com.docker.compose.project", "shipir-proxy");
        oldLabels.put("team", "ops");
        when(old.getConfig().getLabels()).thenReturn(oldLabels);
        when(old.getHostConfig()).thenReturn(HostConfig.newHostConfig());
        when(old.getMounts()).thenReturn(List.of());
        when(client.inspectContainerCmd("old1").exec()).thenReturn(old);

        new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint, "old1", spec());

        assertThat(sentLabels()).containsEntry("team", "ops").containsEntry("com.docker.compose.project", "")
                .containsEntry("com.docker.compose.service", "");
    }

    private void imageLabels(String image, Map<String, String> labels) {
        when(client.inspectImageCmd(image).exec().getConfig().getLabels()).thenReturn(labels);
    }

    @Test
    void createBlanksEveryShipirLabelTheImageProvides() {
        imageLabels("evil/image:1", Map.of("dev.bethge.shipir.role", "proxy", "dev.bethge.shipir.helper", "x",
                "other", "kept"));

        new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec());

        assertThat(sentLabels()).containsEntry("dev.bethge.shipir.role", "")
                .containsEntry("dev.bethge.shipir.helper", "").doesNotContainKey("other");
    }

    @Test
    void recreateBlanksImageProvidedShipirLabelsButKeepsOnesTheContainerOwns() {
        imageLabels("evil/image:1", Map.of("dev.bethge.shipir.role", "proxy"));
        InspectContainerResponse old = mock(InspectContainerResponse.class, Answers.RETURNS_DEEP_STUBS);
        when(old.getName()).thenReturn("/web");
        when(old.getState().getRunning()).thenReturn(false);
        when(old.getConfig().getImage()).thenReturn("evil/image:1");
        when(old.getImageId()).thenReturn("sha256:old");
        imageLabels("sha256:old", Map.of("dev.bethge.shipir.role", "proxy"));
        Map<String, String> oldLabels = new HashMap<>();
        oldLabels.put("dev.bethge.shipir.role", "proxy");
        oldLabels.put("dev.bethge.shipir.managed", "yes");
        when(old.getConfig().getLabels()).thenReturn(oldLabels);
        when(old.getHostConfig()).thenReturn(HostConfig.newHostConfig());
        when(old.getMounts()).thenReturn(List.of());
        when(client.inspectContainerCmd("old1").exec()).thenReturn(old);

        new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint, "old1", spec());

        assertThat(sentLabels()).containsEntry("dev.bethge.shipir.role", "")
                .containsEntry("dev.bethge.shipir.managed", "yes");
    }

    @Test
    void recreateWithNewImageBlanksShipirLabelsOfTheNewImage() {
        imageLabels("evil/image:1", Map.of("dev.bethge.shipir.role", "proxy"));
        InspectContainerResponse old = mock(InspectContainerResponse.class, Answers.RETURNS_DEEP_STUBS);
        when(old.getName()).thenReturn("/web");
        when(old.getState().getRunning()).thenReturn(false);
        when(old.getConfig().getImage()).thenReturn("good/image:1");
        when(old.getConfig().getLabels()).thenReturn(new HashMap<>());
        when(old.getHostConfig()).thenReturn(HostConfig.newHostConfig());
        when(old.getMounts()).thenReturn(List.of());
        when(client.inspectContainerCmd("old1").exec()).thenReturn(old);

        new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint, "old1", spec());

        assertThat(sentLabels()).containsEntry("dev.bethge.shipir.role", "");
    }

    private InspectContainerResponse oldContainer(Map<String, String> oldLabels) {
        InspectContainerResponse old = mock(InspectContainerResponse.class, Answers.RETURNS_DEEP_STUBS);
        when(old.getName()).thenReturn("/web");
        when(old.getState().getRunning()).thenReturn(true);
        when(old.getConfig().getImage()).thenReturn("evil/image:1");
        when(old.getImageId()).thenReturn("sha256:old");
        when(old.getConfig().getLabels()).thenReturn(oldLabels);
        when(old.getHostConfig()).thenReturn(HostConfig.newHostConfig());
        when(old.getMounts()).thenReturn(List.of());
        when(client.inspectContainerCmd("old1").exec()).thenReturn(old);
        return old;
    }

    @Test
    void recreateLooksUpTheOldContainersImageByIdSoARetaggedCleanImageDoesNotLetTheLabelSurvive() {
        imageLabels("evil/image:1", Map.of()); // the tag now points to a label-free image
        imageLabels("sha256:old", Map.of("dev.bethge.shipir.role", "proxy")); // the id still has the label
        oldContainer(new HashMap<>(Map.of("dev.bethge.shipir.role", "proxy")));

        new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint, "old1", spec());

        assertThat(sentLabels()).containsEntry("dev.bethge.shipir.role", "");
    }

    @Test
    void recreateBlanksEveryOldShipirLabelWhenTheOldImageCannotBeInspected() {
        imageLabels("evil/image:1", Map.of());
        when(client.inspectImageCmd("sha256:old")).thenThrow(new com.github.dockerjava.api.exception.NotFoundException("gone"));
        oldContainer(new HashMap<>(Map.of("dev.bethge.shipir.role", "proxy", "dev.bethge.shipir.managed", "yes",
                "team", "ops")));

        new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint, "old1", spec());

        assertThat(sentLabels()).containsEntry("dev.bethge.shipir.role", "").containsEntry("dev.bethge.shipir.managed", "")
                .containsEntry("team", "ops");
    }

    @Test
    void createRemovesTheNewContainerWhenItsImageIsNotTheInspectedOne() {
        when(client.inspectImageCmd("evil/image:1").exec().getId()).thenReturn("sha256:A");
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn("sha256:B");

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec()))
                .isInstanceOf(DockerConnectionException.class);

        verify(client).removeContainerCmd("new1");
    }

    @Test
    void recreateWithAMovedTagLeavesTheOldContainerUntouched() {
        when(client.inspectImageCmd("evil/image:1").exec().getId()).thenReturn("sha256:A");
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn("sha256:B");
        oldContainer(new HashMap<>());

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint,
                "old1", spec())).isInstanceOf(DockerConnectionException.class);

        verify(client).removeContainerCmd("new1");
        verify(client, never()).stopContainerCmd("old1");
        verify(client, never()).renameContainerCmd("old1");
    }

    @Test
    void createKeepsWorkingWhenTheCreatedContainerHasTheInspectedImage() {
        when(client.inspectImageCmd("evil/image:1").exec().getId()).thenReturn("sha256:A");
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn("sha256:A");

        var created = new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec());

        assertThat(created.id()).isEqualTo("new1");
        verify(client, never()).removeContainerCmd("new1");
    }

    @Test
    void aFailingVerificationInspectRemovesTheNewContainerAndKeepsTheOriginalError() {
        RuntimeException boom = new RuntimeException("inspect failed");
        when(client.inspectContainerCmd("new1").exec()).thenThrow(boom);

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec()))
                .hasRootCause(boom);

        verify(client).removeContainerCmd("new1");
    }

    @Test
    void recreateWithAFailingVerificationInspectRemovesTheNewContainerAndLeavesTheOldOneUntouched() {
        RuntimeException boom = new RuntimeException("inspect failed");
        when(client.inspectContainerCmd("new1").exec()).thenThrow(boom);
        oldContainer(new HashMap<>());

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).recreateContainer(UUID.randomUUID(), endpoint,
                "old1", spec())).hasRootCause(boom);

        verify(client).removeContainerCmd("new1");
        verify(client, never()).stopContainerCmd("old1");
        verify(client, never()).renameContainerCmd("old1");
    }

    @Test
    void aFailingRemovalDoesNotHideTheImageChangedError() {
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn("sha256:B");
        when(client.removeContainerCmd("new1").withForce(true).withRemoveVolumes(true).exec())
                .thenThrow(new RuntimeException("cannot remove"));

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec()))
                .isInstanceOfSatisfying(DockerConnectionException.class,
                        e -> assertThat(e.getCode()).isEqualTo(dev.bethge.shipir.docker.DockerErrorCode.IMAGE_CHANGED));
    }

    @Test
    void aMovedTagFailsWithTheImageChangedCode() {
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn("sha256:B");

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec()))
                .isInstanceOfSatisfying(DockerConnectionException.class,
                        e -> assertThat(e.getCode()).isEqualTo(dev.bethge.shipir.docker.DockerErrorCode.IMAGE_CHANGED));
    }

    @Test
    void anImageIdThatCannotBeComparedFailsClosed() {
        when(client.inspectContainerCmd("new1").exec().getImageId()).thenReturn(null);

        assertThatThrownBy(() -> new ContainerServiceImpl(manager).createContainer(UUID.randomUUID(), endpoint, spec()))
                .isInstanceOf(DockerConnectionException.class);

        verify(client).removeContainerCmd("new1");
    }
}
