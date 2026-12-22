package com.collect.platform.cdp;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 驱动状态事件落库：状态变化时间线，关联 task_id 与异常分类证据。
 */
@Repository
public class CdpDriverEventRepository {

    private final JdbcTemplate jdbc;

    public CdpDriverEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String terminalCode, String slot, String state, String reason, String keyword) {
        record(terminalCode, slot, null, state, reason, keyword, null, null, null);
    }

    public void record(String terminalCode, String slot, String taskId, String state, String reason,
                       String keyword, String errorType, Integer httpStatus, Long durationMs) {
        jdbc.update("""
                INSERT INTO cdp_driver_events
                  (terminal_code, slot, task_id, state, reason, keyword, error_type, http_status, duration_ms, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,NOW(3))
                """, terminalCode, slot, trim(taskId, 48), state, trim(reason, 128), trim(keyword, 128),
                trim(errorType, 32), httpStatus, durationMs);
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
