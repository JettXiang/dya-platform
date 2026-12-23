package com.collect.platform.quality;

import com.collect.platform.common.BadRequestException;
import com.collect.platform.security.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 每日 50 条人工抽检：自动抽样、后台逐条标注、统计人工口径主题准确率。
 */
@Service
public class SpotCheckService {

    private static final Logger log = LoggerFactory.getLogger(SpotCheckService.class);
    static final int SAMPLE_SIZE = 50;
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbc;

    public SpotCheckService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 每天 00:20 自动为前一天生成抽检批次；重复执行幂等。 */
    @Scheduled(cron = "0 20 0 * * *", zone = "Asia/Shanghai")
    public void generateYesterday() {
        try {
            LocalDate date = LocalDate.now(CN).minusDays(1);
            int inserted = ensureBatch(date);
            log.info("人工抽检批次生成完成 date={} inserted={}", date, inserted);
        } catch (Exception ex) {
            log.warn("人工抽检批次生成失败: {}", ex.getMessage());
        }
    }

    @Transactional
    public Map<String, Object> getOrCreate(LocalDate date) {
        ensureBatch(date);
        return batch(date);
    }

    @Transactional
    public Map<String, Object> generate(LocalDate date) {
        ensureBatch(date);
        return batch(date);
    }

    private int ensureBatch(LocalDate date) {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM video_spot_checks WHERE check_date = ?", Integer.class, date);
        if (exists != null && exists > 0) {
            return 0;
        }
        Timestamp start = Timestamp.valueOf(date.atStartOfDay());
        Timestamp end = Timestamp.valueOf(date.plusDays(1).atStartOfDay());
        return jdbc.update("""
                INSERT IGNORE INTO video_spot_checks
                  (check_date, video_id, aweme_id, title, cover_url, source_url, author_nickname, mix_name,
                   has_ai, ai_signal, aigc_label_type, search_keyword, keyword_hit, slot, quality_score, verdict)
                SELECT ?, v.id, v.aweme_id, v.title, v.cover_url, v.url, v.author_nickname, v.mix_name,
                       v.has_ai, v.ai_signal, v.aigc_label_type, v.search_keyword, v.keyword_hit, v.slot,
                       v.quality_score, 'PENDING'
                FROM videos v
                WHERE v.collected_at >= ? AND v.collected_at < ?
                ORDER BY RAND()
                LIMIT ?
                """, date, start, end, SAMPLE_SIZE);
    }

    public Map<String, Object> batch(LocalDate date) {
        Map<String, Object> summaryRow = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(verdict = 'RELEVANT'), 0) AS relevant,
                       COALESCE(SUM(verdict = 'IRRELEVANT'), 0) AS irrelevant,
                       COALESCE(SUM(verdict = 'PENDING'), 0) AS pending
                FROM video_spot_checks WHERE check_date = ?
                """, date);
        long total = num(summaryRow.get("total"));
        long relevant = num(summaryRow.get("relevant"));
        long irrelevant = num(summaryRow.get("irrelevant"));
        long pending = num(summaryRow.get("pending"));
        long checked = relevant + irrelevant;
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", total);
        summary.put("checked", checked);
        summary.put("relevant", relevant);
        summary.put("irrelevant", irrelevant);
        summary.put("pending", pending);
        summary.put("accuracy_rate", checked == 0 ? null : Math.round(relevant * 1000.0 / checked) / 10.0);
        summary.put("sample_target", SAMPLE_SIZE);

        List<Map<String, Object>> items = jdbc.queryForList("""
                SELECT id, check_date, video_id, aweme_id, title, cover_url, source_url,
                       author_nickname, mix_name, has_ai, ai_signal, aigc_label_type, search_keyword,
                       keyword_hit, slot, quality_score, verdict, reason, checked_by,
                       DATE_FORMAT(checked_at, '%Y-%m-%d %H:%i:%s') AS checked_at
                FROM video_spot_checks
                WHERE check_date = ?
                ORDER BY FIELD(verdict, 'PENDING', 'RELEVANT', 'IRRELEVANT'), id ASC
                """, date);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());
        out.put("summary", summary);
        out.put("items", items);
        return out;
    }

    @Transactional
    public Map<String, Object> review(long id, String verdict, String reason) {
        if (verdict == null || verdict.isBlank()) {
            throw new BadRequestException("INVALID_VERDICT", "请选择相关或不相关");
        }
        String v = verdict.trim().toUpperCase();
        if (!List.of("RELEVANT", "IRRELEVANT", "PENDING").contains(v)) {
            throw new BadRequestException("INVALID_VERDICT", "标注结果不合法");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT check_date FROM video_spot_checks WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BadRequestException("NOT_FOUND", "抽检记录不存在");
        }
        LocalDate date = toLocalDate(rows.get(0).get("check_date"));
        String trimmed = reason == null ? null : reason.trim();
        if (trimmed != null && trimmed.length() > 255) {
            trimmed = trimmed.substring(0, 255);
        }
        UserContext ctx = UserContext.get();
        String code = ctx == null ? "system" : ctx.getCode();
        if ("PENDING".equals(v)) {
            jdbc.update("UPDATE video_spot_checks SET verdict = 'PENDING', reason = NULL, checked_by = NULL, checked_at = NULL WHERE id = ?", id);
        } else {
            jdbc.update("UPDATE video_spot_checks SET verdict = ?, reason = ?, checked_by = ?, checked_at = NOW(3) WHERE id = ?",
                    v, trimmed, code, id);
        }
        return batch(date);
    }

    private static LocalDate toLocalDate(Object v) {
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (v instanceof java.util.Date d) {
            return new java.sql.Date(d.getTime()).toLocalDate();
        }
        return LocalDate.parse(String.valueOf(v).substring(0, 10));
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
