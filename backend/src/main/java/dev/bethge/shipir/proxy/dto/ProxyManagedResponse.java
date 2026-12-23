package dev.bethge.shipir.proxy.dto;

import java.util.List;

/**
 * Host view: the managed {@code instance}, or null together with why a setup is not possible
 * ({@code setupBlockedReason} null = possible, UNKNOWN = not checkable by this caller). {@code keptVolumes}: without an
 * instance, the volumes a removed proxy left on the Docker host (ADMIN only, empty if not checkable).
 */
public record ProxyManagedResponse(ProxyInstanceView instance, SetupBlockedReason setupBlockedReason,
                                   List<String> keptVolumes) {
}
