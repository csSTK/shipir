package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Answers;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which existing volumes give access beyond plain volume storage. */
class VolumeServiceHostAccessTest {

    private final DockerClient client = mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
    private VolumeService service;

    @BeforeEach
    void setUp() {
        DockerHostConnectionManager manager = mock(DockerHostConnectionManager.class);
        when(manager.readTimeout()).thenReturn(Duration.ofSeconds(2));
        when(manager.client(any(), any())).thenReturn(client);
        service = new VolumeServiceImpl(manager);
    }

    private boolean grants() {
        return service.grantsHostAccess(UUID.randomUUID(), new DockerEndpoint.Local("unix:///x.sock"), "data");
    }

    private void volume(String driver, Map<String, String> options) {
        InspectVolumeResponse inspected = mock(InspectVolumeResponse.class);
        when(inspected.getDriver()).thenReturn(driver);
        when(inspected.getOptions()).thenReturn(options);
        when(client.inspectVolumeCmd("data").exec()).thenReturn(inspected);
    }

    private static Map<String, String> options(String type, String o, String device) {
        Map<String, String> options = new HashMap<>();
        if (type != null) options.put("type", type);
        if (o != null) options.put("o", o);
        if (device != null) options.put("device", device);
        return options;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "local | none      | bind            | /etc",
            "local | -         | bind            | /",
            "local | -         | rw,rbind        | /srv",
            "local | -         | ro, BIND        | /srv",
            "local | bind      | -               | /srv",
            "local | tmpfs     | bind            | /srv",
            "local | nfs       | addr=10.0.0.1   | :/export",
            "local | cifs      | username=x      | //server/share",
            "local | ext4      | -               | /dev/sda1",
            "local | overlay   | lowerdir=/etc   | overlay",
            "local | ' NFS4 '  | -               | :/export",
            "rclone | -        | -               | -",
    })
    void aVolumeThatReachesBeyondItsStorageGrantsHostAccess(String driver, String type, String o, String device) {
        volume(driver, options(type, o, device));

        assertThat(grants()).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "local | -     | -             | -",
            "-     | -     | -             | -",
            "local | tmpfs | size=100m     | tmpfs",
            "local | TMPFS | -             | tmpfs",
            "local | -     | size=10G      | -",
    })
    void aPlainOrHarmlessVolumeDoesNot(String driver, String type, String o, String device) {
        volume(driver, options(type, o, device));

        assertThat(grants()).isFalse();
    }

    @Test
    void aVolumeWithoutAnyOptionsDoesNot() {
        volume("local", null);

        assertThat(grants()).isFalse();
    }

    @Test
    void listsOnlyTheVolumesThatReachTheHost() {
        InspectVolumeResponse plain = listed("plain", null);
        InspectVolumeResponse bind = listed("hostdir", options("none", "bind", "/"));
        when(client.listVolumesCmd().exec().getVolumes()).thenReturn(java.util.List.of(plain, bind));

        assertThat(service.listHostAccessVolumes(UUID.randomUUID(), new DockerEndpoint.Local("unix:///x.sock")))
                .containsExactly("hostdir");
    }

    @Test
    void aFailedVolumeListingIsAnError() {
        when(client.listVolumesCmd().exec()).thenThrow(new InternalServerErrorException("broken"));

        assertThatThrownBy(() -> service.listHostAccessVolumes(UUID.randomUUID(), new DockerEndpoint.Local("unix:///x.sock")))
                .isInstanceOf(DockerConnectionException.class);
    }

    private static InspectVolumeResponse listed(String name, Map<String, String> options) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getDriver()).thenReturn("local");
        when(volume.getOptions()).thenReturn(options);
        return volume;
    }

    @Test
    void aMissingVolumeDoesNot() {
        when(client.inspectVolumeCmd("data").exec()).thenThrow(new NotFoundException("no such volume"));

        assertThat(grants()).isFalse();
    }

    @Test
    void aFailedInspectIsAnErrorAndNotAPass() {
        when(client.inspectVolumeCmd("data").exec()).thenThrow(new InternalServerErrorException("plugin broken"));

        assertThatThrownBy(this::grants).isInstanceOf(DockerConnectionException.class);
    }
}
