package com.example.heartlink.swipe;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PairLockRepositoryTests {
    @Test
    void canonicalKeyIsStableInBothDirectionsAndUsesFullBigintIds() {
        long largeId = (1L << 32) + 1;
        long otherId = Long.MAX_VALUE;
        long key = PairLockRepository.keyFor(largeId, otherId);

        assertThat(key).isEqualTo(6_966_799_818_371_795_572L)
                .isEqualTo(PairLockRepository.keyFor(otherId, largeId))
                .isNotEqualTo(PairLockRepository.keyFor(1L, otherId))
                .isNotEqualTo(PairLockRepository.keyFor(largeId, otherId - 1));
    }
}
