package com.collect.platform.cdp;

import com.collect.platform.notify.NotificationRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 账号级熔断：当天限流/验证码/502 达到 2 次 → 当天停采只养号（阻止自动拉起），次日自动恢复；
 * 连续 2 天被限 → 次日直接降级不再自动拉起。管理员可手动解除。
 */
@Service
public class AccountBreakerService {

    /** 当天受限达到该次数即触发熔断。 */
    public static final int TRIP_THRESHOLD = 2;

    private final JdbcTemplate jdbc;
    private final NotificationRepository notifications;

    public AccountBreakerService(JdbcTemplate jdbc, NotificationRepository notifications) {
        this.jdbc = jdbc;
        this.notifications = notifications;
    }

    public boolean isTripped(String terminalCode) {
        if (terminalCode == null || terminalCode.isBlank()) {
            return false;
        }
        try {
            Integer n = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM account_breakers
                    WHERE terminal_code = ? AND breaker_date = CURDATE() AND released_at IS NULL
                    """, Integer.class, terminalCode);
            return n != null && n > 0;
        } catch (Exception ex) {
            return false;
        }
    }

    public boolean trip(String terminalCode, String ownerCode, String reason) {
        try {
            int n = jdbc.update("""
                    INSERT IGNORE INTO account_breakers (terminal_code, owner_code, breaker_date, reason)
                    VALUES (?,?,CURDATE(),?)
                    """, terminalCode, ownerCode, trim(reason, 255));
            return n > 0;
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * 昨天是否真正发生过受限（达到熔断阈值的限流/验证码/502 事件）。
     * 不能直接查 account_breakers：降级当天写入的「连续 2 天受限」记录会让次日继续命中，
     * 导致账号永久停留在只养号状态。
     */
    public boolean trippedYesterday(String terminalCode) {
        try {
            Integer n = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM cdp_driver_events
                    WHERE terminal_code = ? AND state = 'PAUSED_BLOCKED'
                      AND error_type IN ('GATEWAY_502','RATE_LIMIT','CAPTCHA')
                      AND created_at >= DATE_SUB(CURDATE(), INTERVAL 1 DAY)
                      AND created_at < CURDATE()
                    """, Integer.class, terminalCode);
            return n != null && n >= TRIP_THRESHOLD;
        } catch (Exception ex) {
            return false;
        }
    }

    /** 当天该终端已出现的受限事件次数（502 / 平台限流 / 验证码）。 */
    public int blockedCountToday(String terminalCode) {
        try {
            Integer n = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM cdp_driver_events
                    WHERE terminal_code = ? AND state = 'PAUSED_BLOCKED'
                      AND error_type IN ('GATEWAY_502','RATE_LIMIT','CAPTCHA')
                      AND created_at >= CURDATE()
                    """, Integer.class, terminalCode);
            return n == null ? 0 : n;
        } catch (Exception ex) {
            return 0;
        }
    }

    public void release(String terminalCode) {
        int n = jdbc.update("""
                UPDATE account_breakers SET released_at = NOW(3)
                WHERE terminal_code = ? AND breaker_date = CURDATE() AND released_at IS NULL
                """, terminalCode);
        if (n > 0 && notifications != null) {
            try {
                notifications.recoverAlert("account_breaker:" + terminalCode);
            } catch (Exception ignore) {
                // 告警恢复失败不影响熔断解除
            }
        }
    }

    public List<Map<String, Object>> listToday() {
        return jdbc.queryForList("""
                SELECT id, terminal_code, owner_code, breaker_date, reason,
                       DATE_FORMAT(tripped_at, '%Y-%m-%d %H:%i:%s') AS tripped_at,
                       DATE_FORMAT(released_at, '%Y-%m-%d %H:%i:%s') AS released_at
                FROM account_breakers
                WHERE breaker_date = CURDATE()
                ORDER BY id DESC
                """);
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
