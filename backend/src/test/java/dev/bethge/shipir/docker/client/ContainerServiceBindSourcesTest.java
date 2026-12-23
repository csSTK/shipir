package dev.bethge.shipir.docker.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which places of the host's filesystem an existing container mounts. */
class ContainerServiceBindSourcesTest {

    private static final ObjectMapper JSON = DefaultDockerClientConfig.createDefaultConfigBuilder().build().getObjectMapper();

    private final DockerClient client = mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
    private ContainerService service;

    @BeforeEach
    void setUp() {
        DockerHostConnectionManager manager = mock(DockerHostConnectionManager.class);
        when(manager.readTimeout()).thenReturn(Duration.ofSeconds(2));
        when(manager.client(any(), any())).thenReturn(client);
        service = new ContainerServiceImpl(manager);
    }

    private static <T> T parse(String json, Class<T> type) {
        try {
            return JSON.readValue(json.replace('\'', '"'), type);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private List<String> sources(String container) {
        InspectContainerResponse parsed = parse(container, InspectContainerResponse.class);
        when(client.inspectContainerCmd("c1").exec()).thenReturn(parsed);
        return service.bindSources(UUID.randomUUID(), new DockerEndpoint.Local("unix:///x.sock"), "c1");
    }

    private void volume(String name, String json) {
        InspectVolumeResponse parsed = parse(json, InspectVolumeResponse.class);
        when(client.inspectVolumeCmd(name).exec()).thenReturn(parsed);
    }

    @Test
    void listsRequestedAndActualBindSources() {
        assertThat(sources("{'HostConfig':{'Binds':['/a/b:/x:ro','data:/y'],"
                + "'Mounts':[{'Type':'bind','Source':'/c','Target':'/z'},{'Type':'volume','Source':'data','Target':'/v'}]},"
                + "'Mounts':[{'Source':'/run/translated/a/b','Destination':'/x'}]}"))
                .containsExactlyInAnyOrder("/a/b", "/c", "/run/translated/a/b");
    }

    @Test
    void reportsTheDeviceOfAVolumeThatBindsAHostFolderAndNothingForPlainVolumes() {
        volume("bound", "{'Name':'bound','Driver':'local','Options':{'type':'none','o':'bind','device':'/srv/x'}}");
        volume("plain", "{'Name':'plain','Driver':'local'}");
        volume("nfs", "{'Name':'nfs','Driver':'local','Options':{'type':'nfs','device':':/exp'}}");

        assertThat(sources("{'HostConfig':{},'Mounts':[{'Name':'bound','Source':'/var/lib/docker/volumes/bound/_data','Destination':'/a'},"
                + "{'Name':'plain','Source':'/var/lib/docker/volumes/plain/_data','Destination':'/b'},"
                + "{'Name':'nfs','Source':'/var/lib/docker/volumes/nfs/_data','Destination':'/c'}]}"))
                .containsExactly("/srv/x");
    }

    @Test
    void anUnknownDeviceIsReportedAsAnEmptySource() {
        volume("bound", "{'Name':'bound','Driver':'local','Options':{'o':'bind'}}");
        assertThat(sources("{'Mounts':[{'Name':'bound','Destination':'/a'}]}")).containsExactly("");
    }

    @Test
    void aContainerWithoutMountsHasNone() {
        assertThat(sources("{'HostConfig':{},'Mounts':[]}")).isEmpty();
    }
}
