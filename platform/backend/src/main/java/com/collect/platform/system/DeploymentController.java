package com.collect.platform.system;

import com.collect.platform.cdp.TaskRunService;
import com.collect.platform.common.Result;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 版本与部署记录（轻量版）：每次正式部署记一条（版本、commit、构建/部署时间、部署人、单测结果、回滚版本）。
 * 写入仅管理员；读取登录即可。
 */
@RestController
@RequestMapping("/api/v1/system")
public class DeploymentController {

    private final JdbcTemplate jdbc;

    public DeploymentController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/version")
    public Result<Map<String, Object>> version() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", TaskRunService.APP_VERSION);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, version, commit_id, build_time,
                       DATE_FORMAT(deploy_time, '%Y-%m-%d %H:%i:%s') AS deploy_time,
                       deployer, test_result, deploy_status, rollback_version, note
                FROM app_deployments ORDER BY id DESC LIMIT 1
                """);
        out.put("latest", rows.isEmpty() ? null : rows.get(0));
        return Result.ok(out);
    }

    @GetMapping("/deployments")
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) Integer limit) {
        int n = limit == null || limit < 1 ? 20 : Math.min(limit, 100);
        return Result.ok(jdbc.queryForList("""
                SELECT id, version, commit_id, build_time,
                       DATE_FORMAT(deploy_time, '%Y-%m-%d %H:%i:%s') AS deploy_time,
                       deployer, test_result, deploy_status, rollback_version, note
                FROM app_deployments ORDER BY id DESC LIMIT ?
                """, n));
    }

    @PostMapping("/deployments")
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        String version = text(body.get("version"));
        if (version == null) {
            throw new IllegalArgumentException("version 必填");
        }
        jdbc.update("""
                INSERT INTO app_deployments
                  (version, commit_id, build_time, deployer, test_result, deploy_status, rollback_version, note)
                VALUES (?,?,?,?,?,?,?,?)
                """, version, text(body.get("commitId")), text(body.get("buildTime")),
                text(body.get("deployer")), text(body.get("testResult")),
                body.get("deployStatus") == null ? "SUCCESS" : String.valueOf(body.get("deployStatus")).trim(),
                text(body.get("rollbackVersion")), text(body.get("note")));
        return Result.ok(Map.of("ok", true));
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}
