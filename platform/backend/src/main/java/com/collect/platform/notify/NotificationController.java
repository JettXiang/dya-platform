package com.collect.platform.notify;

import com.collect.platform.audit.Audited;
import com.collect.platform.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService service;

    public NotificationController(NotificationService service) {
        this.service = service;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        return Result.ok(service.list());
    }

    @PostMapping("/{id}/read")
    @Audited("通知已读")
    public Result<Void> read(@PathVariable long id) {
        service.read(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/status")
    @Audited("更新告警状态")
    public Result<Void> updateStatus(@PathVariable long id, @RequestBody Map<String, Object> body) {
        service.updateStatus(id, body == null ? null : text(body.get("status")),
                body == null ? null : text(body.get("note")));
        return Result.ok(null);
    }

    private static String text(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    @PostMapping("/read-all")
    @Audited("通知全部已读")
    public Result<Void> readAll() {
        service.readAll();
        return Result.ok(null);
    }

    @PostMapping("/read-batch")
    @Audited("通知批量已读")
    public Result<Void> readBatch(@RequestBody Map<String, Object> body) {
        service.readBatch(ids(body));
        return Result.ok(null);
    }

    @DeleteMapping("/{id}")
    @Audited("通知删除")
    public Result<Void> hide(@PathVariable long id) {
        service.hide(id);
        return Result.ok(null);
    }

    @PostMapping("/delete-batch")
    @Audited("通知批量删除")
    public Result<Void> hideBatch(@RequestBody Map<String, Object> body) {
        service.hideBatch(ids(body));
        return Result.ok(null);
    }

    @PostMapping("/delete-all")
    @Audited("通知全部删除")
    public Result<Void> hideAll() {
        service.hideAll();
        return Result.ok(null);
    }

    @PostMapping
    @Audited("发送通知")
    public Result<Void> create(@RequestBody Map<String, Object> body) {
        service.create(body);
        return Result.ok(null);
    }

    private static List<Long> ids(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("ids");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Number n) {
                ids.add(n.longValue());
            }
        }
        return ids;
    }
}
