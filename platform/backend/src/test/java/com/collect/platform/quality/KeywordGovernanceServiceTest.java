package com.collect.platform.quality;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KeywordGovernanceServiceTest {

    @Test
    void highHitRateAndOutputGetsTopWeight() {
        // 命中率 60% 且产出 20，3 天内使用：3.0 * 1.1 = 3.3
        assertEquals(3.3, KeywordGovernanceService.calculateWeight(20, 20, 12, 3L));
        // 命中率 35%，10 天内使用：2.0 * 1.0 = 2.0
        assertEquals(2.0, KeywordGovernanceService.calculateWeight(20, 20, 7, 10L));
        // 命中率 10%，20 天前使用：0.5 * 0.8 = 0.4
        assertEquals(0.4, KeywordGovernanceService.calculateWeight(20, 20, 2, 20L));
    }

    @Test
    void smallSampleUsesOutputOnlyAndRecencyDecay() {
        // 样本不足 5 条且产出不足 10 条：基础 1.0，5 天内使用 1.1
        assertEquals(1.1, KeywordGovernanceService.calculateWeight(3, 0, 0, 5L));
        // 样本不足 5 条但产出 15 条：基础 1.5，10 天内使用 1.0
        assertEquals(1.5, KeywordGovernanceService.calculateWeight(15, 2, 1, 10L));
        // 超过 30 天未使用：1.0 * 0.6 = 0.6
        assertEquals(0.6, KeywordGovernanceService.calculateWeight(2, 0, 0, 45L));
        // 没有最近使用时间不衰减
        assertEquals(1.0, KeywordGovernanceService.calculateWeight(2, 0, 0, null));
    }

    @Test
    void weightIsClampedToSafeRange() {
        assertEquals(0.3, KeywordGovernanceService.calculateWeight(20, 20, 0, 45L));
        assertEquals(3.3, KeywordGovernanceService.calculateWeight(50, 10, 10, 1L));
    }
}
