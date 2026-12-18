package com.collect.platform.schedule;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * 排班编辑白名单判断（供 SecurityConfig 使用）：
 * 只有白名单账号（默认向锦灏 INTERN01 / XJH2 INTERN01XJH2）能修改排班、新建账号。
 */
@Component("scheduleGuard")
public class ScheduleGuard {

    private final ScheduleService schedules;

    public ScheduleGuard(ScheduleService schedules) {
        this.schedules = schedules;
    }

    public boolean isEditor(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        Object principal = auth.getPrincipal();
        return principal != null && schedules.canEdit(String.valueOf(principal));
    }
}
