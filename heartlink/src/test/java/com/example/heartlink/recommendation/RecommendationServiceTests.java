package com.example.heartlink.recommendation;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import com.example.heartlink.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RecommendationServiceTests {
    final UserRepository users = mock(UserRepository.class);
    final RecommendationService service = new RecommendationService(users);

    @Test
    void rejectsOutOfRangeLimitsBeforeQuerying() {
        for (int limit : new int[]{Integer.MIN_VALUE, -1, 0, 51, 100}) {
            assertThatThrownBy(() -> service.list(1L, limit)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(400);
                assertThat(e.getCode()).isEqualTo("INVALID_LIMIT");
            });
        }
        verifyNoInteractions(users);
    }

    @Test
    void rejectsMalformedWrongVersionWrongScopeAndWrongUserCursorsBeforeQuerying() {
        String wrongVersion = b64Url("v2:rec:1:10");
        String notificationCursor = b64Url("v1:1:10");
        String wrongUser = RecommendationService.encodeCursor(2L, 10L);
        String zeroAfter = b64Url("v1:rec:1:0");
        String negativeAfter = b64Url("v1:rec:1:-5");
        String leadingZero = b64Url("v1:rec:1:01");
        String plusSign = b64Url("v1:rec:1:+10");
        String padded = Base64.getUrlEncoder().encodeToString("v1:rec:1:10".getBytes(StandardCharsets.UTF_8));
        String tooLong = "a".repeat(129);

        for (String badCursor : List.of(
                "", "   ", "not-valid-base64!", padded, tooLong,
                wrongVersion, notificationCursor, wrongUser, zeroAfter, negativeAfter, leadingZero, plusSign)) {
            assertThatThrownBy(() -> service.list(1L, 20, badCursor)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(400);
                assertThat(e.getCode()).isEqualTo("INVALID_CURSOR");
            });
        }
        verifyNoInteractions(users);
    }

    @Test
    void deletedUserCannotReadRecommendations() {
        assertThatThrownBy(() -> service.list(1L, 20)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus().value()).isEqualTo(401));
    }

    @Test
    void coldAndResumeQueriesUseLookaheadEmitNextCursorWhenMoreExistAndNullOnFinalPage() {
        when(users.existsById(1L)).thenReturn(true);

        // Cold page with limit=2: repository returns 3 lookahead rows -> 2 items + non-null nextCursor for id=3
        when(users.findRecommendations(1L, PageRequest.of(0, 3))).thenReturn(List.of(
                UserRepository.RecommendationProjection.of(2L, "Binh", "Hello"),
                UserRepository.RecommendationProjection.of(3L, "Carmen", null),
                UserRepository.RecommendationProjection.of(4L, "David", "Gamer")
        ));
        var firstPage = service.list(1L, 2);
        assertThat(firstPage.items()).containsExactly(
                new RecommendationResponse.Profile(2L, "Binh", "Hello"),
                new RecommendationResponse.Profile(3L, "Carmen", null)
        );
        assertThat(firstPage.nextCursor()).isEqualTo(RecommendationService.encodeCursor(1L, 3L));

        // Resume page from firstPage.nextCursor() with exact limit=2 remaining -> nextCursor must be null on final page
        when(users.findRecommendationsAfter(1L, 3L, PageRequest.of(0, 3))).thenReturn(List.of(
                UserRepository.RecommendationProjection.of(4L, "David", "Gamer"),
                UserRepository.RecommendationProjection.of(7L, "Grace", "Music")
        ));
        var finalPage = service.list(1L, 2, firstPage.nextCursor());
        assertThat(finalPage.items()).containsExactly(
                new RecommendationResponse.Profile(4L, "David", "Gamer"),
                new RecommendationResponse.Profile(7L, "Grace", "Music")
        );
        assertThat(finalPage.nextCursor()).isNull();

        // Empty list returns null nextCursor
        when(users.findRecommendations(1L, PageRequest.of(0, 51))).thenReturn(List.of());
        var emptyPage = service.list(1L, 50, null);
        assertThat(emptyPage.items()).isEmpty();
        assertThat(emptyPage.nextCursor()).isNull();
    }

    private static String b64Url(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
}
