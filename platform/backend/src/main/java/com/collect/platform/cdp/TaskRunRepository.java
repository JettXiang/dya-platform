package com.collect.platform.cdp;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 任务级执行日志（task_runs）数据访问：一次任务一条汇总，事件明细在 cdp_driver_events。
 */
@Repository
public class TaskRunRepository {

    private final JdbcTemplate jdbc;

    public TaskRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String taskId, String terminalCode, String slot, String taskType, String keyword,
                       String appVersion) {
        jdbc.update("""
                INSERT INTO task_runs (task_id, terminal_code, slot, task_type, keyword, start_time, status, app_version)
                VALUES (?,?,?,?,?,NOW(3),'RUNNING',?)
                """, taskId, terminalCode, slot, taskType, trim(keyword, 128), appVersion);
    }

    /** 以库里的 start_time 计算耗时，保证与 start_time/end_time 一致。 */
    public void finish(String taskId, String status, int raw, int valid, int dup, int inserted, int failed,
                       String errorType, String errorMessage) {
        jdbc.update("""
                UPDATE task_runs
                SET end_time = NOW(3), status = ?, raw_count = ?, valid_count = ?, dup_count = ?,
                    inserted_count = ?, insert_failed_count = ?, error_type = ?, error_message = ?
                WHERE task_id = ?
                """, status, raw, valid, dup, inserted, failed,
                trim(errorType, 32), trim(errorMessage, 255), taskId);
    }

    /** 进行中任务计数快照：长任务结束前也持续刷新，避免库里一直是 0。 */
    public int updateProgress(String taskId, int raw, int valid, int dup, int inserted, int failed) {
        return jdbc.update("""
                UPDATE task_runs
                SET raw_count = ?, valid_count = ?, dup_count = ?, inserted_count = ?, insert_failed_count = ?
                WHERE task_id = ? AND status = 'RUNNING'
                """, raw, valid, dup, inserted, failed, taskId);
    }

    /** 服务启动收尾：库里仍是 RUNNING 的任务是上次进程遗留（内存活动表已清空），统一标 STOPPED。 */
    public int closeStaleRunning(String reason, List<String> keepTaskIds) {
        String msg = trim(reason, 255);
        if (keepTaskIds == null || keepTaskIds.isEmpty()) {
            return jdbc.update("""
                    UPDATE task_runs
                    SET end_time = NOW(3), status = 'STOPPED', error_message = COALESCE(error_message, ?)
                    WHERE status = 'RUNNING'
                    """, msg);
        }
        StringBuilder sql = new StringBuilder("""
                UPDATE task_runs
                SET end_time = NOW(3), status = 'STOPPED', error_message = COALESCE(error_message, ?)
                WHERE status = 'RUNNING' AND task_id NOT IN (
                """);
        List<Object> args = new ArrayList<>();
        args.add(msg);
        for (int i = 0; i < keepTaskIds.size(); i++) {
            if (i > 0) {
                sql.append(",");
            }
            sql.append("?");
            args.add(keepTaskIds.get(i));
        }
        sql.append(")");
        return jdbc.update(sql.toString(), args.toArray());
    }

    public long countByDate(LocalDate date, String terminalCode, String slot, String status, String keyword) {
        List<Object> args = new ArrayList<>();
        String where = where(date, terminalCode, slot, status, keyword, args);
        Long v = jdbc.queryForObject("SELECT COUNT(*) FROM task_runs " + where, Long.class, args.toArray());
        return v == null ? 0 : v;
    }

    public List<Map<String, Object>> pageByDate(LocalDate date, String terminalCode, String slot, String status,
                                                String keyword, int limit, int offset) {
        List<Object> args = new ArrayList<>();
        String where = where(date, terminalCode, slot, status, keyword, args);
        args.add(limit);
        args.add(offset);
        return jdbc.queryForList("""
                SELECT task_id, terminal_code, slot, task_type, keyword,
                       DATE_FORMAT(start_time, '%Y-%m-%d %H:%i:%s') AS start_time,
                       DATE_FORMAT(end_time, '%Y-%m-%d %H:%i:%s') AS end_time,
                       status, raw_count, valid_count, dup_count, inserted_count, insert_failed_count,
                       error_type, error_message, app_version,
                       TIMESTAMPDIFF(SECOND, start_time, COALESCE(end_time, NOW(3))) AS duration_sec
                FROM task_runs
                """ + where + " ORDER BY start_time DESC, id DESC LIMIT ? OFFSET ?", args.toArray());
    }

    public Map<String, Object> summaryByDate(LocalDate date) {
        LocalDate from = date;
        LocalDate to = date.plusDays(1);
        return jdbc.queryForMap("""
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
                FROM task_runs
                WHERE start_time >= ? AND start_time < ?
                """, from.atStartOfDay().toString().replace('T', ' ') + ".000",
                to.atStartOfDay().toString().replace('T', ' ') + ".000");
    }

    public List<Map<String, Object>> errorDistribution(LocalDate date) {
        return jdbc.queryForList("""
                SELECT COALESCE(error_type, 'UNKNOWN') AS error_type, COUNT(*) AS n
                FROM task_runs
                WHERE start_time >= ? AND start_time < ? AND error_type IS NOT NULL
                GROUP BY COALESCE(error_type, 'UNKNOWN')
                ORDER BY n DESC
                """, date.atStartOfDay().toString().replace('T', ' ') + ".000",
                date.plusDays(1).atStartOfDay().toString().replace('T', ' ') + ".000");
    }

    private static String where(LocalDate date, String terminalCode, String slot, String status, String keyword,
                                List<Object> args) {
        StringBuilder sb = new StringBuilder(" WHERE start_time >= ? AND start_time < ? ");
        args.add(date.atStartOfDay().toString().replace('T', ' ') + ".000");
        args.add(date.plusDays(1).atStartOfDay().toString().replace('T', ' ') + ".000");
        if (terminalCode != null && !terminalCode.isBlank()) {
            sb.append(" AND terminal_code = ? ");
            args.add(terminalCode.trim());
        }
        if (slot != null && !slot.isBlank()) {
            sb.append(" AND slot = ? ");
            args.add(slot.trim());
        }
        if (status != null && !status.isBlank()) {
            sb.append(" AND status = ? ");
            args.add(status.trim().toUpperCase());
        }
        if (keyword != null && !keyword.isBlank()) {
            sb.append(" AND keyword LIKE ? ");
            args.add("%" + keyword.trim() + "%");
        }
        return sb.toString();
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
