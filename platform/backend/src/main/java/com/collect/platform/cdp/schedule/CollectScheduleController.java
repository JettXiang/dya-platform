package com.collect.platform.cdp.schedule;

import com.collect.platform.cdp.CdpTerminalStore;
import com.collect.platform.common.ForbiddenException;
import com.collect.platform.common.Result;
import com.collect.platform.security.UserContext;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 定时采集规则配置。权限与驱动一致：管理员或终端归属人。
 */
@RestController
@RequestMapping("/api/v1/cdp/schedules")
public class CollectScheduleController {

    private final CollectScheduleService service;
    private final CdpTerminalStore terminals;

    public CollectScheduleController(CollectScheduleService service, CdpTerminalStore terminals) {
        this.service = service;
        this.terminals = terminals;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam String terminalId) {
        resolve(terminalId);
        return Result.ok(service.list(terminalId));
    }

    @PostMapping
    public Result<Map<String, Object>> save(@RequestBody Map<String, Object> body) {
        String terminalId = text(body.get("terminalId"));
        if (terminalId == null) {
            throw new IllegalArgumentException("terminalId 必填");
        }
        resolve(terminalId);
        return Result.ok(service.save(body, me().getCode()));
    }

    @DeleteMapping("/{id}")
    public Result<Map<String, Object>> delete(@PathVariable long id) {
        Map<String, Object> rule = service.byId(id);
        if (rule == null) {
            throw new IllegalArgumentException("规则不存在");
        }
        resolve(String.valueOf(rule.get("terminal_code")));
        service.delete(id);
        return Result.ok(Map.of("deleted", true));
    }

    private Map<String, Object> resolve(String terminalId) {
        Map<String, Object> terminal = terminals.byCode(terminalId);
        if (terminal == null) {
            throw new IllegalArgumentException("采集终端不存在：" + terminalId);
        }
        UserContext ctx = me();
        if ("admin".equalsIgnoreCase(ctx.getRole())) {
            return terminal;
        }
        if (!Objects.equals(String.valueOf(terminal.get("owner_code")), ctx.getCode())) {
            throw new ForbiddenException("terminal_forbidden", "无权操作该采集终端");
        }
        return terminal;
    }

    private static UserContext me() {
        UserContext ctx = UserContext.get();
        if (ctx == null) {
            throw new ForbiddenException("terminal_forbidden", "未登录");
        }
        return ctx;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
