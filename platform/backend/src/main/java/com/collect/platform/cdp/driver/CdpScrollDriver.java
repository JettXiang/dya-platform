package com.collect.platform.cdp.driver;

import com.collect.platform.cdp.CdpSession;
import com.collect.platform.cdp.TaskErrorType;
import com.collect.platform.cdp.TaskRunService;
import com.collect.platform.search.SearchKeywordService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 一个槽位（终端 + feed/search）的下滑驱动，替代原先跑在浏览器里的定时器。
 *
 * <p>下沉到后端后：平台页面关掉、网络抖一下、人工过完验证码，驱动都能自己接着跑。
 * 状态机只有五个态：</p>
 * <pre>
 *   IDLE 未启动 → RUNNING 下滑中 ↔ PAUSED_BLOCKED 等人工过验证
 *                    ↓ 断线                ↑ 解封自动恢复
 *               PAUSED_OFFLINE 重连中
 *                    ↓ 手动停止 / 到时
 *                 STOPPED（搜索会按 3 分钟无操作规则自动续跑）
 * </pre>
 */
public class CdpScrollDriver {

    public enum State { IDLE, RUNNING, WATCHING, RESTING, PAUSED_BLOCKED, PAUSED_OFFLINE, STOPPED }

    /** 驱动状态事件回调（state, reason, keyword, taskId, errorType, httpStatus, durationMs）；写库失败不影响驱动。 */
    public interface DriverEventSink {
        void record(String state, String reason, String keyword, String taskId, String errorType,
                    Integer httpStatus, Long durationMs);
    }

    private static final Logger log = LoggerFactory.getLogger(CdpScrollDriver.class);

    private static final List<String> CHANNELS = List.of("全部", "二次元", "小剧场", "影视");
    private static final int IDLE_TICKS_BEFORE_SLOW = 4;
    private static final int GOOD_TICKS_BEFORE_FAST = 5;

    private final String terminalCode;
    private final String slot;
    private final String collectorCode;
    private final CdpDriverProperties props;
    private final SearchKeywordService keywords;
    private final TaskRunService taskRuns;
    /** 账号级熔断判定：命中时不允许启动/自动续跑（次日自动恢复或管理员解除）。 */
    private final java.util.function.Predicate<String> breakerTripped;
    /** 自动续跑是否在当前排班窗口内（窗口外不自动续跑，避免空转抖动）。 */
    private final java.util.function.BooleanSupplier resumeWindowOpen;
    /** 当前进行中任务的 task_id（无任务时为 null），事件记录自动带上。 */
    private volatile String taskId;
    private volatile long taskStartedAt;
    /** 每次 tick 取当前会话；内部会在通道断开时尝试重建，失败返回 null。 */
    private final Supplier<CdpSession> sessionSupplier;
    private final DriverEventSink eventSink;
    private final ScheduledExecutorService scheduler;

    private volatile State state = State.IDLE;
    private volatile String message = "未启动";
    private volatile long startedAt;
    private volatile long pausedAt;
    private volatile long lastKeywordAt;
    private volatile long lastSwitchAt;
    private volatile int screens;
    private volatile int delayMs;
    private volatile int channelIndex;
    private volatile String keyword = "";
    /** 搜索模式：auto 词库自动轮换（换词前休息），manual 只由人输入关键词。 */
    private volatile String searchMode = "auto";
    /** 换词休息结束时间点（毫秒时间戳），仅 RESTING 状态有效。 */
    private volatile long restUntil;
    /** 休息结束后要换的词，休息期间预先选好。 */
    private volatile String pendingKeyword = "";
    /** 本次暂停是不是抖音网关 502：502 属于网关级限流，探测间隔要拉长。 */
    private volatile boolean blockedBy502;
    /** 限流冷却截止时间戳：PAUSED_BLOCKED 期间早于此时只等待不探测页面。 */
    private volatile long blockedCooldownUntil;
    /** 当天限流命中次数（按自然日重置，跨多次启动保留）。 */
    private volatile int blockedCount;
    private volatile java.time.LocalDate blockedDay;
    /** 限流解除后的降速截止时间戳。 */
    private volatile long recoverSlowUntil;
    private volatile boolean closed;
    /** 已互动过的「动作:awemeId」，避免重复点击把点赞取消。 */
    private final java.util.Set<String> interacted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 调度链是否已经排上，避免 start 与 tick 同时排链。 */
    private final java.util.concurrent.atomic.AtomicBoolean chainRunning = new java.util.concurrent.atomic.AtomicBoolean(false);

    private int lastScanned = -1;
    private int idleTicks;
    private int goodTicks;
    private long lastProgressAt;
    private int offlineFails;

    public CdpScrollDriver(String terminalCode, String slot, String collectorCode,
                           CdpDriverProperties props, SearchKeywordService keywords, TaskRunService taskRuns,
                           java.util.function.Predicate<String> breakerTripped,
                           java.util.function.BooleanSupplier resumeWindowOpen,
                           Supplier<CdpSession> sessionSupplier, DriverEventSink eventSink) {
        this.terminalCode = terminalCode;
        this.slot = slot;
        this.collectorCode = collectorCode;
        this.props = props;
        this.keywords = keywords;
        this.taskRuns = taskRuns;
        this.breakerTripped = breakerTripped;
        this.resumeWindowOpen = resumeWindowOpen;
        this.sessionSupplier = sessionSupplier;
        this.eventSink = eventSink;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cdp-driver-" + terminalCode + "-" + slot);
            t.setDaemon(true);
            return t;
        });
    }

    public String getSlot() {
        return slot;
    }

    public boolean isActive() {
        State s = state;
        return s == State.RUNNING || s == State.WATCHING || s == State.RESTING
                || s == State.PAUSED_BLOCKED || s == State.PAUSED_OFFLINE;
    }

    private boolean isManualMode() {
        return "manual".equals(searchMode);
    }

    public boolean isClosed() {
        return closed;
    }

    /* ================= 控制入口 ================= */

    /** 启动或换词重启。feed 忽略 word；search 没有词时自动从词库取一个。 */
    public synchronized Map<String, Object> start(String word) {
        return start(word, "auto");
    }

    /** mode=auto 词库自动轮换；mode=manual 只按传入的关键词跑，不自动换词。 */
    public synchronized Map<String, Object> start(String word, String mode) {
        if (closed) {
            throw new IllegalStateException("驱动已关闭");
        }
        if (breakerTripped != null && breakerTripped.test(terminalCode)) {
            throw new IllegalStateException("账号级熔断中：该终端今日已停采只养号，次日自动恢复或由管理员解除");
        }
        if (!props.isEnabled()) {
            throw new IllegalStateException("下滑驱动未启用（app.cdp.driver.enabled=false）");
        }
        CdpSession session = sessionSupplier.get();
        if (session == null || !session.isAlive()) {
            throw new IllegalStateException("采集通道不可用：请确认采集终端在线、抖音页已打开");
        }
        searchMode = "manual".equalsIgnoreCase(mode) ? "manual" : "auto";
        restUntil = 0;
        pendingKeyword = "";
        blockedBy502 = false;
        blockedCooldownUntil = 0;
        recoverSlowUntil = 0;
        session.setListening(true);
        prepare(session, word);
        // 重新启动：上一段任务（如果还在跑）按 STOPPED 收尾，再开新任务
        finishTask("STOPPED", null, "重新启动");
        state = State.RUNNING;
        startedAt = System.currentTimeMillis();
        pausedAt = 0;
        screens = 0;
        lastScanned = -1;
        idleTicks = 0;
        goodTicks = 0;
        lastProgressAt = System.currentTimeMillis();
        offlineFails = 0;
        delayMs = (int) baseDelay();
        lastKeywordAt = System.currentTimeMillis();
        beginTask();
        recordEvent("启动");
        pushState(session);
        ensureChain();
        log.info("{}:{} 驱动启动（{}）", terminalCode, slot, keyword.isEmpty() ? "精选" : "关键词 " + keyword);
        return status();
    }

    public synchronized Map<String, Object> stop(String reason) {
        boolean wasActive = isActive();
        state = State.STOPPED;
        restUntil = 0;
        pendingKeyword = "";
        blockedBy502 = false;
        blockedCooldownUntil = 0;
        message = reason == null || reason.isBlank() ? "已停止" : reason;
        lastKeywordAt = System.currentTimeMillis();
        screens = 0;
        recordEvent(message);
        finishTask("STOPPED", null, message);
        CdpSession session = safeSession();
        if (session != null) {
            pushState(session);
        }
        ensureChain();
        if (wasActive) {
            log.info("{}:{} 驱动停止：{}", terminalCode, slot, message);
        }
        return status();
    }

    /** 槽位销毁时调用，彻底停掉线程。 */
    public synchronized void close() {
        closed = true;
        scheduler.shutdownNow();
        state = State.IDLE;
        recordEvent("关闭");
        finishTask("STOPPED", null, "驱动关闭");
    }

    /** 定时采集窗口结束：手动模式复位成自动，第二天到点仍能自动开跑。 */
    public synchronized void resetManualMode() {
        searchMode = "auto";
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("terminalId", terminalCode);
        out.put("slot", slot);
        out.put("state", state.name());
        out.put("message", message);
        out.put("screens", screens);
        out.put("keyword", keyword);
        out.put("delayMs", delayMs);
        out.put("startedAt", startedAt);
        out.put("pausedAt", pausedAt);
        out.put("offlineFails", offlineFails);
        out.put("watchEnabled", props.isWatchEnabled());
        out.put("interactEnabled", props.isInteractEnabled());
        out.put("interactAiOnly", props.isInteractAiOnly());
        out.put("mode", searchMode);
        long restRemain = 0;
        if (state == State.RESTING) {
            restRemain = Math.max(0, restUntil - System.currentTimeMillis());
        }
        out.put("restRemainMs", restRemain);
        long remain = 0;
        if ("search".equals(slot) && !isManualMode() && isActive() && props.getSearchMaxDurationMs() > 0) {
            remain = Math.max(0, props.getSearchMaxDurationMs() - (System.currentTimeMillis() - startedAt));
        }
        out.put("remainMs", remain);
        return out;
    }

    /* ================= 调度 ================= */

    private void ensureChain() {
        if (closed || !chainRunning.compareAndSet(false, true)) {
            return;
        }
        scheduler.schedule(this::tick, nextDelay(), TimeUnit.MILLISECONDS);
    }

    private long nextDelay() {
        return switch (state) {
            case PAUSED_BLOCKED -> Math.max(1000,
                    Math.max(blockedCooldownUntil - System.currentTimeMillis(), props.getBlockedProbeMs()));
            case PAUSED_OFFLINE -> offlineDelay();
            case RESTING -> 5000;
            case STOPPED, IDLE -> 5000;
            default -> Math.max(300, delayMs);
        };
    }

    private long offlineDelay() {
        long base = Math.max(2000, props.getOfflineBackoffStartMs());
        long max = Math.max(base, props.getOfflineBackoffMaxMs());
        int exp = Math.min(offlineFails, 5);
        return Math.min(max, base * (1L << Math.max(0, exp - 1)));
    }

    private void tick() {
        chainRunning.set(false);
        if (closed) {
            return;
        }
        long scheduleDelay;
        try {
            scheduleDelay = step();
        } catch (Exception ex) {
            log.warn("{}:{} 驱动 tick 异常：{}", terminalCode, slot, ex.getMessage());
            scheduleDelay = 5000;
        }
        if (!closed && chainRunning.compareAndSet(false, true)) {
            scheduler.schedule(this::tick, Math.max(300, scheduleDelay), TimeUnit.MILLISECONDS);
        }
    }

    /** 执行一步，返回下一次 tick 的等待时间。 */
    private long step() {
        State s = state;
        if (s == State.IDLE) {
            return 30000;
        }
        if (s == State.STOPPED) {
            return autoResumeIfIdle();
        }
        CdpSession session = sessionSupplier.get();
        if (session == null || !session.isAlive()) {
            offlineFails++;
            if (state != State.PAUSED_OFFLINE) {
                state = State.PAUSED_OFFLINE;
                message = "采集通道断开，正在自动重连（第 " + offlineFails + " 次）";
                recordEvent("通道断开", TaskErrorType.NETWORK.name(), null, null);
            }
            pushState(safeSession());
            return offlineDelay();
        }
        if (state == State.PAUSED_OFFLINE) {
            state = State.RUNNING;
            message = "通道已恢复，继续下滑";
            offlineFails = 0;
            lastProgressAt = System.currentTimeMillis();
            recordEvent("通道恢复");
            pushState(session);
        }

        // 验证码 / 频率限制 / 抖音网关 502：命中先进入冷却退避，冷却结束才探测页面，恢复后降速运行
        boolean urlBlocked = isBlockedUrl(session.getCurrentUrl());
        if (urlBlocked || state == State.PAUSED_BLOCKED) {
            long now = System.currentTimeMillis();
            if (state != State.PAUSED_BLOCKED) {
                enterBlocked(session, is502Page(session), null);
                return blockedDelay(now);
            }
            if (now < blockedCooldownUntil) {
                // 冷却期内不探测页面，避免越探越黑
                message = blockedMessage(now);
                pushState(session);
                return blockedDelay(now);
            }
            if (!urlBlocked && !pageLooksBlocked(session)) {
                recoverFromBlocked(session);
                return jitteredDelay();
            }
            // 冷却结束但页面仍在限制态：按类型继续低频探测（502 五分钟一次）
            message = blockedMessage(now);
            return Math.max(1000, blockedBy502 ? 300_000L : props.getBlockedProbeMs());
        }

        // 换词休息：下滑到底后先歇 3~5 分钟再搜下一个词，期间不滚动不互动
        if (state == State.RESTING) {
            long left = restUntil - System.currentTimeMillis();
            if (left > 0) {
                message = "下滑到底，休息 " + Math.round(left / 1000.0) + " 秒后换词";
                pushState(session);
                return Math.max(1000, Math.min(5000, left));
            }
            resumeAfterRest(session);
            return jitteredDelay();
        }

        // 搜索单次上限（手动模式不限时，滑到底自己会停）
        if (!isManualMode() && "search".equals(slot) && props.getSearchMaxDurationMs() > 0
                && System.currentTimeMillis() - startedAt >= props.getSearchMaxDurationMs()) {
            stop("搜索采集已到 " + props.getSearchMaxDurationMs() / 60000 + " 分钟上限，自动停止");
            return 5000;
        }

        // 等待会话期间可能被 stop()/close() 改掉状态，执行动作前再确认一次
        if (closed || !isActive()) {
            return 3000;
        }
        // 滚动距离和鼠标位置随机，避免固定节奏被识别成机器
        int distance = props.getWheelMinDistance()
                + ThreadLocalRandom.current().nextInt(
                        Math.max(1, props.getWheelMaxDistance() - props.getWheelMinDistance() + 1));
        // 滚动前用随机弧线轨迹（带抖动）把虚拟光标移到随机位置，滚轮事件发生在光标处
        session.glideTo(500 + ThreadLocalRandom.current().nextDouble() * 320,
                280 + ThreadLocalRandom.current().nextDouble() * 220, props.getJitterPercent());
        session.wheel(session.getMouseX(), session.getMouseY(), distance);
        screens++;

        // 养号模式：滚完一屏后按概率点进视频观看（只在搜索页开）
        if ("search".equals(slot) && props.isWatchEnabled()
                && ThreadLocalRandom.current().nextDouble() < props.getClickProbability()) {
            watchOne(session);
        }

        if ("search".equals(slot)) {
            adjustDelay(session);
            long now = System.currentTimeMillis();
            if (props.getNoProgressRotateMs() > 0 && now - lastProgressAt >= props.getNoProgressRotateMs()) {
                rotate(true);
            } else if (props.getSwitchSearchAfter() > 0 && screens % props.getSwitchSearchAfter() == 0) {
                rotate(false);
            }
        } else if (props.getSwitchFeedAfter() > 0 && screens % props.getSwitchFeedAfter() == 0) {
            switchChannel(session);
        }
        if (screens == 1 || screens % 20 == 0) {
            pushState(session);
        }
        // 每滚 N 屏随机休息一会儿，模拟人离开一下
        long rest = restIfDue(session);
        return rest > 0 ? rest : jitteredDelay();
    }

    /* ================= 启动准备 ================= */

    private void prepare(CdpSession session, String word) {
        if ("feed".equals(slot)) {
            keyword = "";
            message = "精选下滑中（不限时）";
            String url = session.getCurrentUrl();
            if (url == null || !url.contains("/jingxuan")) {
                session.navigateTo("https://www.douyin.com/jingxuan");
            }
            return;
        }
        String target = word == null ? "" : word.trim();
        if (target.isEmpty()) {
            if (isManualMode()) {
                throw new IllegalStateException("手动模式请先输入搜索词");
            }
            target = keywords.pickForDriver(keyword);
        }
        if (target == null || target.isEmpty()) {
            throw new IllegalStateException("词库没有可用关键词，请先在「关键词分析」里补充");
        }
        keyword = target;
        lastSwitchAt = System.currentTimeMillis();
        lastKeywordAt = System.currentTimeMillis();
        search(session, target);
        message = "搜索下滑中：" + target;
    }

    private void search(CdpSession session, String word) {
        session.navigateTo("https://www.douyin.com/search/" + java.net.URLEncoder.encode(
                word, java.nio.charset.StandardCharsets.UTF_8));
        keywords.recordUseForDriver(word, collectorCode);
        // 页面加载完再点「筛选 → 最新发布 → 视频」，和前端原来的 2.6 秒节奏一致
        scheduler.schedule(() -> {
            CdpSession cur = sessionSupplier.get();
            if (cur != null && cur.isAlive()) {
                cur.evaluate(FILTER_JS, 8000);
            }
        }, 2600, TimeUnit.MILLISECONDS);
        screens = 0;
        delayMs = (int) props.getSearchBaseIntervalMs();
        lastProgressAt = System.currentTimeMillis();
        lastScanned = -1;
        idleTicks = 0;
        goodTicks = 0;
    }

    /** 自动模式换词：先休息 3~5 分钟再搜下一个词，降低搜索风控；手动模式不换词，到底就停下等人输入。 */
    private void rotate(boolean force) {
        if (isManualMode()) {
            if (force) {
                CdpSession cur = sessionSupplier.get();
                if (cur != null && cur.isAlive() && pageLooksBlocked(cur)) {
                    stop("手动搜索被限流（验证码/网关502），请过一会儿再试");
                } else {
                    stop("手动模式已下滑到底，等待输入新搜索词");
                }
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && now - lastSwitchAt < props.getSwitchCooldownMs()) {
            return;
        }
        CdpSession session = sessionSupplier.get();
        if (session == null || !session.isAlive()) {
            return;
        }
        // 下滑到底时先确认是不是被限流：搜索过于频繁 / 网关 502 就别再换词，越搜越黑
        if (force && pageLooksBlocked(session)) {
            boolean by502 = is502Page(session);
            enterBlocked(session, by502, by502 ? "502" : "搜索限流");
            return;
        }
        String next = keywords.pickForDriver(keyword);
        if (next == null) {
            message = force ? "连续无新内容，但词库暂无其它可用词" : message;
            return;
        }
        lastSwitchAt = now;
        lastKeywordAt = now;
        beginRest(session, next, force ? "下滑到底" : "已滚 " + screens + " 屏");
    }

    /** 进入换词休息：预选下一个词，到点自动搜索。 */
    private void beginRest(CdpSession session, String next, String reason) {
        long min = Math.max(1000, props.getSearchSwitchRestMinMs());
        long max = Math.max(min, props.getSearchSwitchRestMaxMs());
        long rest = min + ThreadLocalRandom.current().nextLong(max - min + 1);
        pendingKeyword = next;
        restUntil = System.currentTimeMillis() + rest;
        state = State.RESTING;
        message = reason + "，休息 " + Math.round(rest / 1000.0) + " 秒后换词";
        recordEvent(reason + "，换词 " + next);
        // 当前关键词这一段算正常结束（SUCCESS），休息结束后另开新任务
        finishTask("SUCCESS", null, reason);
        pushState(session);
        log.info("{}:{} {}，休息 {} 秒后换词：{}", terminalCode, slot, reason, Math.round(rest / 1000.0), next);
    }

    /** 休息结束：换到预选词，重置单次时长，继续下滑。 */
    private void resumeAfterRest(CdpSession session) {
        String next = pendingKeyword == null ? "" : pendingKeyword;
        pendingKeyword = "";
        restUntil = 0;
        if (next.isEmpty()) {
            next = keywords.pickForDriver(keyword);
        }
        if (next == null || next.isEmpty()) {
            state = State.STOPPED;
            message = "词库暂无可用词，已停止";
            recordEvent("词库暂无可用词");
            pushState(session);
            return;
        }
        keyword = next;
        lastSwitchAt = System.currentTimeMillis();
        lastKeywordAt = System.currentTimeMillis();
        search(session, next);
        startedAt = System.currentTimeMillis();
        state = State.RUNNING;
        message = "休息结束，开始搜索：" + next;
        beginTask();
        recordEvent("休息结束，换词：" + next);
        pushState(session);
        log.info("{}:{} 休息结束，换词：{}", terminalCode, slot, next);
    }

    private void switchChannel(CdpSession session) {
        channelIndex = (channelIndex + 1) % CHANNELS.size();
        String name = CHANNELS.get(channelIndex);
        message = "已滚 " + screens + " 屏，切栏目：" + name;
        session.evaluate(clickByTextJs(name), 6000);
        pushState(session);
    }

    /* ================= 养号模式：点进详情观看 ================= */

    /**
     * 在当前列表里随机挑一个可见视频卡片打开详情，按视频时长看 80%~100%（45 秒封顶），然后返回列表继续下滑。
     * 卡片是 a[href*=/video/] 且默认开新标签页，鼠标坐标点击只会多开一个标签、当前页不动，
     * 所以这里改成把 target 置成 _self 再 JS 点击，保证详情在同一个标签页里打开。
     */
    private void watchOne(CdpSession session) {
        sleepMs(1200);
        if (closed || !isActive()) {
            return;
        }
        String picked = session.evaluate(OPEN_CARD_JS, 4000);
        if (picked == null || picked.isEmpty()) {
            return;
        }
        // 返回 "awemeId|href"
        String clickedAwemeId = picked;
        String pickedHref = "";
        int bar = picked.indexOf('|');
        if (bar >= 0) {
            clickedAwemeId = picked.substring(0, bar);
            pickedHref = picked.substring(bar + 1);
        }
        if (clickedAwemeId.isEmpty()) {
            return;
        }
        state = State.WATCHING;
        message = "养号模式：点进视频观看";
        recordEvent("养号观看 " + clickedAwemeId);
        pushState(session);
        log.info("{}:{} 养号点开视频 {}", terminalCode, slot, clickedAwemeId);

        session.glideTo(320 + ThreadLocalRandom.current().nextDouble() * 520,
                220 + ThreadLocalRandom.current().nextDouble() * 260, props.getJitterPercent());
        sleepMs(1200);
        // 先等弹层，最多 8 秒；弹层没起来就直接打开视频页兜底
        String pageType = "list";
        long loadDeadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < loadDeadline && isActive() && !closed) {
            sleepMs(500);
            if ("video".equals(session.evaluate(PAGE_TYPE_JS, 2500))) {
                pageType = "video";
                break;
            }
        }
        if (!"video".equals(pageType) && !pickedHref.isEmpty()) {
            String full = pickedHref.startsWith("//") ? "https:" + pickedHref
                    : pickedHref.startsWith("/") ? "https://www.douyin.com" + pickedHref : pickedHref;
            session.navigateTo(full);
            sleepMs(4000);
            if ("video".equals(session.evaluate(PAGE_TYPE_JS, 3000))) {
                pageType = "video";
                log.info("{}:{} 弹层未打开，已直接打开视频页 {}", terminalCode, slot, clickedAwemeId);
            }
        }
        if (!"video".equals(pageType)) {
            log.info("[interact] {}:{} 详情未打开，跳过本次观看 (aweme={})", terminalCode, slot, clickedAwemeId);
            return;
        }
            // 刚打开详情时页面最稳，先判定并三连，再观看；看完再读页面容易碰上路由切换读不到内容
            if (props.isInteractEnabled()) {
                String awemeId = clickedAwemeId.isEmpty() ? awemeIdFromUrl(session.getCurrentUrl()) : clickedAwemeId;
                boolean allowInteract = true;
                if (props.isInteractAiOnly()) {
                    String kind = session.evaluate(AI_KIND_JS, 6000);
                    if (kind == null || kind.isEmpty()) {
                        sleepMs(400);
                        kind = session.evaluate(AI_KIND_JS, 6000);
                    }
                    if (kind == null || kind.isEmpty()) {
                        log.info("[interact] {}:{} 判定读取失败 probe={} alive={} url={}", terminalCode, slot,
                                session.evaluate("1+1", 2000), session.isAlive(), session.getCurrentUrl());
                    }
                    allowInteract = "ai_comic".equals(kind);
                    message = allowInteract
                            ? "识别为 AI 漫剧，执行三连：" + awemeId
                            : "非 AI 漫剧内容，跳过三连：" + awemeId;
                    pushState(session);
                    log.info("[interact] {}:{} AI 判定 {} -> {} (page={}, url={})", terminalCode, slot, kind,
                            allowInteract ? "三连" : "跳过", pageType, session.getCurrentUrl());
                }
                if (allowInteract) {
                    // AI 漫剧命中就三连全做，不再按概率只点其中一项
                    interact(session, awemeId, props.isInteractAiOnly());
                }
            }
            long watchMs = props.getMinWatchMs();
            String durationRaw = session.evaluate(
                    "(()=>{try{var v=document.querySelector('video');"
                            + "return v&&isFinite(v.duration)?String(v.duration):'0'}catch(e){return '0'}})()",
                    3000);
            double duration = 0;
            try {
                duration = Double.parseDouble(durationRaw == null ? "0" : durationRaw.trim());
            } catch (NumberFormatException ignore) {
                // 读不到时长就按最短观看
            }
            if (duration > 0) {
                long computed = Math.round(duration * props.getWatchRatio() * 1000);
                watchMs = Math.max(props.getMinWatchMs(), Math.min(props.getMaxWatchMs(), computed));
            }
            // 分段观看：期间每秒检查状态，每 5 秒推一次进度
            long until = System.currentTimeMillis() + watchMs;
            long nextPush = System.currentTimeMillis();
            while (System.currentTimeMillis() < until && isActive() && !closed) {
                sleepMs(1000);
                long left = Math.max(0, (until - System.currentTimeMillis()) / 1000);
                if (System.currentTimeMillis() >= nextPush) {
                    nextPush = System.currentTimeMillis() + 5000;
                    message = "养号观看中，" + left + " 秒后返回";
                    pushState(session);
                    // 观看期间轻微动一下鼠标，避免完全静止
                    session.glideTo(360 + ThreadLocalRandom.current().nextDouble() * 480,
                            260 + ThreadLocalRandom.current().nextDouble() * 280, props.getJitterPercent());
                }
            }
            // 返回列表页：先按 Esc 关弹层，再按需要后退
            session.pressEscape();
            sleepMs(800);
            session.evaluate("(()=>{try{if(location.href.indexOf('/search/')<0&&history.length>1){history.back()}}catch(e){};'ok'})()", 3000);
            sleepMs(1200);
            String url = session.getCurrentUrl();
            if (url == null || !url.contains("/search/")) {
                if (keyword != null && !keyword.isEmpty()) {
                    session.navigateTo("https://www.douyin.com/search/" + java.net.URLEncoder.encode(
                            keyword, java.nio.charset.StandardCharsets.UTF_8));
                    sleepMs(2000);
                }
            }
        if (!closed && isActive()) {
            state = State.RUNNING;
            message = "观看结束，继续下滑：" + keyword;
            recordEvent("观看结束");
            pushState(session);
        }
    }

    /**
     * 三连互动：先检查每日上限。
     * allThree=true（AI 漫剧命中）时点赞/收藏/关注必做；否则按配置概率各掷一次。
     */
    private void interact(CdpSession session, String awemeId, boolean allThree) {
        int limit = props.getDailyInteractLimit();
        if (limit > 0 && session.todayInteractions() >= limit) {
            log.info("[interact] {}:{} 今日三连已达上限 {} 次，跳过", terminalCode, slot, limit);
            return;
        }
        if (allThree || ThreadLocalRandom.current().nextDouble() < props.getLikeProbability()) {
            clickByDataE2e(session, "video-player-digg", "点赞", "like", awemeId);
        }
        sleepMs(1200 + ThreadLocalRandom.current().nextInt(1800));
        if (allThree || ThreadLocalRandom.current().nextDouble() < props.getCollectProbability()) {
            clickByDataE2e(session, "video-player-collect", "收藏", "collect", awemeId);
        }
        sleepMs(1200 + ThreadLocalRandom.current().nextInt(1800));
        if (allThree || ThreadLocalRandom.current().nextDouble() < props.getFollowProbability()) {
            clickFollow(session, awemeId);
        }
    }

    /** 关注按钮在详情页是作者区的 button（文字「关注」/「已关注」），没有 data-e2e，按文字点。 */
    private void clickFollow(CdpSession session, String awemeId) {
        String key = "follow:" + awemeId;
        if (awemeId == null || awemeId.isEmpty() || interacted.contains(key)) {
            log.info("[interact] {}:{} 关注 -> skip{}", terminalCode, slot,
                    awemeId == null || awemeId.isEmpty() ? "(no-aweme)" : "(done)");
            return;
        }
        String result = props.isHumanClickEnabled()
                ? humanClickFollow(session)
                : session.evaluate(FOLLOW_JS, 3000);
        if (props.isHumanClickEnabled()
                && ("unconfirmed".equals(result) || "notfound".equals(result) || "error".equals(result))) {
            // 关注按钮容器高度为 0，坐标定位不稳；拟人点击未确认时退回 JS 点击兜底
            result = session.evaluate(FOLLOW_JS, 3000);
            log.info("[interact] {}:{} 关注 拟人点击未确认，退回 JS 点击 -> {} (aweme={})",
                    terminalCode, slot, result, awemeId);
        }
        if ("ok".equals(result)) {
            interacted.add(key);
            session.markInteraction(awemeId, "follow", slot);
            message = "三连 关注 成功：" + awemeId;
            pushState(session);
        }
        log.info("[interact] {}:{} 关注 -> {} (aweme={})", terminalCode, slot, result, awemeId);
    }

    /** 按 data-e2e 选择器点击（抖音详情弹层实际结构），成功后写回互动标记。 */
    private void clickByDataE2e(CdpSession session, String dataE2e, String label,
                                String type, String awemeId) {
        String key = type + ":" + awemeId;
        if (awemeId == null || awemeId.isEmpty() || interacted.contains(key)) {
            log.info("[interact] {}:{} {} -> skip{}", terminalCode, slot, label,
                    awemeId == null || awemeId.isEmpty() ? "(no-aweme)" : "(done)");
            return;
        }
        String result = props.isHumanClickEnabled()
                ? humanClickByDataE2e(session, dataE2e)
                : jsClickByDataE2e(session, dataE2e);
        if ("ok".equals(result)) {
            interacted.add(key);
            session.markInteraction(awemeId, type, slot);
            message = "三连 " + label + " 成功：" + awemeId;
            pushState(session);
        }
        log.info("[interact] {}:{} {} -> {} (aweme={})", terminalCode, slot, label, result, awemeId);
    }

    /** 旧路径：JS 元素 click。humanClickEnabled=false 时使用。 */
    private String jsClickByDataE2e(CdpSession session, String dataE2e) {
        String js = "(()=>{try{var d=document.querySelector('[data-e2e=\"" + dataE2e + "\"]');"
                + "if(!d)return 'notfound';d.click();return 'ok'}catch(e){return 'error'}})()";
        return session.evaluate(js, 3000);
    }

    /**
     * 拟人路径：取元素中心 → CDP 真实鼠标事件（轨迹移动 + 按下/抬起）→ 查状态确认。
     * data-e2e-state 不含 no- 即已点（video-player-digged / video-player-collected）；
     * 已点过直接算 done，避免再点一次把点赞取消。未确认时重试一次。
     */
    private String humanClickByDataE2e(CdpSession session, String dataE2e) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String info = session.evaluate(rectInfoJs(dataE2e), 3000);
            if (info == null || info.isEmpty()) {
                return "notfound";
            }
            String[] parts = info.split(",", 3);
            if (parts.length < 3) {
                return "error";
            }
            if (!parts[2].contains("no-")) {
                return attempt == 0 ? "done" : "ok";
            }
            try {
                session.humanClick(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                        props.getJitterPercent());
            } catch (NumberFormatException ex) {
                return "error";
            }
            sleepMs(650 + ThreadLocalRandom.current().nextInt(300));
            String after = session.evaluate(stateJs(dataE2e), 3000);
            if (after != null && !after.isEmpty() && !after.contains("no-")) {
                return "ok";
            }
        }
        return "unconfirmed";
    }

    /** 取视口内可见的元素中心坐标与 data-e2e-state，返回 "x,y,state"；没有可见元素返回空串。 */
    private static String rectInfoJs(String dataE2e) {
        return "(()=>{try{var ds=document.querySelectorAll('[data-e2e=\"" + dataE2e + "\"]');"
                + "for(var i=0;i<ds.length;i++){var d=ds[i];var r=d.getBoundingClientRect();"
                + "if(r.width<=0||r.height<=0)continue;"
                + "if(r.y<0||r.y>=innerHeight)continue;"
                + "return (r.x+r.width/2)+','+(r.y+r.height/2)+','+(d.getAttribute('data-e2e-state')||'');}"
                + "return '';}catch(e){return ''}})()";
    }

    private static String stateJs(String dataE2e) {
        return "(()=>{try{var ds=document.querySelectorAll('[data-e2e=\"" + dataE2e + "\"]');"
                + "for(var i=0;i<ds.length;i++){var d=ds[i];var r=d.getBoundingClientRect();"
                + "if(r.width<=0||r.height<=0||r.y<0||r.y>=innerHeight)continue;"
                + "return d.getAttribute('data-e2e-state')||'';}"
                + "return '';}catch(e){return ''}})()";
    }

    /**
     * 拟人路径的关注：定位关注按钮（feed-follow-icon 或作者区「关注」button）→ 真实鼠标点击 →
     * 查按钮文字是否变「已关注」确认，未确认重试一次。
     */
    private String humanClickFollow(CdpSession session) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String info = session.evaluate(FOLLOW_RECT_JS, 3000);
            if (info == null || info.isEmpty()) {
                return "notfound";
            }
            String[] parts = info.split(",", 3);
            if (parts.length < 3) {
                return "error";
            }
            if ("done".equals(parts[2])) {
                return attempt == 0 ? "done" : "ok";
            }
            try {
                session.humanClick(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                        props.getJitterPercent());
            } catch (NumberFormatException ex) {
                return "error";
            }
            sleepMs(650 + ThreadLocalRandom.current().nextInt(300));
            String after = session.evaluate(FOLLOW_STATE_JS, 3000);
            if ("done".equals(after)) {
                return "ok";
            }
        }
        return "unconfirmed";
    }

    /**
     * 关注按钮定位：返回 "x,y,no-follow"；已关注返回 "0,0,done"；找不到返回空串。
     * feed-follow-icon 容器本身高度为 0（图标绝对定位），坐标取内部 svg/子元素的 rect。
     */
    private static final String FOLLOW_RECT_JS = """
            (()=>{try{
              var icons=document.querySelectorAll('[data-e2e="feed-follow-icon"]');
              for(var k=0;k<icons.length;k++){
                var el=icons[k];
                var target=el.querySelector('svg')||el.firstElementChild||el;
                var ir=target.getBoundingClientRect();
                if(ir.width<=0||ir.height<=0||ir.y<0||ir.y>=innerHeight)continue;
                var it=(el.innerText||'').trim();
                if(it.indexOf('已关注')>=0)return '0,0,done';
                return (ir.x+ir.width/2)+','+(ir.y+ir.height/2)+',no-follow'
              }
              var bs=document.querySelectorAll('button');
              for(var i=0;i<bs.length;i++){
                var t=(bs[i].innerText||'').trim();
                if(t.indexOf('已关注')>=0)return '0,0,done';
                if(t==='关注'){
                  var r=bs[i].getBoundingClientRect();
                  if(r.width<=0||r.height<=0||r.y<0||r.y>=innerHeight)continue;
                  return (r.x+r.width/2)+','+(r.y+r.height/2)+',no-follow'
                }
              }
              return ''
            }catch(e){return ''}})()
            """;

    /** 关注状态：视口内可见的关注入口显示「已关注」即 done。 */
    private static final String FOLLOW_STATE_JS = """
            (()=>{try{
              var icons=document.querySelectorAll('[data-e2e="feed-follow-icon"]');
              for(var k=0;k<icons.length;k++){
                var ir=icons[k].getBoundingClientRect();
                if(ir.width<=0||ir.y<0||ir.y>=innerHeight)continue;
                if((icons[k].innerText||'').indexOf('已关注')>=0)return 'done'
              }
              var bs=document.querySelectorAll('button');
              for(var i=0;i<bs.length;i++){
                var r=bs[i].getBoundingClientRect();
                if(r.width<=0||r.y<0||r.y>=innerHeight)continue;
                if((bs[i].innerText||'').trim().indexOf('已关注')>=0)return 'done'
              }
              return 'no'
            }catch(e){return ''}})()
            """;

    /** 从详情页 URL 里取 aweme_id：/video/7xxxxxxxxxx。 */
    private static String awemeIdFromUrl(String url) {
        if (url == null) {
            return null;
        }
        int idx = url.indexOf("/video/");
        if (idx < 0) {
            return null;
        }
        String rest = url.substring(idx + 7);
        int end = 0;
        while (end < rest.length() && Character.isDigit(rest.charAt(end))) {
            end++;
        }
        return end == 0 ? null : rest.substring(0, end);
    }

    /**
     * 详情页识别：URL 命中 /video/、/note/、弹层 modal_id，或详情弹层容器出现。
     * 不再用裸 video 元素判断，搜索结果列表里也有内联播放的 video，会把列表误判成详情页。
     */
    private static final String PAGE_TYPE_JS = """
            (()=>{try{
              var href=location.href||'';
              if(href.indexOf('/video/')>-1||href.indexOf('/note/')>-1||href.indexOf('modal_id=')>-1)return 'video';
              if(document.querySelector('[data-e2e="video-detail"]'))return 'video';
              if(document.querySelector('[data-e2e="modal-video-container"]'))return 'video';
              return 'list'
            }catch(e){return 'list'}})()
            """;

    /**
     * 详情页内容判定：只在详情弹层的「作品信息区」读文字（标题/话题/发布时间），
     * 不读评论区，避免评论里出现 AI、动画等词造成误判。
     * 命中 AI 词 + 漫剧类词 = ai_comic；只有 AI 词 = ai_only；其余 = other（不互动）。
     */
    private static final String AI_KIND_JS =
            "(()=>{try{"
                    + "var d=document.querySelector('[data-e2e=\"video-detail\"]')"
                    + "||document.querySelector('[data-e2e=\"modal-video-container\"]')"
                    + "||document.querySelector('[data-e2e=\"feed-active-video\"]');"
                    + "if(!d)return 'other';"
                    + "var i=d.querySelector('[data-e2e=\"video-desc\"]')"
                    + "||d.querySelector('[data-e2e=\"detail-video-info\"]')||d;"
                    + "var t=(i.innerText||'').slice(0,600);"
                    + "if(t.length<10)return 'other';"
                    + "var a=/AI|人工智能|AIGC|生成|绘画|即梦/i.test(t);"
                    + "var c=/漫剧|短剧|动画|动漫|二次元/.test(t);"
                    + "return a&&c?'ai_comic':(a?'ai_only':'other')"
                    + "}catch(e){return 'other'}})()";

    /**
     * 关注按钮：搜索弹层里是 data-e2e="feed-follow-icon"，整页详情里是作者区的「关注」button。
     * 两种都试，已关注直接算完成。
     */
    private static final String FOLLOW_JS = """
            (()=>{try{
              var icons=document.querySelectorAll('[data-e2e="feed-follow-icon"]');
              for(var k=0;k<icons.length;k++){
                var ir=icons[k].getBoundingClientRect();
                if(ir.width<=0)continue;
                var it=(icons[k].innerText||'').trim();
                if(it.indexOf('已关注')>=0)return 'done';
                icons[k].click();return 'ok'
              }
              var bs=document.querySelectorAll('button');
              for(var i=0;i<bs.length;i++){
                var t=(bs[i].innerText||'').trim();
                if(t.indexOf('已关注')>=0)return 'done';
                if(t==='关注'){
                  var r=bs[i].getBoundingClientRect();
                  if(r.width<=0)continue;
                  bs[i].click();return 'ok'
                }
              }
              return 'notfound'
            }catch(e){return 'error'}})()
            """;

    /**
     * 列表页随机挑一个完整可见的视频卡片，改成同标签打开并返回 awemeId；找不到返回空串。
     * 抖音搜索卡片是 a[href*=/video/]，默认 target=_blank，鼠标点击只会开新标签、当前页不动，
     * 所以必须把 target 置成 _self 再点击，详情才会在同一个标签页里以 modal_id 弹层打开。
     */
    private static final String OPEN_CARD_JS = """
            (()=>{try{
              var vh=window.innerHeight;
              var as=document.querySelectorAll('a[href*="/video/"]');
              var pool=[];
              for(var i=0;i<as.length;i++){
                var r=as[i].getBoundingClientRect();
                if(r.width>180&&r.height>120&&r.top>90&&r.bottom<vh-20)pool.push(as[i])
              }
              if(!pool.length)return '';
              var a=pool[Math.floor(Math.random()*pool.length)];
              var href=a.getAttribute('href')||'';
              var m=href.match(/\\/video\\/(\\d+)/);
              a.setAttribute('target','_self');
              a.click();
              return (m?m[1]:'')+'|'+href
            }catch(e){return ''}})()
            """;


    /* ================= 限流退避 ================= */

    /** 命中验证码/限流/502：计次并进入冷却退避，冷却结束后才探测页面。 */
    private void enterBlocked(CdpSession session, boolean by502, String reason) {
        state = State.PAUSED_BLOCKED;
        pausedAt = System.currentTimeMillis();
        blockedBy502 = by502;
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        if (!today.equals(blockedDay)) {
            blockedDay = today;
            blockedCount = 0;
        }
        blockedCount++;
        long now = System.currentTimeMillis();
        long cooldown = blockCooldownMs(blockedCount, props, now);
        blockedCooldownUntil = now + cooldown;
        message = blockedMessage(now);
        // 异常分类基于可观察证据：502 归网关异常，验证码与平台限流分开记
        TaskErrorType errorType = classifyBlock(session, by502);
        long elapsed = taskStartedAt > 0 ? Math.max(0, now - taskStartedAt) : 0;
        recordEvent(reason != null ? reason : (by502 ? "502" : "验证码/限流"),
                errorType.name(), by502 ? 502 : null, elapsed > 0 ? elapsed : null);
        finishTask("FAILED", errorType.name(), message);
        pushState(session);
        log.info("{}:{} 命中{}，今日第 {} 次，冷却 {} 分钟后探测", terminalCode, slot,
                by502 ? " 502" : "验证码/限流", blockedCount, Math.round(cooldown / 60_000.0));
    }

    /** 冷却时长：第 n 次按 2 倍递增，达到每日上限后暂停到次日（多留 0~30 分钟随机余量）。 */
    static long blockCooldownMs(int blockedCount, CdpDriverProperties props, long now) {
        if (props.getBlockMaxPerDay() > 0 && blockedCount >= props.getBlockMaxPerDay()) {
            return msUntilNextDay(now) + ThreadLocalRandom.current().nextLong(0, 30 * 60_000L);
        }
        long base = Math.max(60_000L, props.getBlockBackoffStartMs());
        long max = Math.max(base, props.getBlockBackoffMaxMs());
        long exp = Math.min(Math.max(0, blockedCount - 1), 6);
        return Math.min(max, base * (1L << exp));
    }

    private static long msUntilNextDay(long now) {
        java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
        java.time.LocalDate today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long nextDay = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        return Math.max(60_000L, nextDay - now);
    }

    private long blockedDelay(long now) {
        return Math.max(1000L, blockedCooldownUntil - now);
    }

    private String blockedMessage(long now) {
        String head = blockedBy502 ? "抖音搜索网关 502（被限流）" : "页面出现验证码或访问频率限制";
        if (now < blockedCooldownUntil) {
            long left = blockedCooldownUntil - now;
            String wait = left >= 120_000L ? Math.round(left / 60_000.0) + " 分钟" : Math.max(1, left / 1000) + " 秒";
            if (props.getBlockMaxPerDay() > 0 && blockedCount >= props.getBlockMaxPerDay()) {
                return head + "，今日已 " + blockedCount + " 次，暂停到次日（" + wait + "后自动探测）";
            }
            return head + "，冷却 " + wait + " 后探测（今日第 " + blockedCount + " 次）";
        }
        return head + "，仍在限制中，稍后自动探测";
    }

    /** 限制解除：恢复下滑，并进入一段降速期，避免马上又被限流。 */
    private void recoverFromBlocked(CdpSession session) {
        state = State.RUNNING;
        pausedAt = 0;
        blockedBy502 = false;
        blockedCooldownUntil = 0;
        lastProgressAt = System.currentTimeMillis();
        delayMs = (int) baseDelay();
        long slowMs = Math.max(0, props.getBlockRecoverSlowMs());
        recoverSlowUntil = slowMs > 0 ? System.currentTimeMillis() + slowMs : 0;
        message = slowMs > 0
                ? "限制已解除，降速恢复（前 " + Math.max(1, slowMs / 60_000) + " 分钟间隔 ×" + props.getBlockRecoverSlowFactor() + "）"
                : "限制已解除，自动继续下滑";
        // 受阻任务已按 FAILED 收尾，解除后继续采集另开一段任务
        beginTask();
        recordEvent("限制解除");
        pushState(session);
        log.info("{}:{} 限制已解除，恢复{}", terminalCode, slot,
                slowMs > 0 ? "（降速 " + slowMs / 60_000 + " 分钟）" : "");
    }

    /* ================= 节奏随机化 ================= */

    /** 基准间隔加 ±抖动；夜间再整体放慢；限流恢复后的降速期内再乘倍率。 */
    private long jitteredDelay() {
        double jitter = Math.max(0, props.getIntervalJitter());
        double factor = 1 + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * jitter;
        long delay = Math.round(Math.max(300, delayMs) * factor);
        if (props.isNightSlowdown() && isNight()) {
            delay = Math.round(delay * Math.max(1, props.getNightSlowdownFactor()));
        }
        long slowUntil = recoverSlowUntil;
        if (slowUntil > 0) {
            if (System.currentTimeMillis() < slowUntil) {
                delay = Math.round(delay * Math.max(1.0, props.getBlockRecoverSlowFactor()));
            } else {
                recoverSlowUntil = 0;
            }
        }
        return Math.max(300, delay);
    }

    /** 到休息点返回休息时长，否则返回 -1。 */
    private long restIfDue(CdpSession session) {
        int every = props.getRestEveryScreens();
        if (every <= 0 || screens <= 0 || screens % every != 0) {
            return -1;
        }
        long min = Math.max(1000, props.getRestMinMs());
        long max = Math.max(min, props.getRestMaxMs());
        long rest = min + ThreadLocalRandom.current().nextLong(max - min + 1);
        message = "已滚 " + screens + " 屏，随机休息 " + Math.round(rest / 1000.0) + " 秒";
        pushState(session);
        return rest;
    }

    private static boolean isNight() {
        int hour = java.time.LocalTime.now().getHour();
        return hour >= 22 || hour < 8;
    }

    /** 可中断的分段等待：驱动被关闭时尽快退出。 */
    private void sleepMs(long ms) {
        long until = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < until && !closed) {
            long left = until - System.currentTimeMillis();
            try {
                Thread.sleep(Math.min(250, Math.max(50, left)));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /* ================= 自适应 ================= */

    private void adjustDelay(CdpSession session) {
        Object raw = session.stats().get("scanned");
        int scanned = raw instanceof Number n ? n.intValue() : 0;
        if (lastScanned < 0) {
            lastScanned = scanned;
            return;
        }
        long base = props.getSearchBaseIntervalMs();
        long max = Math.max(base, props.getSearchMaxIntervalMs());
        if (scanned > lastScanned) {
            lastScanned = scanned;
            lastProgressAt = System.currentTimeMillis();
            idleTicks = 0;
            goodTicks++;
            if (goodTicks >= GOOD_TICKS_BEFORE_FAST && delayMs > base) {
                delayMs = (int) Math.max(base, Math.round(delayMs / 1.5));
                goodTicks = 0;
                message = "数据在恢复，提速到 " + (delayMs / 1000.0) + " 秒/屏";
                pushState(session);
            }
            return;
        }
        goodTicks = 0;
        idleTicks++;
        if (idleTicks >= IDLE_TICKS_BEFORE_SLOW && delayMs < max) {
            delayMs = (int) Math.min(max, Math.round(delayMs * 1.5));
            idleTicks = 0;
            message = "连续没有新数据，降速到 " + (delayMs / 1000.0) + " 秒/屏";
            pushState(session);
        }
    }

    private long baseDelay() {
        return "search".equals(slot) ? props.getSearchBaseIntervalMs() : props.getFeedIntervalMs();
    }

    /* ================= 自动续跑 ================= */

    /** 搜索停止后 3 分钟没有任何搜索操作，自动取词继续；精选不自动起。手动模式不自动续跑。 */
    private long autoResumeIfIdle() {
        if (!"search".equals(slot) || props.getAutoSearchIdleMs() <= 0 || isManualMode()) {
            return 30000;
        }
        // 排班规则窗口外不自动续跑（例如夜间试点 02:00 结束后保持停止，等次日窗口再起）
        if (resumeWindowOpen != null && !resumeWindowOpen.getAsBoolean()) {
            return 30000;
        }
        // 账号级熔断期间不自动续跑
        if (breakerTripped != null && breakerTripped.test(terminalCode)) {
            return 30000;
        }
        // 当天限流次数已到上限：不自动续跑，等次日冷却结束后再恢复
        if (props.getBlockMaxPerDay() > 0 && blockedCount >= props.getBlockMaxPerDay()
                && java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).equals(blockedDay)) {
            return 30000;
        }
        if (System.currentTimeMillis() - lastKeywordAt < props.getAutoSearchIdleMs()) {
            return 5000;
        }
        String word = keywords.pickForDriver(keyword);
        if (word == null) {
            return 30000;
        }
        CdpSession session = sessionSupplier.get();
        if (session == null || !session.isAlive()) {
            return offlineDelay();
        }
        try {
            session.setListening(true);
            keyword = word;
            search(session, word);
            state = State.RUNNING;
            startedAt = System.currentTimeMillis();
            screens = 0;
            lastKeywordAt = System.currentTimeMillis();
            lastSwitchAt = System.currentTimeMillis();
            message = "停止下滑 " + (props.getAutoSearchIdleMs() / 60000) + " 分钟没有搜索操作，自动取词续跑：" + word;
            beginTask();
            recordEvent("自动续跑：" + word);
            pushState(session);
            log.info("{}:{} {}", terminalCode, slot, message);
            return Math.max(300, delayMs);
        } catch (Exception ex) {
            log.warn("自动续跑失败：{}", ex.getMessage());
            return 10000;
        }
    }

    /* ================= 工具 ================= */

    private CdpSession safeSession() {
        try {
            return sessionSupplier.get();
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean isBlockedUrl(String url) {
        return url != null && java.util.regex.Pattern.compile("verify|captcha|nocaptcha",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(url).find();
    }

    /** 验证码/频率限制/网关 502 有时是弹层、URL 不变，读一眼页面文字确认是否还在限制态；异常按仍在限制处理。 */
    private boolean pageLooksBlocked(CdpSession session) {
        String result = session.evaluate(
                "(()=>{try{var t=(document.body?document.body.innerText:'').slice(0,3000);"
                        + "return /验证码|滑块|captcha|过于频繁|操作太频繁|请求太频繁|502 Bad Gateway|kngx/i.test(t)?'blocked':'ok'}catch(e){return 'blocked'}})()",
                4000);
        return !"ok".equals(result);
    }

    /** 抖音搜索网关 502 页面：标题或正文里出现 502 Bad Gateway / kngx。 */
    private boolean is502Page(CdpSession session) {
        String result = session.evaluate(
                "(()=>{try{var t=(document.title||'')+' '+((document.body&&document.body.innerText)||'').slice(0,200);"
                        + "return /502 Bad Gateway|kngx/i.test(t)?'y':'n'}catch(e){return 'n'}})()",
                3000);
        return "y".equals(result);
    }

    /* ================= 任务级执行日志 ================= */

    /** 新开一段任务：一次启动/换词/恢复对应一条 task_runs 记录，事件自动带 task_id。 */
    private void beginTask() {
        if (taskRuns == null) {
            return;
        }
        try {
            taskId = taskRuns.begin(terminalCode, slot, "search".equals(slot) ? "search" : "feed", keyword);
            taskStartedAt = System.currentTimeMillis();
        } catch (Exception ex) {
            taskId = null;
            taskStartedAt = 0;
            log.debug("开始任务日志失败: {}", ex.getMessage());
        }
    }

    /** 结束当前任务：status = SUCCESS / FAILED / STOPPED；失败时带 TaskErrorType 名称与摘要。 */
    private void finishTask(String status, String errorType, String errorMessage) {
        String id = taskId;
        if (id == null) {
            return;
        }
        taskId = null;
        taskStartedAt = 0;
        if (taskRuns == null) {
            return;
        }
        try {
            taskRuns.finish(terminalCode, slot, id, status, errorType, errorMessage);
        } catch (Exception ex) {
            log.debug("收尾任务日志失败: {}", ex.getMessage());
        }
    }

    /** 受限类型判定：502 → 网关异常；验证码 URL / 页面文字 → 验证码；其余 → 平台限流。 */
    private TaskErrorType classifyBlock(CdpSession session, boolean by502) {
        if (by502) {
            return TaskErrorType.GATEWAY_502;
        }
        if (isBlockedUrl(session.getCurrentUrl())) {
            return TaskErrorType.CAPTCHA;
        }
        String kind = session.evaluate(
                "(()=>{try{var t=(document.body?document.body.innerText:'').slice(0,2000);"
                        + "return /验证码|滑块|captcha/i.test(t)?'captcha':'limit'}catch(e){return 'limit'}})()",
                3000);
        return "captcha".equals(kind) ? TaskErrorType.CAPTCHA : TaskErrorType.RATE_LIMIT;
    }

    /** 记录状态事件（写库失败不影响驱动）。 */
    private void recordEvent(String reason) {
        recordEvent(reason, null, null, null);
    }

    private void recordEvent(String reason, String errorType, Integer httpStatus, Long durationMs) {
        if (eventSink == null) {
            return;
        }
        try {
            eventSink.record(state.name(), reason, keyword, taskId, errorType, httpStatus, durationMs);
        } catch (Exception ex) {
            log.debug("驱动事件回调失败: {}", ex.getMessage());
        }
    }

    private void pushState(CdpSession session) {
        if (session == null) {
            return;
        }
        Map<String, Object> msg = new LinkedHashMap<>(status());
        msg.put("type", "driver");
        session.push(msg);
    }

    /** 页面内按可见文本点击（与前端 clickByTextFn 保持一致，抖音改版时两边一起改）。 */
    private static String clickByTextJs(String text) {
        return "(function(){var norm=function(s){return String(s||'').replace(/\\s+/g,'')};"
                + "var visible=function(el){return el&&el.offsetParent!==null&&el.getClientRects().length>0};"
                + "var els=[].slice.call(document.querySelectorAll('div,span,button,a,li'));"
                + "for(var i=0;i<els.length;i++){var el=els[i];"
                + "if(visible(el)&&norm(el.textContent)==='" + text + "'){el.click();"
                + "setTimeout(function(){window.scrollTo({top:0,behavior:'instant'})},600);return 'clicked'}}"
                + "return 'notfound'})()";
    }

    /** 搜索页：筛选 → 最新发布 → 内容形式=视频（与前端 applySearchFilters 同一套 DOM 逻辑）。 */
    private static final String FILTER_JS = """
            (function(){
              var norm=function(s){return String(s||'').replace(/\\s+/g,'')};
              var visible=function(el){return el&&el.offsetParent!==null&&el.getClientRects().length>0};
              var find=function(list,root){
                var els=[].slice.call((root||document).querySelectorAll('div,span,button,a,li'));
                for(var i=0;i<els.length;i++){
                  var el=els[i];
                  if(visible(el)&&list.indexOf(norm(el.textContent))>-1)return el
                }
                return null
              };
              var sleep=function(ms){return new Promise(function(r){setTimeout(r,ms)})};
              return (async function(){
                var steps=[];
                try{
                  var filter=find(["筛选"]);
                  if(filter){filter.click();steps.push("筛选");await sleep(800)}
                  var latest=find(["最新发布"]);
                  if(latest){latest.click();steps.push("最新发布");await sleep(600)}
                  var panel=latest;
                  for(var i=0;i<6&&panel&&panel.parentElement;i++){
                    panel=panel.parentElement;
                    if(panel.textContent&&(panel.textContent.indexOf("内容形式")>-1||panel.textContent.indexOf("排序依据")>-1))break
                  }
                  var video=find(["视频"],panel)||find(["视频"]);
                  if(video){video.click();steps.push("视频");await sleep(600)}
                  if(filter){filter.click()}
                  return "filter:"+(steps.join(">")||"未找到筛选项")
                }catch(e){return "filter-error:"+e.message}
              })()
            })()
            """;
}
