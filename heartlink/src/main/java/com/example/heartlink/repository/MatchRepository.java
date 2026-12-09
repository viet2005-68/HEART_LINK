package com.example.heartlink.repository;

import com.example.heartlink.entity.Match;
import com.example.heartlink.entity.MatchStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface MatchRepository extends JpaRepository<Match, Long> {

    /**
     * Narrow read projection for GET /api/v1/matches so listing active matches
     * never loads user emails/password hashes or hydrates the caller's own User entity.
     */
    interface ActiveMatchProjection {
        Long getId();

        String getStatus();

        Instant getCreatedAt();

        Long getPartnerId();

        String getPartnerName();

        String getPartnerBio();

        static ActiveMatchProjection of(
                Long id, String status, Instant createdAt, Long partnerId, String partnerName, String partnerBio) {
            record Value(
                    Long getId,
                    String getStatus,
                    Instant getCreatedAt,
                    Long getPartnerId,
                    String getPartnerName,
                    String getPartnerBio) implements ActiveMatchProjection {
            }
            return new Value(id, status, createdAt, partnerId, partnerName, partnerBio);
        }
    }

    /**
     * Because chk_matches_canonical_pair enforces user_a_id < user_b_id, the two participant
     * branches are strictly disjoint, allowing PostgreSQL to evaluate total via two Index-Only Scans
     * on idx_matches_user_a_status_created and idx_matches_user_b_status_created.
     */
    @Query(value = """
            SELECT (SELECT count(*) FROM matches WHERE user_a_id = :userId AND status = 'ACTIVE')
                 + (SELECT count(*) FROM matches WHERE user_b_id = :userId AND status = 'ACTIVE')
            """, nativeQuery = true)
    long countActiveByUserId(@Param("userId") Long userId);

    /**
     * Applies ORDER BY (created_at DESC, id DESC) and LIMIT/OFFSET across the two disjoint
     * participant branches BEFORE joining users once for the surviving page's partner (id, name, bio).
     */
    @Query(value = """
            WITH page_matches AS (
                SELECT id, partner_id, status, created_at
                FROM (
                    SELECT m.id, m.user_b_id AS partner_id, m.status, m.created_at
                    FROM matches m
                    WHERE m.user_a_id = :userId AND m.status = 'ACTIVE'
                    UNION ALL
                    SELECT m.id, m.user_a_id AS partner_id, m.status, m.created_at
                    FROM matches m
                    WHERE m.user_b_id = :userId AND m.status = 'ACTIVE'
                ) active_union
                ORDER BY created_at DESC, id DESC
                LIMIT :limit OFFSET :offset
            )
            SELECT pm.id AS id,
                   pm.status AS status,
                   pm.created_at AS createdAt,
                   p.id AS partnerId,
                   p.name AS partnerName,
                   p.bio AS partnerBio
            FROM page_matches pm
            JOIN users p ON p.id = pm.partner_id
            ORDER BY pm.created_at DESC, pm.id DESC
            """, nativeQuery = true)
    List<ActiveMatchProjection> findActivePageByUserId(
            @Param("userId") Long userId,
            @Param("limit") int limit,
            @Param("offset") long offset);

    // Serializes message writes with cancellation of the same match.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Match m where m.id = :id")
    Optional<Match> findByIdForMessage(@Param("id") Long id);

    boolean existsByIdAndStatus(Long id, MatchStatus status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Match m
               set m.status = :status, m.cancelledAt = CURRENT_TIMESTAMP
             where m.id = :matchId
               and m.status = :activeStatus
               and (m.userA.id = :userId or m.userB.id = :userId)
            """)
    int cancelForUser(@Param("matchId") Long matchId,
                      @Param("userId") Long userId,
                      @Param("activeStatus") MatchStatus activeStatus,
                      @Param("status") MatchStatus status);
}
