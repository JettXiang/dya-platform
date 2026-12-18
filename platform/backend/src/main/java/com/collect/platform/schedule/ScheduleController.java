package com.collect.platform.schedule;

import com.collect.platform.audit.Audited;
import com.collect.platform.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/schedules")
public class ScheduleController {

    private final ScheduleService service;

    public ScheduleController(ScheduleService service) {
        this.service = service;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam String date) {
        return Result.ok(service.list(date));
    }

    /** 当前登录账号是否有排班修改权限（前端据此隐藏写操作）。 */
    @GetMapping("/permission")
    public Result<Map<String, Object>> permission() {
        return Result.ok(Map.of("canEdit", service.canEdit()));
    }

    @PutMapping
    @Audited("改排班")
    public Result<Void> upsert(@RequestBody Map<String, Object> body) {
        service.upsert(body);
        return Result.ok(null);
    }

    /** 清除某天手动排班，恢复自动推导。 */
    @DeleteMapping
    @Audited("清除手动排班")
    public Result<Void> deleteManual(@RequestParam String date, @RequestParam String accountCode) {
        service.deleteManual(date, accountCode);
        return Result.ok(null);
    }

    /* ================= 每周上班日规则 ================= */

    @GetMapping("/weekly")
    public Result<List<Map<String, Object>>> weekly() {
        return Result.ok(service.listWeekly());
    }

    @PutMapping("/weekly")
    @Audited("改周排班")
    public Result<Void> saveWeekly(@RequestBody Map<String, Object> body) {
        service.saveWeekly(body);
        return Result.ok(null);
    }

    @DeleteMapping("/weekly/{accountCode}")
    @Audited("删除周排班")
    public Result<Void> deleteWeekly(@PathVariable String accountCode) {
        service.deleteWeekly(accountCode);
        return Result.ok(null);
    }

    /* ================= 节假日 / 补班日 ================= */

    @GetMapping("/calendar")
    public Result<List<Map<String, Object>>> calendar() {
        return Result.ok(service.listCalendar());
    }

    @PostMapping("/calendar")
    @Audited("改排班日历")
    public Result<Void> saveCalendar(@RequestBody Map<String, Object> body) {
        service.saveCalendar(body);
        return Result.ok(null);
    }

    @DeleteMapping("/calendar/{date}")
    @Audited("删除排班日历")
    public Result<Void> deleteCalendar(@PathVariable String date) {
        service.deleteCalendar(date);
        return Result.ok(null);
    }
}
