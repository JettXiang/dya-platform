package com.collect.platform.cdp.schedule;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CollectScheduleServiceTest {

    @Test
    void autoResumeAllowedRequiresEnabledRuleInsideWindow() {
        CollectScheduleRepository repo = mock(CollectScheduleRepository.class);
        CollectScheduleService service = new CollectScheduleService(repo);

        // 没有排班规则时沿用旧行为，允许自动续跑
        when(repo.find("PC-XJH", "search")).thenReturn(null);
        assertTrue(service.autoResumeAllowed("PC-XJH", "search"));

        // 规则被停用则不允许自动续跑
        Map<String, Object> disabled = new HashMap<>();
        disabled.put("weekdays", "1,2,3,4,5,6,7");
        disabled.put("start_time", "00:00:00");
        disabled.put("end_time", "23:59:00");
        disabled.put("enabled", 0);
        when(repo.find("PC-XJH", "search")).thenReturn(disabled);
        assertFalse(service.autoResumeAllowed("PC-XJH", "search"));

        // 跨天夜间窗口 22:00-02:00：白天在窗口外不允许自动续跑
        Map<String, Object> night = new HashMap<>();
        night.put("weekdays", String.valueOf(LocalDate.now().getDayOfWeek().getValue()));
        night.put("start_time", "22:00:00");
        night.put("end_time", "02:00:00");
        night.put("enabled", 1);
        when(repo.find("EXP", "search")).thenReturn(night);
        boolean expected = !LocalTime.now().isBefore(LocalTime.of(22, 0));
        assertEquals(expected, service.autoResumeAllowed("EXP", "search"));
    }
}
