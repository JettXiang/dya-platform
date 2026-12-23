package com.collect.platform.cdp.schedule;

import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/**
 * 定时采集规则的业务校验。规则按「终端 + 槽位」唯一，保存即覆盖。
 */
@Service
public class CollectScheduleService {

    private static final java.util.regex.Pattern TIME_PATTERN =
            java.util.regex.Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d(:[0-5]\\d)?$");

    private final CollectScheduleRepository repo;

    public CollectScheduleService(CollectScheduleRepository repo) {
        this.repo = repo;
    }

    public List<Map<String, Object>> list(String terminalCode) {
        return repo.listByTerminal(terminalCode);
    }

    public Map<String, Object> save(Map<String, Object> body, String operator) {
        String terminal = text(body.get("terminalId"));
        String slot = text(body.get("slot"));
        if (terminal == null) {
            throw new IllegalArgumentException("terminalId 必填");
        }
        if (!"feed".equals(slot) && !"search".equals(slot)) {
            throw new IllegalArgumentException("槽位只能是 feed 或 search");
        }
        String weekdays = normalizeWeekdays(text(body.get("weekdays")));
        String start = text(body.get("startTime"));
        String end = text(body.get("endTime"));
        if (start == null || !TIME_PATTERN.matcher(start).matches()) {
            throw new IllegalArgumentException("开始时间格式应为 HH:mm");
        }
        if (end == null || !TIME_PATTERN.matcher(end).matches()) {
            throw new IllegalArgumentException("结束时间格式应为 HH:mm");
        }
        if (start.equals(end)) {
            throw new IllegalArgumentException("开始和结束时间不能相同");
        }
        String keyword = text(body.get("keyword"));
        if (keyword != null && keyword.length() > 64) {
            throw new IllegalArgumentException("关键词不能超过 64 个字符");
        }
        int enabled = Boolean.FALSE.equals(body.get("enabled")) ? 0 : 1;
        repo.upsert(terminal, slot, weekdays, start, end, keyword, enabled, operator);
        return repo.find(terminal, slot);
    }

    public Map<String, Object> byId(long id) {
        return repo.findById(id);
    }

    public void delete(long id) {
        repo.delete(id);
    }

    /**
     * 自动续跑是否允许：没有排班规则时沿用旧行为放行；有规则时必须启用且当前在窗口内，
     * 避免窗口结束后 search 驱动仍然自动续跑、然后被调度器立刻停掉的空转循环。
     */
    public boolean autoResumeAllowed(String terminalCode, String slot) {
        try {
            Map<String, Object> rule = repo.find(terminalCode, slot);
            if (rule == null) {
                return true;
            }
            Object en = rule.get("enabled");
            boolean enabled = en instanceof Boolean b ? b
                    : en instanceof Number n ? n.intValue() == 1
                    : "1".equals(String.valueOf(en)) || "true".equalsIgnoreCase(String.valueOf(en));
            if (!enabled) {
                return false;
            }
            LocalDateTime now = LocalDateTime.now();
            return inWindow(rule, now.getDayOfWeek(), now.toLocalTime());
        } catch (Exception ex) {
            return true;
        }
    }

    /** 当前时间是否落在规则窗口内；跨天规则（如 22:00-02:00）按「开始日」判断星期。 */
    public static boolean inWindow(Map<String, Object> rule, DayOfWeek dow, LocalTime time) {
        String weekdays = String.valueOf(rule.getOrDefault("weekdays", ""));
        boolean dayMatch = false;
        for (String part : weekdays.split(",")) {
            try {
                if (Integer.parseInt(part.trim()) == dow.getValue()) {
                    dayMatch = true;
                    break;
                }
            } catch (NumberFormatException ignore) {
                // 脏数据跳过
            }
        }
        if (!dayMatch) {
            return false;
        }
        LocalTime start = toTime(rule.get("start_time"));
        LocalTime end = toTime(rule.get("end_time"));
        if (start == null || end == null) {
            return false;
        }
        if (start.isBefore(end)) {
            return !time.isBefore(start) && time.isBefore(end);
        }
        // 跨天窗口
        return !time.isBefore(start) || time.isBefore(end);
    }

    /** MySQL TIME 可能以 java.sql.Time 或字符串返回，统一转 LocalTime。 */
    public static LocalTime toTime(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value);
        try {
            return LocalTime.parse(s.length() > 8 ? s.substring(0, 8) : s);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String normalizeWeekdays(String raw) {
        if (raw == null) {
            return "1,2,3,4,5";
        }
        StringBuilder out = new StringBuilder();
        for (String part : raw.split(",")) {
            try {
                int d = Integer.parseInt(part.trim());
                if (d < 1 || d > 7) {
                    throw new IllegalArgumentException("星期只能是 1-7");
                }
                if (out.length() > 0) {
                    out.append(',');
                }
                out.append(d);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("星期格式应为 1,2,3 这样的数字");
            }
        }
        if (out.length() == 0) {
            throw new IllegalArgumentException("至少选择一天");
        }
        return out.toString();
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
