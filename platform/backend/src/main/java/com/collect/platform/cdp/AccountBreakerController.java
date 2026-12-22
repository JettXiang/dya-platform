package com.collect.platform.cdp;

import com.collect.platform.audit.Audited;
import com.collect.platform.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 账号级熔断查询与手动解除（解除仅管理员）。
 */
@RestController
@RequestMapping("/api/v1/cdp/account-breakers")
public class AccountBreakerController {

    private final AccountBreakerService service;

    public AccountBreakerController(AccountBreakerService service) {
        this.service = service;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> today() {
        return Result.ok(service.listToday());
    }

    @PostMapping("/{terminal}/release")
    @Audited("解除账号级熔断")
    public Result<Map<String, Object>> release(@PathVariable String terminal) {
        service.release(terminal);
        return Result.ok(Map.of("terminal", terminal, "released", true));
    }
}
