package com.collect.platform.cdp;

import com.collect.platform.notify.NotificationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 账号级熔断巡检（每分钟）：按终端统计当天受限事件，触发后停掉该终端所有槽位并写 P1 告警。
 *
 * <p>自动恢复边界（方案 5.5）：A 类自动（心跳/采样/日报）、B 类有限自动（会话重建受次数上限约束）、
 * C 类必须人工（验证码/登录失效只告警不自动重试）；此处熔断属于「严重异常必须触发停止」。 </p>
 */
@Component
public class AccountBreakerMonitor {

    private static final Logger log = LoggerFactory.getLogger(AccountBreakerMonitor.class);

    private final AccountBreakerService breakers;
    private final CdpTerminalStore terminals;
    private final CdpWebSocketHandler handler;
    private final NotificationRepository notifications;
    private final JdbcTemplate jdbc;
    private volatile long adminId;

    public AccountBreakerMonitor(AccountBreakerService breakers, CdpTerminalStore terminals,
                                 CdpWebSocketHandler handler, NotificationRepository notifications,
                                 JdbcTemplate jdbc) {
        this.breakers = breakers;
        this.terminals = terminals;
        this.handler = handler;
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelay = 60_000L, initialDelay = 45_000L)
    public void check() {
        try {
            for (Map<String, Object> t : terminals.list()) {
                String code = String.valueOf(t.get("code"));
                Object owner = t.get("owner_code");
                if (owner == null || String.valueOf(owner).isBlank()) {
                    continue;
                }
                if (breakers.isTripped(code)) {
                    continue;
                }
                int blocked = breakers.blockedCountToday(code);
                String reason = null;
                if (blocked >= AccountBreakerService.TRIP_THRESHOLD) {
                    reason = "今日受限 " + blocked + " 次（限流/验证码/502），按账号级熔断当天停采只养号";
                } else if (breakers.trippedYesterday(code)) {
                    reason = "连续 2 天受限，次日降级：不自动拉起、只养号";
                }
                if (reason == null) {
                    continue;
                }
                if (!breakers.trip(code, String.valueOf(owner), reason)) {
                    continue;
                }
                for (String slot : List.of("search", "feed")) {
                    try {
                        handler.stopDriver(code, slot, "账号级熔断：" + reason);
                    } catch (Exception ignore) {
                        // 槽位本来就没启动
                    }
                }
                notifyBreaker(code, reason);
                log.warn("账号级熔断 {}：{}", code, reason);
            }
        } catch (Exception ex) {
            log.warn("账号级熔断巡检失败: {}", ex.getMessage());
        }
    }

    private void notifyBreaker(String code, String reason) {
        String key = "account_breaker:" + code;
        String title = "账号级熔断";
        String body = "终端 " + code + " " + reason + "。已停止该终端全部槽位采集并阻止自动拉起，次日自动恢复；管理员可在终端页手动解除。";
        try {
            if (!notifications.mergeOpenAlert(key, title, body, "P1")) {
                notifications.insert(adminId(), "all", null, "alert", title, body, 0);
                notifications.tagLatestAlert(key, title, "P1");
            }
        } catch (Exception ex) {
            log.debug("写熔断告警失败: {}", ex.getMessage());
        }
    }

    private long adminId() {
        if (adminId == 0) {
            try {
                List<Long> ids = jdbc.queryForList(
                        "SELECT id FROM users WHERE role = 'admin' AND status = 1 ORDER BY id LIMIT 1", Long.class);
                adminId = ids.isEmpty() ? 1L : ids.get(0);
            } catch (Exception ex) {
                adminId = 1L;
            }
        }
        return adminId;
    }
}
