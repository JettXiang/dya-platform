package com.collect.platform.quality;

import com.collect.platform.notify.NotificationRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 每日质量巡检（默认每天 08:30）：只巡检告警，不自动改阈值/停词。
 * 1) 候选池积压与近转正滞留；2) 昨日人工抽检覆盖率（准确率仅记录指标）；3) 关键词自动停用/连续低产/低权重。
 */
@Service
public class QualityInspectionService {

    private static final Logger log = LoggerFactory.getLogger(QualityInspectionService.class);
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final String KEY_CANDIDATE = "quality.candidate_pool";
    static final String KEY_SPOT = "quality.spot_coverage";
    static final String KEY_KEYWORD = "quality.keyword_anomaly";

    private final JdbcTemplate jdbc;
    private final NotificationRepository notifications;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${app.quality.inspection.pending-threshold:50}")
    private int pendingThreshold;
    @Value("${app.quality.inspection.near-promote-score:50}")
    private int nearPromoteScore;
    @Value("${app.quality.inspection.near-promote-days:2}")
    private int nearPromoteDays;
    @Value("${app.quality.inspection.low-weight-threshold:0.5}")
    private double lowWeightThreshold;
    @Value("${app.quality.inspection.near-disable-streak:2}")
    private int nearDisableStreak;
    @Value("${app.quality.inspection.sample-target:50}")
    private int sampleTarget;

    public QualityInspectionService(JdbcTemplate jdbc, NotificationRepository notifications) {
        this.jdbc = jdbc;
        this.notifications = notifications;
    }

    @Scheduled(cron = "${app.quality.inspection.cron:0 30 8 * * *}",
            zone = "${app.quality.inspection.zone:Asia/Shanghai}")
    public void dailyInspect() {
        try {
            Map<String, Object> result = run("schedule");
            log.info("每日质量巡检完成：date={} status={} alerts={}",
                    result.get("inspect_date"), result.get("status"), result.get("alert_count"));
        } catch (Exception ex) {
            log.warn("每日质量巡检执行失败: {}", ex.getMessage(), ex);
        }
    }

    /** 执行一次巡检并落库、推送/恢复站内告警。 */
    public synchronized Map<String, Object> run(String triggeredBy) {
        LocalDate inspectDate = LocalDate.now(CN);
        LocalDate spotDate = inspectDate.minusDays(1);
        LocalDateTime now = LocalDateTime.now(CN);

        Map<String, Object> candidateMetrics = candidateMetrics(inspectDate, now);
        Map<String, Object> spotMetrics = spotMetrics(spotDate);
        Map<String, Object> keywordMetrics = keywordMetrics(now);

        List<Map<String, Object>> alerts = new ArrayList<>();
        addCandidateAlerts(alerts, candidateMetrics);
        addSpotAlerts(alerts, spotMetrics, spotDate);
        addKeywordAlerts(alerts, keywordMetrics);

        String status = alerts.isEmpty() ? "OK" : "WARN";
        String summary = alerts.isEmpty()
                ? "巡检正常：候选池、昨日抽检覆盖率与关键词均无异常"
                : alerts.stream().map(a -> String.valueOf(a.get("title")) + "：" + a.get("message"))
                .collect(Collectors.joining("；"));
        if (summary.length() > 900) {
            summary = summary.substring(0, 900) + "…";
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("candidates", candidateMetrics);
        metrics.put("spot_check", spotMetrics);
        metrics.put("keywords", keywordMetrics);

        String alertsJson = toJson(alerts);
        String metricsJson = toJson(metrics);
        jdbc.update("""
                INSERT INTO quality_inspections
                  (inspect_date, status, alert_count, alerts_json, metrics_json, summary, triggered_by, generated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, NOW(3))
                ON DUPLICATE KEY UPDATE
                  status = VALUES(status), alert_count = VALUES(alert_count),
                  alerts_json = VALUES(alerts_json), metrics_json = VALUES(metrics_json),
                  summary = VALUES(summary), triggered_by = VALUES(triggered_by), generated_at = NOW(3)
                """, java.sql.Date.valueOf(inspectDate), status, alerts.size(), alertsJson, metricsJson,
                summary, triggeredBy == null ? "manual" : triggeredBy);

        syncAlerts(inspectDate, alerts);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("inspect_date", inspectDate.toString());
        result.put("spot_check_date", spotDate.toString());
        result.put("status", status);
        result.put("alert_count", alerts.size());
        result.put("alerts", alerts);
        result.put("metrics", metrics);
        result.put("summary", summary);
        result.put("triggered_by", triggeredBy == null ? "manual" : triggeredBy);
        result.put("generated_at", now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        return result;
    }

    public List<Map<String, Object>> list(int limit) {
        int size = Math.max(1, Math.min(limit, 60));
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, DATE_FORMAT(inspect_date, '%Y-%m-%d') AS inspect_date, status, alert_count,
                       alerts_json, metrics_json, summary, triggered_by,
                       DATE_FORMAT(generated_at, '%Y-%m-%d %H:%i:%s') AS generated_at
                FROM quality_inspections
                ORDER BY inspect_date DESC LIMIT ?
                """, size);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("inspect_date", row.get("inspect_date"));
            item.put("status", row.get("status"));
            item.put("alert_count", row.get("alert_count"));
            item.put("alerts", parseJson(row.get("alerts_json"), new TypeReference<List<Map<String, Object>>>() {}, new ArrayList<>()));
            item.put("metrics", parseJson(row.get("metrics_json"), new TypeReference<Map<String, Object>>() {}, new LinkedHashMap<>()));
            item.put("summary", row.get("summary"));
            item.put("triggered_by", row.get("triggered_by"));
            item.put("generated_at", row.get("generated_at"));
            out.add(item);
        }
        return out;
    }

    /* ==================== 指标采集 ==================== */

    private Map<String, Object> candidateMetrics(LocalDate today, LocalDateTime now) {
        Timestamp todayStart = Timestamp.valueOf(today.atStartOfDay());
        Timestamp staleBefore = Timestamp.valueOf(now.minusDays(nearPromoteDays));
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(status = 'CANDIDATE'), 0) AS pending,
                       COALESCE(SUM(status = 'PROMOTED'), 0) AS promoted,
                       COALESCE(SUM(status = 'CANDIDATE' AND created_at >= ?), 0) AS today_new,
                       COALESCE(SUM(status = 'CANDIDATE' AND quality_score >= ?), 0) AS near_promote,
                       COALESCE(SUM(status = 'CANDIDATE' AND quality_score >= ? AND updated_at < ?), 0) AS stale_near_promote,
                       COALESCE(ROUND(AVG(CASE WHEN status = 'CANDIDATE' THEN quality_score END), 1), 0) AS avg_score
                FROM video_candidates
                """, todayStart, nearPromoteScore, nearPromoteScore, staleBefore);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", num(row.get("total")));
        m.put("pending", num(row.get("pending")));
        m.put("promoted", num(row.get("promoted")));
        m.put("today_new", num(row.get("today_new")));
        m.put("near_promote", num(row.get("near_promote")));
        m.put("stale_near_promote", num(row.get("stale_near_promote")));
        m.put("avg_score", decimal(row.get("avg_score")));
        m.put("pending_threshold", pendingThreshold);
        m.put("near_promote_score", nearPromoteScore);
        m.put("near_promote_days", nearPromoteDays);
        return m;
    }

    private Map<String, Object> spotMetrics(LocalDate spotDate) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(verdict = 'RELEVANT'), 0) AS relevant,
                       COALESCE(SUM(verdict = 'IRRELEVANT'), 0) AS irrelevant,
                       COALESCE(SUM(verdict = 'PENDING'), 0) AS pending
                FROM video_spot_checks WHERE check_date = ?
                """, java.sql.Date.valueOf(spotDate));
        long total = num(row.get("total"));
        long relevant = num(row.get("relevant"));
        long irrelevant = num(row.get("irrelevant"));
        long pending = num(row.get("pending"));
        long checked = relevant + irrelevant;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", spotDate.toString());
        m.put("total", total);
        m.put("checked", checked);
        m.put("relevant", relevant);
        m.put("irrelevant", irrelevant);
        m.put("pending", pending);
        m.put("sample_target", sampleTarget);
        m.put("coverage_rate", total == 0 ? 0.0 : round1(total * 100.0 / sampleTarget));
        m.put("completion_rate", total == 0 ? 0.0 : round1(checked * 100.0 / total));
        m.put("accuracy_rate", checked == 0 ? null : round1(relevant * 100.0 / checked));
        return m;
    }

    private Map<String, Object> keywordMetrics(LocalDateTime now) {
        Timestamp since = Timestamp.valueOf(now.minusHours(24));
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(enabled = 1), 0) AS enabled,
                       COALESCE(SUM(auto_disabled_at >= ?), 0) AS auto_disabled_recent,
                       COALESCE(SUM(enabled = 1 AND low_yield_streak >= ?), 0) AS near_disable,
                       COALESCE(SUM(enabled = 1 AND weight <= ?), 0) AS low_weight,
                       COALESCE(ROUND(AVG(CASE WHEN enabled = 1 THEN weight END), 2), 0) AS avg_weight
                FROM search_keywords
                """, since, nearDisableStreak, lowWeightThreshold);
        long autoDisabledRecent = num(row.get("auto_disabled_recent"));
        long nearDisable = num(row.get("near_disable"));
        long lowWeight = num(row.get("low_weight"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", num(row.get("total")));
        m.put("enabled", num(row.get("enabled")));
        m.put("auto_disabled_24h", autoDisabledRecent);
        m.put("near_disable", nearDisable);
        m.put("low_weight", lowWeight);
        m.put("avg_weight", decimal(row.get("avg_weight")));
        m.put("near_disable_streak", nearDisableStreak);
        m.put("low_weight_threshold", lowWeightThreshold);
        m.put("auto_disabled_sample", autoDisabledRecent == 0 ? List.of()
                : jdbc.queryForList("SELECT keyword FROM search_keywords WHERE auto_disabled_at >= ? ORDER BY auto_disabled_at DESC LIMIT 5",
                String.class, since));
        m.put("near_disable_sample", nearDisable == 0 ? List.of()
                : jdbc.queryForList("SELECT keyword FROM search_keywords WHERE enabled = 1 AND low_yield_streak >= ? ORDER BY low_yield_streak DESC LIMIT 5",
                String.class, nearDisableStreak));
        m.put("low_weight_sample", lowWeight == 0 ? List.of()
                : jdbc.queryForList("SELECT keyword FROM search_keywords WHERE enabled = 1 AND weight <= ? ORDER BY weight ASC LIMIT 5",
                String.class, lowWeightThreshold));
        return m;
    }

    /* ==================== 告警判定 ==================== */

    private void addCandidateAlerts(List<Map<String, Object>> alerts, Map<String, Object> m) {
        long pending = num(m.get("pending"));
        long stale = num(m.get("stale_near_promote"));
        long near = num(m.get("near_promote"));
        List<String> lines = new ArrayList<>();
        if (pending >= pendingThreshold) {
            lines.add("待转正候选 " + pending + " 条，达到积压阈值 " + pendingThreshold + " 条");
        }
        if (stale > 0) {
            lines.add(nearPromoteScore + " 分以上候选滞留超过 " + nearPromoteDays + " 天：" + stale + " 条（当前 " + nearPromoteScore + " 分以上共 " + near + " 条）");
        }
        if (!lines.isEmpty()) {
            String severity = pending >= pendingThreshold ? "P2" : "P3";
            alerts.add(alert(KEY_CANDIDATE, severity, "质量巡检：候选池积压", String.join("；", lines)));
        }
    }

    private void addSpotAlerts(List<Map<String, Object>> alerts, Map<String, Object> m, LocalDate spotDate) {
        long total = num(m.get("total"));
        long checked = num(m.get("checked"));
        long pending = num(m.get("pending"));
        List<String> lines = new ArrayList<>();
        if (total == 0) {
            lines.add("昨日（" + spotDate + "）抽检批次未生成（0/" + sampleTarget + "）");
        } else {
            if (total < sampleTarget) {
                lines.add("昨日抽检样本不足：已生成 " + total + "/" + sampleTarget + " 条");
            }
            if (pending > 0) {
                lines.add("昨日抽检未完成：已检 " + checked + "/" + total + "，待检 " + pending + " 条");
            }
        }
        if (!lines.isEmpty()) {
            String severity = total < sampleTarget ? "P2" : "P3";
            alerts.add(alert(KEY_SPOT, severity, "质量巡检：抽检覆盖率不足", String.join("；", lines)));
        }
    }

    private void addKeywordAlerts(List<Map<String, Object>> alerts, Map<String, Object> m) {
        long autoDisabled = num(m.get("auto_disabled_24h"));
        long nearDisable = num(m.get("near_disable"));
        long lowWeight = num(m.get("low_weight"));
        List<String> lines = new ArrayList<>();
        if (autoDisabled > 0) {
            lines.add("近 24 小时自动停用 " + autoDisabled + " 个词（" + names(m.get("auto_disabled_sample")) + "）");
        }
        if (nearDisable > 0) {
            lines.add("连续低产≥" + nearDisableStreak + "次待停用 " + nearDisable + " 个词（" + names(m.get("near_disable_sample")) + "）");
        }
        if (lowWeight > 0) {
            lines.add("低权重词（权重≤" + lowWeightThreshold + "）" + lowWeight + " 个（" + names(m.get("low_weight_sample")) + "）");
        }
        if (!lines.isEmpty()) {
            alerts.add(alert(KEY_KEYWORD, "P3", "质量巡检：关键词异常", String.join("；", lines)));
        }
    }

    private static Map<String, Object> alert(String key, String severity, String title, String message) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("key", key);
        a.put("severity", severity);
        a.put("title", title);
        a.put("message", message);
        return a;
    }

    /** 按告警键与站内通知联动：本次有告警则合并/新建，无告警则自动恢复历史未结束告警。 */
    private void syncAlerts(LocalDate inspectDate, List<Map<String, Object>> alerts) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        for (Map<String, Object> a : alerts) {
            byKey.put(String.valueOf(a.get("key")), a);
        }
        List<String> allKeys = List.of(KEY_CANDIDATE, KEY_SPOT, KEY_KEYWORD);
        try {
            for (String key : allKeys) {
                Map<String, Object> a = byKey.get(key);
                if (a == null) {
                    notifications.recoverAlert(key);
                    continue;
                }
                String title = String.valueOf(a.get("title"));
                String body = a.get("message") + "（巡检日期 " + inspectDate + "）";
                String severity = String.valueOf(a.get("severity"));
                if (!notifications.mergeOpenAlert(key, title, body, severity)) {
                    notifications.insert(adminId(), "all", null, "alert", title, body, 0);
                    notifications.tagLatestAlert(key, title, severity);
                }
            }
        } catch (Exception ex) {
            log.warn("质量巡检同步站内告警失败: {}", ex.getMessage());
        }
    }

    private long adminId() {
        try {
            List<Long> ids = jdbc.queryForList(
                    "SELECT id FROM users WHERE role = 'admin' AND status = 1 ORDER BY id LIMIT 1", Long.class);
            return ids.isEmpty() ? 1L : ids.get(0);
        } catch (Exception ex) {
            return 1L;
        }
    }

    /* ==================== 工具 ==================== */

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private <T> T parseJson(Object raw, TypeReference<T> type, T fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return mapper.readValue(String.valueOf(raw), type);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static String names(Object sample) {
        if (sample instanceof List<?> list && !list.isEmpty()) {
            return list.stream().limit(5).map(String::valueOf).collect(Collectors.joining("、"));
        }
        return "无";
    }

    private static long num(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }

    private static double decimal(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
