package com.qiheng.erp.search.fusion;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RrfFusionTest {
    @Test
    void normalizesWeightedRanksAndUsesOneAsExactRank() {
        var weights = Map.of("raw", 0.5, "exact", 0.3, "expanded", 0.2);
        var ranks = Map.of("raw", 1, "exact", 1, "expanded", 2);
        assertThat(RrfFusion.score(5, weights, ranks)).isCloseTo(0.9714285714285714,
                org.assertj.core.data.Offset.offset(0.000001));
    }

    @Test
    void missingRouteStillContributesToDenominatorAndInvalidRanksFail() {
        var weights = Map.of("raw", 0.5, "expanded", 0.5);
        assertThat(RrfFusion.score(5, weights, Map.of("raw", 1))).isEqualTo(0.5);
        assertThatThrownBy(() -> RrfFusion.score(5, weights, Map.of("raw", 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
