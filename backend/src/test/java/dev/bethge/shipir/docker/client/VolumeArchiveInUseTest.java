package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerMount;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Only Shipir's own helper (exact label value) is ignored by the in-use check; any other holder counts. */
class VolumeArchiveInUseTest {

    private static Container container(Map<String, String> labels) {
        Container c = mock(Container.class);
        ContainerMount mount = mock(ContainerMount.class);
        when(mount.getName()).thenReturn("data");
        when(c.getMounts()).thenReturn(List.of(mount));
        when(c.getLabels()).thenReturn(labels);
        return c;
    }

    private static boolean inUse(Container... containers) {
        DockerClient client = mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
        when(client.listContainersCmd().withShowAll(true).exec()).thenReturn(List.of(containers));
        return VolumeArchiveServiceImpl.inUse(client, "data");
    }

    @Test
    void shipirsOwnHelperDoesNotCountAsAUser() {
        assertThat(inUse(container(Map.of("dev.bethge.shipir.helper", "volume-backup")))).isFalse();
    }

    @Test
    void aContainerWithABlankedHelperLabelCountsAsAUser() {
        assertThat(inUse(container(Map.of("dev.bethge.shipir.helper", "")))).isTrue();
    }

    @Test
    void aContainerWithAForeignHelperLabelValueCountsAsAUser() {
        assertThat(inUse(container(Map.of("dev.bethge.shipir.helper", "anything")))).isTrue();
    }

    @Test
    void anUnlabelledContainerCountsAsAUser() {
        assertThat(inUse(container(Map.of()))).isTrue();
    }
}
