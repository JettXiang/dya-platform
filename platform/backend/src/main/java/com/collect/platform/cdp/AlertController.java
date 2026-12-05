package com.collect.platform.cdp;

import com.collect.platform.common.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 采集告警查询：前端顶部横幅轮询当前活跃问题。
 */
@RestController
@RequestMapping("/api/v1/cdp/alerts")
public class AlertController {

    private final AlertMonitor monitor;

    public AlertController(AlertMonitor monitor) {
        this.monitor = monitor;
    }

    @GetMapping("/active")
    public Result<List<Map<String, Object>>> active() {
        return Result.ok(monitor.activeAlerts());
    }
}
