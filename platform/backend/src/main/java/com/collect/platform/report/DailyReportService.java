package com.collect.platform.report;

import com.collect.platform.notify.NotificationRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 每日运行报告 + 夜间实验指标（P2）。
 *
 * <p>口径：有效 = 重复 + 入库 + 写入失败；任务成功率 = 成功 ÷ 已结束任务；
 * 终端在线率 = 在线采样 ÷ 总采样（与任务运行时长分开统计）。</p>
 */
@Service
public class DailyReportService {

    private static final Logger log = LoggerFactory.getLogger(DailyReportService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /**
     * 主题相关（规则估算）：官方 AI 声明 / 标题或合集含核心短剧词 / AI 信号 + 短剧形态，且不含非短剧负向词。
     * 与 VideoIngestService.judge() 收紧后的准入规则保持一致。
     */
    private static final String THEME_OK_EXPR = """
            ((aigc_label_type = 1 OR has_ai = 1
              OR COALESCE(title, '') REGEXP 'ai短剧|ai漫剧|ai微短剧|ai剧集|ai剧场|ai爽剧|aigc短剧|aigc漫剧|ai原创短剧'
              OR COALESCE(mix_name, '') REGEXP 'ai短剧|ai漫剧|ai微短剧|ai剧集|ai剧场|ai爽剧|aigc短剧|aigc漫剧|ai原创短剧'
              OR (COALESCE(ai_signal, 0) = 1 AND (mix_id IS NOT NULL OR mix_name IS NOT NULL
                  OR COALESCE(title, '') REGEXP '第[ ]*[0-9一二三四五六七八九十百千零两]+[ ]*集|合集|全集|大结局|更新至|连载|ep[ ]*[0-9]+')))
             AND NOT (CONCAT_WS(' ', COALESCE(title, ''), COALESCE(mix_name, ''))
                      REGEXP '教程|教学|拆解|全流程|测评|实测|平替|提示词|工作流|推广|代充|科普|综艺|vlog|成长日记|从0到1|说唱|变现|引流|带货|招募|培训|广告|解说|讲剧|拉片|沙雕|吐槽|混剪|搬运|reaction|预告|花絮|ai图片|ai舞蹈|ai音乐|ai写真|ai换脸|ai配音|ai数字人|ai绘画|ai工具|ai教程|ai特效'))
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final NotificationRepository notifications;
    private final String experimentTerminal;

    public DailyReportService(JdbcTemplate jdbc, ObjectMapper mapper, NotificationRepository notifications,
                              @Value("${app.experiment.terminal-code:}") String experimentTerminal) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.notifications = notifications;
        this.experimentTerminal = experimentTerminal == null ? "" : experimentTerminal.trim();
    }

    /** 每天 00:10 生成前一自然日运行报告，并推送一条站内通知。 */
    @Scheduled(cron = "0 10 0 * * *", zone = "Asia/Shanghai")
    public void scheduledGenerate() {
        try {
            LocalDate yesterday = LocalDate.now(ZONE).minusDays(1);
            generateAndStore(yesterday, true);
        } catch (Exception ex) {
            log.warn("生成每日运行报告失败: {}", ex.getMessage());
        }
    }

    public Map<String, Object> getOrGenerate(LocalDate date) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT payload FROM daily_reports WHERE report_date = ?", Date.valueOf(date));
        if (!rows.isEmpty()) {
            try {
                return mapper.readValue(String.valueOf(rows.get(0).get("payload")),
                        new TypeReference<Map<String, Object>>() { });
            } catch (Exception ex) {
                log.debug("读取日报缓存失败，重新生成: {}", ex.getMessage());
            }
        }
        return generateAndStore(date, false);
    }

    public Map<String, Object> generateAndStore(LocalDate date, boolean push) {
        Map<String, Object> payload = build(date);
        try {
            jdbc.update("""
                    INSERT INTO daily_reports (report_date, payload, generated_at) VALUES (?,?,NOW(3))
                    ON DUPLICATE KEY UPDATE payload = VALUES(payload), generated_at = NOW(3)
                    """, Date.valueOf(date), mapper.writeValueAsString(payload));
        } catch (Exception ex) {
            log.warn("保存每日运行报告失败: {}", ex.getMessage());
        }
        // 是否推送看通知记录，不看缓存是否存在：提前生成/查看当日缓存不应阻止 00:10 的推送
        if (push && !reportPushed(date)) {
            pushNotification(date, payload);
        }
        return payload;
    }

    private boolean reportPushed(LocalDate date) {
        try {
            Long n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notifications WHERE kind = 'daily' AND title = ?",
                    Long.class, "每日运行报告 " + date);
            return n != null && n > 0;
        } catch (Exception ex) {
            return false;
        }
    }

    /* ================= 每日运行报告 ================= */

    @SuppressWarnings("unchecked")
    private Map<String, Object> build(LocalDate date) {
        String from = date + " 00:00:00.000";
        String to = date.plusDays(1) + " 00:00:00.000";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());

        Map<String, Object> task = jdbc.queryForMap("""
                SELECT COUNT(*) AS tasks,
                       COALESCE(SUM(status = 'SUCCESS'), 0) AS success,
                       COALESCE(SUM(status = 'FAILED'), 0) AS failed,
                       COALESCE(SUM(status = 'STOPPED'), 0) AS stopped,
                       COALESCE(SUM(status = 'RUNNING'), 0) AS running,
                       COALESCE(SUM(raw_count), 0) AS raw,
                       COALESCE(SUM(valid_count), 0) AS valid,
                       COALESCE(SUM(dup_count), 0) AS dup,
                       COALESCE(SUM(inserted_count), 0) AS inserted,
                       COALESCE(SUM(insert_failed_count), 0) AS insert_failed,
                       COALESCE(ROUND(AVG(CASE WHEN end_time IS NOT NULL
                           AND COALESCE(error_message, '') <> '服务重启，未正常收尾'
                           THEN TIMESTAMPDIFF(SECOND, start_time, end_time) END)), 0) AS avg_duration_sec
                FROM task_runs WHERE start_time >= ? AND start_time < ?
                """, from, to);

        Map<String, Object> video = jdbc.queryForMap("""
                SELECT COUNT(*) AS videos, COUNT(DISTINCT author_sec_uid) AS authors,
                       COALESCE(SUM(keyword_hit = 1), 0) AS hit,
                       COALESCE(SUM(keyword_hit IS NOT NULL), 0) AS tagged,
                       COALESCE(SUM(
                """ + THEME_OK_EXPR + """
                       ), 0) AS theme_ok
                FROM videos WHERE collected_at >= ? AND collected_at < ?
                """, from, to);

        long success = num(task.get("success"));
        long failed = num(task.get("failed"));
        long stopped = num(task.get("stopped"));
        long finished = success + failed + stopped;
        long insertFailed = num(task.get("insert_failed"));
        long dup = num(task.get("dup"));
        // 成功入库以 videos 表实际入库为准：任务日志计数只覆盖已落库的任务，服务重启丢失的进行中任务不回填；
        // 有效按口径 有效 = 重复 + 入库 + 写入失败 还原，保证报表指标自洽
        long inserted = num(video.get("videos"));
        long valid = dup + inserted + insertFailed;
        long raw = Math.max(num(task.get("raw")), valid);

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("raw", raw);
        output.put("valid", valid);
        output.put("dup", dup);
        output.put("inserted", inserted);
        output.put("insert_failed", insertFailed);
        output.put("videos", inserted);
        output.put("authors", num(video.get("authors")));
        output.put("dup_rate", pct(dup, valid));
        output.put("keyword_hit_rate", pct(num(video.get("hit")), num(video.get("tagged"))));

        List<Map<String, Object>> errors = jdbc.queryForList("""
                SELECT error_type, COUNT(*) AS n FROM task_runs
                WHERE start_time >= ? AND start_time < ? AND error_type IS NOT NULL
                GROUP BY error_type ORDER BY n DESC
                """, from, to);
        Map<String, Object> stability = new LinkedHashMap<>();
        stability.put("tasks", num(task.get("tasks")));
        stability.put("success", success);
        stability.put("failed", failed);
        stability.put("stopped", stopped);
        stability.put("running", num(task.get("running")));
        stability.put("success_rate", pct(success, finished));
        stability.put("avg_duration_sec", num(task.get("avg_duration_sec")));
        stability.put("errors", errors);

        Map<String, Map<String, Object>> taskByTerminal = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT terminal_code, COUNT(*) AS tasks,
                       COALESCE(SUM(CASE WHEN end_time IS NOT NULL
                           AND COALESCE(error_message, '') <> '服务重启，未正常收尾'
                           THEN TIMESTAMPDIFF(SECOND, start_time, end_time) ELSE 0 END), 0) AS running_sec,
                       COALESCE(SUM(inserted_count), 0) AS inserted
                FROM task_runs WHERE start_time >= ? AND start_time < ? GROUP BY terminal_code
                """, from, to)) {
            taskByTerminal.put(String.valueOf(r.get("terminal_code")), r);
        }
        Map<String, Map<String, Object>> onlineByTerminal = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT terminal_code, COUNT(*) AS total, COALESCE(SUM(online), 0) AS online
                FROM terminal_online_samples WHERE sampled_at >= ? AND sampled_at < ? GROUP BY terminal_code
                """, from, to)) {
            onlineByTerminal.put(String.valueOf(r.get("terminal_code")), r);
        }
        Map<String, Long> videosByTerminal = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT terminal_code, COUNT(*) AS n FROM videos WHERE collected_at >= ? AND collected_at < ? GROUP BY terminal_code",
                from, to)) {
            videosByTerminal.put(String.valueOf(r.get("terminal_code")), num(r.get("n")));
        }
        List<Map<String, Object>> terminalRows = new ArrayList<>();
        for (Map<String, Object> t : jdbc.queryForList(
                "SELECT code, name, owner_code, cpu_pct, mem_pct, disk_pct FROM cdp_terminals ORDER BY id")) {
            String code = String.valueOf(t.get("code"));
            Map<String, Object> tr = taskByTerminal.get(code);
            Map<String, Object> on = onlineByTerminal.get(code);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", code);
            row.put("name", t.get("name"));
            row.put("owner_code", t.get("owner_code"));
            row.put("tasks", tr == null ? 0L : num(tr.get("tasks")));
            row.put("running_sec", tr == null ? 0L : num(tr.get("running_sec")));
            row.put("inserted", videosByTerminal.getOrDefault(code, 0L));
            row.put("online_rate", on == null ? null : pct(num(on.get("online")), num(on.get("total"))));
            row.put("cpu_pct", t.get("cpu_pct"));
            row.put("mem_pct", t.get("mem_pct"));
            row.put("disk_pct", t.get("disk_pct"));
            terminalRows.add(row);
        }

        long alertsTotal = 0;
        long p1 = 0;
        long p2 = 0;
        long p3 = 0;
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT COALESCE(severity, '-') AS sev, COUNT(*) AS n FROM notifications
                WHERE kind = 'alert' AND created_at >= ? AND created_at < ? GROUP BY COALESCE(severity, '-')
                """, from, to)) {
            long n = num(r.get("n"));
            alertsTotal += n;
            switch (String.valueOf(r.get("sev"))) {
                case "P1" -> p1 += n;
                case "P2" -> p2 += n;
                case "P3" -> p3 += n;
                default -> { }
            }
        }
        long manual = num(jdbc.queryForObject("""
                SELECT COUNT(*) FROM notifications
                WHERE kind = 'alert' AND handled_by IS NOT NULL AND created_at >= ? AND created_at < ?
                """, Long.class, from, to));
        long breakers = num(jdbc.queryForObject(
                "SELECT COUNT(*) FROM account_breakers WHERE breaker_date = ?", Long.class, Date.valueOf(date)));
        long deployments = num(jdbc.queryForObject(
                "SELECT COUNT(*) FROM app_deployments WHERE DATE(deploy_time) = ?", Long.class, Date.valueOf(date)));

        Map<String, Object> ops = new LinkedHashMap<>();
        ops.put("alerts_total", alertsTotal);
        ops.put("alerts_p1", p1);
        ops.put("alerts_p2", p2);
        ops.put("alerts_p3", p3);
        ops.put("manual_interventions", manual);
        ops.put("breakers", breakers);
        ops.put("deployments", deployments);

        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("filter_pass_rate", pct(valid, raw));
        quality.put("theme_accuracy_rate", pct(num(video.get("theme_ok")), num(video.get("videos"))));
        quality.put("dup_rate", pct(dup, valid));
        quality.put("keyword_hit_rate", pct(num(video.get("hit")), num(video.get("tagged"))));
        quality.put("tagged", num(video.get("tagged")));
        quality.put("videos", num(video.get("videos")));

        out.put("output", output);
        out.put("stability", stability);
        out.put("terminals", terminalRows);
        out.put("quality", quality);
        out.put("ops", ops);
        out.put("metrics_note", "口径：成功入库 = videos 表实际入库数；有效 = 重复 + 入库 + 写入失败；原始/重复/写入失败 = 任务日志汇总；成功率 = 成功 ÷ 已结束任务；过滤通过率 = 有效 ÷ 原始（只代表规则过滤通过比例，不等于主题准确）；主题准确率 = 按收紧后的短剧判定规则（官方 AI 声明 / 核心短剧词 / AI 信号 + 短剧形态，排除教程广告等）估算的入库主题相关占比，2026-12-23 新口径起生效；在线率 = 在线采样 ÷ 总采样（与任务运行时长分开统计）");
        return out;
    }

    private void pushNotification(LocalDate date, Map<String, Object> payload) {
        try {
            Map<String, Object> output = (Map<String, Object>) payload.get("output");
            Map<String, Object> stability = (Map<String, Object>) payload.get("stability");
            String body = "入库 " + output.get("inserted") + " 条（有效 " + output.get("valid")
                    + "、重复 " + output.get("dup") + "），任务 " + stability.get("tasks")
                    + " 个、成功率 " + stability.get("success_rate") + "%。详情见「运行日报」。";
            notifications.insert(adminId(), "all", null, "daily", "每日运行报告 " + date, body, 0);
        } catch (Exception ex) {
            log.debug("推送每日报告通知失败: {}", ex.getMessage());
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

    /* ================= 夜间实验指标（试点） ================= */

    /**
     * 夜间试点指标：窗口 = date 22:00 ~ date+1 02:00，仅统计值守节点（实验号终端）；
     * 对照基线 = 同日 09:30–18:30 白天全部终端。两周只验证可行性，不证明长期价值。
     */
    public Map<String, Object> nightExperiment(LocalDate date) {
        String nightStart = date + " 22:00:00.000";
        String nightEnd = date.plusDays(1) + " 02:00:00.000";
        String dayStart = date + " 09:30:00.000";
        String dayEnd = date + " 18:30:00.000";
        String code = experimentTerminal;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());
        out.put("terminal_code", code.isEmpty() ? null : code);
        Map<String, Object> window = new LinkedHashMap<>();
        window.put("night_start", date + " 22:00");
        window.put("night_end", date.plusDays(1) + " 02:00");
        window.put("baseline_start", date + " 09:30");
        window.put("baseline_end", date + " 18:30");
        out.put("window", window);
        out.put("baseline_scope", "同日 09:30–18:30 白天全部终端");
        out.put("decision_note", "2 周夜间试点仅验证可行性，不证明长期价值；判据：额外有效业务价值 且 不显著增加维护成本");

        if (code.isEmpty()) {
            out.put("enabled", false);
            out.put("message", "未配置夜间试点终端（app.experiment.terminal-code）");
            return out;
        }
        out.put("enabled", true);

        Map<String, Object> night = aggregate(nightStart, nightEnd, code, true);
        Map<String, Object> baseline = aggregate(dayStart, dayEnd, null, false);

        // 业务价值：夜间作者里没有在当天白天出现过的比例（补充白天度）
        Set<String> nightAuthors = authors(nightStart, nightEnd, code, true);
        Set<String> dayAuthors = authors(dayStart, dayEnd, null, false);
        long newAuthors = 0;
        for (String a : nightAuthors) {
            if (!dayAuthors.contains(a)) {
                newAuthors++;
            }
        }
        night.put("authors", (long) nightAuthors.size());
        night.put("new_authors", newAuthors);
        night.put("new_author_rate", pct(newAuthors, nightAuthors.size()));
        baseline.put("authors", (long) dayAuthors.size());

        // 人工成本：夜间窗口内创建的 P1 告警条数（人工需要介入的次数代理指标）
        long manual = num(jdbc.queryForObject("""
                SELECT COUNT(*) FROM notifications
                WHERE kind = 'alert' AND severity IN ('P0','P1') AND created_at >= ? AND created_at < ?
                """, Long.class, nightStart, nightEnd));

        Map<String, Object> human = new LinkedHashMap<>();
        human.put("manual_interventions", manual);
        human.put("avg_handle_min", null);
        human.put("note", "平均故障处理时长暂未采集（人工处理时间未记录），先看介入次数");

        out.put("night", night);
        out.put("baseline", baseline);
        out.put("human_cost", human);
        return out;
    }

    private Map<String, Object> aggregate(String start, String end, String terminalCode, boolean onlyTerminal) {
        String taskSql = """
                SELECT COUNT(*) AS tasks,
                       COALESCE(SUM(status = 'SUCCESS'), 0) AS success,
                       COALESCE(SUM(status = 'FAILED'), 0) AS failed,
                       COALESCE(SUM(status = 'STOPPED'), 0) AS stopped,
                       COALESCE(SUM(raw_count), 0) AS raw,
                       COALESCE(SUM(valid_count), 0) AS valid,
                       COALESCE(SUM(dup_count), 0) AS dup,
                       COALESCE(SUM(inserted_count), 0) AS inserted,
                       COALESCE(SUM(insert_failed_count), 0) AS insert_failed,
                       COALESCE(SUM(CASE WHEN end_time IS NOT NULL
                           AND COALESCE(error_message, '') <> '服务重启，未正常收尾'
                           THEN TIMESTAMPDIFF(SECOND, start_time, end_time) ELSE 0 END), 0) AS running_sec,
                       COALESCE(ROUND(AVG(CASE WHEN end_time IS NOT NULL
                           AND COALESCE(error_message, '') <> '服务重启，未正常收尾'
                           THEN TIMESTAMPDIFF(SECOND, start_time, end_time) END)), 0) AS avg_duration_sec
                FROM task_runs WHERE start_time >= ? AND start_time < ?
                """ + (onlyTerminal ? " AND terminal_code = ? " : "");
        Map<String, Object> task = onlyTerminal
                ? jdbc.queryForMap(taskSql, start, end, terminalCode)
                : jdbc.queryForMap(taskSql, start, end);

        String videoSql = """
                SELECT COUNT(*) AS videos, COUNT(DISTINCT author_sec_uid) AS authors,
                       COALESCE(SUM(keyword_hit = 1), 0) AS hit,
                       COALESCE(SUM(keyword_hit IS NOT NULL), 0) AS tagged,
                       COALESCE(SUM(
                """ + THEME_OK_EXPR + """
                       ), 0) AS theme_ok
                FROM videos WHERE collected_at >= ? AND collected_at < ?
                """ + (onlyTerminal ? " AND terminal_code = ? " : "");
        Map<String, Object> video = onlyTerminal
                ? jdbc.queryForMap(videoSql, start, end, terminalCode)
                : jdbc.queryForMap(videoSql, start, end);

        long success = num(task.get("success"));
        long failed = num(task.get("failed"));
        long stopped = num(task.get("stopped"));
        long finished = success + failed + stopped;
        double hours = num(task.get("running_sec")) / 3600.0;
        long insertFailed = num(task.get("insert_failed"));
        long dup = num(task.get("dup"));
        // 与每日运行报告一致：入库取 videos 实际入库数，有效 = 重复 + 入库 + 写入失败
        long inserted = num(video.get("videos"));
        long valid = dup + inserted + insertFailed;
        long raw = Math.max(num(task.get("raw")), valid);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tasks", num(task.get("tasks")));
        m.put("success_rate", pct(success, finished));
        m.put("failed", failed);
        m.put("avg_duration_sec", num(task.get("avg_duration_sec")));
        m.put("raw", raw);
        m.put("valid", valid);
        m.put("dup", dup);
        m.put("inserted", inserted);
        m.put("insert_failed", insertFailed);
        m.put("filter_pass_rate", pct(valid, raw));
        m.put("theme_accuracy_rate", pct(num(video.get("theme_ok")), num(video.get("videos"))));
        m.put("dup_rate", pct(dup, valid));
        m.put("running_hours", Math.round(hours * 100) / 100.0);
        m.put("inserted_per_hour", hours > 0 ? Math.round(inserted / hours * 10) / 10.0 : null);
        m.put("videos", num(video.get("videos")));
        m.put("keyword_hit_rate", pct(num(video.get("hit")), num(video.get("tagged"))));
        return m;
    }

    private Set<String> authors(String start, String end, String terminalCode, boolean onlyTerminal) {
        String sql = "SELECT DISTINCT author_sec_uid FROM videos WHERE collected_at >= ? AND collected_at < ?"
                + " AND author_sec_uid IS NOT NULL AND author_sec_uid <> ''"
                + (onlyTerminal ? " AND terminal_code = ?" : "");
        List<String> rows = onlyTerminal
                ? jdbc.queryForList(sql, String.class, start, end, terminalCode)
                : jdbc.queryForList(sql, String.class, start, end);
        return new HashSet<>(rows);
    }

    private static Double pct(long part, long total) {
        if (total <= 0) {
            return null;
        }
        return Math.round(part * 1000.0 / total) / 10.0;
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
