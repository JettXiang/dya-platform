package com.collect.platform.notify;

import com.collect.platform.security.UserContext;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class NotificationService {

    private final NotificationRepository repo;

    public NotificationService(NotificationRepository repo) {
        this.repo = repo;
    }

    public List<Map<String, Object>> list() {
        UserContext ctx = UserContext.get();
        return repo.listFor(ctx.getUserId());
    }

    public void read(long id) {
        repo.markRead(id, UserContext.get().getUserId());
    }

    public void readAll() {
        repo.markAllRead(UserContext.get().getUserId());
    }

    public void readBatch(List<Long> ids) {
        long userId = UserContext.get().getUserId();
        for (Long id : ids) {
            if (id != null) {
                repo.markRead(id, userId);
            }
        }
    }

    public void hide(long id) {
        repo.hide(id, UserContext.get().getUserId());
    }

    public void hideBatch(List<Long> ids) {
        long userId = UserContext.get().getUserId();
        for (Long id : ids) {
            if (id != null) {
                repo.hide(id, userId);
            }
        }
    }

    public void hideAll() {
        repo.hideAll(UserContext.get().getUserId());
    }

    public void create(Map<String, Object> body) {
        UserContext ctx = UserContext.get();
        long target = body.get("targetUserId") == null ? 0 : ((Number) body.get("targetUserId")).longValue();
        repo.insert(ctx.getUserId(),
                target == 0 ? "all" : "one",
                target == 0 ? null : target,
                String.valueOf(body.getOrDefault("kind", "daily")),
                String.valueOf(body.getOrDefault("title", "通知")),
                String.valueOf(body.getOrDefault("body", "")),
                Boolean.TRUE.equals(body.get("requireNextDay")) ? 1 : 0);
    }

    /** 更新告警处置状态：PENDING / PROCESSING / RECOVERED / CLOSED。 */
    public void updateStatus(long id, String status, String note) {
        String s = status == null ? "" : status.trim().toUpperCase();
        if (!List.of("PENDING", "PROCESSING", "RECOVERED", "CLOSED").contains(s)) {
            throw new IllegalArgumentException("状态只能是 PENDING / PROCESSING / RECOVERED / CLOSED");
        }
        UserContext ctx = UserContext.get();
        repo.updateStatus(id, s, ctx.getCode(), note == null || note.isBlank() ? null : note.trim());
    }
}
