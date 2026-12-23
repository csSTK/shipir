package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Which settings of an existing container give it access to the host and survive a recreate. Every {@code HostConfig}
 * field falls in one of three groups:
 * <ul>
 * <li>replaced by the recreate, so never carried over: Privileged, Binds, Mounts, PortBindings, NetworkMode,
 * RestartPolicy;</li>
 * <li>reported here when set to something other than the daemon's default: the checks below (VolumeDriver, because
 * the daemon creates a not yet existing named volume with it; MaskedPaths and
 * ReadonlyPaths are unknown to docker-java but are sent back as raw values);</li>
 * <li>carried over without a check, because they only limit or tune the container: the memory, CPU, block IO and PID
 * limits, ulimits, OOM settings, ShmSize, Tmpfs, StorageOpt, DiskQuota, CapDrop, ReadonlyRootfs, Init, AutoRemove,
 * PublishAllPorts, Links, Dns*, ExtraHosts, LogConfig, Isolation, ConsoleSize, ContainerIDFile.</li>
 * </ul>
 */
final class ContainerServiceHostSettings {

    private static final Pattern ANONYMOUS_VOLUME = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> OWN_IPC_MODES = Set.of("private", "shareable", "none");
    private static final Set<String> DEFAULT_RUNTIMES = Set.of("runc", "io.containerd.runc.v2");
    private static final Set<String> RESTRICTING_SECURITY_OPTS =
            Set.of("no-new-privileges", "no-new-privileges:true", "no-new-privileges=true");
    /** Paths every Docker version masks or makes read-only; newer versions add more. */
    private static final List<String> MASKED_PATHS = List.of("/proc/kcore", "/proc/keys", "/proc/timer_list", "/sys/firmware");
    private static final List<String> READONLY_PATHS =
            List.of("/proc/bus", "/proc/fs", "/proc/irq", "/proc/sys", "/proc/sysrq-trigger");

    private ContainerServiceHostSettings() {
    }

    static List<String> find(DockerClient client, InspectContainerResponse container) {
        List<String> found = new ArrayList<>();
        HostConfig host = container.getHostConfig();
        if (host != null) {
            Supplier<Info> daemon = () -> client.infoCmd().exec();
            add(found, "CapAdd", host.getCapAdd() != null && host.getCapAdd().length > 0);
            add(found, "PidMode", isSet(host.getPidMode()) && !"private".equals(host.getPidMode()));
            add(found, "IpcMode", isSet(host.getIpcMode()) && !OWN_IPC_MODES.contains(host.getIpcMode()));
            add(found, "UTSMode", isSet(host.getUtSMode()));
            add(found, "UsernsMode", isSet(host.getUsernsMode()));
            add(found, "CgroupnsMode", isSharedCgroupNamespace(host.getCgroupnsMode(), daemon));
            add(found, "Cgroup", isSet(host.getCgroup()));
            add(found, "CgroupParent", isSet(host.getCgroupParent()));
            add(found, "Devices", host.getDevices() != null && host.getDevices().length > 0);
            add(found, "DeviceCgroupRules", isSet(host.getDeviceCgroupRules()));
            add(found, "DeviceRequests", isSet(host.getDeviceRequests()));
            add(found, "SecurityOpt", host.getSecurityOpts() != null
                    && !RESTRICTING_SECURITY_OPTS.containsAll(host.getSecurityOpts()));
            add(found, "VolumesFrom", host.getVolumesFrom() != null && host.getVolumesFrom().length > 0);
            add(found, "Sysctls", isSet(host.getSysctls()));
            add(found, "Runtime", isForeignRuntime(host.getRuntime(), daemon));
            add(found, "GroupAdd", isSet(host.getGroupAdd()));
            add(found, "Annotations", isSet(host.getAnnotations()));
            add(found, "VolumeDriver", isSet(host.getVolumeDriver()) && !"local".equals(host.getVolumeDriver()));
            add(found, "LxcConf", host.getLxcConf() != null && host.getLxcConf().length > 0);
            add(found, "MaskedPaths", isUnprotected(host, "MaskedPaths", MASKED_PATHS));
            add(found, "ReadonlyPaths", isUnprotected(host, "ReadonlyPaths", READONLY_PATHS));
        }
        add(found, "VolumeOptions", hasHostAccessAnonymousVolume(client, container.getMounts()));
        return found;
    }

    private static void add(List<String> found, String name, boolean present) {
        if (present) {
            found.add(name);
        }
    }

    private static boolean isSet(String value) {
        return value != null && !value.isEmpty();
    }

    private static boolean isSet(Collection<?> value) {
        return value != null && !value.isEmpty();
    }

    private static boolean isSet(Map<?, ?> value) {
        return value != null && !value.isEmpty();
    }

    /** A daemon on cgroup v1 puts every container into the host's cgroup namespace unless told otherwise. */
    private static boolean isSharedCgroupNamespace(String mode, Supplier<Info> daemon) {
        if (!isSet(mode) || "private".equals(mode)) {
            return false;
        }
        return !("host".equals(mode) && "1".equals(daemon.get().getCGroupVersion()));
    }

    /** An operator of the daemon may configure another default runtime (e.g. nvidia). */
    private static boolean isForeignRuntime(String runtime, Supplier<Info> daemon) {
        if (!isSet(runtime) || DEFAULT_RUNTIMES.contains(runtime)) {
            return false;
        }
        Map<String, Object> raw = daemon.get().getRawValues();
        return raw == null || !runtime.equals(raw.get("DefaultRuntime"));
    }

    /** {@code systempaths=unconfined} empties these lists; absent means the daemon applies its defaults. */
    private static boolean isUnprotected(HostConfig host, String field, List<String> expected) {
        Object value = host.getRawValues() == null ? null : host.getRawValues().get(field);
        return value != null && !(value instanceof Collection<?> paths && paths.containsAll(expected));
    }

    /**
     * A recreate binds the old anonymous volumes into the new container. One whose driver or options reach the host
     * (e.g. a bind of a host directory, see {@link VolumeServiceHostAccess}) gives the same access as a bind mount.
     */
    private static boolean hasHostAccessAnonymousVolume(DockerClient client, List<InspectContainerResponse.Mount> mounts) {
        if (mounts == null) {
            return false;
        }
        return mounts.stream()
                .map(InspectContainerResponse.Mount::getName)
                .filter(name -> name != null && ANONYMOUS_VOLUME.matcher(name).matches())
                .anyMatch(name -> VolumeServiceHostAccess.grants(client.inspectVolumeCmd(name).exec()));
    }
}
