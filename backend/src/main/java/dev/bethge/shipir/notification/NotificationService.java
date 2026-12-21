package dev.bethge.shipir.notification;

import dev.bethge.shipir.auth.User;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.compose.DeploymentRunFailedEvent;
import dev.bethge.shipir.compose.GitAutoUpdateFailedEvent;
import dev.bethge.shipir.compose.ImageAutoUpdateEvent;
import dev.bethge.shipir.compose.UptimeStateChangedEvent;
import dev.bethge.shipir.host.ContainerProblemEvent;
import dev.bethge.shipir.common.security.SystemScope;
import dev.bethge.shipir.common.util.ReservedNames;
import dev.bethge.shipir.host.HostStatusChangedEvent;
import dev.bethge.shipir.host.ManagedDeploymentLookup;
import dev.bethge.shipir.host.dto.HostOverviewResponse.Status;
import dev.bethge.shipir.notification.dto.NotificationPageResponse;
import dev.bethge.shipir.notification.dto.NotificationPreferenceDto;
import dev.bethge.shipir.notification.dto.NotificationResponse;
import dev.bethge.shipir.permission.PermissionService;
import dev.bethge.shipir.permission.PermissionSubject;
import dev.bethge.shipir.auth.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    static final int MAX_PAGE_SIZE = 100;
    private static final String PROXY = ReservedNames.PROXY_DEPLOYMENT;

    /** True while the system-managed lookup of the read side fails, so an outage is logged once, not on every poll. */
    private final AtomicBoolean lookupFailing = new AtomicBoolean();

    private final NotificationRepository notifications;
    private final NotificationPreferenceRepository preferences;
    private final UserRepository users;
    private final Clock clock;
    private final PermissionService permissions;
    private final ManagedDeploymentLookup managed;

    NotificationService(NotificationRepository notifications, NotificationPreferenceRepository preferences,
                        UserRepository users, Clock clock, PermissionService permissions,
                        ManagedDeploymentLookup managed) {
        this.notifications = notifications;
        this.preferences = preferences;
        this.users = users;
        this.clock = clock;
        this.permissions = permissions;
        this.managed = managed;
    }

    /** One notification per user who has not disabled the type (no preference row = enabled). */
    @EventListener
    @Transactional
    void onHostStatusChanged(HostStatusChangedEvent event) {
        NotificationType type = event.current() == Status.DOWN ? NotificationType.HOST_DOWN : NotificationType.HOST_UP;
        String message = type == NotificationType.HOST_DOWN
                ? "Environment \"%s\" is down%s".formatted(event.hostName(),
                        event.errorCode() == null ? "" : " (" + event.errorCode() + ")")
                : "Environment \"%s\" is back up".formatted(event.hostName());
        Set<UUID> disabled = Set.copyOf(preferences.findUserIdsWithDisabled(type));
        Instant now = event.occurredAt() != null ? event.occurredAt() : clock.instant();
        List<Notification> created = users.findAll().stream()
                .map(User::getId)
                .filter(id -> !disabled.contains(id))
                .map(id -> new Notification(id, type, event.hostId(), event.hostName(), message, now))
                .toList();
        notifications.saveAll(created);
    }

    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void onDeploymentRunFailed(DeploymentRunFailedEvent event) {
        notifyAllowed(NotificationDraft.of(event));
    }

    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void onGitAutoUpdateFailed(GitAutoUpdateFailedEvent event) {
        notifyAllowed(NotificationDraft.of(event));
    }

    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void onImageAutoUpdate(ImageAutoUpdateEvent event) {
        notifyAllowed(NotificationDraft.of(event));
    }

    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void onUptimeStateChanged(UptimeStateChangedEvent event) {
        notifyAllowed(NotificationDraft.of(event));
    }

    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void onContainerProblem(ContainerProblemEvent event) {
        notifyAllowed(NotificationDraft.of(event));
    }

    /** In-app side of {@code VULNERABILITIES_FOUND}; called by {@link VulnerabilityNotificationListener} after commit. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void notifyAllowed(List<NotificationDraft> drafts) {
        drafts.forEach(this::notifyAllowed);
    }

    /**
     * One notification per enabled, opted-in user who may see the target: ADMIN always; others need a grant on the
     * deployment (host grant covers it), or for a container outside any managed deployment a grant on the whole host.
     * Notifications about a system-managed deployment (the managed proxy) and drafts flagged {@code adminOnly} go to
     * ADMINs only; if that cannot be determined for a deployment-scoped draft, it is treated as ADMIN-only.
     * Own transaction, so a failure here never rolls back the publisher's transaction.
     */
    private void notifyAllowed(NotificationDraft draft) {
        Set<UUID> disabled = Set.copyOf(preferences.findUserIdsWithDisabled(draft.type()));
        Instant now = draft.occurredAt() != null ? draft.occurredAt() : clock.instant();
        boolean adminOnly = draft.adminOnly() || concernsSystemManaged(draft);
        List<Notification> created = users.findAll().stream()
                .filter(u -> !u.isDisabled() && !disabled.contains(u.getId()))
                .filter(u -> mayView(PermissionSubject.of(u), draft, adminOnly))
                .map(u -> new Notification(u.getId(), draft, now))
                .toList();
        notifications.saveAll(created);
    }

    /** Fails closed: a deployment-scoped draft whose deployment cannot be looked up counts as system-managed. */
    private boolean concernsSystemManaged(NotificationDraft draft) {
        if (draft.deploymentId() == null || draft.hostId() == null) {
            return false;
        }
        try {
            return systemManagedDeploymentIds(List.of(draft.hostId())).contains(draft.deploymentId());
        } catch (RuntimeException e) {
            log.warn("Could not tell whether deployment {} on host {} is system-managed ({}); notifying ADMINs only",
                    draft.deploymentId(), draft.hostId(), e.getClass().getSimpleName());
            return true;
        }
    }

    /** Ids of the system-managed deployments (the managed proxy) of the hosts, in one lookup. */
    private Set<UUID> systemManagedDeploymentIds(Collection<UUID> hostIds) {
        return SystemScope.call(() -> managed.systemManagedDeploymentIds(hostIds));
    }

    private boolean mayView(PermissionSubject subject, NotificationDraft draft, boolean adminOnly) {
        if (adminOnly) {
            return subject.role() == Role.ADMIN;
        }
        if (draft.deploymentId() != null) {
            return permissions.canView(subject, draft.hostId(), draft.deploymentId());
        }
        return permissions.hostFullyVisible(subject, draft.hostId());
    }

    @Transactional(readOnly = true)
    public NotificationPageResponse list(UUID userId, boolean unreadOnly, int page, int size) {
        PageRequest pr = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Visibility v = visibility(userId);
        Page<Notification> p;
        if (v == null) {
            p = unreadOnly ? notifications.findByUserIdAndReadAtIsNull(userId, pr) : notifications.findByUserId(userId, pr);
        } else if (v.isEmpty()) {
            return new NotificationPageResponse(List.of(), 0);
        } else {
            p = notifications.findVisible(userId, v.full(), v.partial(), HOST_TYPES, v.deployments(), v.restricted(), PROXY, unreadOnly, pr);
        }
        return new NotificationPageResponse(p.getContent().stream().map(NotificationService::toDto).toList(),
                p.getTotalElements());
    }

    @Transactional(readOnly = true)
    long unreadCount(UUID userId) {
        Visibility v = visibility(userId);
        if (v == null) {
            return notifications.countByUserIdAndReadAtIsNull(userId);
        }
        return v.isEmpty() ? 0 : notifications.countVisibleUnread(userId, v.full(), v.partial(), HOST_TYPES,
                v.deployments(), v.restricted(), PROXY, true);
    }

    private static final Set<NotificationType> HOST_TYPES = Set.of(NotificationType.HOST_DOWN, NotificationType.HOST_UP);
    private static final UUID NONE = new UUID(0, 0);

    /** Visible scope for a non-ADMIN; sets are never empty (sentinel) so they can be used in {@code in} clauses. */
    private record Visibility(Set<UUID> full, Set<UUID> partial, Set<UUID> deployments, Set<UUID> restricted,
                              boolean none) {
        boolean isEmpty() { return none; }
    }

    /**
     * Null = no restriction (ADMIN). Otherwise hosts with a host grant (everything visible) and hosts reached only via
     * deployment grants (host events and notifications of granted deployments). Notifications of deleted hosts (no
     * host id), of hosts without a grant and about system-managed deployments are hidden from everyone else.
     */
    private Visibility visibility(UUID userId) {
        User user = users.findById(userId).orElseThrow();
        if (user.getRole() == Role.ADMIN) {
            return null;
        }
        PermissionSubject subject = PermissionSubject.of(user);
        Set<UUID> full = new java.util.HashSet<>();
        Set<UUID> partial = new java.util.HashSet<>();
        Set<UUID> deployments = new java.util.HashSet<>();
        List<UUID> hostIds = permissions.visibleHostIds(subject).stream().toList();
        Set<UUID> restricted;
        try {
            restricted = systemManagedDeploymentIds(hostIds);
            lookupFailing.set(false);
        } catch (RuntimeException e) {
            // fail closed: without knowing which deployments are system-managed, a non-ADMIN sees nothing
            if (lookupFailing.compareAndSet(false, true)) {
                log.warn("Could not look up the system-managed deployments of hosts {} ({}); hiding notifications "
                        + "from non-ADMINs until it works again", hostIds, e.getClass().getSimpleName());
            }
            return new Visibility(orNone(Set.of()), orNone(Set.of()), orNone(Set.of()), orNone(Set.of()), true);
        }
        for (UUID hostId : hostIds) {
            if (permissions.hostFullyVisible(subject, hostId)) {
                full.add(hostId);
            } else {
                partial.add(hostId);
                deployments.addAll(permissions.visibleDeploymentIds(subject, hostId));
            }
        }
        boolean none = full.isEmpty() && partial.isEmpty();
        return new Visibility(orNone(full), orNone(partial), orNone(deployments), orNone(restricted), none);
    }

    private static Set<UUID> orNone(Set<UUID> ids) {
        return ids.isEmpty() ? Set.of(NONE) : ids;
    }

    /** @return false if the notification does not exist, is hidden from the user or belongs to someone else */
    @Transactional
    public boolean markRead(UUID id, UUID userId) {
        Visibility v = visibility(userId);
        if (v != null) {
            boolean hidden = notifications.findById(id).map(n -> !isVisible(v, n)).orElse(false);
            if (hidden) {
                return false;
            }
        }
        return notifications.markRead(id, userId, clock.instant()) > 0;
    }

    private static boolean isVisible(Visibility v, Notification n) {
        if (n.getHostId() == null || (n.getDeploymentId() != null && v.restricted().contains(n.getDeploymentId()))
                || (n.getDeploymentId() == null && PROXY.equals(n.getDeploymentName()))) {
            return false;
        }
        return v.full().contains(n.getHostId()) || (v.partial().contains(n.getHostId())
                && (HOST_TYPES.contains(n.getType()) || (n.getDeploymentId() != null
                && v.deployments().contains(n.getDeploymentId()))));
    }

    @Transactional
    public void markAllRead(UUID userId) {
        Visibility v = visibility(userId);
        if (v == null) {
            notifications.markAllRead(userId, clock.instant());
        } else if (!v.isEmpty()) {
            notifications.markVisibleRead(userId, clock.instant(), v.full(), v.partial(), HOST_TYPES, v.deployments(), v.restricted(), PROXY);
        }
    }

    @Transactional(readOnly = true)
    List<NotificationPreferenceDto> preferences(UUID userId) {
        Map<NotificationType, Boolean> stored = preferences.findByUserId(userId).stream()
                .collect(Collectors.toMap(NotificationPreference::getType, NotificationPreference::isInAppEnabled));
        return java.util.Arrays.stream(NotificationType.values())
                .map(t -> new NotificationPreferenceDto(t, stored.getOrDefault(t, true)))
                .toList();
    }

    @Transactional
    List<NotificationPreferenceDto> updatePreferences(UUID userId, List<NotificationPreferenceDto> updates) {
        Map<NotificationType, Boolean> wanted = new EnumMap<>(NotificationType.class);
        updates.forEach(u -> wanted.put(u.type(), u.inAppEnabled()));
        Map<NotificationType, NotificationPreference> existing = preferences.findByUserId(userId).stream()
                .collect(Collectors.toMap(NotificationPreference::getType, p -> p));
        wanted.forEach((type, enabled) -> {
            NotificationPreference p = existing.get(type);
            if (p == null) {
                preferences.save(new NotificationPreference(userId, type, enabled));
            } else {
                p.setInAppEnabled(enabled);
            }
        });
        return preferences(userId);
    }

    private static NotificationResponse toDto(Notification n) {
        return new NotificationResponse(n.getId(), n.getType(), n.getHostId(), n.getHostName(),
                n.getDeploymentId(), n.getDeploymentName(), n.getContainerId(), n.getContainerName(), n.getMessage(), n.getErrorCode(),
                n.isRead(), n.getCreatedAt());
    }
}
