package com.collect.platform.notify;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 站内通知与已读状态的数据访问层。
 */
@Repository
public class NotificationRepository {

    private final JdbcTemplate jdbc;

    public NotificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listFor(long userId) {
        return jdbc.queryForList("""
                SELECT n.id, n.kind, n.title, n.body, n.created_at, n.require_next_day,
                       n.alert_key, n.severity, n.status, n.occurrences,
                       DATE_FORMAT(n.last_seen_at, '%Y-%m-%d %H:%i:%s') AS last_seen_at,
                       DATE_FORMAT(n.recovered_at, '%Y-%m-%d %H:%i:%s') AS recovered_at,
                       n.handled_by, n.handle_note,
                       (SELECT COUNT(*) FROM notification_reads r WHERE r.notification_id = n.id AND r.user_id = ?) AS read_flag
                FROM notifications n
                WHERE (n.scope = 'all' OR n.target_user_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM notification_hides h
                                  WHERE h.notification_id = n.id AND h.user_id = ?)
                ORDER BY n.id DESC LIMIT 50
                """, userId, userId, userId);
    }

    /** 同一告警键还有未结束的通知时合并更新：累加次数、刷新正文与最近发生时间。 */
    public boolean mergeOpenAlert(String alertKey, String title, String body, String severity) {
        int n = jdbc.update("""
                UPDATE notifications
                SET body = ?, occurrences = occurrences + 1, last_seen_at = NOW(3), severity = ?
                WHERE alert_key = ? AND kind = 'alert' AND status IN ('PENDING', 'PROCESSING')
                """, body, severity, alertKey);
        return n > 0;
    }

    /** 插入告警后补上 alert_key / severity / 初始状态（保留旧 insert 签名，兼容既有调用与单测）。 */
    public void tagLatestAlert(String alertKey, String title, String severity) {
        jdbc.update("""
                UPDATE notifications
                SET alert_key = ?, severity = ?, status = 'PENDING', occurrences = 1, last_seen_at = NOW(3)
                WHERE kind = 'alert' AND title = ? AND alert_key IS NULL
                ORDER BY id DESC LIMIT 1
                """, alertKey, severity, title);
    }

    /** 告警恢复：把该告警键下所有未结束记录标成已恢复。 */
    public void recoverAlert(String alertKey) {
        jdbc.update("""
                UPDATE notifications SET status = 'RECOVERED', recovered_at = NOW(3)
                WHERE alert_key = ? AND status IN ('PENDING', 'PROCESSING')
                """, alertKey);
    }

    /** 人工更新处置状态：PENDING / PROCESSING / RECOVERED / CLOSED。 */
    public int updateStatus(long id, String status, String handlerCode, String note) {
        return jdbc.update("""
                UPDATE notifications
                SET status = ?, handled_by = ?, handle_note = ?,
                    recovered_at = CASE WHEN ? IN ('RECOVERED', 'CLOSED') THEN COALESCE(recovered_at, NOW(3)) ELSE recovered_at END
                WHERE id = ?
                """, status, handlerCode, note, status, id);
    }

    public void markRead(long id, long userId) {
        jdbc.update("INSERT IGNORE INTO notification_reads (notification_id, user_id) VALUES (?,?)",
                id, userId);
    }

    /** 一键已读：当前用户可见且未隐藏的全部未读通知。 */
    public int markAllRead(long userId) {
        return jdbc.update("""
                INSERT IGNORE INTO notification_reads (notification_id, user_id)
                SELECT n.id, ? FROM notifications n
                WHERE (n.scope = 'all' OR n.target_user_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM notification_hides h
                                  WHERE h.notification_id = n.id AND h.user_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM notification_reads r
                                  WHERE r.notification_id = n.id AND r.user_id = ?)
                """, userId, userId, userId, userId);
    }

    /** 用户级隐藏：只对该用户生效，别人仍可见。 */
    public void hide(long id, long userId) {
        jdbc.update("""
                INSERT IGNORE INTO notification_hides (notification_id, user_id)
                SELECT n.id, ? FROM notifications n
                WHERE n.id = ? AND (n.scope = 'all' OR n.target_user_id = ?)
                """, userId, id, userId);
    }

    /** 一键删除：隐藏当前用户可见的全部通知。 */
    public int hideAll(long userId) {
        return jdbc.update("""
                INSERT IGNORE INTO notification_hides (notification_id, user_id)
                SELECT n.id, ? FROM notifications n
                WHERE (n.scope = 'all' OR n.target_user_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM notification_hides h
                                  WHERE h.notification_id = n.id AND h.user_id = ?)
                """, userId, userId, userId);
    }

    public void insert(long senderId, String scope, Long targetUserId, String kind,
                       String title, String body, int requireNextDay) {
        jdbc.update("""
                INSERT INTO notifications (sender_id, scope, target_user_id, kind, title, body, require_next_day)
                VALUES (?,?,?,?,?,?,?)
                """, senderId, scope, targetUserId, kind, title, body, requireNextDay);
    }

    public List<Map<String, Object>> streamRows(long userId, long lastId) {
        return jdbc.queryForList("""
                SELECT n.id, n.kind, n.title, n.body, n.created_at
                FROM notifications n
                WHERE (n.scope = 'all' OR n.target_user_id = ?)
                  AND n.id > ?
                  AND NOT EXISTS (SELECT 1 FROM notification_reads r
                                  WHERE r.notification_id = n.id AND r.user_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM notification_hides h
                                  WHERE h.notification_id = n.id AND h.user_id = ?)
                ORDER BY n.id LIMIT 20
                """, userId, lastId, userId, userId);
    }

    public long maxId(long userId) {
        Long v = jdbc.queryForObject("""
                SELECT COALESCE(MAX(n.id), 0) FROM notifications n
                WHERE n.scope = 'all' OR n.target_user_id = ?
                """, Long.class, userId);
        return v == null ? 0 : v;
    }
}
