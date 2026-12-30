package dev.bethge.shipir.host;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface VolumeBackupScheduleRepository extends JpaRepository<VolumeBackupSchedule, UUID> {

    List<VolumeBackupSchedule> findByHostIdOrderByVolumeName(UUID hostId);

    Optional<VolumeBackupSchedule> findByIdAndHostId(UUID id, UUID hostId);

    /** The volume of a schedule of this host, without loading the entity (so a later locked read cannot be stale). */
    @Query("select s.volumeName from VolumeBackupSchedule s where s.id = :id and s.hostId = :hostId")
    Optional<String> findVolumeName(@Param("id") UUID id, @Param("hostId") UUID hostId);

    /**
     * The schedule, locked ({@code FOR UPDATE}) until the transaction ends. A recorded run and an edit both write every
     * column, so each must read what the other committed. Do not load the entity earlier in the same transaction:
     * Hibernate would return that copy instead of the locked row's state.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from VolumeBackupSchedule s where s.id = :id")
    Optional<VolumeBackupSchedule> lockById(@Param("id") UUID id);

    boolean existsByHostIdAndVolumeName(UUID hostId, String volumeName);

    List<VolumeBackupSchedule> findByNextRunAtLessThanEqualOrderByNextRunAt(Instant now);
}
