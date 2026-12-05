package com.collect.platform.cdp.schedule;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 定时采集规则的数据访问层。
 */
@Repository
public class CollectScheduleRepository {

    private final JdbcTemplate jdbc;

    public CollectScheduleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listByTerminal(String terminalCode) {
        return jdbc.queryForList(
                "SELECT * FROM collect_schedules WHERE terminal_code = ? ORDER BY slot", terminalCode);
    }

    public List<Map<String, Object>> listEnabled() {
        return jdbc.queryForList("SELECT * FROM collect_schedules WHERE enabled = 1 ORDER BY id");
    }

    public Map<String, Object> find(String terminalCode, String slot) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM collect_schedules WHERE terminal_code = ? AND slot = ?", terminalCode, slot);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> findById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM collect_schedules WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 同一终端同一槽位只保留一条，保存即覆盖。 */
    public void upsert(String terminalCode, String slot, String weekdays, String startTime,
                       String endTime, String keyword, int enabled, String createdBy) {
        jdbc.update("""
                INSERT INTO collect_schedules
                  (terminal_code, slot, weekdays, start_time, end_time, keyword, enabled, created_by)
                VALUES (?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE
                  weekdays = VALUES(weekdays),
                  start_time = VALUES(start_time),
                  end_time = VALUES(end_time),
                  keyword = VALUES(keyword),
                  enabled = VALUES(enabled),
                  updated_at = NOW(3)
                """, terminalCode, slot, weekdays, startTime, endTime, keyword, enabled, createdBy);
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM collect_schedules WHERE id = ?", id);
    }
}
