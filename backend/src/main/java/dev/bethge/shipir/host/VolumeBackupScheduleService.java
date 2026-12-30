package dev.bethge.shipir.host;

import dev.bethge.shipir.audit.Auditable;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.host.dto.VolumeBackupScheduleRequest;
import dev.bethge.shipir.host.dto.VolumeBackupScheduleResponse;
import dev.bethge.shipir.host.dto.VolumeBackupScheduleUpdateRequest;
import dev.bethge.shipir.permission.CurrentAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Create, list, edit and delete volume backup schedules (host-level OPERATE); the scheduler records runs via {@link #recordRun}. */
@Service
public class VolumeBackupScheduleService {

    private static final Logger log = LoggerFactory.getLogger(VolumeBackupScheduleService.class);

    static final String SCHEDULE_EXISTS = "A schedule for this volume already exists";

    private final VolumeBackupScheduleRepository schedules;
    private final DockerHostRepository hosts;
    private final UserRepository users;
    private final CurrentAccess access;
    private final Clock clock;
    private final VolumeBackupStore store;
    private final SystemManagedGuard systemManaged;
    private final TransactionTemplate tx;

    VolumeBackupScheduleService(VolumeBackupScheduleRepository schedules, DockerHostRepository hosts, UserRepository users,
                                CurrentAccess access, Clock clock, VolumeBackupStore store,
                                SystemManagedGuard systemManaged, PlatformTransactionManager transactionManager) {
        this.tx = new TransactionTemplate(transactionManager);
        this.systemManaged = systemManaged;
        this.schedules = schedules;
        this.hosts = hosts;
        this.users = users;
        this.access = access;
        this.clock = clock;
        this.store = store;
    }

    @Transactional(readOnly = true)
    public List<VolumeBackupScheduleResponse> list(UUID hostId) {
        requireOperate(hostId);
        List<VolumeBackupSchedule> all = schedules.findByHostIdOrderByVolumeName(hostId);
        Set<String> hidden = systemManaged.restrictedVolumeNames(hostId,
                all.stream().map(VolumeBackupSchedule::getVolumeName).toList());
        return all.stream()
                .filter(s -> !hidden.contains(s.getVolumeName()))
                .map(VolumeBackupScheduleService::toResponse).toList();
    }

    @Auditable(action = "VOLUME_BACKUP_SCHEDULE_CREATE", targetType = "VOLUME", targetId = "#request.volumeName()",
            details = "{'intervalHours': #request.intervalHours(), 'keepCount': #request.keepCount()}")
    public VolumeBackupScheduleResponse create(UUID hostId, VolumeBackupScheduleRequest request) {
        requireOperate(hostId);
        requireValid(validate(request));
        systemManaged.requireNotSystemManagedVolume(hostId, request.volumeName());
        systemManaged.requireNoHostAccessVolume(hostId, request.volumeName());
        if (schedules.existsByHostIdAndVolumeName(hostId, request.volumeName())) {
            throw new HostException(HttpStatus.CONFLICT, "SCHEDULE_EXISTS", SCHEDULE_EXISTS);
        }
        UUID creator = users.findByUsername(currentUsername()).orElseThrow().getId();
        try {
            return toResponse(schedules.saveAndFlush(new VolumeBackupSchedule(hostId, request.volumeName(),
                    request.intervalHours(), request.keepCount(), creator, clock.instant())));
        } catch (DataIntegrityViolationException e) {
            throw new HostException(HttpStatus.CONFLICT, "SCHEDULE_EXISTS", SCHEDULE_EXISTS);
        }
    }

    /**
     * Changes interval and retention; id, volume and stored archives stay (a lower keep count prunes at the next run).
     * Guarded like create and delete, on the stored volume. A run in progress finishes and records its result.
     */
    @Auditable(action = "VOLUME_BACKUP_SCHEDULE_UPDATE", targetType = "VOLUME_BACKUP_SCHEDULE", targetId = "#scheduleId",
            details = "{'intervalHours': #request.intervalHours(), 'keepCount': #request.keepCount()}")
    public VolumeBackupScheduleResponse update(UUID hostId, UUID scheduleId, VolumeBackupScheduleUpdateRequest request) {
        requireOperate(hostId);
        List<String> violations = new ArrayList<>();
        validateTiming(request.intervalHours(), request.keepCount(), violations);
        requireValid(violations);
        String volume = schedules.findVolumeName(scheduleId, hostId)
                .orElseThrow(VolumeBackupScheduleService::scheduleNotFound);
        systemManaged.requireNotSystemManagedVolume(hostId, volume);
        systemManaged.requireNoHostAccessVolume(hostId, volume);
        requireNoAdminOnlyArchives(hostId, volume); // a lower keep count would delete them at the next run
        // Own transaction after the checks, so that no row lock is held while Docker is asked.
        return tx.execute(status -> {
            VolumeBackupSchedule schedule = schedules.lockById(scheduleId)
                    .orElseThrow(VolumeBackupScheduleService::scheduleNotFound);
            schedule.edit(request.intervalHours(), request.keepCount(), clock.instant());
            return toResponse(schedule);
        });
    }

    @Auditable(action = "VOLUME_BACKUP_SCHEDULE_DELETE", targetType = "VOLUME_BACKUP_SCHEDULE", targetId = "#scheduleId")
    public void delete(UUID hostId, UUID scheduleId) {
        requireOperate(hostId);
        VolumeBackupSchedule schedule = schedules.findByIdAndHostId(scheduleId, hostId)
                .orElseThrow(VolumeBackupScheduleService::scheduleNotFound);
        systemManaged.requireNotSystemManagedVolume(hostId, schedule.getVolumeName());
        requireNoAdminOnlyArchives(hostId, schedule.getVolumeName());
        schedules.delete(schedule);
        // Row first, files after and best-effort: a failing file delete must not keep a schedule the user removed
        // (it would keep running). Leftover archives are logged. One schedule per (host, volume) is enforced by a
        // unique constraint, so no other schedule shares these archives.
        try {
            store.deleteAll(hostId, schedule.getVolumeName());
        } catch (RuntimeException e) {
            log.warn("Schedule {} deleted, but its stored backups of volume {} on host {} could not be removed",
                    scheduleId, schedule.getVolumeName(), hostId, e);
        }
    }

    /** 403 for a non-ADMIN when the volume has archives that are ADMIN only (older ones are marked first). */
    private void requireNoAdminOnlyArchives(UUID hostId, String volume) {
        if (access.isAdmin()) {
            return;
        }
        if (!store.list(hostId, volume).isEmpty() && systemManaged.volumeReachesHost(hostId, volume)) {
            store.markAdminOnly(hostId, volume);
        }
        if (store.list(hostId, volume).stream().anyMatch(b -> VolumeBackupStore.isAdminOnly(b.name()))) {
            throw new HostException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED",
                    "The schedule has backups of a volume that reaches the host; only the ADMIN role may change or delete it");
        }
    }

    /** Stores the outcome of a run and plans the next one; a schedule deleted meanwhile is ignored. */
    @Transactional
    public void recordRun(UUID scheduleId, boolean success) {
        schedules.lockById(scheduleId).ifPresent(s -> s.recordRun(success, clock.instant()));
    }

    private static HostException scheduleNotFound() {
        return new HostException(HttpStatus.NOT_FOUND, "SCHEDULE_NOT_FOUND", "Backup schedule not found");
    }

    private static void requireValid(List<String> violations) {
        if (!violations.isEmpty()) {
            throw new HostException(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULE", "Invalid backup schedule", violations);
        }
    }

    private static List<String> validate(VolumeBackupScheduleRequest r) {
        List<String> violations = new ArrayList<>();
        if (r == null) {
            violations.add("body is required");
            return violations;
        }
        try {
            VolumeBackupService.validateVolumeName(r.volumeName());
        } catch (HostException e) {
            violations.add("volumeName: not a valid volume name");
        }
        validateTiming(r.intervalHours(), r.keepCount(), violations);
        return violations;
    }

    private static void validateTiming(Integer intervalHours, Integer keepCount, List<String> violations) {
        if (intervalHours == null || intervalHours < 1 || intervalHours > 8760) {
            violations.add("intervalHours: must be between 1 and 8760");
        }
        if (keepCount == null || keepCount < 1 || keepCount > 100) {
            violations.add("keepCount: must be between 1 and 100");
        }
    }

    private static String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : auth.getName();
    }

    private void requireOperate(UUID hostId) {
        if (!hosts.existsById(hostId) || !access.canView(hostId)) {
            throw new HostException(HttpStatus.NOT_FOUND, "HOST_NOT_FOUND", "Environment not found");
        }
        if (!access.canOperate(hostId)) {
            throw new HostException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
        }
    }

    private static VolumeBackupScheduleResponse toResponse(VolumeBackupSchedule s) {
        return new VolumeBackupScheduleResponse(s.getId(), s.getVolumeName(), s.getIntervalHours(), s.getKeepCount(),
                s.getNextRunAt(), s.getLastRunAt(), s.getLastStatus());
    }
}
