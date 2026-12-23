package com.collect.platform.quality;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 选词治理：按近 30 天命中率/产出/最近使用计算权重，并按上线后新完成的搜索任务
 * 判断连续低产（连续 3 次单次入库少于 2 条）自动停用。
 */
@Service
public class KeywordGovernanceService {

    private static final Logger log = LoggerFactory.getLogger(KeywordGovernanceService.class);

    static final int LOW_YIELD_MIN_INSERTED = 2;
    static final int LOW_YIELD_STREAK_LIMIT = 3;

    private final JdbcTemplate jdbc;

    public KeywordGovernanceService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 每天 00:35 重算权重并评估低产任务。 */
    @Scheduled(cron = "0 35 0 * * *", zone = "Asia/Shanghai")
    public void dailyGovernance() {
        try {
            Map<String, Object> res = recalculate();
            log.info("选词治理完成: {}", res);
        } catch (Exception ex) {
            log.warn("选词治理执行失败: {}", ex.getMessage());
        }
    }

    public Map<String, Object> recalculate() {
        int weights = recalculateWeights();
        int[] lowYield = evaluateLowYield();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("weights_updated", weights);
        out.put("runs_processed", lowYield[0]);
        out.put("auto_disabled", lowYield[1]);
        Integer enabled = jdbc.queryForObject("SELECT COUNT(*) FROM search_keywords WHERE enabled = 1", Integer.class);
        out.put("enabled_keywords", enabled == null ? 0 : enabled);
        return out;
    }

    /** 按近 30 天表现与最近使用时间更新启用词的抽取权重。 */
    public int recalculateWeights() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT k.id, k.enabled, k.last_used_at,
                       COUNT(v.id) AS produced,
                       COALESCE(SUM(v.keyword_hit IS NOT NULL), 0) AS tagged,
                       COALESCE(SUM(v.keyword_hit = 1), 0) AS hits
                FROM search_keywords k
                LEFT JOIN videos v ON v.search_keyword = k.keyword
                  AND v.collected_at >= DATE_SUB(NOW(3), INTERVAL 30 DAY)
                GROUP BY k.id, k.enabled, k.last_used_at
                """);
        int updated = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Map<String, Object> row : rows) {
            long id = num(row.get("id"));
            boolean enabled = num(row.get("enabled")) == 1;
            long produced = num(row.get("produced"));
            long tagged = num(row.get("tagged"));
            long hits = num(row.get("hits"));
            Long days = daysSince(row.get("last_used_at"), now);
            if (!enabled) {
                continue;
            }
            double weight = calculateWeight(produced, tagged, hits, days);
            jdbc.update("UPDATE search_keywords SET weight = ?, weight_updated_at = NOW(3) WHERE id = ?", weight, id);
            updated++;
        }
        return updated;
    }

    /**
     * 连续低产自动停用：只处理启用词在 last_evaluated_run_id 之后完成的搜索任务；
     * 只统计 status=SUCCESS 的任务，失败/停止不改变连续计数；单次 inserted_count < 2 视为低产。
     */
    public int[] evaluateLowYield() {
        List<Map<String, Object>> keywords = jdbc.queryForList(
                "SELECT id, keyword, low_yield_streak, last_evaluated_run_id FROM search_keywords WHERE enabled = 1 ORDER BY id");
        int processed = 0;
        int autoDisabled = 0;
        for (Map<String, Object> kw : keywords) {
            long id = num(kw.get("id"));
            String keyword = String.valueOf(kw.get("keyword"));
            int streak = (int) num(kw.get("low_yield_streak"));
            long lastId = num(kw.get("last_evaluated_run_id"));
            List<Map<String, Object>> runs = jdbc.queryForList("""
                    SELECT id, status, inserted_count FROM task_runs
                    WHERE task_type = 'search' AND keyword = ? AND end_time IS NOT NULL
                      AND status IN ('SUCCESS', 'FAILED', 'STOPPED') AND id > ?
                    ORDER BY id ASC LIMIT 200
                    """, keyword, lastId);
            if (runs.isEmpty()) {
                continue;
            }
            boolean disabled = false;
            for (Map<String, Object> run : runs) {
                lastId = num(run.get("id"));
                processed++;
                if ("SUCCESS".equalsIgnoreCase(String.valueOf(run.get("status")))) {
                    long inserted = num(run.get("inserted_count"));
                    if (inserted < LOW_YIELD_MIN_INSERTED) {
                        streak++;
                    } else {
                        streak = 0;
                    }
                    if (streak >= LOW_YIELD_STREAK_LIMIT) {
                        disabled = true;
                        break;
                    }
                }
            }
            if (disabled) {
                String reason = "连续" + LOW_YIELD_STREAK_LIMIT + "次搜索任务低产（单次入库<" + LOW_YIELD_MIN_INSERTED + "条），自动停用";
                jdbc.update("""
                        UPDATE search_keywords SET low_yield_streak = ?, last_evaluated_run_id = ?,
                               enabled = 0, auto_disabled_at = NOW(3), auto_disable_reason = ?
                        WHERE id = ?
                        """, streak, lastId, reason, id);
                autoDisabled++;
            } else {
                jdbc.update("UPDATE search_keywords SET low_yield_streak = ?, last_evaluated_run_id = ? WHERE id = ?",
                        streak, lastId, id);
            }
        }
        return new int[]{processed, autoDisabled};
    }

    /** 近 30 天权重：命中率/产出决定基础权重，最近使用时间做衰减。 */
    static double calculateWeight(long produced, long tagged, long hits, Long daysSinceLastUse) {
        double base;
        if (tagged >= 5) {
            double rate = hits * 1.0 / tagged;
            if (rate >= 0.5 && produced >= 10) {
                base = 3.0;
            } else if (rate >= 0.3) {
                base = 2.0;
            } else if (rate < 0.15) {
                base = 0.5;
            } else {
                base = 1.0;
            }
        } else {
            base = produced >= 10 ? 1.5 : 1.0;
        }
        double recency = 1.0;
        if (daysSinceLastUse != null) {
            if (daysSinceLastUse <= 7) {
                recency = 1.1;
            } else if (daysSinceLastUse <= 14) {
                recency = 1.0;
            } else if (daysSinceLastUse <= 30) {
                recency = 0.8;
            } else {
                recency = 0.6;
            }
        }
        double weight = Math.max(0.3, Math.min(3.5, base * recency));
        return Math.round(weight * 100.0) / 100.0;
    }

    /** 选词治理页：词库 + 近 30 天产出与命中率 + 权重/低产状态。 */
    public List<Map<String, Object>> keywords() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT k.id, k.keyword, k.source, k.enabled, k.weight, k.low_yield_streak,
                       k.hit_count,
                       DATE_FORMAT(k.last_used_at, '%Y-%m-%d %H:%i:%s') AS last_used_at,
                       DATE_FORMAT(k.auto_disabled_at, '%Y-%m-%d %H:%i:%s') AS auto_disabled_at,
                       k.auto_disable_reason,
                       DATE_FORMAT(k.weight_updated_at, '%Y-%m-%d %H:%i:%s') AS weight_updated_at,
                       COALESCE(s.produced_30d, 0) AS produced_30d,
                       COALESCE(s.tagged_30d, 0) AS tagged_30d,
                       COALESCE(s.hits_30d, 0) AS hits_30d
                FROM search_keywords k
                LEFT JOIN (
                    SELECT search_keyword,
                           COUNT(*) AS produced_30d,
                           SUM(keyword_hit IS NOT NULL) AS tagged_30d,
                           SUM(keyword_hit = 1) AS hits_30d
                    FROM videos
                    WHERE search_keyword IS NOT NULL AND collected_at >= DATE_SUB(NOW(3), INTERVAL 30 DAY)
                    GROUP BY search_keyword
                ) s ON s.search_keyword = k.keyword
                ORDER BY k.enabled DESC, k.weight DESC, k.id DESC
                LIMIT 300
                """);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            long tagged = num(row.get("tagged_30d"));
            long hits = num(row.get("hits_30d"));
            item.put("hit_rate", tagged == 0 ? null : Math.round(hits * 1000.0 / tagged) / 10.0);
            boolean enabled = num(row.get("enabled")) == 1;
            item.put("status", enabled ? "启用" : (row.get("auto_disabled_at") != null ? "自动停用" : "手动停用"));
            out.add(item);
        }
        return out;
    }

    private static Long daysSince(Object value, LocalDateTime now) {
        if (value == null) {
            return null;
        }
        LocalDateTime time;
        if (value instanceof Timestamp ts) {
            time = ts.toLocalDateTime();
        } else if (value instanceof LocalDateTime ldt) {
            time = ldt;
        } else {
            return null;
        }
        long days = Duration.between(time, now).toDays();
        return Math.max(0, days);
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
