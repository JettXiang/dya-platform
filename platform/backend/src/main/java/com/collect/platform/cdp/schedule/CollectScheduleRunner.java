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
    /** 同一规则启动失败 5 分钟内不重复刷日志。 */
    private static final long FAIL_LOG_COOLDOWN_MS = 5 * 60_000L;

    private final CollectScheduleRepository repo;
    private final CdpWebSocketHandler handler;
    private final CdpTerminalStore terminals;

    private final Map<String, Long> lastFailAt = new ConcurrentHashMap<>();

    public CollectScheduleRunner(CollectScheduleRepository repo,
                                 CdpWebSocketHandler handler, CdpTerminalStore terminals) {
        this.repo = repo;
        this.handler = handler;
        this.terminals = terminals;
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
            boolean inWindow = CollectScheduleService.inWindow(rule, now.getDayOfWeek(), now.toLocalTime());
            String state = currentState(terminal, slot);
            boolean active = "RUNNING".equals(state)
                    || "WATCHING".equals(state)
                    || "PAUSED_BLOCKED".equals(state)
                    || "PAUSED_OFFLINE".equals(state);
            if (inWindow && !active) {
                start(terminal, slot, rule);
            } else if (!inWindow && active) {
                handler.stopDriver(terminal, slot, "定时采集窗口结束，自动停止");
                log.info("定时采集停止 {}:{}", terminal, slot);
            }
        }
    }

    private String currentState(String terminal, String slot) {
        Map<String, Object> status = handler.driverStatus(terminal, slot);
        return status == null ? "IDLE" : String.valueOf(status.get("state"));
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
            driver.start(keyword);
            lastFailAt.remove(key);
            log.info("定时采集启动 {}:{}", terminal, slot);
        } catch (Exception ex) {
            lastFailAt.put(key, now);
            log.warn("定时采集启动失败 {}:{} -> {}", terminal, slot, ex.getMessage());
        }
    }
}
