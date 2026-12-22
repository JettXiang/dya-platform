package com.collect.platform.cdp;

import com.collect.platform.notify.NotificationRepository;
import com.collect.platform.schedule.ScheduleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 采集异常巡检：终端离线、验证码、通道长时间断开、连续无入库。
 *
 * <p>检测结果有两条出口：写站内通知（带 30 分钟冷却，避免刷屏），
 * 以及内存里的活跃告警列表（前端顶部横幅实时展示，恢复后自动消失）。</p>
 */
@Component
public class AlertMonitor {

    private static final Logger log = LoggerFactory.getLogger(AlertMonitor.class);

    /** 同类型同槽位的通知冷却时间。 */
    private static final long COOLDOWN_MS = 30 * 60_000L;
    /** 终端离线多久算异常。 */
    private static final long TERMINAL_OFFLINE_MS = 5 * 60_000L;
    /** 驱动通道断开多久算异常。 */
    private static final long DRIVER_OFFLINE_MS = 10 * 60_000L;
    /** 连续多久没有新作品入库算异常。 */
    private static final long NO_INGEST_MS = 30 * 60_000L;

    private final CdpTerminalStore terminals;
    private final CdpWebSocketHandler handler;
    private final NotificationRepository notifications;
    private final JdbcTemplate jdbc;
    private final ScheduleService schedules;

    private final Map<String, Long> lastSentAt = new ConcurrentHashMap<>();
    private final Map<String, Long> terminalOfflineSince = new ConcurrentHashMap<>();
    private final Map<String, Long> driverOfflineSince = new ConcurrentHashMap<>();
    /** 当前活跃告警，前端横幅读取。 */
    private final List<Map<String, Object>> active = new CopyOnWriteArrayList<>();
    private volatile long adminId;

    public AlertMonitor(CdpTerminalStore terminals, CdpWebSocketHandler handler,
                        NotificationRepository notifications, JdbcTemplate jdbc,
                        ScheduleService schedules) {
        this.terminals = terminals;
        this.handler = handler;
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.schedules = schedules;
    }

    /** 终端在线探测有网络开销，5 分钟一次就够。 */
    @Scheduled(fixedDelay = 300_000L, initialDelay = 60_000L)
    public void probeTerminals() {
        try {
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
            for (Map<String, Object> terminal : terminals.list()) {
                String code = String.valueOf(terminal.get("code"));
                boolean online = Boolean.TRUE.equals(terminals.probe(terminal).get("online"));
                recordOnlineSample(code, online);
                checkResources(code, terminal);
                if (online) {
                    terminalOfflineSince.remove(code);
                    clearActive("terminal_offline", code, null);
                    continue;
                }
                // 排班联动：只有 owner 当天明确排了在岗（work）才报离线；请假、休假、未排班都不报
                if (!isScheduledWork(terminal.get("owner_code"), today)) {
                    terminalOfflineSince.remove(code);
                    clearActive("terminal_offline", code, null);
                    continue;
                }
                long since = terminalOfflineSince.computeIfAbsent(code, k -> System.currentTimeMillis());
                if (System.currentTimeMillis() - since >= TERMINAL_OFFLINE_MS) {
                    raise("terminal_offline", code, null, "终端离线",
                            "采集终端 " + code + " 已离线超过 5 分钟，请检查那台电脑的网络和采集浏览器。");
                }
            }
        } catch (Exception ex) {
            log.warn("终端在线巡检失败: {}", ex.getMessage());
        }
    }

    /** owner 当天有效排班是否明确为在岗（手动优先，其次周规则+节假日推导）；未排班、请假、休假都算不在岗。 */
    private boolean isScheduledWork(Object ownerCode, LocalDate today) {
        if (ownerCode == null || String.valueOf(ownerCode).isBlank()) {
            return false;
        }
        try {
            return "work".equals(schedules.effectiveStatusByUserCode(String.valueOf(ownerCode), today));
        } catch (Exception ex) {
            // 排班查询失败时按在岗处理，避免真实离线被静默吞掉
            log.debug("查询排班失败，按在岗处理: {}", ex.getMessage());
            return true;
        }
    }

    /** 驱动状态全在内存里，30 秒检查一次。 */
    @Scheduled(fixedDelay = 30_000L, initialDelay = 15_000L)
    public void checkDrivers() {
        long now = System.currentTimeMillis();
        try {
            for (Map<String, Object> row : handler.driverSnapshots()) {
                String terminal = String.valueOf(row.get("terminalId"));
                String slot = String.valueOf(row.get("slot"));
                String state = String.valueOf(row.get("state"));
                String key = terminal + ":" + slot;

                if ("PAUSED_BLOCKED".equals(state)) {
                    // 直接用驱动当前文案：验证码 / 搜索过于频繁 / 网关 502 都要能区分
                    String driverMsg = String.valueOf(row.getOrDefault("message", "已暂停下滑"));
                    raise("captcha", terminal, slot, "采集受限暂停",
                            "终端 " + terminal + " 槽位 " + slot + "：" + driverMsg
                                    + "（恢复后会自动继续，必要时到采集画面人工确认）");
                } else {
                    clearActive("captcha", terminal, slot);
                }

                if ("PAUSED_OFFLINE".equals(state)) {
                    long since = driverOfflineSince.computeIfAbsent(key, k -> now);
                    if (now - since >= DRIVER_OFFLINE_MS) {
                        raise("driver_offline", terminal, slot, "采集通道离线",
                                "终端 " + terminal + " 槽位 " + slot + " 采集通道断开超过 10 分钟，驱动正在自动重连，"
                                        + "请确认那台电脑的采集浏览器是否正常。");
                    }
                } else {
                    driverOfflineSince.remove(key);
                    clearActive("driver_offline", terminal, slot);
                }

                if ("RUNNING".equals(state)) {
                    long startedAt = number(row.get("startedAt"));
                    long lastIngest = number(row.get("lastIngestAt"));
                    long since = Math.max(startedAt, lastIngest);
                    if (since > 0 && now - since >= NO_INGEST_MS) {
                        raise("no_ingest", terminal, slot, "长时间无入库",
                                "终端 " + terminal + " 槽位 " + slot + " 已连续 30 分钟没有新作品入库，"
                                        + "请检查页面是否被风控或网络异常。");
                    } else {
                        clearActive("no_ingest", terminal, slot);
                    }
                } else {
                    clearActive("no_ingest", terminal, slot);
                }
            }
        } catch (Exception ex) {
            log.warn("驱动状态巡检失败: {}", ex.getMessage());
        }
    }

    /** 当前活跃告警，前端横幅轮询。 */
    public List<Map<String, Object>> activeAlerts() {
        return new ArrayList<>(active);
    }

    private void raise(String type, String terminal, String slot, String title, String message) {
        String key = type + ":" + terminal + ":" + (slot == null ? "" : slot);
        long now = System.currentTimeMillis();
        String severity = severityOf(type);
        Long last = lastSentAt.get(key);
        if (last == null || now - last >= COOLDOWN_MS) {
            lastSentAt.put(key, now);
            try {
                // 同一告警还有未结束记录时合并（累加次数、刷新正文），否则新开一条并打上级别
                if (!notifications.mergeOpenAlert(key, title, message, severity)) {
                    notifications.insert(adminId(), "all", null, "alert", title, message, 0);
                    notifications.tagLatestAlert(key, title, severity);
                }
            } catch (Exception ex) {
                log.debug("写告警通知失败: {}", ex.getMessage());
            }
            log.info("告警 {}：{}", key, message);
        }
        active.removeIf(item -> key.equals(item.get("key")));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("type", type);
        item.put("terminalId", terminal);
        item.put("slot", slot);
        item.put("title", title);
        item.put("message", message);
        item.put("at", now);
        active.add(item);
    }

    private void clearActive(String type, String terminal, String slot) {
        String key = type + ":" + terminal + ":" + (slot == null ? "" : slot);
        boolean removed = active.removeIf(item -> key.equals(item.get("key")));
        if (removed) {
            try {
                // 告警恢复：通知中心里该告警的未结束记录标成 RECOVERED
                notifications.recoverAlert(key);
            } catch (Exception ex) {
                log.debug("告警恢复状态写库失败: {}", ex.getMessage());
            }
        }
    }

    /** 告警分级：多终端/关键服务影响 P1，局部异常 P2，提示 P3；P0 预留给核心服务不可用。 */
    private static String severityOf(String type) {
        return switch (type) {
            case "account_breaker", "captcha" -> "P1";
            case "resource_high" -> "P3";
            default -> "P2";
        };
    }

    /** 每次终端探测记一条在线样本，用于每日报告的终端在线率（与任务运行时长分开统计）。 */
    private void recordOnlineSample(String code, boolean online) {
        try {
            jdbc.update("INSERT INTO terminal_online_samples (terminal_code, online, sampled_at) VALUES (?,?,NOW(3))",
                    code, online ? 1 : 0);
        } catch (Exception ex) {
            log.debug("写在线采样失败: {}", ex.getMessage());
        }
    }

    /** 终端资源（CPU / 内存 / 磁盘）≥90% 记 P3 提示；没上报指标的旧终端跳过。 */
    private void checkResources(String code, Map<String, Object> terminal) {
        double cpu = dec(terminal.get("cpu_pct"));
        double mem = dec(terminal.get("mem_pct"));
        double disk = dec(terminal.get("disk_pct"));
        if (cpu < 0 && mem < 0 && disk < 0) {
            return;
        }
        if (Math.max(cpu, Math.max(mem, disk)) >= 90) {
            raise("resource_high", code, null, "终端资源占用偏高",
                    "采集终端 " + code + " 资源占用偏高：CPU " + fmt(cpu) + "%、内存 " + fmt(mem)
                            + "%、磁盘 " + fmt(disk) + "%，请检查该电脑。");
        } else {
            clearActive("resource_high", code, null);
        }
    }

    private static double dec(Object v) {
        return v instanceof Number n ? n.doubleValue() : -1;
    }

    private static String fmt(double v) {
        return v < 0 ? "—" : String.valueOf(Math.round(v));
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    /** 通知需要一个有效发送人，取第一个启用的管理员。 */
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
