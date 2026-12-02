package com.example.heartlink.recommendation;

import com.example.heartlink.common.security.JwtAuthFilter;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.Swipe;
import com.example.heartlink.entity.SwipeAction;
import com.example.heartlink.entity.User;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import com.example.heartlink.repository.SwipeRepository;
import com.example.heartlink.repository.UserRepository;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T11 integration tests verifying:
 *  1. Projection SQL never reads email, password_hash, or created_at from users while preserving anti-join.
 *  2. Exact result sets across empty, contiguous, and sparse swipe histories, incoming likes/passes, self-exclusion, and limits.
 *  3. Public JSON DTO exposes only id, name, bio.
 *  4. Real PostgreSQL 16 EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) plans for cold-start vs cursor-resume contract,
 *     confirming uq_swipe_pair index usage without duplicate swipes indexes.
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.example.heartlink.recommendation.RecommendationProjectionAndQueryPlanIT$SqlCaptureInspector"
})
class RecommendationProjectionAndQueryPlanIT {

    private static final String ADMIN_URL = "jdbc:postgresql://127.0.0.1:55432/postgres";
    private static final String IT_DB_NAME = "heartlink_t11_it";
    private static final String IT_DB_URL = "jdbc:postgresql://127.0.0.1:55432/" + IT_DB_NAME;
    private static final String PLAN_DB_NAME = "heartlink_t11_plan_probe";
    private static final String PLAN_DB_URL = "jdbc:postgresql://127.0.0.1:55432/" + PLAN_DB_NAME;
    private static final String DB_USER = "postgres";
    private static final String DB_PASS = "test";

    @DynamicPropertySource
    static void registerIsolatedTestDatabase(DynamicPropertyRegistry registry) {
        recreateDatabase(IT_DB_NAME);
        registry.add("spring.datasource.url", () -> IT_DB_URL);
    }

    public static class SqlCaptureInspector implements StatementInspector {
        static final List<String> CAPTURED_SQL = new CopyOnWriteArrayList<>();

        static void clear() {
            CAPTURED_SQL.clear();
        }

        @Override
        public String inspect(String sql) {
            CAPTURED_SQL.add(sql);
            return sql;
        }
    }

    @Autowired WebApplicationContext context;
    @Autowired JwtAuthFilter jwtAuthFilter;
    @Autowired JwtService jwtService;
    @Autowired UserRepository userRepository;
    @Autowired SwipeRepository swipeRepository;
    @Autowired RecommendationService recommendationService;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired ObjectMapper objectMapper;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(jwtAuthFilter).build();
        jdbcTemplate.update("DELETE FROM refresh_tokens");
        jdbcTemplate.update("DELETE FROM notifications");
        jdbcTemplate.update("DELETE FROM messages");
        jdbcTemplate.update("DELETE FROM matches");
        jdbcTemplate.update("DELETE FROM swipes");
        jdbcTemplate.update("DELETE FROM users");
        SqlCaptureInspector.clear();
    }

    @AfterAll
    static void cleanUpDatabases() throws SQLException {
        try (Connection conn = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + PLAN_DB_NAME + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + PLAN_DB_NAME);
        }
    }

    private static void recreateDatabase(String dbName) {
        try (Connection conn = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + dbName + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + dbName);
            stmt.execute("CREATE DATABASE " + dbName);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize isolated test database " + dbName, e);
        }
    }

    @Test
    void generatedSqlProjectsOnlyIdNameBioAndPublicDtoNeverLeaksEmailOrPasswordHash() throws Exception {
        User viewer = createUser(1, "Viewer", "Viewer bio");
        User candidateWithBio = createUser(2, "Anna", "Likes hiking");
        User candidateNullBio = createUser(3, "Binh", null);

        SqlCaptureInspector.clear();
        String responseBody = mvc.perform(get("/api/v1/recommendations?limit=10")
                        .header("Authorization", bearer(viewer.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(candidateWithBio.getId()))
                .andExpect(jsonPath("$.items[0].name").value("Anna"))
                .andExpect(jsonPath("$.items[0].bio").value("Likes hiking"))
                .andExpect(jsonPath("$.items[1].id").value(candidateNullBio.getId()))
                .andExpect(jsonPath("$.items[1].name").value("Binh"))
                .andExpect(jsonPath("$.items[1].bio").isEmpty())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        // Verify JSON DTO keys strictly equal {items, next_cursor} and profile keys equal {id, name, bio}
        JsonNode root = objectMapper.readTree(responseBody);
        assertThat(iterableNames(root.propertyNames())).containsExactlyInAnyOrder("items", "next_cursor");
        for (JsonNode item : root.get("items")) {
            assertThat(iterableNames(item.propertyNames()))
                    .containsExactlyInAnyOrder("id", "name", "bio")
                    .doesNotContain("email", "passwordHash", "password_hash", "createdAt", "created_at");
        }

        // Verify SQL executed on PostgreSQL selects ONLY id, name, bio (never email, password_hash, created_at)
        List<String> recommendationSqls = SqlCaptureInspector.CAPTURED_SQL.stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> s.contains("from users") && s.contains("not exists") && s.contains("from swipes"))
                .toList();
        assertThat(recommendationSqls).hasSize(1);

        String recSql = recommendationSqls.getFirst();
        String selectClause = recSql.substring(0, recSql.indexOf("from users"));
        assertThat(selectClause)
                .contains(".id")
                .contains(".name")
                .contains(".bio")
                .doesNotContain("email")
                .doesNotContain("password_hash")
                .doesNotContain("created_at")
                .doesNotContain(".*");
        assertThat(recSql).contains("order by");
    }

    @Test
    void handlesEmptyContiguousAndSparseHistoriesSelfExclusionIncomingSwipesAndLimits() {
        List<User> created = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            created.add(createUser(i, "User" + i, i % 5 == 0 ? null : "Bio " + i));
        }
        // Choose a middle user as viewer to prove self-exclusion is not only at id=1
        User viewer = created.get(9); // 10th user

        // 1. Empty history: excludes only self, ordered strictly by ascending ID, respects limits 1, 20, 50
        List<Long> allOtherIds = created.stream()
                .map(User::getId)
                .filter(id -> !id.equals(viewer.getId()))
                .toList();

        assertThat(extractIds(recommendationService.list(viewer.getId(), 1)))
                .containsExactlyElementsOf(allOtherIds.subList(0, 1));
        assertThat(extractIds(recommendationService.list(viewer.getId(), 20)))
                .containsExactlyElementsOf(allOtherIds.subList(0, 20));
        assertThat(extractIds(recommendationService.list(viewer.getId(), 50)))
                .containsExactlyElementsOf(allOtherIds.subList(0, 50));

        // Incoming LIKE and PASS towards viewer must NOT exclude those users from viewer's recommendations
        User incomingLiker = created.get(0);
        User incomingPasser = created.get(1);
        swipe(incomingLiker, viewer, SwipeAction.LIKE);
        swipe(incomingPasser, viewer, SwipeAction.PASS);

        assertThat(extractIds(recommendationService.list(viewer.getId(), 5)))
                .contains(incomingLiker.getId(), incomingPasser.getId());

        // 2. Contiguous history: viewer swipes the first 25 other users (mix of LIKE and PASS)
        for (int i = 0; i < 25; i++) {
            Long targetId = allOtherIds.get(i);
            User target = created.stream().filter(u -> u.getId().equals(targetId)).findFirst().orElseThrow();
            swipe(viewer, target, i % 2 == 0 ? SwipeAction.LIKE : SwipeAction.PASS);
        }
        assertThat(extractIds(recommendationService.list(viewer.getId(), 10)))
                .containsExactlyElementsOf(allOtherIds.subList(25, 35));

        // 3. Sparse history: viewer additionally swipes every 3rd remaining user
        List<Long> expectedAfterSparse = new ArrayList<>();
        for (int i = 25; i < allOtherIds.size(); i++) {
            Long candidateId = allOtherIds.get(i);
            if ((i - 25) % 3 == 0) {
                User target = created.stream().filter(u -> u.getId().equals(candidateId)).findFirst().orElseThrow();
                swipe(viewer, target, SwipeAction.PASS);
            } else {
                expectedAfterSparse.add(candidateId);
            }
        }
        // Remaining candidates (< 50) returned completely without error when limit=50
        assertThat(extractIds(recommendationService.list(viewer.getId(), 50)))
                .containsExactlyElementsOf(expectedAfterSparse);
    }

    @Test
    void collectsColdAndResumeExplainPlansAndVerifiesNoDuplicateSwipesIndex() throws Exception {
        // Verify on test DB (migrated by Flyway V1+V2) that swipes has ONLY swipes_pkey and uq_swipe_pair (no duplicate index)
        List<String> swipeIndexes = jdbcTemplate.queryForList("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename = 'swipes'
                 ORDER BY indexname
                """, String.class);
        assertThat(swipeIndexes).containsExactly("swipes_pkey", "uq_swipe_pair");

        // Build an isolated 25,000-user benchmark dataset in PLAN_DB_NAME to collect authentic PostgreSQL 16 plans
        try (Connection admin = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = admin.createStatement()) {
            stmt.execute("DROP DATABASE IF EXISTS " + PLAN_DB_NAME);
            stmt.execute("CREATE DATABASE " + PLAN_DB_NAME);
        }

        String coldSql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)
                SELECT u.id, u.name, u.bio
                FROM users u
                WHERE u.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = ? AND s.target_id = u.id
                  )
                ORDER BY u.id
                LIMIT 20
                """;

        String resumeNaiveSql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)
                SELECT u.id, u.name, u.bio
                FROM users u
                WHERE u.id > ?
                  AND u.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = ? AND s.target_id = u.id
                  )
                ORDER BY u.id
                LIMIT 20
                """;

        String resumeSargableSql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)
                SELECT u.id, u.name, u.bio
                FROM users u
                WHERE u.id > ?
                  AND u.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = ?
                        AND s.target_id = u.id
                        AND s.target_id > ?
                  )
                ORDER BY u.id
                LIMIT 20
                """;

        Map<String, Object> report = new LinkedHashMap<>();
        try (Connection conn = DriverManager.getConnection(PLAN_DB_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            // Apply canonical V1 + V2 schema
            stmt.execute(Files.readString(Path.of("src/main/resources/db/migration/V1__baseline_schema.sql"), StandardCharsets.UTF_8));
            stmt.execute(Files.readString(Path.of("src/main/resources/db/migration/V2__audit_and_add_pair_self_checks.sql"), StandardCharsets.UTF_8));

            // Populate 25,000 users: user 1 = empty history, user 2 = 5k contiguous, user 3 = 5k sparse, user 4 = 20k contiguous
            stmt.execute("""
                    INSERT INTO users (id, email, password_hash, name, bio, created_at)
                    OVERRIDING SYSTEM VALUE
                    SELECT g,
                           'user' || g || '@bench.local',
                           '$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva',
                           'User ' || g,
                           'Sample bio for user ' || g || ' to give realistic heap tuple width',
                           NOW()
                      FROM generate_series(1, 25000) AS g;
                    SELECT setval(pg_get_serial_sequence('users', 'id'), 25000, true);

                    -- User 2: contiguous H = 5,000 (targets 5..5004)
                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 2, g, CASE WHEN g % 2 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
                      FROM generate_series(5, 5004) AS g;

                    -- User 3: sparse H = 5,000 (every 4th user from 8..20004)
                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 3, g, 'PASS', NOW()
                      FROM generate_series(8, 20004, 4) AS g;

                    -- User 4: contiguous H = 20,000 (targets 5..20004)
                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 4, g, CASE WHEN g % 3 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
                      FROM generate_series(5, 20004) AS g;
                    """);
            // Populate visibility map & planner statistics as single statements (VACUUM cannot run in multi-statement tx)
            stmt.execute("VACUUM ANALYZE users");
            stmt.execute("VACUUM ANALYZE swipes");

            // Warm buffer cache once before measuring plans
            runColdExplain(conn, coldSql, 1L);
            runColdExplain(conn, coldSql, 4L);
            runResumeSargableExplain(conn, resumeSargableSql, 20004L, 4L);

            JsonNode coldEmpty = runColdExplain(conn, coldSql, 1L);
            JsonNode coldContig5k = runColdExplain(conn, coldSql, 2L);
            JsonNode coldSparse5k = runColdExplain(conn, coldSql, 3L);
            JsonNode coldContig20k = runColdExplain(conn, coldSql, 4L);
            JsonNode resumeNaiveContig20k = runResumeExplain(conn, resumeNaiveSql, 20004L, 4L);
            JsonNode resumeSargableContig20k = runResumeSargableExplain(conn, resumeSargableSql, 20004L, 4L);

            report.put("database_version", singleString(conn, "SHOW server_version"));
            report.put("dataset_users", 25000);
            report.put("cases", List.of(
                    summarizeCase("cold_empty_H0", 1L, null, coldEmpty),
                    summarizeCase("cold_contiguous_H5000", 2L, null, coldContig5k),
                    summarizeCase("cold_sparse_H5000", 3L, null, coldSparse5k),
                    summarizeCase("cold_contiguous_H20000", 4L, null, coldContig20k),
                    summarizeCase("resume_naive_after_20004_H20000", 4L, 20004L, resumeNaiveContig20k),
                    summarizeCase("resume_sargable_after_20004_H20000", 4L, 20004L, resumeSargableContig20k)
            ));

            Path outPath = Path.of("target/t11-explain-recommendations.json");
            Files.createDirectories(outPath.getParent());
            Files.writeString(outPath, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(report), StandardCharsets.UTF_8);

            // Verify equivalence on contiguous prefix after cursor=20004 for User 4: next 20 IDs are 20005..20024
            List<Long> resumeNaiveIds = queryResumeIds(conn, 20004L, 4L, 20, false);
            List<Long> resumeSargableIds = queryResumeIds(conn, 20004L, 4L, 20, true);
            assertThat(resumeNaiveIds).hasSize(20);
            assertThat(resumeNaiveIds.getFirst()).isEqualTo(20005L);
            assertThat(resumeNaiveIds.getLast()).isEqualTo(20024L);
            assertThat(resumeSargableIds).isEqualTo(resumeNaiveIds);

            // Verify plans leverage existing uq_swipe_pair without any duplicate swipes index
            String allPlansJson = objectMapper.writeValueAsString(
                    List.of(coldEmpty, coldContig5k, coldSparse5k, coldContig20k, resumeNaiveContig20k, resumeSargableContig20k));
            assertThat(allPlansJson).contains("uq_swipe_pair");

            long cold20kBlocks = totalBlocks(coldContig20k);
            long resumeNaiveBlocks = totalBlocks(resumeNaiveContig20k);
            long resumeSargableBlocks = totalBlocks(resumeSargableContig20k);
            assertThat(resumeNaiveBlocks).isLessThan(cold20kBlocks);
            assertThat(resumeSargableBlocks).isLessThan(resumeNaiveBlocks);
            assertThat(resumeSargableBlocks).isLessThan(cold20kBlocks / 10);
        }
    }

    private JsonNode runColdExplain(Connection conn, String sql, long userId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setLong(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return objectMapper.readTree(rs.getString(1)).get(0);
            }
        }
    }

    private JsonNode runResumeExplain(Connection conn, String sql, long afterId, long userId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, afterId);
            ps.setLong(2, userId);
            ps.setLong(3, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return objectMapper.readTree(rs.getString(1)).get(0);
            }
        }
    }

    private JsonNode runResumeSargableExplain(Connection conn, String sql, long afterId, long userId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, afterId);
            ps.setLong(2, userId);
            ps.setLong(3, userId);
            ps.setLong(4, afterId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return objectMapper.readTree(rs.getString(1)).get(0);
            }
        }
    }

    private List<Long> queryResumeIds(Connection conn, long afterId, long userId, int limit, boolean sargableSwipeBound) throws SQLException {
        List<Long> ids = new ArrayList<>();
        String sql = sargableSwipeBound
                ? """
                SELECT u.id
                FROM users u
                WHERE u.id > ?
                  AND u.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = ? AND s.target_id = u.id AND s.target_id > ?
                  )
                ORDER BY u.id
                LIMIT ?
                """
                : """
                SELECT u.id
                FROM users u
                WHERE u.id > ?
                  AND u.id <> ?
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = ? AND s.target_id = u.id
                  )
                ORDER BY u.id
                LIMIT ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, afterId);
            ps.setLong(2, userId);
            ps.setLong(3, userId);
            if (sargableSwipeBound) {
                ps.setLong(4, afterId);
                ps.setInt(5, limit);
            } else {
                ps.setInt(4, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }

    private Map<String, Object> summarizeCase(String name, long userId, Long afterId, JsonNode explainRoot) {
        JsonNode plan = explainRoot.get("Plan");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("case", name);
        m.put("user_id", userId);
        m.put("after_id", afterId);
        m.put("execution_time_ms", explainRoot.get("Execution Time").asDouble());
        m.put("planning_time_ms", explainRoot.get("Planning Time").asDouble());
        m.put("shared_hit_blocks", plan.path("Shared Hit Blocks").asLong(0));
        m.put("shared_read_blocks", plan.path("Shared Read Blocks").asLong(0));
        m.put("total_blocks", totalBlocks(explainRoot));
        m.put("root_node_type", plan.path("Node Type").asText());
        m.put("plan", explainRoot);
        return m;
    }

    private long totalBlocks(JsonNode explainRoot) {
        JsonNode plan = explainRoot.get("Plan");
        return plan.path("Shared Hit Blocks").asLong(0) + plan.path("Shared Read Blocks").asLong(0);
    }

    private String singleString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private User createUser(int seq, String name, String bio) {
        return userRepository.saveAndFlush(User.builder()
                .email("t11_u" + seq + "@example.com")
                .passwordHash("$2a$10$secretHashNeverReturnedToClient" + seq)
                .name(name)
                .bio(bio)
                .build());
    }

    private void swipe(User swiper, User target, SwipeAction action) {
        swipeRepository.saveAndFlush(Swipe.builder()
                .swiper(swiper)
                .target(target)
                .action(action)
                .build());
    }

    private List<Long> extractIds(RecommendationResponse response) {
        return response.items().stream().map(RecommendationResponse.Profile::id).toList();
    }

    private String bearer(Long userId) {
        return "Bearer " + jwtService.issue(userId);
    }

    private List<String> iterableNames(Iterable<String> names) {
        List<String> list = new ArrayList<>();
        names.forEach(list::add);
        return list;
    }
}

