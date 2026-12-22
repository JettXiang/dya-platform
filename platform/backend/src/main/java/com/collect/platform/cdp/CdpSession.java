package com.collect.platform.cdp;

import com.collect.platform.cdp.driver.HumanMouse;
import com.collect.platform.cdp.driver.VirtualCursor;
import com.collect.platform.video.VideoIngestService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 一条「平台前端 <- 本机 Chrome 页面」的会话：
 *  - Page.startScreencast 画面推给前端
 *  - 前端鼠标/键盘事件回放到页面
 *  - 监听 XHR/Fetch 的 JSON 响应，把 aweme 列表实时入库
 */
public class CdpSession implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CdpSession.class);
    private static final long FRAME_INTERVAL_MS = 80;
    private static final java.util.concurrent.ScheduledExecutorService SCHED =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cdp-screencast");
                t.setDaemon(true);
                return t;
            });

    private final String pageWsUrl;
    private final String terminalCode;
    private final ObjectMapper mapper;
    /** 前端出口可换绑：同一槽位的前端重连时直接挂到已有会话上，采集状态不归零。 */
    private volatile Consumer<String> sink;
    private volatile boolean attached;
    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicLong cmdId = new AtomicLong();
    private final Map<Long, Consumer<JsonNode>> callbacks = new ConcurrentHashMap<>();
    /** 入库桥接：网络响应解析、关键词归因与采集计数都收敛在这里。 */
    private final CdpIngestBridge ingestBridge;

    private volatile WebSocket ws;
    private volatile boolean listening;
    private volatile boolean closed;
    private volatile long lastFrameAt;
    /** 最近一次重启推流的时间，防止看门狗反复重启。 */
    private volatile long lastRestartAt;
    /** 兜底截图的时间戳：截图请求没回来时用来解开 shotBusy，避免画面永久卡死。 */
    private volatile long shotAt;
    private volatile int deviceWidth = 1280;
    private volatile int deviceHeight = 800;
    /** 拟人鼠标：轨迹生成器（默认合成）与虚拟光标位置。 */
    private final HumanMouse humanMouse = new HumanMouse();
    private volatile double mouseX;
    private volatile double mouseY;
    private volatile String currentUrl = "";
    private volatile boolean shotBusy;
    private volatile boolean shotLoopOn;
    /** 采集页在后台标签页：Chrome 会挂起推流并让截图挂住，此时不能判通道死。 */
    private volatile boolean pageHidden;
    /** 后台提示只打一次日志，避免刷屏。 */
    private volatile boolean hiddenLogged;
    /** 看门狗和兜底截图的句柄：close 时必须取消，否则静态调度池里越积越多。 */
    private volatile java.util.concurrent.ScheduledFuture<?> frameWatchdog;
    private volatile java.util.concurrent.ScheduledFuture<?> shotFallback;
    /**
     * 入库异步队列：解析和写库不占 CDP 回调线程；有界队列，高峰时丢最老的响应，
     * 避免接口突发把内存撑爆。
     */
    private static final java.util.concurrent.ThreadPoolExecutor INGEST_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(200),
                    r -> {
                        Thread t = new Thread(r, "cdp-ingest");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    /** 通道失效回调：由槽位管理器踢掉前端连接，让浏览器重连后重建会话，避免一直「已连接但黑屏」。 */
    private volatile Runnable onDead;
    private final java.util.concurrent.atomic.AtomicInteger sendFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private int shotTimeouts;

    public CdpSession(String pageWsUrl, String collector, String terminalCode, String slot,
                      VideoIngestService ingest, ObjectMapper mapper, TaskRunService taskRuns,
                      Consumer<String> sink) {
        this.pageWsUrl = pageWsUrl;
        this.terminalCode = terminalCode;
        this.mapper = mapper;
        this.ingestBridge = new CdpIngestBridge(ingest, mapper, collector, terminalCode, slot, taskRuns);
        this.sink = sink;
        this.attached = sink != null;
    }

    public void setOnDead(Runnable callback) {
        this.onDead = callback;
    }

    /** 前端重连时把画面出口换到新连接，采集会话本身继续跑。 */
    public void attach(Consumer<String> newSink) {
        boolean wasDetached = !attached || sink == null;
        this.sink = newSink;
        this.attached = newSink != null;
        if (newSink != null && wasDetached) {
            // 之前没人看的时候 Chrome 可能已经把推流停了，重新挂上时重开一次
            restartScreencast();
        }
    }

    /** 前端断开但保留采集：不再推画面，不再丢日志。 */
    public void detach() {
        this.attached = false;
        this.sink = null;
    }

    public boolean isAlive() {
        WebSocket socket = ws;
        return !closed && socket != null && !socket.isOutputClosed();
    }

    public int getIngestedTotal() {
        return ingestBridge.ingestedTotal();
    }

    /** 最近一次入库时间戳，告警巡检用。 */
    public long getLastIngestAt() {
        return ingestBridge.lastIngestAt();
    }

    /** 养号三连结果写回视频记录。 */
    public void markInteraction(String awemeId, String type, String slot) {
        ingestBridge.markInteraction(awemeId, type, slot);
    }

    /** 今日已互动次数，用于每日上限。 */
    public int todayInteractions() {
        return ingestBridge.todayInteractions();
    }

    /** 采集口径计数，前端重连后回填用。 */
    public Map<String, Object> stats() {
        return ingestBridge.stats();
    }

    public void connect() {
        try {
            ws = http.newWebSocketBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(8))
                    .buildAsync(URI.create(pageWsUrl), new ChromeListener())
                    .join();
            send("Page.enable", null);
            send("Network.enable", Map.of("maxTotalBufferSize", 50 * 1024 * 1024));
            send("Runtime.enable", null);
            pageHidden = false;
            hiddenLogged = false;
            restartScreencast();
            startShotFallback();
            startFrameWatchdog();
            emitState();
        } catch (Exception ex) {
            throw new IllegalStateException("连接页面调试通道失败：" + ex.getMessage(), ex);
        }
    }

    /** 页面内虚拟光标：注册新文档注入 + 当前页立即注入（幂等；非抖音页脚本自己跳过）。 */
    public void installVirtualCursor() {
        try {
            send("Page.addScriptToEvaluateOnNewDocument", Map.of("source", VirtualCursor.SCRIPT));
        } catch (Exception ex) {
            log.debug("注册虚拟光标脚本失败: {}", ex.getMessage());
        }
        try {
            evaluate(VirtualCursor.SCRIPT, 2500);
        } catch (Exception ex) {
            log.debug("注入虚拟光标失败: {}", ex.getMessage());
        }
    }

    public boolean isListening() {
        return listening;
    }

    public String getCurrentUrl() {
        return currentUrl;
    }

    public long getLastFrameAt() {
        return lastFrameAt;
    }

    /* ================= 后端驱动入口 ================= */
    /* 下滑循环下沉后由 CdpScrollDriver 直接调用这些方法，不再绕前端 WebSocket。 */

    public void wheel(double x, double y, double deltaY) {
        send("Input.dispatchMouseEvent", Map.of(
                "type", "mouseWheel", "x", x, "y", y,
                "deltaX", 0, "deltaY", deltaY));
    }

    /** 鼠标移动到坐标：模拟真实轨迹，点击前先移过去。 */
    public void moveTo(double x, double y) {
        send("Input.dispatchMouseEvent", Map.of(
                "type", "mouseMoved", "x", x, "y", y,
                "button", "none", "buttons", 0));
    }

    /** 在坐标点击一次：移动 → 按下 → 抬起，走真实鼠标事件而不是 JS click。 */
    public void clickAt(double x, double y) {
        moveTo(x, y);
        send("Input.dispatchMouseEvent", Map.of(
                "type", "mousePressed", "x", x, "y", y,
                "button", "left", "buttons", 1, "clickCount", 1));
        send("Input.dispatchMouseEvent", Map.of(
                "type", "mouseReleased", "x", x, "y", y,
                "button", "left", "buttons", 0, "clickCount", 1));
    }

    /** 当前虚拟光标位置（视口 CSS 像素）。 */
    public double getMouseX() {
        return mouseX;
    }

    public double getMouseY() {
        return mouseY;
    }

    /**
     * 拟人移动（不点击）：从虚拟光标当前位置沿随机弧线轨迹（含 AR(1) 抖动、随机时长、偶发微停顿）
     * 移到目标点。页面里的虚拟光标监听 mousemove，会跟着轨迹走。
     *
     * @param jitterPercent 抖动强度 0-100（55 ≈ 中档）
     */
    public void glideTo(double x, double y, int jitterPercent) {
        moveAlong(x, y, HumanMouse.jitterFactor(jitterPercent));
    }

    /** 沿合成轨迹逐点派发 mouseMoved，更新虚拟光标位置。 */
    private void moveAlong(double tx, double ty, double jf) {
        for (HumanMouse.Step s : humanMouse.planMove(mouseX, mouseY, tx, ty, jf)) {
            sleepQuiet(s.dtMs());
            moveTo(s.x(), s.y());
            mouseX = s.x();
            mouseY = s.y();
        }
        if (Math.hypot(mouseX - tx, mouseY - ty) > 1.5) {
            moveTo(tx, ty);
            mouseX = tx;
            mouseY = ty;
        }
    }

    /**
     * 拟人点击：从虚拟光标当前位置沿合成轨迹移到目标，再按真实鼠标事件序列派发
     * （moved 序列 → pressed → released），坐标是视口 CSS 像素。
     *
     * @param jitterPercent 抖动强度 0-100（55 ≈ 中档）
     */
    public void humanClick(double x, double y, int jitterPercent) {
        double jf = HumanMouse.jitterFactor(jitterPercent);
        double[] pt = humanMouse.clickPoint(x, y, jf);
        double tx = pt[0];
        double ty = pt[1];
        moveAlong(tx, ty, jf);
        sleepQuiet(55 + ThreadLocalRandom.current().nextInt(106));
        send("Input.dispatchMouseEvent", Map.of(
                "type", "mousePressed", "x", tx, "y", ty,
                "button", "left", "buttons", 1, "clickCount", 1));
        sleepQuiet(35 + ThreadLocalRandom.current().nextInt(51));
        send("Input.dispatchMouseEvent", Map.of(
                "type", "mouseReleased", "x", tx, "y", ty,
                "button", "left", "buttons", 0, "clickCount", 1));
        sleepQuiet(70 + ThreadLocalRandom.current().nextInt(131));
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 按一次 Esc：详情弹层播放时用它关闭，回到列表。 */
    public void pressEscape() {
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("key", "Escape");
        base.put("code", "Escape");
        base.put("windowsVirtualKeyCode", 27);
        base.put("nativeVirtualKeyCode", 27);
        Map<String, Object> down = new LinkedHashMap<>(base);
        down.put("type", "keyDown");
        send("Input.dispatchKeyEvent", down);
        Map<String, Object> up = new LinkedHashMap<>(base);
        up.put("type", "keyUp");
        send("Input.dispatchKeyEvent", up);
    }

    public void navigateTo(String url) {
        ingestBridge.syncSearchKeyword(url);
        send("Page.navigate", Map.of("url", url));
    }

    public void setListening(boolean on) {
        listening = on;
        if (on) {
            send("Network.setCacheDisabled", Map.of("cacheDisabled", false));
        }
        emitState();
    }

    /** 后端驱动执行脚本并同步等结果；异常或超时返回空串，不抛给调用方。 */
    public String evaluate(String expression, long timeoutMs) {
        if (expression == null || expression.isBlank()) {
            return "";
        }
        java.util.concurrent.CompletableFuture<String> future = new java.util.concurrent.CompletableFuture<>();
        long id = cmdId.incrementAndGet();
        callbacks.put(id, resp -> future.complete(
                resp.path("result").path("result").path("value").asText("")));
        write(Map.of("id", id, "method", "Runtime.evaluate",
                "params", Map.of("expression", expression, "returnByValue", true)));
        try {
            return future.get(Math.max(500, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            callbacks.remove(id);
            return "";
        }
    }

    /** 向后端驱动以外的地方（前端页面）推一条消息；没人看时直接丢弃。 */
    public void push(Map<String, Object> msg) {
        emit(msg);
    }

    /* ================= 前端消息入口 ================= */

    public void onClientMessage(JsonNode msg) {
        String type = msg.path("type").asText("");
        switch (type) {
            case "listening" -> {
                listening = msg.path("on").asBoolean(false);
                emitState();
                emit(Map.of("type", "toast",
                        "message", listening ? "已开始监听采集" : "已停止监听"));
                // 重新开启时，让 Network 域重发一次缓存响应，避免错过页面停留数据
                if (listening) {
                    send("Network.setCacheDisabled", Map.of("cacheDisabled", false));
                }
            }
            case "mouse" -> dispatchMouse(msg);
            case "wheel" -> send("Input.dispatchMouseEvent", Map.of(
                    "type", "mouseWheel",
                    "x", msg.path("x").asDouble(),
                    "y", msg.path("y").asDouble(),
                    "deltaX", msg.path("deltaX").asDouble(0),
                    "deltaY", msg.path("deltaY").asDouble(0)));
            case "key" -> dispatchKey(msg);
            case "navigate" -> {
                String url = msg.path("url").asText("https://www.douyin.com");
                ingestBridge.syncSearchKeyword(url);
                send("Page.navigate", Map.of("url", url));
            }
            case "reload" -> send("Page.reload", Map.of("ignoreCache", false));
            case "eval" -> executeScript(msg.path("expression").asText(""));
            case "resize" -> send("Emulation.setDeviceMetricsOverride", Map.of(
                    "width", Math.max(320, msg.path("width").asInt(1280)),
                    "height", Math.max(320, msg.path("height").asInt(800)),
                    "deviceScaleFactor", 1, "mobile", false));
            default -> { }
        }
    }

    private void dispatchMouse(JsonNode msg) {
        String event = msg.path("event").asText("moved");
        String type = switch (event) {
            case "pressed" -> "mousePressed";
            case "released" -> "mouseReleased";
            default -> "mouseMoved";
        };
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", type);
        params.put("x", msg.path("x").asDouble());
        params.put("y", msg.path("y").asDouble());
        params.put("button", msg.path("button").asText("left"));
        if (!"mouseMoved".equals(type)) {
            params.put("buttons", "pressed".equals(event) ? 1 : 0);
            params.put("clickCount", msg.path("clickCount").asInt(1));
        }
        send("Input.dispatchMouseEvent", params);
    }

    private void executeScript(String expression) {
        if (expression == null || expression.isBlank()) {
            return;
        }
        long id = cmdId.incrementAndGet();
        callbacks.put(id, resp -> {
            JsonNode result = resp.path("result").path("result");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "eval");
            out.put("ok", !resp.has("error"));
            out.put("value", result.path("value").asText(""));
            if (resp.has("error")) {
                out.put("message", resp.path("error").path("message").asText(""));
            }
            emit(out);
        });
        write(Map.of("id", id, "method", "Runtime.evaluate",
                "params", Map.of("expression", expression, "returnByValue", true)));
    }

    private void dispatchKey(JsonNode msg) {
        String event = msg.path("event").asText("keyDown");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", switch (event) {
            case "keyUp" -> "keyUp";
            case "char" -> "char";
            default -> "keyDown";
        });
        params.put("key", msg.path("key").asText(""));
        params.put("code", msg.path("code").asText(""));
        params.put("windowsVirtualKeyCode", msg.path("keyCode").asInt(0));
        params.put("nativeVirtualKeyCode", msg.path("keyCode").asInt(0));
        params.put("modifiers", msg.path("modifiers").asInt(0));
        if ("char".equals(event)) {
            params.put("text", msg.path("text").asText(""));
            params.put("unmodifiedText", msg.path("text").asText(""));
        }
        send("Input.dispatchKeyEvent", params);
    }

    /* ================= Chrome 消息处理 ================= */

    private void handleChrome(String raw) {
        JsonNode node;
        try {
            node = mapper.readTree(raw);
        } catch (Exception ex) {
            return;
        }
        if (node.has("id")) {
            Consumer<JsonNode> cb = callbacks.remove(node.path("id").asLong());
            if (cb != null) {
                cb.accept(node);
            }
            return;
        }
        String method = node.path("method").asText("");
        JsonNode params = node.path("params");
        switch (method) {
            case "Page.screencastFrame" -> onFrame(params);
            case "Page.frameNavigated" -> {
                if (params.path("frame").path("parentId").isMissingNode()) {
                    currentUrl = params.path("frame").path("url").asText("");
                    ingestBridge.syncSearchKeyword(currentUrl);
                    emitState();
                    // 页面导航后 Chrome 会停掉 screencast，必须重新开，否则画面卡在上一页
                    restartScreencast();
                }
            }
            case "Network.responseReceived" -> {
                String type = params.path("type").asText("");
                if ("XHR".equals(type) || "Fetch".equals(type)) {
                    ingestBridge.responseReceived(params.path("requestId").asText(),
                            params.path("response").path("url").asText(""));
                }
            }
            case "Network.loadingFinished" -> onLoadingFinished(params.path("requestId").asText());
            default -> { }
        }
    }

    private void restartScreencast() {
        lastFrameAt = 0;
        lastRestartAt = System.currentTimeMillis();
        // 上一个会话可能把 screencast 留在开启态；先停、隔一会儿再开，
        // 否则 Chrome 会忽略新的 start，前端一直黑屏。
        send("Page.stopScreencast", null);
        SCHED.schedule(() -> {
            if (closed) {
                return;
            }
            send("Page.startScreencast", Map.of(
                    "format", "jpeg", "quality", 45,
                    "maxWidth", 960, "maxHeight", 600, "everyNthFrame", 1));
        }, 300, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 画面看门狗：有人看但 15 秒没有新帧，说明 Chrome 那边的推流已经哑了，
     * 重启一次；两次重启之间至少隔 20 秒，避免弱机被反复重启放大抖动。
     */
    private void startFrameWatchdog() {
        frameWatchdog = SCHED.scheduleWithFixedDelay(() -> {
            if (closed || !attached || pageHidden) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastFrameAt > 15000 && now - lastRestartAt > 20000) {
                log.info("{} 15 秒无画面，重启推流", terminalCode);
                restartScreencast();
            }
        }, 5, 5, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Chrome 窗口被最小化/遮挡时 document.visibilityState = hidden，
     * screencast 会被暂停且不再推帧（帧列表里 visible:false），前端一直黑屏。
     * 这里在 screencast 静默时用 captureScreenshot 兜底拉帧，保证任何状态下都有画面。
     */
    private void startShotFallback() {
        if (shotLoopOn) {
            return;
        }
        shotLoopOn = true;
        shotFallback = SCHED.scheduleWithFixedDelay(() -> {
            try {
                pollScreenshot();
            } catch (Exception ex) {
                log.debug("兜底截图失败: {}", ex.getMessage());
            }
        }, 1500, 800, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void pollScreenshot() {
        if (closed) {
            shotLoopOn = false;
            return;
        }
        long now0 = System.currentTimeMillis();
        // 后台标签页：不推流也不回截图属正常，只定期确认是否回到前台，别把会话判死
        if (pageHidden) {
            if (now0 - shotAt > 10000) {
                shotAt = now0;
                if (!pageLooksHidden()) {
                    pageHidden = false;
                    hiddenLogged = false;
                    log.info("{} 采集页回到前台，恢复推流", terminalCode);
                    restartScreencast();
                }
            }
            return;
        }
        // 上一次截图请求丢了响应时把 busy 解开，否则兜底永远不再发新图
        if (shotBusy && now0 - shotAt > 5000) {
            shotBusy = false;
            if (++shotTimeouts >= 3) {
                if (pageLooksHidden()) {
                    pageHidden = true;
                    shotTimeouts = 0;
                    shotAt = now0;
                    if (!hiddenLogged) {
                        hiddenLogged = true;
                        log.info("{} 采集页在后台，暂停推流与截图（切到前台自动恢复）", terminalCode);
                    }
                    return;
                }
                markDead("兜底截图连续超时");
                return;
            }
        }
        if (shotBusy || now0 - lastFrameAt < 1500) {
            return;
        }
        shotBusy = true;
        shotAt = now0;
        long id = cmdId.incrementAndGet();
        callbacks.put(id, resp -> {
            shotBusy = false;
            String data = resp.path("result").path("data").asText("");
            if (data.isEmpty() || closed) {
                return;
            }
            shotTimeouts = 0;
            long now = System.currentTimeMillis();
            if (now - lastFrameAt < FRAME_INTERVAL_MS) {
                return;
            }
            lastFrameAt = now;
            emit(Map.of("type", "frame", "data", data,
                    "w", deviceWidth, "h", deviceHeight));
        });
        write(Map.of("id", id, "method", "Page.captureScreenshot",
                "params", Map.of("format", "jpeg", "quality", 60)));
    }

    /** 采集页当前是否在后台标签页（后台时 Chrome 会挂起推流）。 */
    private boolean pageLooksHidden() {
        String state = evalQuick("document.visibilityState", 1500);
        return "hidden".equals(state);
    }

    /** 同步执行一小段 JS 拿返回值，读页面状态用。 */
    private String evalQuick(String expression, long timeoutMs) {
        java.util.concurrent.CompletableFuture<String> future = new java.util.concurrent.CompletableFuture<>();
        long id = cmdId.incrementAndGet();
        callbacks.put(id, resp -> future.complete(
                resp.path("result").path("result").path("value").asText("")));
        write(Map.of("id", id, "method", "Runtime.evaluate",
                "params", Map.of("expression", expression, "returnByValue", true)));
        try {
            return future.get(Math.max(500, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            callbacks.remove(id);
            return "";
        }
    }

    private void onFrame(JsonNode params) {
        long sessionId = params.path("sessionId").asLong();
        send("Page.screencastFrameAck", Map.of("sessionId", sessionId));
        int w = params.path("metadata").path("deviceWidth").asInt(deviceWidth);
        int h = params.path("metadata").path("deviceHeight").asInt(deviceHeight);
        deviceWidth = w;
        deviceHeight = h;
        long now = System.currentTimeMillis();
        if (now - lastFrameAt < FRAME_INTERVAL_MS) {
            return;
        }
        lastFrameAt = now;
        emit(Map.of("type", "frame", "data", params.path("data").asText(""),
                "w", w, "h", h));
    }

    private void onLoadingFinished(String requestId) {
        String url = ingestBridge.takeAwemeUrl(requestId, listening);
        if (url == null || closed) {
            return;
        }
        long id = cmdId.incrementAndGet();
        // 响应体解析和入库扔到异步队列，别让一次 2000 条的响应堵住 CDP 回调线程
        callbacks.put(id, resp -> INGEST_EXECUTOR.submit(
                () -> ingestBridge.handleBody(resp, url, this::emit)));
        write(Map.of("id", id, "method", "Network.getResponseBody",
                "params", Map.of("requestId", requestId)));
    }

    /* ================= 基础收发 ================= */

    private void send(String method, Map<String, Object> params) {
        long id = cmdId.incrementAndGet();
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("id", id);
        msg.put("method", method);
        if (params != null) {
            msg.put("params", params);
        }
        write(msg);
    }

    private void write(Map<String, Object> msg) {
        WebSocket socket = ws;
        if (socket == null || closed) {
            return;
        }
        String text;
        try {
            text = mapper.writeValueAsString(msg);
        } catch (Exception ex) {
            log.debug("CDP 消息序列化失败 {}: {}", msg.get("method"), ex.getMessage());
            return;
        }
        // 不 join：这里跑在 CDP 回调线程上，同步等发送完成会阻塞自己的接收循环
        socket.sendText(text, true).whenComplete((r, ex) -> {
            if (ex == null) {
                sendFailures.set(0);
                return;
            }
            if (sendFailures.incrementAndGet() >= 3) {
                markDead("连续发送失败：" + ex.getMessage());
            }
            log.debug("CDP 发送失败 {}: {}", msg.get("method"), ex.getMessage());
        });
    }

    private void emitState() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("type", "state");
        state.put("listening", listening);
        state.put("url", currentUrl);
        state.put("width", deviceWidth);
        state.put("height", deviceHeight);
        emit(state);
    }

    private void emit(Map<String, Object> msg) {
        Consumer<String> out = sink;
        if (closed || !attached || out == null) {
            return;
        }
        try {
            out.accept(mapper.writeValueAsString(msg));
        } catch (Exception ex) {
            log.debug("转发前端失败: {}", ex.getMessage());
        }
    }

    @Override
    public void close() {
        closed = true;
        cancelSchedules();
        WebSocket socket = ws;
        if (socket != null) {
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
            } catch (Exception ex) {
                socket.abort();
            }
        }
    }

    /** 取消本会话挂的两个周期任务，防止静态调度池累积僵尸任务。 */
    private void cancelSchedules() {
        java.util.concurrent.ScheduledFuture<?> watchdog = frameWatchdog;
        if (watchdog != null) {
            watchdog.cancel(false);
        }
        java.util.concurrent.ScheduledFuture<?> fallback = shotFallback;
        if (fallback != null) {
            fallback.cancel(false);
        }
    }

    /** 通道已死：标记关闭并通知槽位管理器重建，否则前端会一直显示「已连接」却收不到任何画面。 */
    private void markDead(String reason) {
        if (closed) {
            return;
        }
        closed = true;
        cancelSchedules();
        log.warn("{} 采集通道失效：{}", terminalCode, reason);
        Runnable callback = onDead;
        if (callback != null) {
            try {
                callback.run();
            } catch (Exception ignore) {
                // 回调失败不影响后续重建
            }
        }
    }

    private class ChromeListener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String msg = buffer.toString();
                buffer.setLength(0);
                try {
                    handleChrome(msg);
                } catch (Exception ex) {
                    log.debug("处理 CDP 消息失败: {}", ex.getMessage());
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            markDead("页面调试通道已断开：" + reason);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            markDead("CDP 通道异常：" + error.getMessage());
        }
    }
}
