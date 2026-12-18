package com.collect.platform.schedule;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 排班数据访问层：按天手动排班、每周固定上班日、节假日/补班日日历。
 */
@Repository
public class ScheduleRepository {

    private final JdbcTemplate jdbc;

    public ScheduleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 启用账号当天的手动排班（可能为空）+ 每周上班日规则。 */
    public List<Map<String, Object>> listByDate(LocalDate date) {
        return jdbc.queryForList("""
                SELECT a.code AS account_code, a.id AS account_id, u.name,
                       s.status AS manual_status, s.note, w.weekdays
                FROM accounts a
                JOIN users u ON u.id = a.user_id
                LEFT JOIN schedules s ON s.account_id = a.id AND s.`date` = ?
                LEFT JOIN weekly_schedules w ON w.account_id = a.id
                WHERE u.status = 1
                ORDER BY a.code
                """, date);
    }

    public Long findAccountIdOrNull(String accountCode) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM accounts WHERE code = ?", Long.class, accountCode);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 按用户编码（终端 owner_code）找绑定的账号。 */
    public Long findAccountIdByUserCode(String userCode) {
        List<Long> ids = jdbc.queryForList("""
                SELECT a.id FROM accounts a JOIN users u ON u.id = a.user_id
                WHERE u.code = ? ORDER BY a.id LIMIT 1
                """, Long.class, userCode);
        return ids.isEmpty() ? null : ids.get(0);
    }

    public void upsert(long accountId, LocalDate date, String status, Object note) {
        jdbc.update("""
                INSERT INTO schedules (account_id, `date`, status, note) VALUES (?,?,?,?)
                ON DUPLICATE KEY UPDATE status = VALUES(status), note = VALUES(note)
                """, accountId, date, status, note);
    }

    public int deleteManual(long accountId, LocalDate date) {
        return jdbc.update("DELETE FROM schedules WHERE account_id = ? AND `date` = ?", accountId, date);
    }

    public String manualStatus(long accountId, LocalDate date) {
        List<String> rows = jdbc.queryForList(
                "SELECT status FROM schedules WHERE account_id = ? AND `date` = ?", String.class, accountId, date);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /* ================= 每周上班日规则 ================= */

    public List<Map<String, Object>> listWeekly() {
        return jdbc.queryForList("""
                SELECT a.code AS account_code, u.name, w.weekdays
                FROM accounts a
                JOIN users u ON u.id = a.user_id
                LEFT JOIN weekly_schedules w ON w.account_id = a.id
                WHERE u.status = 1
                ORDER BY a.code
                """);
    }

    public String weeklyWeekdays(long accountId) {
        List<String> rows = jdbc.queryForList(
                "SELECT weekdays FROM weekly_schedules WHERE account_id = ?", String.class, accountId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void upsertWeekly(long accountId, String weekdays) {
        jdbc.update("""
                INSERT INTO weekly_schedules (account_id, weekdays) VALUES (?,?)
                ON DUPLICATE KEY UPDATE weekdays = VALUES(weekdays)
                """, accountId, weekdays);
    }

    public int deleteWeekly(long accountId) {
        return jdbc.update("DELETE FROM weekly_schedules WHERE account_id = ?", accountId);
    }

    /* ================= 节假日 / 补班日 ================= */

    public List<Map<String, Object>> listCalendar() {
        return jdbc.queryForList("""
                SELECT DATE_FORMAT(`date`, '%Y-%m-%d') AS `date`, kind, name
                FROM schedule_calendar ORDER BY `date`
                """);
    }

    public Map<String, Object> calendarEntry(LocalDate date) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT kind, name FROM schedule_calendar WHERE `date` = ?", date);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void upsertCalendar(LocalDate date, String kind, String name) {
        jdbc.update("""
                INSERT INTO schedule_calendar (`date`, kind, name) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE kind = VALUES(kind), name = VALUES(name)
                """, date, kind, name);
    }

    public int deleteCalendar(LocalDate date) {
        return jdbc.update("DELETE FROM schedule_calendar WHERE `date` = ?", date);
    }
}
