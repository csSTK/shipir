package dev.bethge.shipir.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Whoever reads a user in order to change it uses a {@code ForUpdate} query, as the first read of that user in the
 * transaction (a lock query does not refresh an already loaded entity): without {@code @Version} an update writes
 * every column, and would restore what a concurrent reset or disable had just replaced.
 *
 * <p>Lock order, so no two transactions deadlock: enabled ADMIN rows by id ({@link #lockEnabledAdminIds}), then the
 * target user, then rows belonging to it (reset codes, recovery codes, tokens).
 */
public interface UserRepository extends JpaRepository<User, UUID> {

    /** Case-insensitive, like the unique index on lower(username) (V44): at most one user matches. */
    @Query("select u from User u where lower(u.username) = lower(:username)")
    Optional<User> findByUsername(@Param("username") String username);

    boolean existsByUsernameIgnoreCase(String username);

    /** Row lock: concurrent changes and code checks (replay protection, recovery code use) of one user serialize. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where lower(u.username) = lower(:username)")
    Optional<User> findByUsernameForUpdate(@Param("username") String username);

    Optional<User> findByExternalIssuerAndExternalSubject(String externalIssuer, String externalSubject);

    boolean existsByExternalIssuerAndExternalSubject(String externalIssuer, String externalSubject);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.externalIssuer = :issuer and u.externalSubject = :subject")
    Optional<User> findByExternalIdentityForUpdate(@Param("issuer") String issuer, @Param("subject") String subject);

    /**
     * Row-locks every enabled ADMIN (ordered by id, so two lockers never deadlock). The last-ADMIN check runs on
     * this result: Postgres re-evaluates the predicate after a wait, so an ADMIN removed by a concurrent
     * transaction that committed meanwhile is no longer returned.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u.id from User u where u.role = dev.bethge.shipir.auth.Role.ADMIN and u.disabledAt is null order by u.id")
    List<UUID> lockEnabledAdminIds();
}
