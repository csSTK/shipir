package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.command.InspectVolumeResponse;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Whether mounting an existing volume gives more than plain volume storage. The same rule as the Compose allowlist for
 * top-level volumes ({@code ComposeSecurityPolicy}): driver {@code local} with no {@code type} option or type {@code tmpfs}, and never
 * a {@code bind}/{@code rbind} mount option.
 */
final class VolumeServiceHostAccess {

    private VolumeServiceHostAccess() {
    }

    /** The host path a volume binds ("" when its options do not say which), or empty for a volume that is not a bind. */
    static Optional<String> boundHostPath(InspectVolumeResponse volume) {
        Map<String, String> options = volume.getOptions();
        if (options == null) {
            return Optional.empty();
        }
        String type = type(options);
        return hasBindOption(options) || "none".equals(type) || "bind".equals(type)
                ? Optional.of(options.getOrDefault("device", "")) : Optional.empty();
    }

    private static String type(Map<String, String> options) {
        return options.getOrDefault("type", "").strip().toLowerCase(Locale.ROOT);
    }

    private static boolean hasBindOption(Map<String, String> options) {
        return Arrays.stream(options.getOrDefault("o", "").toLowerCase(Locale.ROOT).split(","))
                .map(String::strip).anyMatch(o -> o.equals("bind") || o.equals("rbind"));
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
        String type = type(options);
        return hasBindOption(options) || !(type.isEmpty() || "tmpfs".equals(type));
    }
}
