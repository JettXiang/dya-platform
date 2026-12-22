package com.collect.platform.report;

import com.collect.platform.security.UserContext;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 日报统计与采集日报 CSV 生成。
 */
@Service
public class ReportService {

    private final ReportRepository repo;

    public ReportService(ReportRepository repo) {
        this.repo = repo;
    }

    /** 今日总览：以 videos 实时入库为准，不依赖排班/批次/日终流程。 */
    public Map<String, Object> daily(String date) {
        LocalDate d = LocalDate.parse(date);
        Timestamp from = Timestamp.valueOf(d.atStartOfDay());
        Timestamp to = Timestamp.valueOf(d.plusDays(1).atStartOfDay());
        Timestamp prevFrom = Timestamp.valueOf(d.minusDays(1).atStartOfDay());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date);

        Map<String, Object> today = repo.videoSummary(from, to);
        Map<String, Object> prev = repo.videoSummary(prevFrom, from);
        out.put("videos", number(today.get("videos")));
        out.put("authors", number(today.get("authors")));
        out.put("last_at", epochMs(today.get("last_at")));
        out.put("prev_videos", number(prev.get("videos")));
        out.put("prev_authors", number(prev.get("authors")));

        Map<String, Object> upload = new LinkedHashMap<>();
        upload.put("pending", 0L);
        upload.put("uploaded", 0L);
        upload.put("failed", 0L);
        for (Map<String, Object> row : repo.statusCounts(from, to)) {
            upload.put(String.valueOf(row.get("status")), number(row.get("n")));
        }
        out.put("upload", upload);

        long hit = 0;
        long miss = 0;
        long untagged = 0;
        for (Map<String, Object> row : repo.keywordCounts(from, to)) {
            long n = number(row.get("n"));
            Object k = row.get("keyword_hit");
            if (k == null) {
                untagged += n;
            } else if (number(k) == 1) {
                hit += n;
            } else {
                miss += n;
            }
        }
        Map<String, Object> keyword = new LinkedHashMap<>();
        keyword.put("hit", hit);
        keyword.put("miss", miss);
        keyword.put("untagged", untagged);
        out.put("keyword", keyword);

        long[] hourly = new long[24];
        for (Map<String, Object> row : repo.hourlyCounts(from, to)) {
            int h = (int) number(row.get("h"));
            if (h >= 0 && h < 24) {
                hourly[h] = number(row.get("n"));
            }
        }
        List<Long> hourlyList = new ArrayList<>();
        for (long n : hourly) {
            hourlyList.add(n);
        }
        out.put("hourly", hourlyList);

        // 终端明细：终端表为准，视频里出现但未登记的终端也补一行
        Map<String, Map<String, Object>> aggByCode = new LinkedHashMap<>();
        for (Map<String, Object> agg : repo.terminalAgg(from, to)) {
            aggByCode.put(String.valueOf(agg.get("terminal_code")), agg);
        }
        List<Map<String, Object>> terminalRows = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        for (Map<String, Object> t : repo.terminals()) {
            String code = String.valueOf(t.get("code"));
            listed.add(code);
            Map<String, Object> row = terminalRow(code, t.get("name"), t.get("owner_code"), aggByCode.get(code));
            row.put("cpu_pct", t.get("cpu_pct"));
            row.put("mem_pct", t.get("mem_pct"));
            row.put("disk_pct", t.get("disk_pct"));
            terminalRows.add(row);
        }
        for (Map.Entry<String, Map<String, Object>> e : aggByCode.entrySet()) {
            if (!listed.contains(e.getKey())) {
                terminalRows.add(terminalRow(e.getKey(), "未登记终端", null, e.getValue()));
            }
        }
        out.put("terminals", terminalRows);

        // 今日排班 + 各账号今日入库
        Map<String, Long> scheduleCount = new LinkedHashMap<>();
        scheduleCount.put("work", 0L);
        scheduleCount.put("leave", 0L);
        scheduleCount.put("vacation", 0L);
        scheduleCount.put("unset", 0L);
        List<Map<String, Object>> accounts = new ArrayList<>();
        for (Map<String, Object> row : repo.accountRows(d, from, to)) {
            Object status = row.get("status");
            scheduleCount.merge(status == null ? "unset" : String.valueOf(status), 1L, Long::sum);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("account_code", row.get("account_code"));
            item.put("name", row.get("name"));
            item.put("status", status);
            item.put("note", row.get("note"));
            item.put("videos", number(row.get("videos")));
            accounts.add(item);
        }
        Map<String, Object> schedule = new LinkedHashMap<>(scheduleCount);
        schedule.put("accounts", accounts);
        out.put("schedule", schedule);

        return out;
    }

    private static Map<String, Object> terminalRow(String code, Object name, Object ownerCode,
                                                   Map<String, Object> agg) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("code", code);
        item.put("name", name);
        item.put("owner_code", ownerCode);
        item.put("videos", agg == null ? 0L : number(agg.get("videos")));
        item.put("authors", agg == null ? 0L : number(agg.get("authors")));
        item.put("feed_videos", agg == null ? 0L : number(agg.get("feed_videos")));
        item.put("search_videos", agg == null ? 0L : number(agg.get("search_videos")));
        item.put("last_at", agg == null ? null : epochMs(agg.get("last_at")));
        return item;
    }

    private static Long epochMs(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.getTime();
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        }
        if (value instanceof java.util.Date dt) {
            return dt.getTime();
        }
        return null;
    }

    /** 采集日报 CSV：按采集人汇总当天入库量、任务完成率，可直接用 Excel 打开。 */
    public String collectionCsv(String date) {
        LocalDate d = (date == null || date.isBlank()) ? LocalDate.now() : LocalDate.parse(date.trim());
        Timestamp from = Timestamp.valueOf(d.atStartOfDay());
        Timestamp to = Timestamp.valueOf(d.plusDays(1).atStartOfDay());
        UserContext me = UserContext.get();
        boolean admin = me != null && ("admin".equalsIgnoreCase(me.getRole())
                || "uploader".equalsIgnoreCase(me.getRole()));
        String collectorCode = admin || me == null ? null : me.getCode();

        List<Map<String, Object>> rows = repo.exportRows(from, to, collectorCode);

        Map<String, Map<String, Object>> tasks = new LinkedHashMap<>();
        for (Map<String, Object> t : repo.listTaskRows(d)) {
            tasks.put(String.valueOf(t.get("collector_code")), t);
        }

        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        StringBuilder csv = new StringBuilder();
        csv.append("日期,采集人编码,采集人,采集终端,采集视频数,作者数,已上传,待上传,上传失败,任务目标,完成率,首次采集,最后采集\n");
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String code = String.valueOf(row.get("collected_by"));
            seen.add(code);
            csv.append(rowLine(d, fmt, code, row.get("collector_name"), row.get("terminals"),
                    number(row.get("video_count")), number(row.get("author_count")),
                    number(row.get("uploaded")), number(row.get("pending")), number(row.get("failed")),
                    tasks.get(code), row.get("first_at"), row.get("last_at")));
        }
        // 有任务但当天没采到数据的采集员也要出现在日报里
        for (Map.Entry<String, Map<String, Object>> e : tasks.entrySet()) {
            if (seen.contains(e.getKey())) {
                continue;
            }
            Map<String, Object> t = e.getValue();
            csv.append(rowLine(d, fmt, e.getKey(), t.get("collector_name"), "",
                    0, 0, 0, 0, 0, t, null, null));
        }
        return csv.toString();
    }

    private static String rowLine(LocalDate d, DateTimeFormatter fmt, String code, Object collectorName,
                                  Object terminals, long videos, long authors, long uploaded,
                                  long pending, long failed, Map<String, Object> task,
                                  Object firstAt, Object lastAt) {
        long target = task == null ? 0 : number(task.get("target_count"));
        String rate = target > 0 ? Math.min(100, Math.round(videos * 100.0 / target)) + "%" : "—";
        return csvCell(d) + "," + csvCell(code) + "," + csvCell(collectorName) + ","
                + csvCell(terminals) + "," + videos + "," + authors + "," + uploaded + ","
                + pending + "," + failed + "," + target + "," + rate + ","
                + csvCell(time(firstAt, fmt)) + "," + csvCell(time(lastAt, fmt)) + "\n";
    }

    private static long number(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static String time(Object v, DateTimeFormatter fmt) {
        if (v == null) {
            return "";
        }
        if (v instanceof Timestamp ts) {
            return ts.toLocalDateTime().format(fmt);
        }
        if (v instanceof LocalDateTime ldt) {
            return ldt.format(fmt);
        }
        return String.valueOf(v);
    }

    private static String csvCell(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
