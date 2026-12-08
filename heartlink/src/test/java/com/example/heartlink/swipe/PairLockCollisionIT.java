package com.example.heartlink.swipe;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import com.example.heartlink.swipe.dto.SwipeRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

@ActiveProfiles("test")
@SpringBootTest
class PairLockCollisionIT {
    @Autowired SwipeService swipes;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void forcedKeyCollisionSerializesPairsWithoutMixingTheirMatches() {
        long a = createUser();
        long b = createUser();
        long c = createUser();
        long sharedKey = PairLockRepository.keyFor(a, b);
        var transaction = new TransactionTemplate(transactionManager);

        try (var pool = Executors.newSingleThreadExecutor()) {
            transaction.executeWithoutResult(status -> {
                swipes.swipe(a, new SwipeRequest(b, "like"));
                var contender = pool.submit(() -> {
                    try (var keys = mockStatic(PairLockRepository.class, CALLS_REAL_METHODS)) {
                        keys.when(() -> PairLockRepository.keyFor(a, c)).thenReturn(sharedKey);
                        assertThatThrownBy(() -> swipes.swipe(a, new SwipeRequest(c, "like")))
                                .isInstanceOfSatisfying(ApiException.class,
                                        exception -> assertThat(exception.getCode()).isEqualTo("SWIPE_LOCK_TIMEOUT"));
                    }
                });
                assertThatCode(() -> contender.get(8, TimeUnit.SECONDS)).doesNotThrowAnyException();
                status.setRollbackOnly();
            });

            transaction.executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("select count(*) from swipes where swiper_id = ?", Long.class, a))
                        .isZero();
                swipes.swipe(b, new SwipeRequest(a, "like"));
                swipes.swipe(c, new SwipeRequest(a, "like"));
                assertThat(swipes.swipe(a, new SwipeRequest(b, "like")).matched()).isTrue();
                try (var keys = mockStatic(PairLockRepository.class, CALLS_REAL_METHODS)) {
                    keys.when(() -> PairLockRepository.keyFor(a, c)).thenReturn(sharedKey);
                    assertThat(swipes.swipe(a, new SwipeRequest(c, "like")).matched()).isTrue();
                }
                assertThat(jdbc.queryForList("select user_b_id from matches where user_a_id = ? order by user_b_id",
                        Long.class, a)).containsExactly(b, c);
                status.setRollbackOnly();
            });
        } finally {
            users.deleteAllById(List.of(a, b, c));
        }
    }

    private long createUser() {
        return users.saveAndFlush(User.builder().email(UUID.randomUUID() + "@example.com")
                .name("Pair lock test").passwordHash("unused").build()).getId();
    }
}
