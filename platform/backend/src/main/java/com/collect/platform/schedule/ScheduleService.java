package com.collect.platform.schedule;

import com.collect.platform.common.ForbiddenException;
import com.collect.platform.security.UserContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class ScheduleService {

    private final ScheduleRepository repo;
    /** 能修改排班的账号白名单（默认向锦灏 INTERN01 / XJH2 INTERN01XJH2）。 */
    private final Set<String> editors;

    public ScheduleService(ScheduleRepository repo,
                           @Value("${app.schedule.editors:INTERN01,INTERN01XJH2}") String editors) {
        this.repo = repo;
        this.editors = Arrays.stream(editors.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toUpperCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    /** 当前登录账号是否能修改排班。 */
    public boolean canEdit() {
        UserContext me = UserContext.get();
        return me != null && canEdit(me.getCode());
    }

    public boolean canEdit(String code) {
        return code != null && editors.contains(code.trim().toUpperCase(Locale.ROOT));
    }

    private void requireEditor() {
        if (!canEdit()) {
            throw new ForbiddenException("forbidden", "只有向锦灏（INTERN01）/ XJH2（INTERN01XJH2）可以修改排班");
        }
    }

    /**
     * 某天排班列表：手动排班优先；没手动设置的按「每周上班日 + 节假日/补班日」自动推导。
     * 返回每行带 status（生效状态）、source（manual/auto/null）、auto_reason。
     */
    public List<Map<String, Object>> list(String date) {
        LocalDate d = LocalDate.parse(date);
        Map<String, Object> calendar = repo.calendarEntry(d);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : repo.listByDate(d)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("account_code", row.get("account_code"));
            item.put("name", row.get("name"));
            item.put("note", row.get("note"));
            Object manual = row.get("manual_status");
            if (manual != null) {
                item.put("status", String.valueOf(manual));
                item.put("source", "manual");
                item.put("auto_reason", null);
            } else {
                String[] derived = derive(text(row.get("weekdays")), calendar, d);
                item.put("status", derived[0]);
                item.put("source", derived[0] == null ? null : "auto");
                item.put("auto_reason", derived[1]);
            }
            out.add(item);
        }
        return out;
    }

    /** 手动按天排班（优先于周规则）。 */
    public void upsert(Map<String, Object> body) {
        requireEditor();
        String accountCode = String.valueOf(body.get("accountCode"));
        Object rawStatus = body.get("status");
        String status = rawStatus == null || String.valueOf(rawStatus).isBlank()
                ? null : String.valueOf(rawStatus).trim();
        if (status != null && !"work".equals(status) && !"leave".equals(status) && !"vacation".equals(status)) {
            throw new IllegalArgumentException("排班状态只能是 work / leave / vacation");
        }
        Long accountId = repo.findAccountIdOrNull(accountCode);
        if (accountId == null) {
            throw new IllegalArgumentException("账号不存在：" + accountCode);
        }
        LocalDate day = parseDate(body.get("date"));
        if (status == null) {
            // 清空选择 = 清除手动排班，恢复按周规则自动推导
            repo.deleteManual(accountId, day);
            return;
        }
        repo.upsert(accountId, day, status, body.get("note"));
    }

    /** 清除某天手动排班，恢复按周规则自动推导。 */
    public void deleteManual(String date, String accountCode) {
        requireEditor();
        Long accountId = repo.findAccountIdOrNull(accountCode);
        if (accountId == null) {
            throw new IllegalArgumentException("账号不存在：" + accountCode);
        }
        repo.deleteManual(accountId, parseDate(date));
    }

    /** 某账号某天的有效排班状态（告警判断用）：手动优先，其次周规则 + 节假日推导；未排班返回 null。 */
    public String effectiveStatusByUserCode(String userCode, LocalDate date) {
        Long accountId = repo.findAccountIdByUserCode(userCode);
        if (accountId == null) {
            return null;
        }
        String manual = repo.manualStatus(accountId, date);
        if (manual != null) {
            return manual;
        }
        String weekdays = repo.weeklyWeekdays(accountId);
        if (weekdays == null || weekdays.isBlank()) {
            return null;
        }
        return derive(weekdays, repo.calendarEntry(date), date)[0];
    }

    /**
     * 自动推导：仅对配置了每周上班日的账号生效。
     * 节假日→休假，补班日→在岗，其余按星期几是否在上班日里。
     * @return [status, reason]，未配置周规则时返回 [null, null]
     */
    private static String[] derive(String weekdays, Map<String, Object> calendar, LocalDate date) {
        if (weekdays == null || weekdays.isBlank()) {
            return new String[]{null, null};
        }
        if (calendar != null) {
            String kind = String.valueOf(calendar.get("kind"));
            String name = calendar.get("name") == null ? null : String.valueOf(calendar.get("name"));
            boolean hasName = name != null && !name.isBlank();
            if ("holiday".equals(kind)) {
                return new String[]{"vacation", hasName ? "节假日·" + name : "法定节假日"};
            }
            if ("workday".equals(kind)) {
                return new String[]{"work", hasName ? "补班·" + name : "补班日"};
            }
        }
        int dow = date.getDayOfWeek().getValue(); // 1=周一 ... 7=周日
        for (String part : weekdays.split(",")) {
            if (part.trim().equals(String.valueOf(dow))) {
                return new String[]{"work", "周规则"};
            }
        }
        return new String[]{"vacation", "周休"};
    }

    /* ================= 每周上班日规则 ================= */

    public List<Map<String, Object>> listWeekly() {
        return repo.listWeekly();
    }

    public void saveWeekly(Map<String, Object> body) {
        requireEditor();
        String accountCode = String.valueOf(body.get("accountCode"));
        Long accountId = repo.findAccountIdOrNull(accountCode);
        if (accountId == null) {
            throw new IllegalArgumentException("账号不存在：" + accountCode);
        }
        String weekdays = normalizeWeekdays(body.get("weekdays"));
        if (weekdays.isEmpty()) {
            throw new IllegalArgumentException("至少选择一天上班");
        }
        repo.upsertWeekly(accountId, weekdays);
    }

    public void deleteWeekly(String accountCode) {
        requireEditor();
        Long accountId = repo.findAccountIdOrNull(accountCode);
        if (accountId != null) {
            repo.deleteWeekly(accountId);
        }
    }

    private static String normalizeWeekdays(Object raw) {
        List<Integer> days = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                try {
                    days.add(Integer.parseInt(String.valueOf(item).trim()));
                } catch (NumberFormatException ignored) {
                    // 非法项直接忽略
                }
            }
        } else if (raw != null) {
            for (String part : String.valueOf(raw).split(",")) {
                try {
                    days.add(Integer.parseInt(part.trim()));
                } catch (NumberFormatException ignored) {
                    // 非法项直接忽略
                }
            }
        }
        return days.stream()
                .filter(d -> d >= 1 && d <= 7)
                .distinct()
                .sorted()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
    }

    /* ================= 节假日 / 补班日 ================= */

    public List<Map<String, Object>> listCalendar() {
        return repo.listCalendar();
    }

    public void saveCalendar(Map<String, Object> body) {
        requireEditor();
        LocalDate day = parseDate(body.get("date"));
        String kind = String.valueOf(body.get("kind"));
        if (!"holiday".equals(kind) && !"workday".equals(kind)) {
            throw new IllegalArgumentException("类型只能是 holiday（节假日）或 workday（补班日）");
        }
        String name = body.get("name") == null ? null : String.valueOf(body.get("name")).trim();
        if (name != null && name.isEmpty()) {
            name = null;
        }
        repo.upsertCalendar(day, kind, name);
    }

    public void deleteCalendar(String date) {
        requireEditor();
        repo.deleteCalendar(parseDate(date));
    }

    private static LocalDate parseDate(Object raw) {
        if (raw == null) {
            throw new IllegalArgumentException("日期必填");
        }
        try {
            return LocalDate.parse(String.valueOf(raw).trim());
        } catch (java.time.format.DateTimeParseException ex) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd");
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
