package com.example.heartlink.recommendation;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import com.example.heartlink.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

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
            assertThatThrownBy(() -> service.list(1L, limit)).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.getStatus().value()).isEqualTo(400));
        }
        verifyNoInteractions(users);
    }

    @Test
    void deletedUserCannotReadRecommendations() {
        assertThatThrownBy(() -> service.list(1L, 20)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus().value()).isEqualTo(401));
    }

    @Test
    void mapsProjectionFieldsSupportsNullableBioBoundaryLimitsAndEmptyList() {
        when(users.existsById(1L)).thenReturn(true);
        when(users.findRecommendations(1L, PageRequest.of(0, 1))).thenReturn(List.of(
                UserRepository.RecommendationProjection.of(2L, "Binh", "Hello")));

        var single = service.list(1L, 1);
        assertThat(single.items()).containsExactly(
                new RecommendationResponse.Profile(2L, "Binh", "Hello"));

        when(users.findRecommendations(1L, PageRequest.of(0, 50))).thenReturn(List.of(
                UserRepository.RecommendationProjection.of(3L, "Carmen", null)));
        var maxPage = service.list(1L, 50);
        assertThat(maxPage.items()).containsExactly(
                new RecommendationResponse.Profile(3L, "Carmen", null));

        when(users.findRecommendations(1L, PageRequest.of(0, 1))).thenReturn(List.of());
        assertThat(service.list(1L, 1).items()).isEmpty();
    }
}
