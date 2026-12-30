package dev.bethge.shipir.host;

import dev.bethge.shipir.common.event.ImagesPulledEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * In-memory result of the last update check per host: the tagged references with a newer remote digest, each with the
 * local digests it was flagged for.
 */
@Component
class ImageUpdateStore implements ImageUpdates {

    private record Result(Map<String, Set<String>> updatable, Instant checkedAt) {
    }

    private final Map<UUID, Result> results = new ConcurrentHashMap<>();
    /** Per host with a check in progress: the keys applied since it began. */
    private final Map<UUID, Set<String>> appliedDuringCheck = new HashMap<>();

    /** Call before the host's images are listed: what is applied from now on is not flagged by that check. */
    synchronized void beginCheck(UUID hostId) {
        appliedDuringCheck.put(hostId, new HashSet<>());
    }

    /**
     * Stores the outcome of a check. Both maps go from reference key to the local digests seen. A key in
     * {@code unknown} (lookup failed) keeps its previous flag only while those digests are the flagged ones.
     */
    synchronized void replace(UUID hostId, Map<String, Set<String>> outdated, Map<String, Set<String>> unknown,
                              Instant checkedAt) {
        Map<String, Set<String>> next = new HashMap<>(outdated);
        Result previous = results.get(hostId);
        if (previous != null) {
            unknown.forEach((key, digests) -> {
                if (digests.equals(previous.updatable().get(key))) {
                    next.put(key, digests);
                }
            });
        }
        Set<String> applied = appliedDuringCheck.remove(hostId);
        if (applied != null) {
            next.keySet().removeAll(applied);
        }
        results.put(hostId, new Result(Map.copyOf(next), checkedAt));
    }

    /** Flags exactly these keys, without local digests: a failed lookup never carries such a flag over. */
    void replace(UUID hostId, Set<String> updatableKeys, Instant checkedAt) {
        replace(hostId, updatableKeys.stream().collect(Collectors.toMap(k -> k, k -> Set.of())), Map.of(), checkedAt);
    }

    @Override
    public synchronized void markApplied(UUID hostId, Collection<String> keys) {
        Set<String> applied = appliedDuringCheck.get(hostId);
        if (applied != null) {
            applied.addAll(keys);
        }
        results.computeIfPresent(hostId, (id, r) -> {
            Map<String, Set<String>> remaining = new HashMap<>(r.updatable());
            remaining.keySet().removeAll(keys);
            return new Result(Map.copyOf(remaining), r.checkedAt());
        });
    }

    @EventListener
    void on(ImagesPulledEvent event) {
        markPulled(event.hostId(), event.references());
    }

    /** Drops the flags of the tags that were just pulled. A pull by digest moves no tag, so it clears nothing. */
    void markPulled(UUID hostId, Collection<String> references) {
        markApplied(hostId, references.stream().filter(r -> !r.contains("@")).map(ImageReference::parse)
                .filter(ref -> ref != null).map(ImageReference::key).collect(Collectors.toSet()));
    }

    boolean isEmpty(UUID hostId) {
        Result r = results.get(hostId);
        return r == null || r.updatable().isEmpty();
    }

    /** True when the tagged reference ({@link ImageReference#key()}) has a newer remote digest. */
    @Override
    public boolean hasUpdate(UUID hostId, String key) {
        Result r = results.get(hostId);
        return r != null && r.updatable().containsKey(key);
    }

    @Override
    public Instant checkedAt(UUID hostId) {
        Result r = results.get(hostId);
        return r == null ? null : r.checkedAt();
    }

    void retainHosts(Set<UUID> hostIds) {
        results.keySet().retainAll(hostIds);
    }
}
