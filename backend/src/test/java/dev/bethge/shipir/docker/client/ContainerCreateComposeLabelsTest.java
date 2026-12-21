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
        when(manager.readTimeout()).thenReturn(Duration.ofSeconds(2));
        when(manager.client(any(), any())).thenReturn(client);
        CreateContainerResponse created = mock(CreateContainerResponse.class);
        when(created.getId()).thenReturn("new1");
        create = mock(CreateContainerCmd.class, invocation ->
                invocation.getMethod().getName().equals("exec") ? created
                        : CreateContainerCmd.class.isAssignableFrom(invocation.getMethod().getReturnType())
                        ? invocation.getMock() : null);
        when(client.createContainerCmd(any())).thenReturn(create);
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
}
