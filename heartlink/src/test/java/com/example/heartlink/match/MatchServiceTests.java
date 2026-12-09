package com.example.heartlink.match;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.notification.NotificationService;
import com.example.heartlink.repository.MatchRepository;
import com.example.heartlink.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MatchServiceTests {

    private final MatchRepository matchRepository = mock(MatchRepository.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final MatchService matchService = new MatchService(matchRepository, userRepository, notificationService);

    @Test
    void listActiveShortCircuitsPageQueryWhenTotalIsZeroOrOffsetReachesTotal() {
        when(userRepository.existsById(10L)).thenReturn(true);
        when(matchRepository.countActiveByUserId(10L)).thenReturn(0L);

        var empty = matchService.listActive(10L, 20, 0);
        assertThat(empty.items()).isEmpty();
        assertThat(empty.total()).isZero();
        verify(matchRepository, never()).findActivePageByUserId(anyLong(), anyInt(), anyLong());

        when(matchRepository.countActiveByUserId(10L)).thenReturn(15L);
        var pastEnd = matchService.listActive(10L, 20, 15);
        assertThat(pastEnd.items()).isEmpty();
        assertThat(pastEnd.total()).isEqualTo(15L);
        assertThat(pastEnd.offset()).isEqualTo(15L);
        verify(matchRepository, never()).findActivePageByUserId(anyLong(), anyInt(), anyLong());
    }

    @Test
    void listActiveMapsNarrowPartnerProjectionAndValidatesUserAndOffset() {
        assertThatThrownBy(() -> matchService.listActive(99L, 20, 0))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));

        when(userRepository.existsById(10L)).thenReturn(true);
        assertThatThrownBy(() -> matchService.listActive(10L, 20, (long) Integer.MAX_VALUE + 1L))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getCode()).isEqualTo("INVALID_OFFSET");
                });

        Instant ts = Instant.parse("2026-12-09T01:02:03.456789Z");
        when(matchRepository.countActiveByUserId(10L)).thenReturn(1L);
        when(matchRepository.findActivePageByUserId(10L, 20, 0L)).thenReturn(List.of(
                MatchRepository.ActiveMatchProjection.of(55L, "ACTIVE", ts, 25L, "Binh", "Likes football")
        ));

        var page = matchService.listActive(10L, 20, 0);
        assertThat(page.total()).isEqualTo(1L);
        assertThat(page.items()).hasSize(1);
        var item = page.items().getFirst();
        assertThat(item.id()).isEqualTo(55L);
        assertThat(item.status()).isEqualTo("ACTIVE");
        assertThat(item.createdAt()).isEqualTo(ts);
        assertThat(item.user().id()).isEqualTo(25L);
        assertThat(item.user().name()).isEqualTo("Binh");
        assertThat(item.user().bio()).isEqualTo("Likes football");
    }
}

