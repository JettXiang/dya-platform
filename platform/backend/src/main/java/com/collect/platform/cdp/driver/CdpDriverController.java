package com.collect.platform.cdp.driver;

import com.collect.platform.cdp.CdpTerminalStore;
import com.collect.platform.cdp.CdpWebSocketHandler;
import com.collect.platform.common.ForbiddenException;
import com.collect.platform.common.Result;
import com.collect.platform.security.UserContext;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 下滑驱动的启停与状态查询。
 * 前端只负责展示，真正的下滑循环在后端跑，页面关掉也不影响采集。
 */
@RestController
@RequestMapping("/api/v1/cdp/driver")
public class CdpDriverController {

    private final CdpWebSocketHandler handler;
    private final CdpTerminalStore terminals;
    private final com.collect.platform.cdp.AccountBreakerService breakers;

    public CdpDriverController(CdpWebSocketHandler handler, CdpTerminalStore terminals,
                               com.collect.platform.cdp.AccountBreakerService breakers) {
        this.handler = handler;
        this.terminals = terminals;
        this.breakers = breakers;
    }

    @PostMapping("/{terminalId}/{slot}/start")
    public Result<Map<String, Object>> start(@PathVariable String terminalId, @PathVariable String slot,
                                             @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> terminal = resolve(terminalId);
        if (breakers.isTripped(terminalId)) {
            return Result.fail("账号级熔断中：该终端今日已停采只养号，次日自动恢复或由管理员解除");
        }
        String keyword = body == null ? null : text(body.get("keyword"));
        String mode = body == null ? null : text(body.get("mode"));
        try {
            CdpScrollDriver driver = handler.driverFor(terminalId, normalizeSlot(slot), collectorOf(terminal));
            return Result.ok(driver.start(keyword, mode));
        } catch (IllegalStateException ex) {
            return Result.fail(ex.getMessage());
        }
    }

    @PostMapping("/{terminalId}/{slot}/stop")
    public Result<Map<String, Object>> stop(@PathVariable String terminalId, @PathVariable String slot,
                                            @RequestBody(required = false) Map<String, Object> body) {
        resolve(terminalId);
        String slotName = normalizeSlot(slot);
        String reason = body == null ? null : text(body.get("reason"));
        // 没创建过驱动就直接返回未启动，避免 stop 顺手造一个出来
        Map<String, Object> stopped = handler.stopDriver(terminalId, slotName, reason);
        return Result.ok(stopped != null ? stopped : idleStatus(terminalId, slotName));
    }

    @GetMapping("/{terminalId}/{slot}")
    public Result<Map<String, Object>> status(@PathVariable String terminalId, @PathVariable String slot) {
        resolve(terminalId);
        String slotName = normalizeSlot(slot);
        Map<String, Object> status = handler.driverStatus(terminalId, slotName);
        return Result.ok(status != null ? status : idleStatus(terminalId, slotName));
    }

    private static Map<String, Object> idleStatus(String terminalId, String slot) {
        Map<String, Object> idle = new LinkedHashMap<>();
        idle.put("terminalId", terminalId);
        idle.put("slot", slot);
        idle.put("state", "IDLE");
        idle.put("message", "未启动");
        idle.put("screens", 0);
        idle.put("keyword", "");
        idle.put("delayMs", 0);
        idle.put("remainMs", 0);
        return idle;
    }

    /* ================= 内部 ================= */

    private Map<String, Object> resolve(String terminalId) {
        Map<String, Object> terminal = terminals.byCode(terminalId);
        if (terminal == null) {
            throw new IllegalArgumentException("采集终端不存在：" + terminalId);
        }
        UserContext me = UserContext.get();
        if (me == null) {
            throw new ForbiddenException("terminal_forbidden", "未登录");
        }
        if ("admin".equalsIgnoreCase(me.getRole())) {
            return terminal;
        }
        if (!Objects.equals(String.valueOf(terminal.get("owner_code")), me.getCode())) {
            throw new ForbiddenException("terminal_forbidden", "无权操作该采集终端");
        }
        return terminal;
    }

    /** 入库归属：终端绑定账号优先，未绑定用当前操作人。 */
    private String collectorOf(Map<String, Object> terminal) {
        if (terminal != null) {
            Object owner = terminal.get("owner_code");
            if (owner != null && !String.valueOf(owner).isBlank()) {
                return String.valueOf(owner);
            }
        }
        UserContext me = UserContext.get();
        return me == null ? "" : String.valueOf(me.getCode());
    }

    private static String normalizeSlot(String slot) {
        String s = slot == null ? "" : slot.trim();
        if (!"feed".equals(s) && !"search".equals(s)) {
            throw new IllegalArgumentException("槽位只能是 feed 或 search");
        }
        return s;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
