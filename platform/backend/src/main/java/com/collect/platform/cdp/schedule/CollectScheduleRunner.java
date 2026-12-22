package com.collect.platform.cdp.schedule;

import com.collect.platform.cdp.CdpTerminalStore;
import com.collect.platform.cdp.CdpWebSocketHandler;
import com.collect.platform.cdp.driver.CdpScrollDriver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 定时采集执行器：窗口内自动启动下滑驱动，窗口结束自动停止。
 *
 * <p>窗口内如果驱动被手动停下或因搜索上限停止，30 秒内会自动重新拉起，
 * 相当于「到点必采」。想彻底停就关闭规则或调整时间。</p>
 */
@Component
public class CollectScheduleRunner {

    private static final Logger log = LoggerFactory.getLogger(CollectScheduleRunner.class);
    /** 同一规则启动失败 1 分钟内不重复重试/刷日志，避免服务重启后通道未就绪要等 5 分钟才恢复。 */
    private static final long FAIL_LOG_COOLDOWN_MS = 60_000L;

    private final CollectScheduleRepository repo;
    private final CdpWebSocketHandler handler;
    private final CdpTerminalStore terminals;
    /** 账号级熔断：熔断期间不自动拉起。 */
    private final com.collect.platform.cdp.AccountBreakerService breakers;

    private final Map<String, Long> lastFailAt = new ConcurrentHashMap<>();
    /** 上一轮是否处于采集窗口内：只在「窗口刚结束」那一次复位手动模式，窗口外的手动使用不打扰。 */
    private final java.util.Set<String> windowOpen = ConcurrentHashMap.newKeySet();

    public CollectScheduleRunner(CollectScheduleRepository repo,
                                 CdpWebSocketHandler handler, CdpTerminalStore terminals,
                                 com.collect.platform.cdp.AccountBreakerService breakers) {
        this.repo = repo;
        this.handler = handler;
        this.terminals = terminals;
        this.breakers = breakers;
    }

    @Scheduled(fixedDelay = 30_000L, initialDelay = 20_000L)
    public void tick() {
        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> rules;
        try {
            rules = repo.listEnabled();
        } catch (Exception ex) {
            log.debug("读取定时采集规则失败: {}", ex.getMessage());
            return;
        }
        for (Map<String, Object> rule : rules) {
            String terminal = String.valueOf(rule.get("terminal_code"));
            String slot = String.valueOf(rule.get("slot"));
            String key = terminal + ":" + slot;
            boolean inWindow = CollectScheduleService.inWindow(rule, now.getDayOfWeek(), now.toLocalTime());
            Map<String, Object> status = handler.driverStatus(terminal, slot);
            String state = status == null ? "IDLE" : String.valueOf(status.get("state"));
            boolean manual = status != null && "manual".equals(String.valueOf(status.get("mode")));
            boolean active = "RUNNING".equals(state)
                    || "WATCHING".equals(state)
                    || "RESTING".equals(state)
                    || "PAUSED_BLOCKED".equals(state)
                    || "PAUSED_OFFLINE".equals(state);
            boolean wasOpen = windowOpen.contains(key);
            if (inWindow) {
                windowOpen.add(key);
            } else {
                windowOpen.remove(key);
            }
            if (inWindow && !active) {
                // 手动模式下是人自己控制节奏，定时任务不抢
                if (!manual) {
                    if (breakers != null && breakers.isTripped(terminal)) {
                        // 账号级熔断期间不自动拉起（次日自动恢复）
                    } else {
                        start(terminal, slot, rule);
                    }
                }
            } else if (!inWindow && active) {
                handler.stopDriver(terminal, slot, "定时采集窗口结束，自动停止");
                log.info("定时采集停止 {}:{}", terminal, slot);
            }
            // 只在窗口刚结束那一次把手动模式复位，窗口外临时手动使用不受影响
            if (wasOpen && !inWindow && status != null) {
                resetMode(terminal, slot);
            }
        }
    }

    private void resetMode(String terminal, String slot) {
        Map<String, Object> t = terminals.byCode(terminal);
        if (t == null) {
            return;
        }
        handler.driverFor(terminal, slot, String.valueOf(t.getOrDefault("owner_code", ""))).resetManualMode();
    }

    private void start(String terminal, String slot, Map<String, Object> rule) {
        String key = terminal + ":" + slot;
        long now = System.currentTimeMillis();
        Long failAt = lastFailAt.get(key);
        if (failAt != null && now - failAt < FAIL_LOG_COOLDOWN_MS) {
            return;
        }
        try {
            Map<String, Object> t = terminals.byCode(terminal);
            if (t == null) {
                throw new IllegalStateException("终端不存在");
            }
            String collector = String.valueOf(t.getOrDefault("owner_code", ""));
            String keyword = rule.get("keyword") == null ? null : String.valueOf(rule.get("keyword"));
            CdpScrollDriver driver = handler.driverFor(terminal, slot, collector);
            driver.start(keyword, "auto");
            lastFailAt.remove(key);
            log.info("定时采集启动 {}:{}", terminal, slot);
        } catch (Exception ex) {
            lastFailAt.put(key, now);
            log.warn("定时采集启动失败 {}:{} -> {}", terminal, slot, ex.getMessage());
        }
    }
}
