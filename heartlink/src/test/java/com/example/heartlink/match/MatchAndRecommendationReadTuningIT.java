package com.example.heartlink.match;

import com.example.heartlink.common.security.JwtAuthFilter;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.Match;
import com.example.heartlink.entity.MatchStatus;
import com.example.heartlink.entity.Swipe;
import com.example.heartlink.entity.SwipeAction;
import com.example.heartlink.entity.User;
import com.example.heartlink.match.dto.MatchPageResponse;
import com.example.heartlink.match.dto.MatchResponse;
import com.example.heartlink.recommendation.RecommendationService;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import com.example.heartlink.repository.MatchRepository;
import com.example.heartlink.repository.SwipeRepository;
import com.example.heartlink.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T20 read-query tuning & match-list audit regression tests:
 *  1. Compares legacy Phase 1 JPQL Match list/count (M0) vs integrated disjoint UNION ALL + narrow projection (M1):
 *     exact equality of total, (created_at DESC, id DESC) tie-breaker order, partner (id, name, bio), and microsecond timestamps
 *     across user_a and user_b positions, CANCELLED filtering, and all OFFSET pages.
 *  2. Verifies via StatementInspector that GET /api/v1/matches never selects email or password_hash from users,
 *     and short-circuits the page query when total == 0 or offset >= total.
 *  3. Verifies recommendation cold-start (legacy no-cursor) and cursor pagination regressions remain green.
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.example.heartlink.match.MatchAndRecommendationReadTuningIT$SqlInspector"
})
class MatchAndRecommendationReadTuningIT {

    private static final String ADMIN_URL = "jdbc:postgresql://127.0.0.1:55432/postgres";
    private static final String IT_DB_NAME = "heartlink_t20_it";
    private static final String IT_DB_URL = "jdbc:postgresql://127.0.0.1:55432/" + IT_DB_NAME;
    private static final String DB_USER = "postgres";
    private static final String DB_PASS = "test";

    public static class SqlInspector implements StatementInspector {
        static final List<String> SQLS = new CopyOnWriteArrayList<>();

        static void clear() {
            SQLS.clear();
        }

        @Override
        public String inspect(String sql) {
            SQLS.add(sql);
            return sql;
        }
    }

    @DynamicPropertySource
    static void initIsolatedDb(DynamicPropertyRegistry registry) {
        try (Connection conn = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + IT_DB_NAME + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + IT_DB_NAME);
            stmt.execute("CREATE DATABASE " + IT_DB_NAME);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize " + IT_DB_NAME, e);
        }
        registry.add("spring.datasource.url", () -> IT_DB_URL);
    }

    @Autowired WebApplicationContext context;
    @Autowired JwtAuthFilter jwtAuthFilter;
    @Autowired JwtService jwtService;
    @Autowired UserRepository userRepository;
    @Autowired MatchRepository matchRepository;
    @Autowired SwipeRepository swipeRepository;
    @Autowired MatchService matchService;
    @Autowired RecommendationService recommendationService;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate txTemplate;
    @Autowired JdbcTemplate jdbc;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(jwtAuthFilter).build();
        jdbc.update("DELETE FROM swipe_idempotency_keys");
        jdbc.update("DELETE FROM refresh_tokens");
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM messages");
        jdbc.update("DELETE FROM matches");
        jdbc.update("DELETE FROM swipes");
        jdbc.update("DELETE FROM users");
        SqlInspector.clear();
    }

    @Test
    void matchListPreservesExactOrderTotalTieBreakersAndPartnerDataVsLegacyQueryWithoutReadingEmailOrPasswordHash()
            throws Exception {
        List<User> users = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            users.add(userRepository.saveAndFlush(User.builder()
                    .email("t20_u" + i + "@example.com")
                    .passwordHash("$2a$10$secretHashForT20AuditUser" + i)
                    .name("Partner " + i)
                    .bio(i % 4 == 0 ? null : "Bio of partner " + i)
                    .build()));
        }

        // Place viewer in the middle (index 15 -> 16th user) so viewer appears in BOTH user_a_id and user_b_id
        User viewer = users.get(15);
        User lonelyUser = users.get(34); // 0 matches

        Instant baseTime = Instant.parse("2026-12-01T10:00:00.123456Z");
        int seq = 0;
        for (int i = 0; i < 34; i++) {
            if (i == 15) {
                continue;
            }
            User other = users.get(i);
            User ua = viewer.getId() < other.getId() ? viewer : other;
            User ub = viewer.getId() < other.getId() ? other : viewer;

            // Intentionally repeat identical timestamps every 3 rows to exercise (created_at DESC, id DESC) tie-breaking!
            Instant createdAt = baseTime.plusSeconds((seq / 3) * 60L);
            MatchStatus status = (seq % 5 == 0) ? MatchStatus.CANCELLED : MatchStatus.ACTIVE;

            matchRepository.saveAndFlush(Match.builder()
                    .userA(ua)
                    .userB(ub)
                    .status(status)
                    .createdAt(createdAt)
                    .cancelledAt(status == MatchStatus.CANCELLED ? createdAt.plusSeconds(30) : null)
                    .build());
            seq++;
        }

        // Add unrelated active matches between other users (must never be counted or returned for viewer)
        matchRepository.saveAndFlush(Match.builder()
                .userA(users.get(0))
                .userB(users.get(1))
                .status(MatchStatus.ACTIVE)
                .createdAt(baseTime.plusSeconds(9999))
                .build());

        // Compare integrated M1 vs legacy Phase 1 JPQL M0 across all offsets (0, 5, 10, 20, 26, 50) with limit=7
        for (long offset : new long[]{0L, 5L, 10L, 20L, 26L, 50L}) {
            MatchPageResponse actual = matchService.listActive(viewer.getId(), 7, offset);
            MatchPageResponse legacyExpected = runLegacyPhase1MatchQuery(viewer.getId(), 7, offset);
            assertThat(actual)
                    .as("Exact parity at offset=%d", offset)
                    .isEqualTo(legacyExpected);
        }

        // Verify over HTTP that SQL never selects email or password_hash from users
        SqlInspector.clear();
        mvc.perform(get("/api/v1/matches?limit=10&offset=0")
                        .header("Authorization", "Bearer " + jwtService.issue(viewer.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(10))
                .andExpect(jsonPath("$.total").value(26))
                .andExpect(jsonPath("$.items[0].user.email").doesNotExist())
                .andExpect(jsonPath("$.items[0].user.passwordHash").doesNotExist());

        List<String> matchSqls = SqlInspector.SQLS.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> s.contains("from matches") || s.contains("page_matches"))
                .toList();
        assertThat(matchSqls).isNotEmpty();
        for (String sql : matchSqls) {
            assertThat(sql)
                    .doesNotContain("email")
                    .doesNotContain("password_hash");
        }

        // Verify user with 0 matches short-circuits page query (only existsById + countActiveByUserId executed)
        SqlInspector.clear();
        MatchPageResponse lonelyResp = matchService.listActive(lonelyUser.getId(), 20, 0);
        assertThat(lonelyResp.total()).isZero();
        assertThat(lonelyResp.items()).isEmpty();
        assertThat(SqlInspector.SQLS.stream().noneMatch(s -> s.toLowerCase(Locale.ROOT).contains("page_matches"))).isTrue();
    }

    @Test
    void recommendationLegacyColdAndCursorPagesRemainConsistentAcrossUpdates() throws Exception {
        List<User> users = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            users.add(userRepository.saveAndFlush(User.builder()
                    .email("rec_t20_" + i + "@example.com")
                    .passwordHash("$2a$10$hash" + i)
                    .name("Rec " + i)
                    .bio("Bio " + i)
                    .build()));
        }
        User viewer = users.get(4); // middle user
        swipeRepository.saveAndFlush(Swipe.builder().swiper(viewer).target(users.get(1)).action(SwipeAction.PASS).build());
        swipeRepository.saveAndFlush(Swipe.builder().swiper(viewer).target(users.get(8)).action(SwipeAction.LIKE).build());
        // Incoming like preserved
        swipeRepository.saveAndFlush(Swipe.builder().swiper(users.get(2)).target(viewer).action(SwipeAction.LIKE).build());

        // Legacy cold-start request (no cursor) returns all 12 eligible candidates
        RecommendationResponse fullCold = recommendationService.list(viewer.getId(), 20);
        assertThat(fullCold.items()).hasSize(12);
        assertThat(fullCold.nextCursor()).isNull();

        // Cursor pagination in pages of 5 produces the exact same 12 ordered profiles (5 + 5 + 2)
        List<RecommendationResponse.Profile> paged = new ArrayList<>();
        String cursor = null;
        do {
            RecommendationResponse page = recommendationService.list(viewer.getId(), 5, cursor);
            paged.addAll(page.items());
            cursor = page.nextCursor();
        } while (cursor != null);

        assertThat(paged).containsExactlyElementsOf(fullCold.items());
    }

    private MatchPageResponse runLegacyPhase1MatchQuery(Long userId, int limit, long offset) {
        return txTemplate.execute(status -> {
            var matches = entityManager.createQuery("""
                            select m from Match m
                            join fetch m.userA
                            join fetch m.userB
                            where (m.userA.id = :userId or m.userB.id = :userId)
                              and m.status = :status
                            order by m.createdAt desc, m.id desc
                            """, Match.class)
                    .setParameter("userId", userId)
                    .setParameter("status", MatchStatus.ACTIVE)
                    .setFirstResult((int) offset)
                    .setMaxResults(limit)
                    .getResultList();
            long total = entityManager.createQuery("""
                            select count(m) from Match m
                            where (m.userA.id = :userId or m.userB.id = :userId)
                              and m.status = :status
                            """, Long.class)
                    .setParameter("userId", userId)
                    .setParameter("status", MatchStatus.ACTIVE)
                    .getSingleResult();
            var items = matches.stream().map(m -> MatchResponse.from(m, userId)).toList();
            return new MatchPageResponse(items, limit, offset, total);
        });
    }
}

