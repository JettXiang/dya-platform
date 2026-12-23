package com.collect.platform.quality;

import com.collect.platform.notify.NotificationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QualityInspectionServiceTest {

    private JdbcTemplate jdbc;
    private NotificationRepository notifications;
    private QualityInspectionService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        notifications = mock(NotificationRepository.class);
        service = new QualityInspectionService(jdbc, notifications);
        ReflectionTestUtils.setField(service, "pendingThreshold", 50);
        ReflectionTestUtils.setField(service, "nearPromoteScore", 50);
        ReflectionTestUtils.setField(service, "nearPromoteDays", 2);
        ReflectionTestUtils.setField(service, "lowWeightThreshold", 0.5);
        ReflectionTestUtils.setField(service, "nearDisableStreak", 2);
        ReflectionTestUtils.setField(service, "sampleTarget", 50);
        when(notifications.mergeOpenAlert(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> candidate(long total, long pending, long near, long stale) {
        return row("total", total, "pending", pending, "promoted", total - pending, "today_new", 0L,
                "near_promote", near, "stale_near_promote", stale, "avg_score", 80.0);
    }

    private static Map<String, Object> spot(long total, long relevant, long irrelevant, long pending) {
        return row("total", total, "relevant", relevant, "irrelevant", irrelevant, "pending", pending);
    }

    private static Map<String, Object> keyword(long total, long enabled, long autoDisabled, long nearDisable, long lowWeight) {
        return row("total", total, "enabled", enabled, "auto_disabled_recent", autoDisabled,
                "near_disable", nearDisable, "low_weight", lowWeight, "avg_weight", 1.85);
    }

    private void stubMetrics(Map<String, Object> candidateRow, Map<String, Object> spotRow, Map<String, Object> keywordRow) {
        when(jdbc.queryForMap(contains("FROM video_candidates"), any(Object[].class))).thenReturn(candidateRow);
        when(jdbc.queryForMap(contains("FROM video_spot_checks"), any(Object[].class))).thenReturn(spotRow);
        when(jdbc.queryForMap(contains("FROM search_keywords"), any(Object[].class))).thenReturn(keywordRow);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> alertsOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("alerts");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> spotMetricsOf(Map<String, Object> result) {
        Map<String, Object> metrics = (Map<String, Object>) result.get("metrics");
        return (Map<String, Object>) metrics.get("spot_check");
    }

    @Test
    void allNormalProducesOkAndRecoversAllAlertKeys() {
        stubMetrics(candidate(10, 3, 1, 0), spot(50, 38, 12, 0), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("schedule");

        assertEquals("OK", result.get("status"));
        assertEquals(0, result.get("alert_count"));
        assertTrue(alertsOf(result).isEmpty());
        assertTrue(String.valueOf(result.get("summary")).contains("巡检正常"));
        assertEquals("schedule", result.get("triggered_by"));
        assertEquals(100.0, spotMetricsOf(result).get("coverage_rate"));
        assertEquals(76.0, spotMetricsOf(result).get("accuracy_rate"));
        verify(notifications).recoverAlert(QualityInspectionService.KEY_CANDIDATE);
        verify(notifications).recoverAlert(QualityInspectionService.KEY_SPOT);
        verify(notifications).recoverAlert(QualityInspectionService.KEY_KEYWORD);
        verify(notifications, never()).insert(any(Long.class), anyString(), any(), anyString(), anyString(), anyString(), eq(0));
    }

    @Test
    void lowAccuracyIsRecordedButDoesNotTriggerAlert() {
        // 抽检已完成、样本量足够，即使准确率只有 20% 也不告警（准确率仅作指标）
        stubMetrics(candidate(10, 3, 1, 0), spot(50, 10, 40, 0), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("manual");

        assertEquals("OK", result.get("status"));
        assertEquals(0, result.get("alert_count"));
        assertEquals(20.0, spotMetricsOf(result).get("accuracy_rate"));
        assertTrue(alertsOf(result).isEmpty());
    }

    @Test
    void candidateBacklogAndStaleAreCombinedIntoP2Alert() {
        stubMetrics(candidate(60, 50, 50, 10), spot(50, 38, 12, 0), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("schedule");

        assertEquals("WARN", result.get("status"));
        assertEquals(1, alertsOf(result).size());
        Map<String, Object> alert = alertsOf(result).get(0);
        assertEquals(QualityInspectionService.KEY_CANDIDATE, alert.get("key"));
        assertEquals("P2", alert.get("severity"));
        String message = String.valueOf(alert.get("message"));
        assertTrue(message.contains("待转正候选 50 条，达到积压阈值 50 条"));
        assertTrue(message.contains("50 分以上候选滞留超过 2 天：10 条"));
        verify(notifications).mergeOpenAlert(eq(QualityInspectionService.KEY_CANDIDATE), contains("候选池积压"),
                contains("巡检日期"), eq("P2"));
        verify(notifications).recoverAlert(QualityInspectionService.KEY_SPOT);
        verify(notifications).recoverAlert(QualityInspectionService.KEY_KEYWORD);
    }

    @Test
    void staleOnlyCandidateAlertUsesP3() {
        stubMetrics(candidate(10, 10, 10, 1), spot(50, 38, 12, 0), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("schedule");

        assertEquals(1, alertsOf(result).size());
        Map<String, Object> alert = alertsOf(result).get(0);
        assertEquals(QualityInspectionService.KEY_CANDIDATE, alert.get("key"));
        assertEquals("P3", alert.get("severity"));
        assertTrue(String.valueOf(alert.get("message")).contains("滞留超过 2 天：1 条"));
        assertTrue(!String.valueOf(alert.get("message")).contains("达到积压阈值"));
    }

    @Test
    void missingSpotBatchIsP2AndAccuracyIsNull() {
        stubMetrics(candidate(10, 3, 1, 0), spot(0, 0, 0, 0), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("schedule");

        assertEquals("WARN", result.get("status"));
        assertEquals(1, alertsOf(result).size());
        Map<String, Object> alert = alertsOf(result).get(0);
        assertEquals(QualityInspectionService.KEY_SPOT, alert.get("key"));
        assertEquals("P2", alert.get("severity"));
        assertTrue(String.valueOf(alert.get("message")).contains("抽检批次未生成（0/50）"));
        assertNull(spotMetricsOf(result).get("accuracy_rate"));
        assertEquals(0.0, spotMetricsOf(result).get("coverage_rate"));
    }

    @Test
    void insufficientAndIncompleteSpotAreCombinedWithP2() {
        stubMetrics(candidate(10, 3, 1, 0), spot(30, 20, 0, 10), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("schedule");

        Map<String, Object> alert = alertsOf(result).get(0);
        assertEquals(QualityInspectionService.KEY_SPOT, alert.get("key"));
        assertEquals("P2", alert.get("severity"));
        String message = String.valueOf(alert.get("message"));
        assertTrue(message.contains("昨日抽检样本不足：已生成 30/50 条"));
        assertTrue(message.contains("昨日抽检未完成：已检 20/30，待检 10 条"));
    }

    @Test
    void fullSampleButPendingSpotIsP3() {
        stubMetrics(candidate(10, 3, 1, 0), spot(50, 40, 5, 5), keyword(128, 128, 0, 0, 0));

        Map<String, Object> result = service.run("schedule");

        Map<String, Object> alert = alertsOf(result).get(0);
        assertEquals(QualityInspectionService.KEY_SPOT, alert.get("key"));
        assertEquals("P3", alert.get("severity"));
        assertTrue(String.valueOf(alert.get("message")).contains("待检 5 条"));
    }

    @Test
    void keywordAnomaliesAreCombinedIntoP3WithSamples() {
        stubMetrics(candidate(10, 3, 1, 0), spot(50, 38, 12, 0), keyword(128, 120, 2, 3, 4));
        when(jdbc.queryForList(contains("auto_disabled_at >="), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("老词A", "老词B"));
        when(jdbc.queryForList(contains("low_yield_streak >="), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("低产词A", "低产词B", "低产词C"));
        when(jdbc.queryForList(contains("weight <="), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("低权重A", "低权重B", "低权重C", "低权重D"));

        Map<String, Object> result = service.run("schedule");

        assertEquals(1, alertsOf(result).size());
        Map<String, Object> alert = alertsOf(result).get(0);
        assertEquals(QualityInspectionService.KEY_KEYWORD, alert.get("key"));
        assertEquals("P3", alert.get("severity"));
        String message = String.valueOf(alert.get("message"));
        assertTrue(message.contains("近 24 小时自动停用 2 个词（老词A、老词B）"));
        assertTrue(message.contains("连续低产≥2次待停用 3 个词（低产词A、低产词B、低产词C）"));
        assertTrue(message.contains("低权重词（权重≤0.5）4 个（低权重A、低权重B、低权重C、低权重D）"));
    }

    @Test
    void newAlertInsertsAndTagsWhenNoOpenAlertExists() {
        stubMetrics(candidate(60, 50, 50, 0), spot(50, 38, 12, 0), keyword(128, 128, 0, 0, 0));
        when(notifications.mergeOpenAlert(anyString(), anyString(), anyString(), anyString())).thenReturn(false);
        when(jdbc.queryForList(contains("FROM users"), eq(Long.class))).thenReturn(List.of(9L));

        service.run("schedule");

        verify(notifications).insert(eq(9L), eq("all"), isNull(), eq("alert"), contains("候选池积压"),
                contains("巡检日期"), eq(0));
        verify(notifications).tagLatestAlert(eq(QualityInspectionService.KEY_CANDIDATE), contains("候选池积压"), eq("P2"));
        verify(notifications, never()).recoverAlert(QualityInspectionService.KEY_CANDIDATE);
        verify(notifications).recoverAlert(QualityInspectionService.KEY_SPOT);
        verify(notifications).recoverAlert(QualityInspectionService.KEY_KEYWORD);
    }

    @Test
    void allThreeAlertsCanCoexist() {
        stubMetrics(candidate(60, 50, 50, 10), spot(30, 20, 0, 10), keyword(128, 120, 2, 3, 4));
        when(jdbc.queryForList(contains("auto_disabled_at >="), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("A"));
        when(jdbc.queryForList(contains("low_yield_streak >="), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("B"));
        when(jdbc.queryForList(contains("weight <="), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("C"));

        Map<String, Object> result = service.run("schedule");

        assertEquals(3, result.get("alert_count"));
        assertEquals("WARN", result.get("status"));
        verify(notifications).mergeOpenAlert(eq(QualityInspectionService.KEY_CANDIDATE), anyString(), anyString(), eq("P2"));
        verify(notifications).mergeOpenAlert(eq(QualityInspectionService.KEY_SPOT), anyString(), anyString(), eq("P2"));
        verify(notifications).mergeOpenAlert(eq(QualityInspectionService.KEY_KEYWORD), anyString(), anyString(), eq("P3"));
        verify(notifications, never()).recoverAlert(anyString());
    }

    @Test
    void listParsesJsonAndClampsLimit() {
        Map<String, Object> row = row("id", 1L, "inspect_date", "2026-12-23", "status", "WARN", "alert_count", 1,
                "alerts_json", "[{\"key\":\"quality.spot_coverage\",\"severity\":\"P3\"}]",
                "metrics_json", "{\"spot_check\":{\"total\":50,\"pending\":50}}",
                "summary", "摘要", "triggered_by", "schedule", "generated_at", "2026-12-23 08:30:00");
        when(jdbc.queryForList(contains("FROM quality_inspections"), any(Object[].class))).thenReturn(List.of(row));

        List<Map<String, Object>> list = service.list(100);

        assertEquals(1, list.size());
        Map<String, Object> item = list.get(0);
        assertEquals("2026-12-23", item.get("inspect_date"));
        assertEquals(1, ((List<?>) item.get("alerts")).size());
        assertEquals(50, ((Map<?, ?>) ((Map<?, ?>) item.get("metrics")).get("spot_check")).get("total"));
        verify(jdbc, times(1)).queryForList(contains("FROM quality_inspections"), eq(60));
    }

    @Test
    void listLimitMinimumIsOne() {
        when(jdbc.queryForList(contains("FROM quality_inspections"), any(Object[].class))).thenReturn(List.of());

        service.list(0);

        verify(jdbc).queryForList(contains("FROM quality_inspections"), eq(1));
    }
}
