package com.collect.platform.report;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 日报统计与采集日报导出的数据访问层。
 */
@Repository
public class ReportRepository {

    private final JdbcTemplate jdbc;

    public ReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 区间内入库视频总数、去重作者数、最近入库时间。 */
    public Map<String, Object> videoSummary(Timestamp from, Timestamp to) {
        return jdbc.queryForMap("""
                SELECT COUNT(*) AS videos,
                       COUNT(DISTINCT author_sec_uid) AS authors,
                       MAX(collected_at) AS last_at
                FROM videos WHERE collected_at >= ? AND collected_at < ?
                """, from, to);
    }

    public List<Map<String, Object>> statusCounts(Timestamp from, Timestamp to) {
        return jdbc.queryForList("""
                SELECT status, COUNT(*) AS n FROM videos
                WHERE collected_at >= ? AND collected_at < ? GROUP BY status
                """, from, to);
    }

    public List<Map<String, Object>> keywordCounts(Timestamp from, Timestamp to) {
        return jdbc.queryForList("""
                SELECT keyword_hit, COUNT(*) AS n FROM videos
                WHERE collected_at >= ? AND collected_at < ? GROUP BY keyword_hit
                """, from, to);
    }

    public List<Map<String, Object>> hourlyCounts(Timestamp from, Timestamp to) {
        return jdbc.queryForList("""
                SELECT HOUR(collected_at) AS h, COUNT(*) AS n FROM videos
                WHERE collected_at >= ? AND collected_at < ? GROUP BY HOUR(collected_at)
                """, from, to);
    }

    /** 按终端汇总当日入库（含槽位拆分）。 */
    public List<Map<String, Object>> terminalAgg(Timestamp from, Timestamp to) {
        return jdbc.queryForList("""
                SELECT terminal_code,
                       COUNT(*) AS videos,
                       COUNT(DISTINCT author_sec_uid) AS authors,
                       SUM(CASE WHEN slot = 'feed' THEN 1 ELSE 0 END) AS feed_videos,
                       SUM(CASE WHEN slot = 'search' THEN 1 ELSE 0 END) AS search_videos,
                       MAX(collected_at) AS last_at
                FROM videos
                WHERE collected_at >= ? AND collected_at < ? AND terminal_code IS NOT NULL
                GROUP BY terminal_code
                """, from, to);
    }

    public List<Map<String, Object>> terminals() {
        return jdbc.queryForList("""
                SELECT code, name, owner_code, cpu_pct, mem_pct, disk_pct, metrics_at
                FROM cdp_terminals ORDER BY id
                """);
    }

    /** 启用账号的当日排班 + 该账号今日入库数（按采集人编码统计 videos.collected_by）。 */
    public List<Map<String, Object>> accountRows(LocalDate d, Timestamp from, Timestamp to) {
        return jdbc.queryForList("""
                SELECT a.code AS account_code, u.name, s.status, s.note,
                       (SELECT COUNT(*) FROM videos v
                        WHERE v.collected_by = u.code
                          AND v.collected_at >= ? AND v.collected_at < ?) AS videos
                FROM accounts a
                JOIN users u ON u.id = a.user_id
                LEFT JOIN schedules s ON s.account_id = a.id AND s.`date` = ?
                WHERE u.status = 1
                ORDER BY a.code
                """, from, to, d);
    }

    /** 采集日报导出：collectorCode 非空时只导出该采集人。 */
    public List<Map<String, Object>> exportRows(Object from, Object to, String collectorCode) {
        StringBuilder sql = new StringBuilder("""
                SELECT v.collected_by,
                       COALESCE(u.name, v.collected_by) AS collector_name,
                       GROUP_CONCAT(DISTINCT v.terminal_code) AS terminals,
                       COUNT(*) AS video_count,
                       COUNT(DISTINCT v.author_sec_uid) AS author_count,
                       MIN(v.collected_at) AS first_at,
                       MAX(v.collected_at) AS last_at,
                       SUM(CASE WHEN v.status = 'uploaded' THEN 1 ELSE 0 END) AS uploaded,
                       SUM(CASE WHEN v.status = 'pending' THEN 1 ELSE 0 END) AS pending,
                       SUM(CASE WHEN v.status = 'failed' THEN 1 ELSE 0 END) AS failed
                FROM videos v LEFT JOIN users u ON u.code = v.collected_by
                WHERE v.collected_at >= ? AND v.collected_at < ?
                """);
        java.util.List<Object> args = new java.util.ArrayList<>();
        args.add(from);
        args.add(to);
        if (collectorCode != null) {
            sql.append(" AND v.collected_by = ?");
            args.add(collectorCode);
        }
        sql.append(" GROUP BY v.collected_by, u.name ORDER BY video_count DESC");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> listTaskRows(LocalDate d) {
        return jdbc.queryForList("""
                SELECT t.collector_code, u.name AS collector_name, t.target_count
                FROM daily_tasks t LEFT JOIN users u ON u.code = t.collector_code
                WHERE t.task_date = ?
                """, java.sql.Date.valueOf(d));
    }
}
