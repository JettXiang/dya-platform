package com.collect.platform.cdp.driver;

import com.collect.platform.cdp.CdpSession;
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

    private static final Logger log = LoggerFactory.getLogger(CdpScrollDriver.class);

    private static final List<String> CHANNELS = List.of("全部", "二次元", "小剧场", "影视");
    private static final int IDLE_TICKS_BEFORE_SLOW = 4;
    private static final int GOOD_TICKS_BEFORE_FAST = 5;

    private final String terminalCode;
    private final String slot;
    private final String collectorCode;
    private final CdpDriverProperties props;
    private final SearchKeywordService keywords;
    /** 每次 tick 取当前会话；内部会在通道断开时尝试重建，失败返回 null。 */
    private final Supplier<CdpSession> sessionSupplier;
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
                           CdpDriverProperties props, SearchKeywordService keywords,
                           Supplier<CdpSession> sessionSupplier) {
        this.terminalCode = terminalCode;
        this.slot = slot;
        this.collectorCode = collectorCode;
        this.props = props;
        this.keywords = keywords;
        this.sessionSupplier = sessionSupplier;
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
        session.setListening(true);
        prepare(session, word);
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
        message = reason == null || reason.isBlank() ? "已停止" : reason;
        lastKeywordAt = System.currentTimeMillis();
        screens = 0;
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
            case PAUSED_BLOCKED -> Math.max(1000, props.getBlockedProbeMs());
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
            }
            pushState(safeSession());
            return offlineDelay();
        }
        if (state == State.PAUSED_OFFLINE) {
            state = State.RUNNING;
            message = "通道已恢复，继续下滑";
            offlineFails = 0;
            lastProgressAt = System.currentTimeMillis();
            pushState(session);
        }

        // 验证码：命中就先停手，每 8 秒探一次是否解封
        boolean urlBlocked = isBlockedUrl(session.getCurrentUrl());
        if (urlBlocked || state == State.PAUSED_BLOCKED) {
            if (state != State.PAUSED_BLOCKED) {
                state = State.PAUSED_BLOCKED;
                pausedAt = System.currentTimeMillis();
                message = "页面出现验证码或访问频率限制，已暂停下滑；恢复后自动继续";
                pushState(session);
                log.info("{}:{} 命中验证码/频率限制，暂停", terminalCode, slot);
            }
            if (!urlBlocked && !pageLooksBlocked(session)) {
                state = State.RUNNING;
                message = "限制已解除，自动继续下滑";
                pausedAt = 0;
                lastProgressAt = System.currentTimeMillis();
                delayMs = (int) baseDelay();
                pushState(session);
                log.info("{}:{} 验证/限制已解除，恢复", terminalCode, slot);
                return jitteredDelay();
            }
            return Math.max(1000, props.getBlockedProbeMs());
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
        session.moveTo(500 + ThreadLocalRandom.current().nextDouble() * 320,
                280 + ThreadLocalRandom.current().nextDouble() * 220);
        session.wheel(640, 420, distance);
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
                    stop("手动搜索被限流（搜索过于频繁），请过一会儿再试");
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
        // 下滑到底时先确认是不是被限流：搜索过于频繁就别再换词，越搜越黑
        if (force && pageLooksBlocked(session)) {
            state = State.PAUSED_BLOCKED;
            pausedAt = System.currentTimeMillis();
            message = "搜索被限流（过于频繁），已停止下滑，限制解除后自动继续";
            pushState(session);
            log.info("{}:{} 下滑到底发现搜索被限流，暂停", terminalCode, slot);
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
     * 在当前列表里随机挑一个可见视频卡片，用真实鼠标事件点进去，
     * 按视频时长看 80%~100%（45 秒封顶），然后返回列表继续下滑。
     * 任何一步找不到元素都直接退回下滑，不卡流程。
     */
    private void watchOne(CdpSession session) {
        sleepMs(1200);
        if (closed || !isActive()) {
            return;
        }
        String point = session.evaluate(PICK_CARD_JS, 4000);
        if (point == null || !point.contains(",")) {
            return;
        }
        String[] parts = point.split(",");
        double x;
        double y;
        String clickedAwemeId;
        try {
            x = Double.parseDouble(parts[0].trim());
            y = Double.parseDouble(parts[1].trim());
            clickedAwemeId = parts.length > 2 ? parts[2].trim() : "";
        } catch (Exception ex) {
            return;
        }
        state = State.WATCHING;
        message = "养号模式：点进视频观看";
        pushState(session);
        log.info("{}:{} 养号点击视频 ({}, {})", terminalCode, slot, Math.round(x), Math.round(y));

        // 分几步移动到目标，模拟真实鼠标轨迹
        double fromX = 180 + ThreadLocalRandom.current().nextDouble() * 500;
        double fromY = 180 + ThreadLocalRandom.current().nextDouble() * 320;
        session.moveTo(fromX, fromY);
        sleepMs(140);
        session.moveTo((fromX + x) / 2 + ThreadLocalRandom.current().nextInt(60) - 30,
                (fromY + y) / 2 + ThreadLocalRandom.current().nextInt(60) - 30);
        sleepMs(160);
        session.clickAt(x, y);
        sleepMs(1500);
        // 轮询等待详情页或播放弹层出现，最多 8 秒；URL 不变但 video 元素可见也算进入
        String pageType = "list";
        long loadDeadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < loadDeadline && isActive() && !closed) {
            sleepMs(500);
            if ("video".equals(session.evaluate(PAGE_TYPE_JS, 2500))) {
                pageType = "video";
                break;
            }
        }
        if ("video".equals(pageType)) {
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
                    session.moveTo(360 + ThreadLocalRandom.current().nextDouble() * 480,
                            260 + ThreadLocalRandom.current().nextDouble() * 280);
                }
            }
            // 看完再互动，顺序更像真人：识别为 AI 漫剧才三连，其余直接划走
            if (props.isInteractEnabled()) {
                // 观看期间终端可能重连，旧 session 读页面会直接返回空串，先换成当前会话
                CdpSession cur = sessionSupplier.get();
                if (cur != null && cur.isAlive()) {
                    session = cur;
                }
                String awemeId = clickedAwemeId.isEmpty() ? awemeIdFromUrl(session.getCurrentUrl()) : clickedAwemeId;
                boolean allowInteract = true;
                if (props.isInteractAiOnly()) {
                    String kind = session.evaluate(AI_KIND_JS, 6000);
                    if (kind == null || kind.isEmpty()) {
                        sleepMs(400);
                        CdpSession again = sessionSupplier.get();
                        if (again != null && again.isAlive()) {
                            session = again;
                        }
                        kind = session.evaluate(AI_KIND_JS, 6000);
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
        }
        if (!closed && isActive()) {
            state = State.RUNNING;
            message = "观看结束，继续下滑：" + keyword;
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
        String result = session.evaluate(FOLLOW_JS, 3000);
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
        String js = "(()=>{try{var d=document.querySelector('[data-e2e=\"" + dataE2e + "\"]');"
                + "if(!d)return 'notfound';d.click();return 'ok'}catch(e){return 'error'}})()";
        String result = session.evaluate(js, 3000);
        if ("ok".equals(result)) {
            interacted.add(key);
            session.markInteraction(awemeId, type, slot);
            message = "三连 " + label + " 成功：" + awemeId;
            pushState(session);
        }
        log.info("[interact] {}:{} {} -> {} (aweme={})", terminalCode, slot, label, result, awemeId);
    }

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

    /** 详情页识别：URL 命中 /video/、/note/、弹层 modal_id，详情弹层出现，或可见且已加载的 video 元素。 */
    private static final String PAGE_TYPE_JS = """
            (()=>{try{
              var href=location.href||'';
              if(href.indexOf('/video/')>-1||href.indexOf('/note/')>-1||href.indexOf('modal_id=')>-1)return 'video';
              if(document.querySelector('[data-e2e="video-detail"]'))return 'video';
              var v=document.querySelector('video');
              if(v&&v.offsetParent!==null&&v.readyState>=2)return 'video';
              return 'list'
            }catch(e){return 'list'}})()
            """;

    /**
     * 详情页内容判定：只在详情弹层的「作品信息区」读文字（标题/话题/发布时间），
     * 不读评论区，避免评论里出现 AI、动画等词造成误判。
     * 命中 AI 词 + 漫剧类词 = ai_comic；只有 AI 词 = ai_only；其余 = other（不互动）。
     */
    private static final String AI_KIND_JS = """
            (()=>{try{
              var detail=document.querySelector('[data-e2e="video-detail"]')
                ||document.querySelector('[data-e2e="feed-active-video"]');
              if(!detail)return 'other';
              var info=detail.querySelector('[data-e2e="detail-video-info"]')||detail;
              var t=((info.innerText)||'').slice(0,600);
              if(t.length<10)return 'other';
              var ai=/(\\bAI\\b|人工智能|AIGC|AI生成|AI绘画|ai漫剧)/i.test(t);
              var comic=/(漫剧|短剧|动画|动漫|二次元)/.test(t);
              return ai&&comic?'ai_comic':(ai?'ai_only':'other')
            }catch(e){return 'other'})()
            """;

    /**
     * 关注按钮：详情页里没有 data-e2e，只有作者区的 <button> 文字为「关注」。
     * 左侧导航的「关注」是 div，按 button 找就不会点错；已关注直接算完成。
     */
    private static final String FOLLOW_JS = """
            (()=>{try{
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

    /** 列表页随机挑一个完整可见的视频卡片，返回 "x,y,awemeId"；找不到返回空串。 */
    private static final String PICK_CARD_JS = """
            (()=>{try{
              var vh=window.innerHeight,vw=window.innerWidth;
              var els=[].slice.call(document.querySelectorAll('a[href*="/video/"],li[data-e2e],div[data-e2e]'));
              var cards=[];
              for(var i=0;i<els.length;i++){
                var r=els[i].getBoundingClientRect();
                if(r.width>180&&r.height>120&&r.top>90&&r.bottom<vh-20&&r.left>=0&&r.right<=vw){
                  cards.push({el:els[i],r:r})
                }
              }
              if(!cards.length)return '';
              var pick=cards[Math.floor(Math.random()*cards.length)];
              var href=pick.el.getAttribute('href')||'';
              if(!href&&pick.el.querySelector){
                var a=pick.el.querySelector('a[href*="/video/"]');
                href=a?a.getAttribute('href'):''
              }
              var m=(href||'').match(/\\/video\\/(\\d+)/);
              return Math.round(pick.r.left+pick.r.width/2)+','+Math.round(pick.r.top+pick.r.height/2)+','+(m?m[1]:'')
            }catch(e){return ''}})()
            """;


    /* ================= 节奏随机化 ================= */

    /** 基准间隔加 ±抖动；夜间再整体放慢。 */
    private long jitteredDelay() {
        double jitter = Math.max(0, props.getIntervalJitter());
        double factor = 1 + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * jitter;
        long delay = Math.round(Math.max(300, delayMs) * factor);
        if (props.isNightSlowdown() && isNight()) {
            delay = Math.round(delay * Math.max(1, props.getNightSlowdownFactor()));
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

    /** 验证码/频率限制有时是弹层、URL 不变，读一眼页面文字确认是否还在限制态；异常按仍在限制处理。 */
    private boolean pageLooksBlocked(CdpSession session) {
        String result = session.evaluate(
                "(()=>{try{var t=(document.body?document.body.innerText:'').slice(0,3000);"
                        + "return /验证码|滑块|captcha|过于频繁|操作太频繁|请求太频繁/i.test(t)?'blocked':'ok'}catch(e){return 'blocked'}})()",
                4000);
        return !"ok".equals(result);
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
