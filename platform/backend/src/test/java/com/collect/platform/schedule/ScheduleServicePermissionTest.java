package com.collect.platform.schedule;

import com.collect.platform.common.ForbiddenException;
import com.collect.platform.security.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 排班写操作白名单：只有向锦灏（INTERN01）/ XJH2（INTERN01XJH2）能改，其他账号（含 XJH）403。 */
class ScheduleServicePermissionTest {

    private ScheduleService service(ScheduleRepository repo) {
        return new ScheduleService(repo, "INTERN01,INTERN01XJH2");
    }

    @AfterEach
    void clear() {
        UserContext.clear();
    }

    @Test
    void editorCanSaveWeekly() {
        ScheduleRepository repo = mock(ScheduleRepository.class);
        when(repo.findAccountIdOrNull("INTERN01XJH")).thenReturn(8L);
        UserContext.set(new UserContext(1L, "INTERN01", "admin", "127.0.0.1"));
        assertDoesNotThrow(() -> service(repo).saveWeekly(
                Map.of("accountCode", "INTERN01XJH", "weekdays", List.of(1, 2, 3, 4, 5))));
        verify(repo).upsertWeekly(8L, "1,2,3,4,5");
    }

    @Test
    void otherAccountGetsForbiddenOnAllWrites() {
        ScheduleRepository repo = mock(ScheduleRepository.class);
        ScheduleService s = service(repo);
        UserContext.set(new UserContext(5L, "INTERN01XJH", "admin", "127.0.0.1"));
        assertFalse(s.canEdit());
        assertThrows(ForbiddenException.class, () -> s.upsert(
                Map.of("date", "2026-12-18", "accountCode", "INTERN01XJH", "status", "work")));
        assertThrows(ForbiddenException.class, () -> s.deleteManual("2026-12-18", "INTERN01XJH"));
        assertThrows(ForbiddenException.class, () -> s.saveWeekly(
                Map.of("accountCode", "INTERN01XJH", "weekdays", List.of(1))));
        assertThrows(ForbiddenException.class, () -> s.deleteWeekly("INTERN01XJH"));
        assertThrows(ForbiddenException.class, () -> s.saveCalendar(
                Map.of("date", "2026-12-18", "kind", "holiday")));
        assertThrows(ForbiddenException.class, () -> s.deleteCalendar("2026-12-18"));
        verifyNoInteractions(repo);
    }

    @Test
    void canEditIgnoresCase() {
        assertTrue(service(mock(ScheduleRepository.class)).canEdit("intern01"));
        assertTrue(service(mock(ScheduleRepository.class)).canEdit("INTERN01XJH2"));
        assertFalse(service(mock(ScheduleRepository.class)).canEdit("INTERN01XJH"));
        assertFalse(service(mock(ScheduleRepository.class)).canEdit("INTERN01FJJ"));
    }
}
