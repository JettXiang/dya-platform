package com.collect.platform.quality;

import com.collect.platform.common.BadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 候选池：官方 AI 声明但缺少短剧形态、且质量分未达自动转正阈值的内容。
 */
@Service
public class CandidatePoolService {

    private final JdbcTemplate jdbc;

    public CandidatePoolService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> summary() {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COALESCE(SUM(status = 'CANDIDATE'), 0) AS pending,
                       COALESCE(SUM(status = 'PROMOTED'), 0) AS promoted,
                       COALESCE(ROUND(AVG(CASE WHEN status = 'CANDIDATE' THEN quality_score END), 1), 0) AS avg_score,
                       COALESCE(SUM(created_at >= DATE_SUB(NOW(3), INTERVAL 1 DAY)), 0) AS today_new,
                       COALESCE(SUM(CASE WHEN quality_score >= 50 THEN 1 ELSE 0 END), 0) AS near_promote
                FROM video_candidates
                """);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pending", num(row.get("pending")));
        out.put("promoted", num(row.get("promoted")));
        out.put("avg_score", row.get("avg_score") instanceof Number n ? n.doubleValue() : 0.0);
        out.put("today_new", num(row.get("today_new")));
        out.put("near_promote", num(row.get("near_promote")));
        out.put("promote_score", 60);
        return out;
    }

    public Map<String, Object> list(String status, String keyword, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, size));
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            String s = status.trim().toUpperCase();
            if (!List.of("CANDIDATE", "PROMOTED").contains(s)) {
                throw new BadRequestException("INVALID_STATUS", "候选状态只支持 CANDIDATE / PROMOTED");
            }
            where.append(" AND status = ?");
            args.add(s);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (title LIKE ? OR author_nickname LIKE ? OR search_keyword LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM video_candidates" + where, Long.class, args.toArray());
        List<Object> queryArgs = new ArrayList<>(args);
        queryArgs.add(safeSize);
        queryArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> items = jdbc.queryForList("""
                SELECT id, aweme_id, title, cover_url, source_url, author_nickname, mix_name,
                       has_ai, ai_signal, digg_count, comment_count, quality_score, score_detail,
                       status, slot, search_keyword, keyword_hit, collected_by,
                       DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at,
                       DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at,
                       DATE_FORMAT(promoted_at, '%Y-%m-%d %H:%i:%s') AS promoted_at
                FROM video_candidates
                """ + where + " ORDER BY quality_score DESC, id DESC LIMIT ? OFFSET ?", queryArgs.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("page", safePage);
        out.put("size", safeSize);
        out.put("items", items);
        out.put("score_threshold", 60);
        return out;
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
