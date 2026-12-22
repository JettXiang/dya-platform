package com.collect.platform.report;

import com.collect.platform.common.Result;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {

    private final ReportService service;
    private final DailyReportService dailyReportService;

    public ReportController(ReportService service, DailyReportService dailyReportService) {
        this.service = service;
        this.dailyReportService = dailyReportService;
    }

    @GetMapping("/daily")
    public Result<Map<String, Object>> daily(@RequestParam String date) {
        return Result.ok(service.daily(date));
    }

    /** 每日运行报告（前一自然日）：已生成则读缓存，没有则即时生成。 */
    @GetMapping("/daily-run")
    public Result<Map<String, Object>> dailyRun(@RequestParam(required = false) String date) {
        return Result.ok(dailyReportService.getOrGenerate(day(date, 1)));
    }

    /** 手动重新生成每日运行报告。 */
    @org.springframework.web.bind.annotation.PostMapping("/daily-run/generate")
    public Result<Map<String, Object>> generateDailyRun(@RequestParam(required = false) String date) {
        return Result.ok(dailyReportService.generateAndStore(day(date, 1), false));
    }

    /** 夜间试点指标：窗口 = date 22:00 ~ date+1 02:00，对照白天 09:30–18:30 基线。 */
    @GetMapping("/night-experiment")
    public Result<Map<String, Object>> nightExperiment(@RequestParam(required = false) String date) {
        return Result.ok(dailyReportService.nightExperiment(day(date, 0)));
    }

    /** 日期参数：缺省时 offsetDays=-1 取昨天（日报），0 取今天。 */
    private static java.time.LocalDate day(String date, int offsetDays) {
        try {
            if (date != null && !date.isBlank()) {
                return java.time.LocalDate.parse(date.trim());
            }
        } catch (Exception ignore) {
            // 非法日期回退默认
        }
        return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(offsetDays);
    }

    /** 采集日报 CSV：按采集人汇总当天入库量、任务完成率，可直接用 Excel 打开。 */
    @GetMapping("/collection-export")
    public void collectionExport(@RequestParam(required = false) String date,
                                 HttpServletResponse response) throws IOException {
        String csv = service.collectionCsv(date);
        String day = (date == null || date.isBlank()) ? java.time.LocalDate.now().toString() : date.trim();
        String filename = "collection-report-" + day + ".csv";
        response.setCharacterEncoding("UTF-8");
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        response.getOutputStream().write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
        response.getOutputStream().write(csv.getBytes(StandardCharsets.UTF_8));
    }
}
