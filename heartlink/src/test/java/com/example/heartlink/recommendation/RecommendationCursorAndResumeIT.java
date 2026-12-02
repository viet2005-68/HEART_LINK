package com.example.heartlink.recommendation;

import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.Swipe;
import com.example.heartlink.entity.SwipeAction;
import com.example.heartlink.entity.User;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import com.example.heartlink.repository.SwipeRepository;
import com.example.heartlink.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T12 end-to-end integration tests for cursor seek pagination and session resumption:
 *  - Legacy cold-start compatibility when cursor is omitted.
 *  - Multi-page non-overlapping traversal & exact final-page null next_cursor on stable snapshots.
 *  - Malformed / wrong-version / wrong-scope / wrong-user cursor -> 400 INVALID_CURSOR; invalid limit -> 400.
 *  - Sparse swipe history & high out-of-order swipe (proving MAX(target_id) is never used as checkpoint),
 *    self exclusion, outgoing LIKE/PASS exclusion, and incoming LIKE/PASS preservation across pages.
 *  - End-to-end execution of benchmark/recommendation_resume_client.py preserving pending IDs across pause/resume.
 */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RecommendationCursorAndResumeIT {

    private static final String ADMIN_URL = "jdbc:postgresql://127.0.0.1:55432/postgres";
    private static final String IT_DB_NAME = "heartlink_t12_it";
    private static final String IT_DB_URL = "jdbc:postgresql://127.0.0.1:55432/" + IT_DB_NAME;
    private static final String DB_USER = "postgres";
    private static final String DB_PASS = "test";

    @DynamicPropertySource
    static void registerIsolatedDatabase(DynamicPropertyRegistry registry) {
        try (Connection conn = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + IT_DB_NAME + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + IT_DB_NAME);
            stmt.execute("CREATE DATABASE " + IT_DB_NAME);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create isolated database " + IT_DB_NAME, e);
        }
        registry.add("spring.datasource.url", () -> IT_DB_URL);
    }

    @LocalServerPort int port;
    @Autowired JwtService jwtService;
    @Autowired UserRepository userRepository;
    @Autowired SwipeRepository swipeRepository;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired ObjectMapper objectMapper;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetTables() {
        jdbcTemplate.update("DELETE FROM refresh_tokens");
        jdbcTemplate.update("DELETE FROM notifications");
        jdbcTemplate.update("DELETE FROM messages");
        jdbcTemplate.update("DELETE FROM matches");
        jdbcTemplate.update("DELETE FROM swipes");
        jdbcTemplate.update("DELETE FROM users");
    }

    @Test
    void paginatesWithoutOverlapHandlesExactAndPartialFinalPageAndPreservesNoCursorBehavior() throws Exception {
        List<User> users = createUsers(13); // 1 viewer + 12 candidates (exact multiple of limit=4, partial for limit=5)
        User viewer = users.getFirst();
        List<Long> expectedIds = users.subList(1, users.size()).stream().map(User::getId).toList();

        // 1. Omitting cursor with default limit=20 preserves legacy single-call behavior and sets next_cursor=null
        HttpResponse<String> legacyResp = getRecommendations(viewer.getId(), null, null);
        assertThat(legacyResp.statusCode()).isEqualTo(200);
        RecommendationResponse legacyPage = objectMapper.readValue(legacyResp.body(), RecommendationResponse.class);
        assertThat(legacyPage.items().stream().map(RecommendationResponse.Profile::id).toList())
                .containsExactlyElementsOf(expectedIds);
        assertThat(legacyPage.nextCursor()).isNull();

        // 2. Exact multiple (12 candidates, limit=4 -> 3 pages of 4; 3rd page must already have next_cursor=null)
        List<Long> exactCollected = new ArrayList<>();
        String cursor = null;
        int pageCount = 0;
        do {
            HttpResponse<String> resp = getRecommendations(viewer.getId(), 4, cursor);
            assertThat(resp.statusCode()).isEqualTo(200);
            RecommendationResponse page = objectMapper.readValue(resp.body(), RecommendationResponse.class);
            assertThat(page.items()).hasSize(4);
            page.items().forEach(p -> exactCollected.add(p.id()));
            cursor = page.nextCursor();
            pageCount++;
        } while (cursor != null);

        assertThat(pageCount).isEqualTo(3);
        assertThat(new LinkedHashSet<>(exactCollected)).hasSize(12);
        assertThat(exactCollected).containsExactlyElementsOf(expectedIds);

        // 3. Non-multiple (12 candidates, limit=5 -> pages of 5, 5, 2; final page has next_cursor=null)
        List<Integer> sizes = new ArrayList<>();
        List<Long> partialCollected = new ArrayList<>();
        cursor = null;
        do {
            RecommendationResponse page = objectMapper.readValue(
                    getRecommendations(viewer.getId(), 5, cursor).body(), RecommendationResponse.class);
            sizes.add(page.items().size());
            page.items().forEach(p -> partialCollected.add(p.id()));
            cursor = page.nextCursor();
        } while (cursor != null);

        assertThat(sizes).containsExactly(5, 5, 2);
        assertThat(partialCollected).containsExactlyElementsOf(expectedIds);

        // 4. Valid cursor pointing at or beyond max ID returns empty items and null next_cursor
        String pastEndCursor = RecommendationService.encodeCursor(viewer.getId(), expectedIds.getLast() + 1000);
        RecommendationResponse pastEndPage = objectMapper.readValue(
                getRecommendations(viewer.getId(), 5, pastEndCursor).body(), RecommendationResponse.class);
        assertThat(pastEndPage.items()).isEmpty();
        assertThat(pastEndPage.nextCursor()).isNull();
    }

    @Test
    void rejectsMalformedTamperedWrongUserCursorAndInvalidLimitsWith400() throws Exception {
        List<User> users = createUsers(3);
        User u1 = users.get(0);
        User u2 = users.get(1);

        String u2Cursor = RecommendationService.encodeCursor(u2.getId(), u1.getId());
        String notificationStyleCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v1:" + u1.getId() + ":10").getBytes(StandardCharsets.UTF_8));
        String wrongVersionCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v2:rec:" + u1.getId() + ":10").getBytes(StandardCharsets.UTF_8));
        String zeroAfterCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v1:rec:" + u1.getId() + ":0").getBytes(StandardCharsets.UTF_8));

        for (String badCursor : List.of(
                "", "%%%bad%%%", "not_base64!", u2Cursor, notificationStyleCursor, wrongVersionCursor, zeroAfterCursor)) {
            HttpResponse<String> resp = getRecommendations(u1.getId(), 10, badCursor);
            assertThat(resp.statusCode()).as("cursor=%s", badCursor).isEqualTo(400);
            JsonNode err = objectMapper.readTree(resp.body());
            assertThat(err.path("error").path("code").asText()).isEqualTo("INVALID_CURSOR");
        }

        for (String badLimit : List.of("0", "-5", "51", "abc")) {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl() + "/api/v1/recommendations?limit=" + badLimit))
                    .header("Authorization", "Bearer " + jwtService.issue(u1.getId()))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(400);
        }
    }

    @Test
    void sparseHistoryAndOutOfOrderMaxSwipeNeverSkipUnswipedGapsExcludeSelfAndKeepIncomingLikes() throws Exception {
        List<User> users = createUsers(20);
        // Place viewer in the middle (index 8 -> 9th user) so cursor crosses viewer's own ID during paging
        User viewer = users.get(8);

        // Viewer swipes sparse targets including the VERY LAST user (MAX(target_id) = users.getLast().id)
        Set<Long> outgoingSwipedIds = Set.of(
                users.get(1).getId(),
                users.get(5).getId(),
                users.get(12).getId(),
                users.getLast().getId()
        );
        int idx = 0;
        for (User u : users) {
            if (outgoingSwipedIds.contains(u.getId())) {
                swipeRepository.saveAndFlush(Swipe.builder()
                        .swiper(viewer)
                        .target(u)
                        .action((idx++ % 2 == 0) ? SwipeAction.LIKE : SwipeAction.PASS)
                        .build());
            }
        }

        // Incoming LIKE and PASS towards viewer must STILL appear in recommendations
        User incomingLiker = users.get(2);
        User incomingPasser = users.get(14);
        swipeRepository.saveAndFlush(Swipe.builder().swiper(incomingLiker).target(viewer).action(SwipeAction.LIKE).build());
        swipeRepository.saveAndFlush(Swipe.builder().swiper(incomingPasser).target(viewer).action(SwipeAction.PASS).build());

        // Traverse in small pages of 4; mid-stream, viewer swipes an upcoming unvisited user (users.get(16))
        User midStreamSwiped = users.get(16);
        List<Long> visited = new ArrayList<>();
        String cursor = null;
        int pageNum = 0;
        do {
            RecommendationResponse page = objectMapper.readValue(
                    getRecommendations(viewer.getId(), 4, cursor).body(), RecommendationResponse.class);
            page.items().forEach(p -> visited.add(p.id()));
            cursor = page.nextCursor();
            pageNum++;
            if (pageNum == 1) {
                swipeRepository.saveAndFlush(Swipe.builder()
                        .swiper(viewer).target(midStreamSwiped).action(SwipeAction.PASS).build());
            }
        } while (cursor != null);

        List<Long> expected = users.stream()
                .map(User::getId)
                .filter(id -> !id.equals(viewer.getId()))
                .filter(id -> !outgoingSwipedIds.contains(id))
                .filter(id -> !id.equals(midStreamSwiped.getId()))
                .toList();

        assertThat(visited)
                .contains(incomingLiker.getId(), incomingPasser.getId())
                .doesNotContain(viewer.getId(), midStreamSwiped.getId())
                .containsExactlyElementsOf(expected);
    }

    @Test
    void resumeClientScriptPreservesPendingIdsAcrossSessionPauseAndReportsColdVsResumeSeparately() throws Exception {
        List<User> users = createUsers(18);
        User viewer = users.get(3); // 4th user
        // Pre-swipe the highest user to verify client + API never jump to MAX(target_id)
        User maxUser = users.getLast();
        swipeRepository.saveAndFlush(Swipe.builder()
                .swiper(viewer).target(maxUser).action(SwipeAction.LIKE).build());

        List<Long> expectedAll = users.stream()
                .map(User::getId)
                .filter(id -> !id.equals(viewer.getId()) && !id.equals(maxUser.getId()))
                .toList(); // 16 eligible candidates

        Path tempDir = Files.createTempDirectory("heartlink-t12-resume-it");
        Path stateFile = tempDir.resolve("session_state.json");
        String token = jwtService.issue(viewer.getId());

        try {
            // Session 1: page_size=6 fetches 6 items, consumes & swipes only 2 -> 4 pending IDs must be persisted!
            JsonNode run1 = runPythonResumeClient(token, viewer.getId(), stateFile, 6, 2, "like");
            assertThat(run1.get("consumed_count").asInt()).isEqualTo(2);
            assertThat(run1.path("session").path("pending_count").asInt()).isEqualTo(4);
            assertThat(run1.path("session").path("cold_start").path("requests").asInt()).isEqualTo(1);
            assertThat(run1.path("session").path("resume").path("requests").asInt()).isEqualTo(0);

            List<Long> consumed1 = toLongList(run1.get("consumed_ids"));
            List<Long> pendingAfterRun1 = toLongList(run1.path("session").get("pending_ids"));
            assertThat(consumed1).containsExactlyElementsOf(expectedAll.subList(0, 2));
            assertThat(pendingAfterRun1).containsExactlyElementsOf(expectedAll.subList(2, 6));

            // Session 2 (new OS process reading stateFile): consumes remaining 50 -> drains 4 pending IDs first, then 2 resume pages (6 + 4)
            JsonNode run2 = runPythonResumeClient(token, viewer.getId(), stateFile, 6, 50, "pass");
            List<Long> consumed2 = toLongList(run2.get("consumed_ids"));
            assertThat(consumed2.subList(0, 4)).containsExactlyElementsOf(pendingAfterRun1);

            List<Long> allVisited = new ArrayList<>(consumed1);
            allVisited.addAll(consumed2);
            assertThat(allVisited).containsExactlyElementsOf(expectedAll);

            JsonNode sessionSummary = run2.get("session");
            assertThat(sessionSummary.get("exhausted").asBoolean()).isTrue();
            assertThat(sessionSummary.get("pending_count").asInt()).isZero();
            assertThat(sessionSummary.path("cold_start").path("requests").asInt()).isEqualTo(1);
            assertThat(sessionSummary.path("resume").path("requests").asInt()).isEqualTo(2);
        } finally {
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(tempDir);
        }
    }

    private JsonNode runPythonResumeClient(
            String token, long userId, Path stateFile, int pageSize, int consume, String swipeAction)
            throws IOException, InterruptedException {
        String pythonExe = findPythonExecutable();
        ProcessBuilder pb = new ProcessBuilder(
                pythonExe,
                "benchmark/recommendation_resume_client.py",
                "--base-url", baseUrl(),
                "--token", token,
                "--user-id", Long.toString(userId),
                "--state-file", stateFile.toAbsolutePath().toString(),
                "--page-size", Integer.toString(pageSize),
                "--consume", Integer.toString(consume),
                "--swipe-action", swipeAction
        );
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertThat(exit).as("Python client output:\n%s", output).isZero();
        return objectMapper.readTree(output);
    }

    private static String findPythonExecutable() {
        for (String candidate : List.of("python3", "python")) {
            try {
                Process p = new ProcessBuilder(candidate, "--version").start();
                if (p.waitFor() == 0) {
                    return candidate;
                }
            } catch (Exception ignored) {
            }
        }
        throw new IllegalStateException("Python 3 interpreter is required to run recommendation_resume_client.py");
    }

    private HttpResponse<String> getRecommendations(Long userId, Integer limit, String cursor) throws Exception {
        StringBuilder url = new StringBuilder(baseUrl()).append("/api/v1/recommendations");
        List<String> params = new ArrayList<>();
        if (limit != null) {
            params.add("limit=" + limit);
        }
        if (cursor != null) {
            params.add("cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
        }
        if (!params.isEmpty()) {
            url.append("?").append(String.join("&", params));
        }
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url.toString()))
                .header("Authorization", "Bearer " + jwtService.issue(userId))
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private List<User> createUsers(int count) {
        List<User> list = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            list.add(userRepository.saveAndFlush(User.builder()
                    .email("t12_u" + i + "@example.com")
                    .passwordHash("$2a$10$hashForT12TestUser" + i)
                    .name("Candidate " + i)
                    .bio(i % 4 == 0 ? null : "Bio " + i)
                    .build()));
        }
        return list;
    }

    private static List<Long> toLongList(JsonNode arrayNode) {
        List<Long> result = new ArrayList<>();
        for (JsonNode n : arrayNode) {
            result.add(n.asLong());
        }
        return result;
    }
}

