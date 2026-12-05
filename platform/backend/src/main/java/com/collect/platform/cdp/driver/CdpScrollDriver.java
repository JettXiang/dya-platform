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

    public enum State { IDLE, RUNNING, PAUSED_BLOCKED, PAUSED_OFFLINE, STOPPED }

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
    private volatile boolean closed;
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
        return s == State.RUNNING || s == State.PAUSED_BLOCKED || s == State.PAUSED_OFFLINE;
    }

    public boolean isClosed() {
        return closed;
    }

    /* ================= 控制入口 ================= */

    /** 启动或换词重启。feed 忽略 word；search 没有词时自动从词库取一个。 */
    public synchronized Map<String, Object> start(String word) {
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
        long remain = 0;
        if ("search".equals(slot) && isActive() && props.getSearchMaxDurationMs() > 0) {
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
                message = "页面出现人机验证，已暂停下滑；人工过完会自动继续";
                pushState(session);
                log.info("{}:{} 命中验证码，暂停", terminalCode, slot);
            }
            if (!urlBlocked && !pageLooksBlocked(session)) {
                state = State.RUNNING;
                message = "验证已通过，自动继续下滑";
                pausedAt = 0;
                lastProgressAt = System.currentTimeMillis();
                delayMs = (int) baseDelay();
                pushState(session);
                log.info("{}:{} 验证已通过，恢复", terminalCode, slot);
                return Math.max(300, delayMs);
            }
            return Math.max(1000, props.getBlockedProbeMs());
        }

        // 搜索单次上限
        if ("search".equals(slot) && props.getSearchMaxDurationMs() > 0
                && System.currentTimeMillis() - startedAt >= props.getSearchMaxDurationMs()) {
            stop("搜索采集已到 " + props.getSearchMaxDurationMs() / 60000 + " 分钟上限，自动停止");
            return 5000;
        }

        // 等待会话期间可能被 stop()/close() 改掉状态，执行动作前再确认一次
        if (closed || !isActive()) {
            return 3000;
        }
        session.wheel(640, 420, 900);
        screens++;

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
        return Math.max(300, delayMs);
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

    private void rotate(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastSwitchAt < props.getSwitchCooldownMs()) {
            return;
        }
        String next = keywords.pickForDriver(keyword);
        if (next == null) {
            message = force ? "连续无新内容，但词库暂无其它可用词" : message;
            return;
        }
        lastSwitchAt = now;
        lastKeywordAt = now;
        keyword = next;
        CdpSession session = sessionSupplier.get();
        if (session == null || !session.isAlive()) {
            return;
        }
        search(session, next);
        message = (force ? "连续无新内容，强制换词：" : "已滚 " + screens + " 屏，换词：") + next;
        pushState(session);
        log.info("{}:{} {}", terminalCode, slot, message);
    }

    private void switchChannel(CdpSession session) {
        channelIndex = (channelIndex + 1) % CHANNELS.size();
        String name = CHANNELS.get(channelIndex);
        message = "已滚 " + screens + " 屏，切栏目：" + name;
        session.evaluate(clickByTextJs(name), 6000);
        pushState(session);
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

    /** 搜索停止后 3 分钟没有任何搜索操作，自动取词继续；精选不自动起。 */
    private long autoResumeIfIdle() {
        if (!"search".equals(slot) || props.getAutoSearchIdleMs() <= 0) {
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

    /** 验证码有时是弹层、URL 不变，读一眼页面文字确认是否还在验证态；异常按仍在验证处理。 */
    private boolean pageLooksBlocked(CdpSession session) {
        String result = session.evaluate(
                "(()=>{try{var t=(document.body?document.body.innerText:'').slice(0,3000);"
                        + "return /验证|滑块|captcha/i.test(t)?'blocked':'ok'}catch(e){return 'blocked'}})()",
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
