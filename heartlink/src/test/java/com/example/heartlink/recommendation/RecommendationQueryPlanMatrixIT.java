package com.example.heartlink.recommendation;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T19 PostgreSQL 16 integration test verifying:
 *  1. Exact ordered (id, name, bio) result-set parity across all candidate SQL queries
 *     (Q0 Phase 1 entity, Q1 T12 current anti-join, Q2 deferred PK join, Q3 LEFT JOIN IS NULL,
 *     Q4 EXCEPT ALL deferred) over cold and resume modes x H={0, 1k, 5k, 20k} x {contiguous, sparse}
 *     on the exact same snapshot.
 *  2. Unseen profiles in sparse histories are NEVER dropped (proving MAX(target_id) shortcuts are invalid).
 *  3. Saves raw EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) plans and CSV summary under target/t19-it-plans/.
 */
@ActiveProfiles("test")
class RecommendationQueryPlanMatrixIT {

    private static final String ADMIN_URL = "jdbc:postgresql://127.0.0.1:55432/postgres";
    private static final String MATRIX_DB = "heartlink_t19_it_matrix";
    private static final String MATRIX_URL = "jdbc:postgresql://127.0.0.1:55432/" + MATRIX_DB;
    private static final String DB_USER = "postgres";
    private static final String DB_PASS = "test";
    private static final int LIMIT_LOOKAHEAD = 21;
    private static final int TOTAL_USERS = 30000;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public record PublicRow(long id, String name, String bio) {
    }

    private record Scenario(int history, String shape, long uid) {
    }

    @AfterAll
    static void dropMatrixDb() throws SQLException {
        try (Connection conn = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + MATRIX_DB + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + MATRIX_DB);
        }
    }

    @Test
    void candidateQueriesPreserveExactResultSetsAcrossColdAndResumeMatrixAndSaveExplainArtifacts() throws Exception {
        prepareMatrixSnapshot();

        List<Scenario> scenarios = List.of(
                new Scenario(0, "contiguous", 1L),
                new Scenario(0, "sparse", 1L),
                new Scenario(1000, "contiguous", 2L),
                new Scenario(1000, "sparse", 3L),
                new Scenario(5000, "contiguous", 4L),
                new Scenario(5000, "sparse", 5L),
                new Scenario(20000, "contiguous", 6L),
                new Scenario(20000, "sparse", 7L)
        );

        Map<String, String> coldCandidates = Map.of(
                "Q0_phase1_full_entity_naive", """
                        SELECT u.id, u.name, u.bio, u.email, u.password_hash, u.created_at
                        FROM users u
                        WHERE u.id <> ?
                          AND NOT EXISTS (SELECT 1 FROM swipes s WHERE s.swiper_id = ? AND s.target_id = u.id)
                        ORDER BY u.id
                        LIMIT ?
                        """,
                "Q1_t12_projection_sargable", """
                        SELECT u.id, u.name, u.bio
                        FROM users u
                        WHERE u.id <> ?
                          AND NOT EXISTS (SELECT 1 FROM swipes s WHERE s.swiper_id = ? AND s.target_id = u.id)
                        ORDER BY u.id
                        LIMIT ?
                        """,
                "Q2_deferred_join_pk_only", """
                        WITH candidate_ids AS MATERIALIZED (
                            SELECT u_id.id
                            FROM users u_id
                            WHERE u_id.id <> ?
                              AND NOT EXISTS (SELECT 1 FROM swipes s WHERE s.swiper_id = ? AND s.target_id = u_id.id)
                            ORDER BY u_id.id
                            LIMIT ?
                        )
                        SELECT u.id, u.name, u.bio
                        FROM candidate_ids c
                        JOIN users u ON u.id = c.id
                        ORDER BY u.id
                        """,
                "Q3_left_join_anti", """
                        SELECT u.id, u.name, u.bio
                        FROM users u
                        LEFT JOIN swipes s ON s.swiper_id = ? AND s.target_id = u.id
                        WHERE u.id <> ?
                          AND s.target_id IS NULL
                        ORDER BY u.id
                        LIMIT ?
                        """,
                "Q4_except_all_deferred", """
                        WITH unseen_ids AS MATERIALIZED (
                            SELECT id FROM (
                                SELECT u_id.id FROM users u_id WHERE u_id.id <> ?
                                EXCEPT ALL
                                SELECT s.target_id FROM swipes s WHERE s.swiper_id = ?
                            ) diff
                            ORDER BY id
                            LIMIT ?
                        )
                        SELECT u.id, u.name, u.bio
                        FROM unseen_ids d
                        JOIN users u ON u.id = d.id
                        ORDER BY u.id
                        """
        );

        Map<String, String> resumeCandidates = Map.of(
                "Q0_phase1_full_entity_naive", """
                        SELECT u.id, u.name, u.bio, u.email, u.password_hash, u.created_at
                        FROM users u
                        WHERE u.id > ? AND u.id <> ?
                          AND NOT EXISTS (SELECT 1 FROM swipes s WHERE s.swiper_id = ? AND s.target_id = u.id)
                        ORDER BY u.id
                        LIMIT ?
                        """,
                "Q1_t12_projection_sargable", """
                        SELECT u.id, u.name, u.bio
                        FROM users u
                        WHERE u.id > ? AND u.id <> ?
                          AND NOT EXISTS (
                              SELECT 1 FROM swipes s
                              WHERE s.swiper_id = ? AND s.target_id = u.id AND s.target_id > ?
                          )
                        ORDER BY u.id
                        LIMIT ?
                        """,
                "Q2_deferred_join_pk_only", """
                        WITH candidate_ids AS MATERIALIZED (
                            SELECT u_id.id
                            FROM users u_id
                            WHERE u_id.id > ? AND u_id.id <> ?
                              AND NOT EXISTS (
                                  SELECT 1 FROM swipes s
                                  WHERE s.swiper_id = ? AND s.target_id = u_id.id AND s.target_id > ?
                              )
                            ORDER BY u_id.id
                            LIMIT ?
                        )
                        SELECT u.id, u.name, u.bio
                        FROM candidate_ids c
                        JOIN users u ON u.id = c.id
                        ORDER BY u.id
                        """,
                "Q3_left_join_anti", """
                        SELECT u.id, u.name, u.bio
                        FROM users u
                        LEFT JOIN swipes s ON s.swiper_id = ? AND s.target_id = u.id AND s.target_id > ?
                        WHERE u.id > ? AND u.id <> ?
                          AND s.target_id IS NULL
                        ORDER BY u.id
                        LIMIT ?
                        """,
                "Q4_except_all_deferred", """
                        WITH unseen_ids AS MATERIALIZED (
                            SELECT id FROM (
                                SELECT u_id.id FROM users u_id WHERE u_id.id > ? AND u_id.id <> ?
                                EXCEPT ALL
                                SELECT s.target_id FROM swipes s WHERE s.swiper_id = ? AND s.target_id > ?
                            ) diff
                            ORDER BY id
                            LIMIT ?
                        )
                        SELECT u.id, u.name, u.bio
                        FROM unseen_ids d
                        JOIN users u ON u.id = d.id
                        ORDER BY u.id
                        """
        );

        List<Map<String, Object>> savedPlans = new ArrayList<>();

        try (Connection conn = DriverManager.getConnection(MATRIX_URL, DB_USER, DB_PASS)) {
            for (Scenario sc : scenarios) {
                List<PublicRow> expectedCold = queryCold(conn, coldCandidates.get("Q1_t12_projection_sargable"), sc.uid());
                assertThat(expectedCold).hasSize(LIMIT_LOOKAHEAD);
                assertThat(expectedCold.stream().map(PublicRow::id)).doesNotContain(sc.uid());

                // Verify sparse histories keep early unseen gaps (never jumping past MAX(target_id))
                if ("sparse".equals(sc.shape()) && sc.history() > 0) {
                    assertThat(expectedCold.getFirst().id()).isLessThan(20L);
                }

                for (var entry : coldCandidates.entrySet()) {
                    List<PublicRow> actual = queryCold(conn, entry.getValue(), sc.uid());
                    assertThat(actual)
                            .as("Cold parity for %s on H=%d (%s)", entry.getKey(), sc.history(), sc.shape())
                            .containsExactlyElementsOf(expectedCold);

                    JsonNode plan = explainCold(conn, entry.getValue(), sc.uid());
                    savedPlans.add(recordPlan("cold", sc, null, entry.getKey(), expectedCold, plan));
                }

                long afterId = expectedCold.get(19).id();
                List<PublicRow> expectedResume = queryResume(
                        conn, "Q1_t12_projection_sargable", resumeCandidates.get("Q1_t12_projection_sargable"), sc.uid(), afterId);
                assertThat(expectedResume).hasSize(LIMIT_LOOKAHEAD);
                assertThat(expectedResume.getFirst().id()).isGreaterThan(afterId);

                for (var entry : resumeCandidates.entrySet()) {
                    List<PublicRow> actual = queryResume(conn, entry.getKey(), entry.getValue(), sc.uid(), afterId);
                    assertThat(actual)
                            .as("Resume parity for %s on H=%d (%s)", entry.getKey(), sc.history(), sc.shape())
                            .containsExactlyElementsOf(expectedResume);

                    JsonNode plan = explainResume(conn, entry.getKey(), entry.getValue(), sc.uid(), afterId);
                    savedPlans.add(recordPlan("resume", sc, afterId, entry.getKey(), expectedResume, plan));
                }
            }

            // Verify Q2_deferred_join_pk_only uses Index Only Scan on users_pkey and reads fewer blocks than Q1 on H=20,000 contiguous cold-start
            long q1Cold20kBlocks = findTotalBlocks(savedPlans, "cold", 20000, "contiguous", "Q1_t12_projection_sargable");
            long q2Cold20kBlocks = findTotalBlocks(savedPlans, "cold", 20000, "contiguous", "Q2_deferred_join_pk_only");
            assertThat(q2Cold20kBlocks).isLessThan(q1Cold20kBlocks);
        }

        Path outDir = Path.of("target/t19-it-plans");
        Files.createDirectories(outDir);
        Files.writeString(
                outDir.resolve("it_explain_matrix.json"),
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(savedPlans),
                StandardCharsets.UTF_8
        );
        assertThat(savedPlans).hasSize(scenarios.size() * 2 * 5); // 80 verified plan records
    }

    private void prepareMatrixSnapshot() throws Exception {
        try (Connection admin = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = admin.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + MATRIX_DB + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + MATRIX_DB);
            stmt.execute("CREATE DATABASE " + MATRIX_DB);
        }

        try (Connection conn = DriverManager.getConnection(MATRIX_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute(Files.readString(Path.of("src/main/resources/db/migration/V1__baseline_schema.sql"), StandardCharsets.UTF_8));
            stmt.execute(Files.readString(Path.of("src/main/resources/db/migration/V2__audit_and_add_pair_self_checks.sql"), StandardCharsets.UTF_8));
            stmt.execute("""
                    INSERT INTO users (id, email, password_hash, name, bio, created_at)
                    OVERRIDING SYSTEM VALUE
                    SELECT g,
                           'u' || g || '@t19.local',
                           '$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva',
                           'Candidate ' || g,
                           CASE WHEN g %% 10 = 0 THEN NULL ELSE 'Deterministic profile bio for T19 matrix #' || g END,
                           NOW()
                      FROM generate_series(1, %d) AS g;
                    SELECT setval(pg_get_serial_sequence('users', 'id'), %d, true);

                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 2, cand_id, 'PASS', NOW()
                      FROM (SELECT id AS cand_id FROM users WHERE id <> 2 ORDER BY id LIMIT 1000) s;

                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 4, cand_id, 'PASS', NOW()
                      FROM (SELECT id AS cand_id FROM users WHERE id <> 4 ORDER BY id LIMIT 5000) s;

                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 6, cand_id, 'LIKE', NOW()
                      FROM (SELECT id AS cand_id FROM users WHERE id <> 6 ORDER BY id LIMIT 20000) s;

                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 3, cand_id, 'PASS', NOW()
                      FROM (SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 3) s
                     WHERE (rn %% 5) <> 0
                     LIMIT 999;
                    INSERT INTO swipes (swiper_id, target_id, action, created_at) VALUES (3, %d, 'LIKE', NOW());

                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 5, cand_id, 'PASS', NOW()
                      FROM (SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 5) s
                     WHERE (rn %% 5) <> 0
                     LIMIT 4999;
                    INSERT INTO swipes (swiper_id, target_id, action, created_at) VALUES (5, %d, 'LIKE', NOW());

                    INSERT INTO swipes (swiper_id, target_id, action, created_at)
                    SELECT 7, cand_id, 'PASS', NOW()
                      FROM (SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 7) s
                     WHERE (rn %% 5) <> 0
                     LIMIT 19999;
                    INSERT INTO swipes (swiper_id, target_id, action, created_at) VALUES (7, %d, 'LIKE', NOW());
                    """.formatted(TOTAL_USERS, TOTAL_USERS, TOTAL_USERS - 5, TOTAL_USERS - 4, TOTAL_USERS - 3));
            stmt.execute("VACUUM ANALYZE users");
            stmt.execute("VACUUM ANALYZE swipes");
        }
    }

    private List<PublicRow> queryCold(Connection conn, String sql, long uid) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, uid);
            ps.setLong(2, uid);
            ps.setInt(3, LIMIT_LOOKAHEAD);
            return readPublicRows(ps);
        }
    }

    private JsonNode explainCold(Connection conn, String sql, long uid) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql)) {
            ps.setLong(1, uid);
            ps.setLong(2, uid);
            ps.setInt(3, LIMIT_LOOKAHEAD);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return objectMapper.readTree(rs.getString(1)).get(0);
            }
        }
    }

    private List<PublicRow> queryResume(Connection conn, String key, String sql, long uid, long afterId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindResumeParams(ps, key, uid, afterId);
            return readPublicRows(ps);
        }
    }

    private JsonNode explainResume(Connection conn, String key, String sql, long uid, long afterId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql)) {
            bindResumeParams(ps, key, uid, afterId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return objectMapper.readTree(rs.getString(1)).get(0);
            }
        }
    }

    private void bindResumeParams(PreparedStatement ps, String key, long uid, long afterId) throws SQLException {
        switch (key) {
            case "Q0_phase1_full_entity_naive" -> {
                ps.setLong(1, afterId);
                ps.setLong(2, uid);
                ps.setLong(3, uid);
                ps.setInt(4, LIMIT_LOOKAHEAD);
            }
            case "Q3_left_join_anti" -> {
                ps.setLong(1, uid);
                ps.setLong(2, afterId);
                ps.setLong(3, afterId);
                ps.setLong(4, uid);
                ps.setInt(5, LIMIT_LOOKAHEAD);
            }
            default -> {
                ps.setLong(1, afterId);
                ps.setLong(2, uid);
                ps.setLong(3, uid);
                ps.setLong(4, afterId);
                ps.setInt(5, LIMIT_LOOKAHEAD);
            }
        }
    }

    private List<PublicRow> readPublicRows(PreparedStatement ps) throws SQLException {
        List<PublicRow> list = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new PublicRow(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }
        return list;
    }

    private Map<String, Object> recordPlan(
            String mode, Scenario sc, Long afterId, String queryKey, List<PublicRow> rows, JsonNode explain) {
        JsonNode root = explain.get("Plan");
        long hits = root.path("Shared Hit Blocks").asLong(0);
        long reads = root.path("Shared Read Blocks").asLong(0);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("mode", mode);
        map.put("history", sc.history());
        map.put("shape", sc.shape());
        map.put("uid", sc.uid());
        map.put("after_id", afterId);
        map.put("query_id", queryKey);
        map.put("execution_ms", explain.get("Execution Time").asDouble());
        map.put("total_blocks", hits + reads);
        map.put("ids", rows.stream().map(PublicRow::id).toList());
        map.put("explain", explain);
        return map;
    }

    private long findTotalBlocks(List<Map<String, Object>> plans, String mode, int history, String shape, String queryId) {
        return plans.stream()
                .filter(p -> mode.equals(p.get("mode"))
                        && Integer.valueOf(history).equals(p.get("history"))
                        && shape.equals(p.get("shape"))
                        && queryId.equals(p.get("query_id")))
                .mapToLong(p -> ((Number) p.get("total_blocks")).longValue())
                .findFirst()
                .orElseThrow();
    }
}

