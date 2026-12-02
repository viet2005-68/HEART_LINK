package com.example.heartlink.repository;

import com.example.heartlink.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {

    /**
     * Narrow read projection for recommendation cards so queries never fetch
     * email, password_hash, or created_at from users.
     */
    interface RecommendationProjection {
        Long getId();

        String getName();

        String getBio();

        static RecommendationProjection of(Long id, String name, String bio) {
            record Value(Long getId, String getName, String getBio) implements RecommendationProjection {
            }
            return new Value(id, name, bio);
        }
    }

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    @Query("""
            select u.id as id, u.name as name, u.bio as bio from User u
            where u.id <> :userId
              and not exists (select 1 from Swipe s
                              where s.swiper.id = :userId and s.target.id = u.id)
            order by u.id
            """)
    List<RecommendationProjection> findRecommendations(@Param("userId") Long userId, Pageable pageable);

    /**
     * Cursor-seek query for resuming discovery strictly after {@code afterId}.
     * Pushes {@code s.target.id > :afterId} into the anti-join so PostgreSQL seeks directly
     * on {@code uq_swipe_pair(swiper_id, target_id)} without scanning historical swipes <= afterId.
     */
    @Query("""
            select u.id as id, u.name as name, u.bio as bio from User u
            where u.id > :afterId
              and u.id <> :userId
              and not exists (select 1 from Swipe s
                              where s.swiper.id = :userId
                                and s.target.id = u.id
                                and s.target.id > :afterId)
            order by u.id
            """)
    List<RecommendationProjection> findRecommendationsAfter(
            @Param("userId") Long userId,
            @Param("afterId") Long afterId,
            Pageable pageable);

    /** Call in ascending ID order inside the swipe transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") Long id);
}
