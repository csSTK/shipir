package dev.bethge.shipir.docker.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerHostConnectionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which host settings of an existing container count as access to the host. */
class ContainerServiceHostSettingsTest {

    /** docker-java's own mapper: it keeps fields its model does not know (MaskedPaths, DefaultRuntime) as raw values. */
    private static final ObjectMapper JSON = DefaultDockerClientConfig.createDefaultConfigBuilder().build().getObjectMapper();
    private static final String MASKED = "'/proc/asound','/proc/kcore','/proc/keys','/proc/timer_list','/sys/firmware'";
    private static final String READONLY = "'/proc/bus','/proc/fs','/proc/irq','/proc/sys','/proc/sysrq-trigger'";

    private final DockerClient client = mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
    private final InspectContainerResponse old = mock(InspectContainerResponse.class);
    private ContainerService service;

    @BeforeEach
    void setUp() {
        DockerHostConnectionManager manager = mock(DockerHostConnectionManager.class);
        when(manager.readTimeout()).thenReturn(Duration.ofSeconds(2));
        when(manager.client(any(), any())).thenReturn(client);
        when(client.inspectContainerCmd("c1").exec()).thenReturn(old);
        service = new ContainerServiceImpl(manager);
    }

    private static <T> T parse(String json, Class<T> type) {
        try {
            return JSON.readValue(json.replace('\'', '"'), type);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private List<String> settings(String hostConfig) {
        HostConfig parsed = parse(hostConfig, HostConfig.class);
        when(old.getHostConfig()).thenReturn(parsed);
        return service.hostLevelSettings(UUID.randomUUID(), new DockerEndpoint.Local("unix:///x.sock"), "c1");
    }

    private void daemon(String info) {
        Info parsed = parse(info, Info.class);
        when(client.infoCmd().exec()).thenReturn(parsed);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "CapAdd | {'CapAdd':['SYS_ADMIN']}",
            "PidMode | {'PidMode':'host'}",
            "PidMode | {'PidMode':'container:abc'}",
            "IpcMode | {'IpcMode':'host'}",
            "IpcMode | {'IpcMode':'container:abc'}",
            "UTSMode | {'UTSMode':'host'}",
            "UsernsMode | {'UsernsMode':'host'}",
            "CgroupnsMode | {'CgroupnsMode':'host'}",
            "Cgroup | {'Cgroup':'container:abc'}",
            "CgroupParent | {'CgroupParent':'system.slice'}",
            "Devices | {'Devices':[{'PathOnHost':'/dev/sda','PathInContainer':'/dev/sda','CgroupPermissions':'rwm'}]}",
            "DeviceCgroupRules | {'DeviceCgroupRules':['b 8:* rmw']}",
            "DeviceRequests | {'DeviceRequests':[{'Driver':'nvidia','Count':-1}]}",
            "SecurityOpt | {'SecurityOpt':['seccomp=unconfined']}",
            "SecurityOpt | {'SecurityOpt':['no-new-privileges','apparmor=unconfined']}",
            "SecurityOpt | {'SecurityOpt':['no-new-privileges:false']}",
            "VolumesFrom | {'VolumesFrom':['other:rw']}",
            "Sysctls | {'Sysctls':{'net.ipv4.ip_forward':'1'}}",
            "Runtime | {'Runtime':'sysbox-runc'}",
            "GroupAdd | {'GroupAdd':['docker']}",
            "Annotations | {'Annotations':{'run.oci.keep_original_groups':'1'}}",
            "LxcConf | {'LxcConf':[{'Key':'lxc.utsname','Value':'x'}]}",
            "VolumeDriver | {'VolumeDriver':'rclone'}",
            "MaskedPaths | {'MaskedPaths':[]}",
            "ReadonlyPaths | {'ReadonlyPaths':['/proc/bus']}",
    })
    void reportsSettingThatGivesHostAccess(String name, String hostConfig) {
        daemon("{'DefaultRuntime':'runc','CgroupVersion':'2'}");

        assertThat(settings(hostConfig)).containsExactly(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{'VolumeDriver':''}",
            "{'VolumeDriver':'local'}",
            "{'IpcMode':'private','CgroupnsMode':'private','Runtime':'runc','PidMode':'','UTSMode':'','UsernsMode':''}",
            "{'IpcMode':'shareable','CapAdd':null,'Devices':[],'DeviceCgroupRules':null,'SecurityOpt':null,'VolumesFrom':null}",
            "{'IpcMode':'none','CapDrop':['ALL'],'SecurityOpt':['no-new-privileges'],'CgroupParent':'','GroupAdd':[]}",
            "{'SecurityOpt':['no-new-privileges:true'],'Sysctls':{},'Annotations':{},'ReadonlyRootfs':true,'Init':true}",
            "{'Privileged':true,'NetworkMode':'host','Binds':['/:/host'],'Memory':1048576000,'MaskedPaths':null}",
            "{'MaskedPaths':[" + MASKED + "],'ReadonlyPaths':[" + READONLY + "]}",
    })
    void aPlainContainerHasNoHostLevelSettings(String hostConfig) {
        assertThat(settings(hostConfig)).isEmpty();
    }

    @Test
    void theDaemonsOwnDefaultsAreNotHostAccess() {
        daemon("{'DefaultRuntime':'nvidia','CgroupVersion':'1'}");

        assertThat(settings("{'Runtime':'nvidia','CgroupnsMode':'host'}")).isEmpty();
    }

    @Test
    void reportsAnAnonymousVolumeThatMapsAHostDirectory() {
        String volume = "a".repeat(64);
        InspectContainerResponse.Mount mount = mock(InspectContainerResponse.Mount.class);
        when(mount.getName()).thenReturn(volume);
        when(old.getMounts()).thenReturn(List.of(mount));
        InspectVolumeResponse inspected = mock(InspectVolumeResponse.class);
        when(inspected.getOptions()).thenReturn(Map.of("o", "bind", "device", "/"));
        when(client.inspectVolumeCmd(volume).exec()).thenReturn(inspected);

        assertThat(settings("{}")).containsExactly("VolumeOptions");
    }
}
