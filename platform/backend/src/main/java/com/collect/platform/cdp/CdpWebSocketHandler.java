package com.collect.platform.cdp;

import com.collect.platform.cdp.driver.CdpDriverProperties;
import com.collect.platform.cdp.driver.CdpScrollDriver;
import com.collect.platform.cdp.schedule.CollectScheduleService;
import com.collect.platform.search.SearchKeywordService;
import com.collect.platform.video.VideoIngestService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class CdpWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(CdpWebSocketHandler.class);

    /** 前端长时间不回来就把槽位采集会话收掉，避免关掉浏览器后一直空转采集。 */
    private static final long IDLE_CLOSE_MS = 5 * 60 * 1000L;

    /** 槽位被另一个窗口接管时使用的关闭码，前端据此停止自动重连。 */
    private static final CloseStatus REPLACED = new CloseStatus(4001, "replaced by another window");
    /** Chrome 侧通道已断，用这个码踢掉前端，前端按普通断线自动重连并重建会话。 */
    private static final CloseStatus CHANNEL_LOST = new CloseStatus(4002, "cdp channel lost");

    private final CdpClient cdpClient;
    private final CdpTerminalStore terminals;
    private final VideoIngestService ingest;
    private final ObjectMapper mapper;
    private final CdpDriverProperties driverProps;
    private final SearchKeywordService keywords;
    private final CdpDriverEventRepository driverEvents;
    private final TaskRunService taskRuns;
    private final AccountBreakerService accountBreakers;
    private final CollectScheduleService scheduleService;
    /** B 类有限自动恢复：同一槽位每小时最多自动重建会话次数，超限暂停等人工（与 10/30/60 秒退避配合）。 */
    private static final int MAX_REBUILDS_PER_HOUR = 12;
    private final Map<String, java.util.ArrayDeque<Long>> rebuildTimes = new ConcurrentHashMap<>();
    /** 前端连接 → 采集会话，只用于转发前端消息。 */
    private final Map<String, CdpSession> sessions = new ConcurrentHashMap<>();
    /** 终端:槽位 → 常驻采集会话。前端切页/重连都复用它，采集状态不归零。 */
    private final Map<String, SlotRuntime> slots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cdp-slot-reaper");
        t.setDaemon(true);
        return t;
    });

    public CdpWebSocketHandler(CdpClient cdpClient, CdpTerminalStore terminals,
                               VideoIngestService ingest, ObjectMapper mapper,
                               CdpDriverProperties driverProps, SearchKeywordService keywords,
                               CdpDriverEventRepository driverEvents, TaskRunService taskRuns,
                               AccountBreakerService accountBreakers, CollectScheduleService scheduleService) {
        this.cdpClient = cdpClient;
        this.terminals = terminals;
        this.ingest = ingest;
        this.mapper = mapper;
        this.driverProps = driverProps;
        this.keywords = keywords;
        this.driverEvents = driverEvents;
        this.taskRuns = taskRuns;
        this.accountBreakers = accountBreakers;
        this.scheduleService = scheduleService;
        reaper.scheduleWithFixedDelay(this::reapIdleSlots, 60, 60, TimeUnit.SECONDS);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String collector = String.valueOf(session.getAttributes().getOrDefault("code", ""));
        String terminalId = String.valueOf(session.getAttributes().getOrDefault("terminalId", ""));
        String slot = String.valueOf(session.getAttributes().getOrDefault("slot", ""));
        String slotKey = terminalId + ":" + slot;
        session.getAttributes().put("slotKey", slotKey);
        WebSocketSession previous = null;
        try {
            Map<String, Object> terminal = null;
            CdpClient client = cdpClient;
            if (!terminalId.isBlank()) {
                terminal = terminals.byCode(terminalId);
                if (terminal == null) {
                    throw new IllegalStateException("采集终端不存在：" + terminalId);
                }
                String role = String.valueOf(session.getAttributes().getOrDefault("role", ""));
                String owner = String.valueOf(terminal.get("owner_code"));
                if (!"admin".equalsIgnoreCase(role) && !owner.equals(collector)) {
                    throw new IllegalStateException("无权访问该采集终端：" + terminalId);
                }
                client = terminals.clientFor(terminal);
            }
            SlotRuntime rt = slots.computeIfAbsent(slotKey, SlotRuntime::new);
            CdpSession cdp;
            synchronized (rt) {
                cdp = rt.cdp;
                boolean reused = cdp != null && cdp.isAlive();
                if (!reused) {
                    if (cdp != null) {
                        log.info("槽位 {} 旧会话已失效，重建（listening={}）", slotKey, cdp.isListening());
                        cdp.close();
                        rt.cdp = null;
                    }
                    long nowMs = System.currentTimeMillis();
                    if (nowMs < rt.rebuildBlockedUntil) {
                        // 通道抖动退避期内不再重建，让前端过几秒再来（前端自己会指数退避重连）
                        throw new IllegalStateException("采集通道抖动，"
                                + ((rt.rebuildBlockedUntil - nowMs) / 1000 + 1) + " 秒后自动重连");
                    }
                    String pageWs = client.ensureDouyinPage(entryUrlFor(slot), slot);
                    CdpSession created = new CdpSession(pageWs, ownerOf(terminal, collector),
                            terminalId, slot, ingest, mapper, taskRuns, payload -> { });
                    created.connect();
                    if (driverProps.isVirtualCursorEnabled()) {
                        created.installVirtualCursor();
                    }
                    // 先摘掉出口：前端还没挂上，不需要推帧
                    created.detach();
                    bindDeadCallback(rt, created);
                    rt.cdp = created;
                    rt.sessionBoundAt = System.currentTimeMillis();
                    rt.collector = ownerOf(terminal, collector);
                    cdp = created;
                }
                log.info("槽位 {} 前端接入：{}（listening={} ingested={}）",
                        slotKey, reused ? "复用会话" : "新建会话",
                        cdp.isListening(), cdp.getIngestedTotal());
                // 出口永远指向该槽位当前的前端连接：切页重连只是换绑，采集不中断
                cdp.attach(payload -> {
                    WebSocketSession owner = rt.owner;
                    if (owner != null) {
                        send(owner, payload);
                    }
                });
                previous = rt.owner;
                rt.owner = session;
                rt.idleSince = 0;
            }
            sessions.put(session.getId(), cdp);
            if (previous != null && !previous.getId().equals(session.getId())) {
                // 同一终端同一槽位只保留最新那条前端连接；用 4001 告知旧页面不要再自动重连，
                // 否则两个窗口会互相顶掉，形成 3 秒一次的重连死循环。
                try {
                    previous.close(REPLACED);
                } catch (Exception ignore) {
                    // ignore
                }
            }
            Map<String, Object> ready = new java.util.LinkedHashMap<>();
            ready.put("type", "ready");
            ready.put("url", cdp.getCurrentUrl());
            ready.put("endpoint", client.baseUrl());
            ready.put("terminalId", terminalId);
            ready.put("slot", slot);
            ready.put("listening", cdp.isListening());
            ready.put("ingested", cdp.getIngestedTotal());
            ready.putAll(cdp.stats());
            CdpScrollDriver driver = rt.driver;
            ready.put("driver", driver == null
                    ? Map.of("state", "IDLE", "message", "未启动")
                    : driver.status());
            send(session, mapper.writeValueAsString(ready));
        } catch (Exception ex) {
            log.warn("建立 CDP 会话失败: {}", ex.getMessage());
            try {
                send(session, mapper.writeValueAsString(Map.of(
                        "type", "error",
                        "message", "无法连接采集终端 " + (terminalId.isBlank() ? "" : terminalId + " ")
                                + "：" + ex.getMessage()
                                + "。请确认那台电脑已运行「抖音采集窗口」快捷方式（9222 调试端口）。")));
                session.close(CloseStatus.SERVER_ERROR);
            } catch (Exception ignore) {
                // ignore
            }
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        CdpSession cdp = sessions.get(session.getId());
        if (cdp == null) {
            return;
        }
        try {
            JsonNode node = mapper.readTree(message.getPayload());
            cdp.onClientMessage(node);
        } catch (Exception ex) {
            log.debug("前端消息解析失败: {}", ex.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        String slotKey = String.valueOf(session.getAttributes().getOrDefault("slotKey", ""));
        SlotRuntime rt = slots.get(slotKey);
        if (rt == null) {
            return;
        }
        synchronized (rt) {
            // 只有当前占用者断开才摘出口；被顶掉的旧连接不影响新连接
            if (rt.owner != null && rt.owner.getId().equals(session.getId())) {
                rt.owner = null;
                rt.idleSince = System.currentTimeMillis();
                CdpSession cdp = rt.cdp;
                if (cdp != null) {
                    cdp.detach();
                    log.info("槽位 {} 前端断开，采集会话保留（listening={} ingested={}）",
                            slotKey, cdp.isListening(), cdp.getIngestedTotal());
                }
            }
        }
    }

    /* ================= 后端驱动 ================= */

    /**
     * 取（必要时创建）槽位驱动。REST 启停和前端页面都走这里。
     */
    public CdpScrollDriver driverFor(String terminalId, String slot, String collector) {
        String key = terminalId + ":" + slot;
        SlotRuntime rt = slots.computeIfAbsent(key, SlotRuntime::new);
        synchronized (rt) {
            if (rt.driver == null) {
                rt.driver = new CdpScrollDriver(terminalId, slot, collector, driverProps, keywords, taskRuns,
                        accountBreakers::isTripped,
                        () -> scheduleService == null || scheduleService.autoResumeAllowed(terminalId, slot),
                        () -> ensureDriverSession(rt, terminalId, slot),
                        (state, reason, keyword, taskId, errorType, httpStatus, durationMs) -> {
                            try {
                                driverEvents.record(terminalId, slot, taskId, state, reason, keyword,
                                        errorType, httpStatus, durationMs);
                            } catch (Exception ex) {
                                log.debug("写驱动事件失败: {}", ex.getMessage());
                            }
                        });
            }
            return rt.driver;
        }
    }

    /** 停止驱动：没创建过就返回 null，不凭空造一个新的。 */
    public Map<String, Object> stopDriver(String terminalId, String slot, String reason) {
        SlotRuntime rt = slots.get(terminalId + ":" + slot);
        CdpScrollDriver driver = rt == null ? null : rt.driver;
        return driver == null ? null : driver.stop(reason);
    }

    /** 调试用：在指定槽位的页面上执行一小段 JS。 */
    public String evalInSlot(String terminalId, String slot, String expression, long timeoutMs) {
        SlotRuntime rt = slots.get(terminalId + ":" + slot);
        if (rt == null) {
            return null;
        }
        CdpSession cdp = rt.cdp;
        if (cdp == null || !cdp.isAlive()) {
            return null;
        }
        return cdp.evaluate(expression, timeoutMs);
    }

    /** 告警巡检用：内存快照各槽位驱动状态，不触发建连。 */
    public List<Map<String, Object>> driverSnapshots() {
        List<Map<String, Object>> out = new ArrayList<>();
        slots.forEach((key, rt) -> {
            CdpScrollDriver driver = rt.driver;
            if (driver == null) {
                return;
            }
            Map<String, Object> row = new LinkedHashMap<>(driver.status());
            int idx = key.indexOf(':');
            row.put("terminalId", idx > 0 ? key.substring(0, idx) : key);
            CdpSession cdp = rt.cdp;
            row.put("lastIngestAt", cdp == null ? 0L : cdp.getLastIngestAt());
            row.put("sessionAlive", cdp != null && cdp.isAlive());
            out.add(row);
        });
        return out;
    }

    /** 滑动窗口限流：同槽位每小时最多重建 MAX_REBUILDS_PER_HOUR 次。 */
    private boolean allowRebuild(String key) {
        long now = System.currentTimeMillis();
        java.util.ArrayDeque<Long> q = rebuildTimes.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 3_600_000L) {
                q.pollFirst();
            }
            if (q.size() >= MAX_REBUILDS_PER_HOUR) {
                return false;
            }
            q.addLast(now);
            return true;
        }
    }

    /** 查询驱动状态；还没创建过就返回 null（前端按 IDLE 显示）。 */
    public Map<String, Object> driverStatus(String terminalId, String slot) {
        SlotRuntime rt = slots.get(terminalId + ":" + slot);
        if (rt == null) {
            return null;
        }
        CdpScrollDriver driver = rt.driver;
        return driver == null ? null : driver.status();
    }

    /** 驱动专用：有活会话直接返回，没有就重建；无人看所以不挂画面出口。 */
    private CdpSession ensureDriverSession(SlotRuntime rt, String terminalId, String slot) {
        synchronized (rt) {
            CdpSession cdp = rt.cdp;
            if (cdp != null && cdp.isAlive()) {
                return cdp;
            }
            CdpScrollDriver driver = rt.driver;
            if (driver == null || driver.isClosed()) {
                // 驱动已被回收：只取不建，避免槽位关闭前又拉起一条没人用的会话
                return null;
            }
            long now = System.currentTimeMillis();
            if (now < rt.rebuildBlockedUntil) {
                // 通道抖动退避期内不再重建，等驱动下一轮 tick 自然重试
                return null;
            }
            if (!allowRebuild(terminalId + ":" + slot)) {
                // B 类有限自动：一小时内自动重建次数达上限后不再无限重试，等人工或次日
                log.warn("槽位 {}:{} 自动重建已达每小时上限（{} 次），暂停自动恢复等待人工处理",
                        terminalId, slot, MAX_REBUILDS_PER_HOUR);
                return null;
            }
            try {
                Map<String, Object> terminal = terminals.byCode(terminalId);
                if (terminal == null) {
                    return null;
                }
                CdpClient client = terminals.clientFor(terminal);
                String pageWs = client.ensureDouyinPage(entryUrlFor(slot), slot);
                CdpSession created = new CdpSession(pageWs, ownerOf(terminal, rt.collector),
                        terminalId, slot, ingest, mapper, taskRuns, payload -> { });
                created.connect();
                if (driverProps.isVirtualCursorEnabled()) {
                    created.installVirtualCursor();
                }
                created.detach();
                bindDeadCallback(rt, created);
                rt.cdp = created;
                rt.sessionBoundAt = System.currentTimeMillis();
                log.info("槽位 {}:{} 驱动自动重建采集会话成功", terminalId, slot);
                return created;
            } catch (Exception ex) {
                log.warn("槽位 {}:{} 驱动重建会话失败：{}", terminalId, slot, ex.getMessage());
                return null;
            }
        }
    }

    /** 通道失效：清引用并踢掉前端；驱动在下一轮 tick 自己重连。 */
    private void bindDeadCallback(SlotRuntime rt, CdpSession bound) {
        // 说明：自动恢复次数上限见 allowRebuild；验证码/登录失效属 C 类必须人工，不走自动重建。
        bound.setOnDead(() -> {
            synchronized (rt) {
                if (rt.cdp != bound) {
                    return;
                }
                rt.cdp = null;
                // 刚建就掉说明通道本身在抖，按 10/30/60 秒退避重建；活过 90 秒算正常掉线，从头计数
                long now = System.currentTimeMillis();
                long lived = rt.sessionBoundAt == 0 ? 0 : now - rt.sessionBoundAt;
                if (lived > 90_000L) {
                    rt.deadStreak = 1;
                } else {
                    rt.deadStreak = Math.min(rt.deadStreak + 1, 6);
                }
                long backoff = rt.deadStreak <= 1 ? 10_000L : rt.deadStreak == 2 ? 30_000L : 60_000L;
                rt.rebuildBlockedUntil = now + backoff;
                rt.sessionBoundAt = 0;
                WebSocketSession owner = rt.owner;
                if (owner != null && owner.isOpen()) {
                    try {
                        owner.close(CHANNEL_LOST);
                    } catch (Exception ignore) {
                        // ignore
                    }
                }
            }
        });
    }

    /** 前端离开后槽位采集继续跑；有驱动时按 30 分钟阈值收，否则 5 分钟。 */
    private void reapIdleSlots() {
        long now = System.currentTimeMillis();
        slots.forEach((key, rt) -> {
            synchronized (rt) {
                CdpScrollDriver driver = rt.driver;
                // 搜索驱动停止后 3 分钟会自动续跑，不能按 5 分钟把槽位回收掉，
                // 否则「停止 → 自动续跑」这条规则永远等不到触发。
                long idleLimit = driver != null
                        ? Math.max(IDLE_CLOSE_MS, driverProps.getIdleStopMs())
                        : IDLE_CLOSE_MS;
                if (rt.owner != null || rt.idleSince == 0 || now - rt.idleSince < idleLimit) {
                    return;
                }
                CdpSession cdp = rt.cdp;
                rt.cdp = null;
                if (driver != null) {
                    // 先标记关闭再停：避免 stop 里取会话时又重建一条马上要被丢掉的会话
                    driver.close();
                    driver.stop("无前端连接已 " + (idleLimit / 60000) + " 分钟，自动停机");
                    rt.driver = null;
                }
                if (cdp != null) {
                    cdp.close();
                }
                slots.remove(key, rt);
                log.info("槽位 {} 无前端连接已 {} 分钟，关闭采集会话", key, idleLimit / 60000);
            }
        });
    }

    /** 槽位的起始页：精选走 /jingxuan 频道，搜索先进首页等用户输关键词。 */
    private static String entryUrlFor(String slot) {
        return switch (slot) {
            case "feed" -> "https://www.douyin.com/jingxuan";
            case "search" -> "https://www.douyin.com";
            default -> "https://www.douyin.com";
        };
    }

    /** 入库归属：终端绑定的账号优先，没绑定才用当前操作人。 */
    private static String ownerOf(Map<String, Object> terminal, String fallback) {
        if (terminal != null) {
            Object owner = terminal.get("owner_code");
            if (owner != null && !String.valueOf(owner).isBlank()) {
                return String.valueOf(owner);
            }
        }
        return fallback == null ? "" : fallback;
    }

    private void send(WebSocketSession session, String payload) {
        if (!session.isOpen()) {
            return;
        }
        try {
            synchronized (session) {
                session.sendMessage(new TextMessage(payload));
            }
        } catch (Exception ex) {
            log.debug("推送前端失败: {}", ex.getMessage());
        }
    }

    /** 一个槽位（终端 + feed/search）的常驻状态。 */
    private static final class SlotRuntime {
        private final String key;
        /** 当前前端连接；为 null 表示没人看，采集/驱动照常跑。 */
        private WebSocketSession owner;
        /** 前端断开的时间，用于空闲回收。 */
        private long idleSince;
        private CdpSession cdp;
        private CdpScrollDriver driver;
        /** 最近一次建立会话时的归属账号，驱动重建时沿用。 */
        private String collector;
        /** 连续「刚建就掉」的次数，用于重建退避，避免弱网机器每十几秒重建一次。 */
        private int deadStreak;
        /** 退避截止时间点，之前不再新建会话。 */
        private long rebuildBlockedUntil;
        /** 当前会话建立时间，用来判断是不是刚建就死。 */
        private long sessionBoundAt;

        private SlotRuntime(String key) {
            this.key = key;
        }
    }
}
