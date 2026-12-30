package dev.bethge.shipir.host;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Test access to the package-private update store: flags references as a finished update check would. */
public final class ImageUpdateFlags {

    private ImageUpdateFlags() {
    }

    public static void flag(ImageUpdates updates, UUID hostId, Set<String> keys) {
        ((ImageUpdateStore) updates).replace(hostId, keys, Instant.EPOCH);
    }
}
