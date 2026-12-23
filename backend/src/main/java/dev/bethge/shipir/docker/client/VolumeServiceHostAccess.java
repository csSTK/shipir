package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.command.InspectVolumeResponse;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;

/**
 * Whether mounting an existing volume gives more than plain volume storage. The same rule as the Compose allowlist for
 * top-level volumes ({@code ComposeSecurityPolicy}), without its exception for binds inside a deployment directory
 * (a volume on the daemon has none): driver {@code local} with no {@code type} option or type {@code tmpfs}, and never
 * a {@code bind}/{@code rbind} mount option.
 */
final class VolumeServiceHostAccess {

    private VolumeServiceHostAccess() {
    }

    static boolean grants(InspectVolumeResponse volume) {
        String driver = volume.getDriver();
        if (driver != null && !driver.isEmpty() && !"local".equals(driver)) {
            return true;
        }
        Map<String, String> options = volume.getOptions();
        if (options == null) {
            return false;
        }
        String type = options.getOrDefault("type", "").strip().toLowerCase(Locale.ROOT);
        boolean bind = Arrays.stream(options.getOrDefault("o", "").toLowerCase(Locale.ROOT).split(","))
                .map(String::strip).anyMatch(o -> o.equals("bind") || o.equals("rbind"));
        return bind || !(type.isEmpty() || "tmpfs".equals(type));
    }
}
