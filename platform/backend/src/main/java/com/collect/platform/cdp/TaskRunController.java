package com.collect.platform.cdp;

import com.collect.platform.common.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务级执行日志查询：任务列表 + 当日汇总（成功率、计数、异常分布）。
 */
@RestController
@RequestMapping("/api/v1/cdp/task-runs")
public class TaskRunController {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final TaskRunRepository repo;

    public TaskRunController(TaskRunRepository repo) {
        this.repo = repo;
    }

    @GetMapping
    public Result<Map<String, Object>> list(@RequestParam(required = false) String date,
                                            @RequestParam(required = false) String terminalCode,
                                            @RequestParam(required = false) String slot,
                                            @RequestParam(required = false) String status,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) Integer page,
                                            @RequestParam(required = false) Integer size) {
        LocalDate day = parseDate(date);
        int p = page == null || page < 1 ? 1 : page;
        int s = size == null || size < 1 ? 20 : Math.min(size, 200);
        long total = repo.countByDate(day, terminalCode, slot, status, keyword);
        List<Map<String, Object>> rows = repo.pageByDate(day, terminalCode, slot, status, keyword,
                s, (p - 1) * s);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", day.toString());
        out.put("total", total);
        out.put("page", p);
        out.put("size", s);
        out.put("rows", rows);
        return Result.ok(out);
    }

    @GetMapping("/summary")
    public Result<Map<String, Object>> summary(@RequestParam(required = false) String date) {
        LocalDate day = parseDate(date);
        Map<String, Object> row = new LinkedHashMap<>(repo.summaryByDate(day));
        long success = num(row.get("success"));
        long failed = num(row.get("failed"));
        long stopped = num(row.get("stopped"));
        long finished = success + failed + stopped;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", day.toString());
        out.put("tasks", num(row.get("tasks")));
        out.put("success", success);
        out.put("failed", failed);
        out.put("stopped", stopped);
        out.put("running", num(row.get("running")));
        out.put("success_rate", finished > 0 ? Math.round(success * 1000.0 / finished) / 10.0 : null);
        out.put("raw", num(row.get("raw")));
        out.put("valid", num(row.get("valid")));
        out.put("dup", num(row.get("dup")));
        out.put("inserted", num(row.get("inserted")));
        out.put("insert_failed", num(row.get("insert_failed")));
        out.put("avg_duration_sec", num(row.get("avg_duration_sec")));
        out.put("errors", repo.errorDistribution(day));
        return Result.ok(out);
    }

    private static LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) {
            return LocalDate.now(ZONE);
        }
        try {
            return LocalDate.parse(date.trim());
        } catch (Exception ex) {
            return LocalDate.now(ZONE);
        }
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
