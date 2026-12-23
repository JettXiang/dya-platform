package com.collect.platform.quality;

import com.collect.platform.audit.Audited;
import com.collect.platform.common.BadRequestException;
import com.collect.platform.common.Result;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * P1 质量治理：候选池、每日人工抽检、选词加权与自动停用。
 */
@RestController
@RequestMapping("/api/v1/quality")
public class QualityController {

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private final CandidatePoolService candidatePoolService;
    private final SpotCheckService spotCheckService;
    private final KeywordGovernanceService keywordGovernanceService;
    private final QualityInspectionService qualityInspectionService;

    public QualityController(CandidatePoolService candidatePoolService,
                             SpotCheckService spotCheckService,
                             KeywordGovernanceService keywordGovernanceService,
                             QualityInspectionService qualityInspectionService) {
        this.candidatePoolService = candidatePoolService;
        this.spotCheckService = spotCheckService;
        this.keywordGovernanceService = keywordGovernanceService;
        this.qualityInspectionService = qualityInspectionService;
    }

    @GetMapping("/candidates/summary")
    public Result<Map<String, Object>> candidateSummary() {
        return Result.ok(candidatePoolService.summary());
    }

    @GetMapping("/candidates")
    public Result<Map<String, Object>> candidates(@RequestParam(required = false) String status,
                                                  @RequestParam(required = false) String keyword,
                                                  @RequestParam(required = false, defaultValue = "1") int page,
                                                  @RequestParam(required = false, defaultValue = "20") int size) {
        return Result.ok(candidatePoolService.list(status, keyword, page, size));
    }

    @GetMapping("/spot-checks")
    public Result<Map<String, Object>> spotChecks(@RequestParam(required = false) String date) {
        return Result.ok(spotCheckService.getOrCreate(parseDate(date)));
    }

    @PostMapping("/spot-checks/generate")
    public Result<Map<String, Object>> generateSpotChecks(@RequestParam(required = false) String date) {
        return Result.ok(spotCheckService.generate(parseDate(date)));
    }

    @PostMapping("/spot-checks/{id}/review")
    @Audited("人工抽检标注")
    public Result<Map<String, Object>> reviewSpotCheck(@PathVariable long id, @RequestBody Map<String, Object> body) {
        String verdict = body == null || body.get("verdict") == null ? null : String.valueOf(body.get("verdict"));
        String reason = body == null || body.get("reason") == null ? null : String.valueOf(body.get("reason"));
        return Result.ok(spotCheckService.review(id, verdict, reason));
    }

    @GetMapping("/keywords")
    public Result<List<Map<String, Object>>> keywords() {
        return Result.ok(keywordGovernanceService.keywords());
    }

    @PostMapping("/keywords/recalculate")
    @Audited("重算选词权重")
    public Result<Map<String, Object>> recalculateKeywords() {
        return Result.ok(keywordGovernanceService.recalculate());
    }

    @GetMapping("/inspections")
    public Result<List<Map<String, Object>>> inspections(@RequestParam(required = false, defaultValue = "14") int limit) {
        return Result.ok(qualityInspectionService.list(limit));
    }

    @PostMapping("/inspections/run")
    @Audited("执行质量巡检")
    public Result<Map<String, Object>> runInspection() {
        return Result.ok(qualityInspectionService.run("manual"));
    }

    private static LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) {
            return LocalDate.now(CN).minusDays(1);
        }
        try {
            return LocalDate.parse(date.trim());
        } catch (Exception ex) {
            throw new BadRequestException("INVALID_DATE", "日期格式应为 yyyy-MM-dd");
        }
    }
}
