package com.collect.platform.cdp;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskRunServiceTest {

    @Test
    void reportAccumulatesAndFinishWritesCounts() {
        TaskRunRepository repo = mock(TaskRunRepository.class);
        TaskRunService service = new TaskRunService(repo);

        String id = service.begin("PC-XJH", "search", "search", "ai漫剧");
        assertEquals(id, service.activeTaskId("PC-XJH", "search"));
        verify(repo).insert(eq(id), eq("PC-XJH"), eq("search"), eq("search"), eq("ai漫剧"), anyString());

        // 第一批：原始 10、有效 6；第二批：重复 2、入库 4
        service.report("PC-XJH", "search", 10, 6, 0, 0, 0);
        service.report("PC-XJH", "search", 0, 0, 2, 4, 0);
        service.finish("PC-XJH", "search", id, "SUCCESS", null, null);

        verify(repo).finish(id, "SUCCESS", 10, 6, 2, 4, 0, null, null);
        assertNull(service.activeTaskId("PC-XJH", "search"));
    }

    @Test
    void finishRecordsFailureTypeAndIgnoresStaleTask() {
        TaskRunRepository repo = mock(TaskRunRepository.class);
        TaskRunService service = new TaskRunService(repo);

        String first = service.begin("PC-XJH", "search", "search", "ai短剧");
        service.report("PC-XJH", "search", 8, 5, 0, 0, 0);
        service.finish("PC-XJH", "search", first, "FAILED", TaskErrorType.GATEWAY_502.name(), "抖音搜索网关 502");
        verify(repo).finish(first, "FAILED", 8, 5, 0, 0, 0, "GATEWAY_502", "抖音搜索网关 502");

        // 恢复后新开任务；旧 taskId 迟到的收尾不应影响新任务
        String second = service.begin("PC-XJH", "search", "search", "ai短剧");
        assertNotEquals(first, second);
        service.finish("PC-XJH", "search", first, "STOPPED", null, "旧任务");
        verify(repo, never()).finish(eq(first), eq("STOPPED"), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        assertEquals(second, service.activeTaskId("PC-XJH", "search"));
    }

    @Test
    void beginReplacesRunningTaskAndReportWithoutTaskIsIgnored() {
        TaskRunRepository repo = mock(TaskRunRepository.class);
        TaskRunService service = new TaskRunService(repo);

        // 没有活动任务时计数被忽略
        service.report("PC-XJH", "feed", 5, 3, 1, 2, 0);

        String first = service.begin("PC-XJH", "feed", "feed", "");
        String second = service.begin("PC-XJH", "feed", "feed", "");
        verify(repo).finish(first, "STOPPED", 0, 0, 0, 0, 0, null, "被新任务替换");
        assertEquals(second, service.activeTaskId("PC-XJH", "feed"));
    }

    @Test
    void errorTypeParseFallsBackToUnknown() {
        assertEquals(TaskErrorType.GATEWAY_502, TaskErrorType.parse("gateway_502"));
        assertEquals(TaskErrorType.UNKNOWN, TaskErrorType.parse("something_new"));
        assertNull(TaskErrorType.parse(null));
    }

    @Test
    void flushActiveWritesRunningCountsAndReconcileClosesStale() {
        TaskRunRepository repo = mock(TaskRunRepository.class);
        TaskRunService service = new TaskRunService(repo);

        String id = service.begin("INTERN01 实验号", "feed", "feed", "");
        service.report("INTERN01 实验号", "feed", 20, 12, 5, 7, 0);

        service.flushActive();
        verify(repo).updateProgress(id, 20, 12, 5, 7, 0);

        when(repo.closeStaleRunning(eq("服务重启，未正常收尾"), anyList())).thenReturn(3);
        service.reconcileStaleRunning();
        verify(repo).closeStaleRunning(eq("服务重启，未正常收尾"), eq(List.of(id)));
    }
}
