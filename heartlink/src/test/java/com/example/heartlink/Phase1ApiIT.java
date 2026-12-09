package com.example.heartlink;

import com.example.heartlink.chat.ChatService;
import com.example.heartlink.chat.dto.SendMessageRequest;
import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.common.security.JwtAuthFilter;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import com.example.heartlink.swipe.SwipeService;
import com.example.heartlink.swipe.dto.SwipeRequest;
import com.example.heartlink.swipe.dto.SwipeResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Integration tests use only the disposable PostgreSQL instance in test profile. */
@ActiveProfiles("test")
@SpringBootTest
class Phase1ApiIT {
    @Autowired WebApplicationContext context;
    @Autowired JwtAuthFilter filter;
    @Autowired JwtService jwt;
    @Autowired UserRepository users;
    @Autowired SwipeService swipes;
    @Autowired ChatService chat;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    MockMvc mvc;
    Long a;
    Long b;
    Long c;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
        jdbc.update("delete from refresh_tokens");
        jdbc.update("delete from notifications");
        jdbc.update("delete from messages");
        jdbc.update("delete from matches");
        jdbc.update("delete from swipes");
        jdbc.update("delete from users");
        a = user("a");
        b = user("b");
        c = user("c");
    }

    private Long user(String name) {
        return users.saveAndFlush(User.builder().email(name + "@example.com")
                .name(name).bio("bio").passwordHash("unused-in-token-auth-tests").build()).getId();
    }

    private String auth(Long id) { return "Bearer " + jwt.issue(id); }

    @Test
    void chatPersistsBothSidesPaginatesAndClosesOnUnmatch() throws Exception {
        swipes.swipe(a, new SwipeRequest(b, "like"));
        Long matchId = swipes.swipe(b, new SwipeRequest(a, "like")).match().id();
        String path = "/api/v1/matches/" + matchId + "/messages";
        mvc.perform(get(path).header("Authorization", auth(a)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(post(path).header("Authorization", auth(a)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Chào bạn!\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.sender_id").value(a.intValue()))
                .andExpect(jsonPath("$.content").value("Chào bạn!"))
                .andExpect(jsonPath("$.created_at").isString());
        Long firstId = jdbc.queryForObject("select min(id) from messages", Long.class);
        mvc.perform(post(path).header("Authorization", auth(b)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Rất vui được làm quen\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.sender_id").value(b.intValue()));
        Long latestId = jdbc.queryForObject("select max(id) from messages", Long.class);
        mvc.perform(get(path + "?limit=1").header("Authorization", auth(a)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(latestId.intValue()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.next_before").value(latestId.intValue()))
                .andExpect(jsonPath("$.next_after").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.has_more").doesNotHaveJsonPath());
        mvc.perform(get(path + "?limit=1&before=" + latestId).header("Authorization", auth(b)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(firstId.intValue()))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"next_before\":null")));
        swipes.swipe(a, new SwipeRequest(c, "like"));
        Long otherMatch = swipes.swipe(c, new SwipeRequest(a, "like")).match().id();
        mvc.perform(get("/api/v1/matches/" + otherMatch + "/messages?before=" + latestId)
                        .header("Authorization", auth(c)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get(path).header("Authorization", auth(c))).andExpect(status().isForbidden());
        mvc.perform(get(path).param("after", "0").header("Authorization", auth(c)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("MATCH_FORBIDDEN"));
        mvc.perform(post(path).header("Authorization", auth(c)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"not allowed\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/matches/" + matchId).header("Authorization", auth(a)))
                .andExpect(status().isNoContent());
        mvc.perform(get(path).header("Authorization", auth(b))).andExpect(status().isNotFound());
        mvc.perform(get(path).param("after", "0").header("Authorization", auth(b)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("MATCH_NOT_FOUND"));
        mvc.perform(post(path).header("Authorization", auth(a)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"too late\"}"))
                .andExpect(status().isNotFound());
        assertThat(count("messages")).isEqualTo(2);
    }

    @Test
    void chatRequiresTokenAndValidatesBodyAndPagination() throws Exception {
        swipes.swipe(a, new SwipeRequest(b, "like"));
        Long matchId = swipes.swipe(b, new SwipeRequest(a, "like")).match().id();
        String path = "/api/v1/matches/" + matchId + "/messages";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).param("after", "0").header("Authorization", "Bearer bad-token"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"hi\"}"))
                .andExpect(status().isUnauthorized());
        for (String body : new String[]{"{}", "null", "{", "{\"content\":null}",
                "{\"content\":\"   \"}", "{\"content\":\"" + "x".repeat(2001) + "\"}"}) {
            mvc.perform(post(path).header("Authorization", auth(a)).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        for (String query : new String[]{"limit=0", "limit=51", "limit=abc", "before=0", "before=-1", "before=abc",
                "after=-1", "after=abc", "after=", "after=9223372036854775808", "after=0&before=1", "after=0&before="}) {
            mvc.perform(get(path + "?" + query).header("Authorization", auth(a)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        mvc.perform(get("/api/v1/matches/9223372036854775807/messages").header("Authorization", auth(a)))
                .andExpect(status().isNotFound());
        mvc.perform(post(path).header("Authorization", auth(a)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"" + "x".repeat(2000) + "\"}"))
                .andExpect(status().isCreated());
        assertThat(count("messages")).isEqualTo(1);
    }

    @Test
    void chatDeltaDrainsBacklogInIdOrderAndResumesPollingFromTheLastSeenId() throws Exception {
        swipes.swipe(a, new SwipeRequest(b, "like"));
        long matchId = swipes.swipe(b, new SwipeRequest(a, "like")).match().id();
        swipes.swipe(a, new SwipeRequest(c, "like"));
        long otherMatchId = swipes.swipe(c, new SwipeRequest(a, "like")).match().id();
        String path = "/api/v1/matches/" + matchId + "/messages";
        assertDeltaPage(path, 0, false);

        long cursor = chat.send(a, matchId, new SendMessageRequest("already seen")).id();
        long second = chat.send(b, matchId, new SendMessageRequest("two")).id();
        chat.send(c, otherMatchId, new SendMessageRequest("different match"));
        long third = chat.send(a, matchId, new SendMessageRequest("three")).id();
        long fourth = chat.send(b, matchId, new SendMessageRequest("four")).id();
        long fifth = chat.send(a, matchId, new SendMessageRequest("five")).id();

        assertDeltaPage(path, cursor, true, second, third);
        assertDeltaPage(path, third, false, fourth, fifth); // Exactly limit rows on the terminal page.

        long sixth = chat.send(b, matchId, new SendMessageRequest("arrived between polls")).id();
        assertDeltaPage(path, third, true, fourth, fifth);
        assertDeltaPage(path, fifth, false, sixth);
        assertDeltaPage(path, sixth, false);
    }

    @Test
    void concurrentChatSendsInTheSameMatchCommitInIdOrderForDeltaReads() throws Exception {
        swipes.swipe(a, new SwipeRequest(b, "like"));
        long matchId = swipes.swipe(b, new SwipeRequest(a, "like")).match().id();
        String path = "/api/v1/matches/" + matchId + "/messages";
        var transaction = new TransactionTemplate(transactionManager);
        var contenderPid = new CompletableFuture<Integer>();
        record PendingSend(long id, Future<Long> contender) {}
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(status -> {
                long id = chat.send(a, matchId, new SendMessageRequest("first")).id();
                var contender = pool.submit(() -> transaction.execute(otherStatus -> {
                    contenderPid.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                    return chat.send(b, matchId, new SendMessageRequest("second")).id();
                }));
                int pid = contenderPid.orTimeout(5, TimeUnit.SECONDS).join();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean blocked = false;
                while (System.nanoTime() < deadline && !contender.isDone()) {
                    if (Boolean.TRUE.equals(jdbc.queryForObject(
                            "select cardinality(pg_blocking_pids(?)) > 0", Boolean.class, pid))) {
                        blocked = true;
                        break;
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                assertThat(blocked).as("second send waits on the match before inserting").isTrue();
                return new PendingSend(id, contender);
            });
            long secondId = pending.contender().get(5, TimeUnit.SECONDS);
            assertThat(secondId).isGreaterThan(pending.id());
            assertDeltaPage(path, 0, false, pending.id(), secondId);
        }
    }

    private void assertDeltaPage(String path, long after, boolean hasMore, long... expectedIds) throws Exception {
        var response = mvc.perform(get(path).param("after", Long.toString(after)).param("limit", "2")
                        .header("Authorization", auth(a)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(expectedIds.length))
                .andExpect(jsonPath("$.next_before").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.has_more").value(hasMore));
        for (int i = 0; i < expectedIds.length; i++) {
            response.andExpect(jsonPath("$.items[%d].id", i).value((Object) expectedIds[i]));
        }
        long nextAfter = expectedIds.length == 0 ? after : expectedIds[expectedIds.length - 1];
        response.andExpect(jsonPath("$.next_after").value((Object) nextAfter));
    }

    @Test
    void recommendationsExcludeSelfAndBothActionsButKeepIncomingLikes() throws Exception {
        swipes.swipe(b, new SwipeRequest(a, "like"));
        mvc.perform(get("/api/v1/recommendations").header("Authorization", auth(a)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(b.intValue()))
                .andExpect(jsonPath("$.items[0].email").doesNotExist())
                .andExpect(jsonPath("$.items[0].passwordHash").doesNotExist());
        swipes.swipe(a, new SwipeRequest(b, "like"));
        swipes.swipe(a, new SwipeRequest(c, "pass"));
        mvc.perform(get("/api/v1/recommendations").header("Authorization", auth(a)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void recommendationsEnforceDefaultAndLimit() throws Exception {
        for (int i = 0; i < 55; i++) user("extra" + i);
        mvc.perform(get("/api/v1/recommendations").header("Authorization", auth(a)))
                .andExpect(jsonPath("$.items.length()").value(20));
        mvc.perform(get("/api/v1/recommendations?limit=50").header("Authorization", auth(a)))
                .andExpect(jsonPath("$.items.length()").value(50));
        for (String limit : new String[]{"0", "-1", "51", "abc"}) {
            mvc.perform(get("/api/v1/recommendations?limit=" + limit).header("Authorization", auth(a)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").exists());
        }
    }

    @Test
    void bothEndpointsRequireAuthentication() throws Exception {
        mvc.perform(get("/api/v1/recommendations")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/swipes").contentType(MediaType.APPLICATION_JSON)
                .content("{\"target_id\":" + b + ",\"action\":\"like\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/recommendations").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validatesRequestAndBusinessErrors() throws Exception {
        for (String body : new String[]{"{}", "null", "{", "{\"target_id\":0,\"action\":\"like\"}",
                "{\"target_id\":" + b + ",\"action\":\"LIKE\"}",
                "{\"target_id\":" + b + ",\"action\":\"undo\"}",
                "{\"target_id\":" + a + ",\"action\":\"like\"}"}) {
            mvc.perform(post("/api/v1/swipes").header("Authorization", auth(a))
                    .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").exists());
        }
        mvc.perform(post("/api/v1/swipes").header("Authorization", auth(a))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target_id\":9223372036854775807,\"action\":\"like\"}"))
                .andExpect(status().isNotFound());
        assertThat(count("swipes")).isZero();
    }

    @Test
    void likeCreatesOneCanonicalMatchAndCancelDoesNotAllowReswipe() throws Exception {
        mvc.perform(post("/api/v1/swipes").header("Authorization", auth(b))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target_id\":" + a + ",\"action\":\"like\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.swipe_id").isNumber())
                .andExpect(jsonPath("$.matched").value(false)).andExpect(content().string(org.hamcrest.Matchers.containsString("\"match\":null")));
        mvc.perform(post("/api/v1/swipes").header("Authorization", auth(a))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target_id\":" + b + ",\"action\":\"like\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.matched").value(true))
                .andExpect(jsonPath("$.match.with_user_id").value(b.intValue()));
        assertThat(count("matches")).isEqualTo(1);
        assertThat(count("notifications")).isEqualTo(2);
        assertThat(jdbc.queryForObject("select user_a_id from matches", Long.class)).isEqualTo(a);
        Long matchId = jdbc.queryForObject("select id from matches", Long.class);
        mvc.perform(delete("/api/v1/matches/" + matchId).header("Authorization", auth(a)))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/swipes").header("Authorization", auth(a))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target_id\":" + b + ",\"action\":\"pass\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("ALREADY_SWIPED"));
        assertThat(count("swipes")).isEqualTo(2);
        assertThat(jdbc.queryForObject("select status from matches", String.class)).isEqualTo("CANCELLED");
    }

    @Test
    void passDoesNotMatchIncomingLike() {
        swipes.swipe(a, new SwipeRequest(b, "like"));
        assertThat(swipes.swipe(b, new SwipeRequest(a, "pass")).matched()).isFalse();
        assertThat(count("matches")).isZero();
        assertThat(count("notifications")).isZero();
    }

    @Test
    void concurrentReciprocalLikesCreateExactlyOneMatch() throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(a, new SwipeRequest(b, "like")); });
            var second = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(b, new SwipeRequest(a, "like")); });
            SwipeResponse x = first.get(15, TimeUnit.SECONDS);
            SwipeResponse y = second.get(15, TimeUnit.SECONDS);
            assertThat(x.matched() ^ y.matched()).isTrue();
        }
        assertThat(count("swipes")).isEqualTo(2);
        assertThat(count("matches")).isEqualTo(1);
        assertThat(count("notifications")).isEqualTo(2);
    }

    @Test
    void concurrentStarPairsAndIndependentPairsKeepMatchAndNotificationCounts() throws Exception {
        Long d = user("d");
        Long e = user("e");
        var gate = new CyclicBarrier(4);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var abForward = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(a, new SwipeRequest(b, "like")); });
            var abReverse = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(b, new SwipeRequest(a, "like")); });
            var deForward = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(d, new SwipeRequest(e, "like")); });
            var deReverse = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(e, new SwipeRequest(d, "like")); });
            for (var future : java.util.List.of(abForward, abReverse, deForward, deReverse)) {
                future.get(15, TimeUnit.SECONDS);
            }
        }
        assertThat(count("swipes")).isEqualTo(4);
        assertThat(count("matches")).isEqualTo(2);
        assertThat(count("notifications")).isEqualTo(4);
        assertThat(jdbc.queryForObject("select count(*) from matches where user_a_id = ? and user_b_id = ?", Long.class,
                Math.min(a, b), Math.max(a, b))).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from matches where user_a_id = ? and user_b_id = ?", Long.class,
                Math.min(d, e), Math.max(d, e))).isEqualTo(1);
        assertMatchNotifications();
    }

    @Test
    void concurrentSwipesAroundSharedStarUserCreateOneMatchPerPair() throws Exception {
        var gate = new CyclicBarrier(4);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var jobs = java.util.List.of(
                    pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(a, new SwipeRequest(b, "like")); }),
                    pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(b, new SwipeRequest(a, "like")); }),
                    pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(a, new SwipeRequest(c, "like")); }),
                    pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return swipes.swipe(c, new SwipeRequest(a, "like")); }));
            for (var future : jobs) future.get(15, TimeUnit.SECONDS);
        }
        assertThat(count("swipes")).isEqualTo(4);
        assertThat(count("matches")).isEqualTo(2);
        assertThat(count("notifications")).isEqualTo(4);
        assertThat(jdbc.queryForObject("select count(*) from matches where user_a_id = ?", Long.class, a)).isEqualTo(2);
        assertMatchNotifications();
    }

    @Test
    void concurrentDuplicateSwipesReturnCreatedAndConflict() throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var like = pool.submit(() -> submitDuplicate(gate, "like"));
            var pass = pool.submit(() -> submitDuplicate(gate, "pass"));
            int likeStatus = like.get(15, TimeUnit.SECONDS);
            assertThat(java.util.List.of(likeStatus, pass.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
            assertThat(jdbc.queryForObject("select action from swipes where swiper_id = ? and target_id = ?",
                    String.class, a, b)).isEqualTo(likeStatus == 201 ? "LIKE" : "PASS");
        }
        assertThat(count("swipes")).isEqualTo(1);
        assertThat(count("matches")).isZero();
        assertThat(count("notifications")).isZero();
    }

    @Test
    void failedMatchInsertRollsBackNewSwipe() {
        swipes.swipe(b, new SwipeRequest(a, "like"));
        jdbc.execute("alter table matches add constraint test_reject_match check (id < 0)");
        try {
            assertThatThrownBy(() -> swipes.swipe(a, new SwipeRequest(b, "like")))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(count("swipes")).isEqualTo(1);
            assertThat(count("matches")).isZero();
            assertThat(count("notifications")).isZero();
        } finally {
            jdbc.execute("alter table matches drop constraint test_reject_match");
        }
        assertFaultRecovery();
    }

    @Test
    void failedNotificationInsertRollsBackMatchAndNewSwipe() {
        swipes.swipe(b, new SwipeRequest(a, "like"));
        jdbc.execute("alter table notifications add constraint test_reject_notification check (id < 0)");
        try {
            assertThatThrownBy(() -> swipes.swipe(a, new SwipeRequest(b, "like")))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(count("swipes")).isEqualTo(1);
            assertThat(count("matches")).isZero();
            assertThat(count("notifications")).isZero();
        } finally {
            jdbc.execute("alter table notifications drop constraint test_reject_notification");
        }
        assertFaultRecovery();
    }

    @Test
    void overlappingPairsCanSwipeWhileReversePairTimesOutAndRetriesAfterRollback() {
        var transaction = new TransactionTemplate(transactionManager);
        try (var pool = Executors.newSingleThreadExecutor()) {
            transaction.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '6s'");
                assertThat(swipes.swipe(a, new SwipeRequest(b, "like")).matched()).isFalse();
                assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("6s");

                var contender = pool.submit(() -> {
                    mvc.perform(post("/api/v1/swipes").header("Authorization", auth(a))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"target_id\":" + c + ",\"action\":\"like\"}"))
                            .andExpect(status().isCreated());
                    mvc.perform(post("/api/v1/swipes").header("Authorization", auth(b))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"target_id\":" + a + ",\"action\":\"like\"}"))
                            .andExpect(status().isServiceUnavailable())
                            .andExpect(jsonPath("$.error.code").value("SWIPE_LOCK_TIMEOUT"));
                    return null;
                });
                assertThatCode(() -> contender.get(8, TimeUnit.SECONDS)).doesNotThrowAnyException();
                status.setRollbackOnly();
            });
        }

        assertThat(count("swipes")).isEqualTo(1);
        assertThat(count("matches")).isZero();
        assertNoAdvisoryLocks();
        assertThat(swipes.swipe(b, new SwipeRequest(a, "like")).matched()).isFalse();
        assertThat(swipes.swipe(a, new SwipeRequest(b, "like")).matched()).isTrue();
        assertThat(count("matches")).isEqualTo(1);
        assertThat(count("notifications")).isEqualTo(2);
    }

    private int submitDuplicate(CyclicBarrier gate, String action) throws Exception {
        gate.await(5, TimeUnit.SECONDS);
        try {
            swipes.swipe(a, new SwipeRequest(b, action));
            return 201;
        } catch (ApiException exception) {
            assertThat(exception.getCode()).isEqualTo("ALREADY_SWIPED");
            return exception.getStatus().value();
        }
    }

    private void assertFaultRecovery() {
        assertNoAdvisoryLocks();
        assertThat(swipes.swipe(a, new SwipeRequest(b, "like")).matched()).isTrue();
        assertThat(count("swipes")).isEqualTo(2);
        assertThat(count("matches")).isEqualTo(1);
        assertMatchNotifications();
    }

    private void assertNoAdvisoryLocks() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_locks
                WHERE locktype = 'advisory' AND database = (SELECT oid FROM pg_database WHERE datname = current_database())
                """, Long.class)).isZero();
    }

    private void assertMatchNotifications() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM (
                    SELECT m.id FROM matches m
                    LEFT JOIN notifications n ON n.match_id = m.id
                    GROUP BY m.id, m.user_a_id, m.user_b_id
                    HAVING count(n.id) <> 2
                        OR count(n.id) FILTER (WHERE n.user_id = m.user_a_id) <> 1
                        OR count(n.id) FILTER (WHERE n.user_id = m.user_b_id) <> 1
                ) AS invalid_matches
                """, Long.class)).isZero();
    }

    private long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }
}
