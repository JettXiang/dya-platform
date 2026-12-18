package com.collect.platform.cdp;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 驱动状态事件落库：状态变化时间线，供 Stage 0 停机损失分析使用。
 */
@Repository
public class CdpDriverEventRepository {

    private final JdbcTemplate jdbc;

    public CdpDriverEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String terminalCode, String slot, String state, String reason, String keyword) {
        jdbc.update("""
                INSERT INTO cdp_driver_events (terminal_code, slot, state, reason, keyword, created_at)
                VALUES (?,?,?,?,?,NOW(3))
                """, terminalCode, slot, state, trim(reason, 128), trim(keyword, 128));
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
