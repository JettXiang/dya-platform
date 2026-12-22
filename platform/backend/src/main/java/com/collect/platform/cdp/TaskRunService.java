package com.collect.platform.cdp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 任务级执行日志：驱动层在任务开始/结束调用，入库桥接持续累加计数。
 *
 * <p>任务边界：一次驱动 start(keyword) 到 stop / 换词 / 受阻算一个任务；
 * 口径：valid = dup + inserted + insert_failed（其他丢弃原因单独统计，不混入重复）。</p>
 */
@Service
public class TaskRunService {

    private static final Logger log = LoggerFactory.getLogger(TaskRunService.class);
    public static final String APP_VERSION = "0.1.0";

    private final TaskRunRepository repo;
    /** 终端:槽位 → 当前进行中的任务 */
    private final Map<String, Active> active = new ConcurrentHashMap<>();

    public TaskRunService(TaskRunRepository repo) {
        this.repo = repo;
    }

    private static final class Active {
        final String taskId;
        final String terminalCode;
        final String slot;
        final String taskType;
        final String keyword;
        final long startMs;
        final AtomicInteger raw = new AtomicInteger();
        final AtomicInteger valid = new AtomicInteger();
        final AtomicInteger dup = new AtomicInteger();
        final AtomicInteger inserted = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();

        Active(String taskId, String terminalCode, String slot, String taskType, String keyword) {
            this.taskId = taskId;
            this.terminalCode = terminalCode;
            this.slot = slot;
            this.taskType = taskType;
            this.keyword = keyword;
            this.startMs = System.currentTimeMillis();
        }
    }

    /** 开始一段任务，返回 task_id；同一槽位有未结束任务时先按 STOPPED 收尾。 */
    public String begin(String terminalCode, String slot, String taskType, String keyword) {
        String key = key(terminalCode, slot);
        Active prev = active.remove(key);
        if (prev != null) {
            persistFinish(prev, "STOPPED", null, "被新任务替换");
        }
        String taskId = UUID.randomUUID().toString().replace("-", "");
        Active a = new Active(taskId, terminalCode, slot, taskType, keyword);
        active.put(key, a);
        try {
            repo.insert(taskId, terminalCode, slot, taskType, keyword, APP_VERSION);
        } catch (Exception ex) {
            log.debug("写任务日志失败: {}", ex.getMessage());
        }
        return taskId;
    }

    /** 入库桥接累加计数（没有进行中的任务时忽略）。 */
    public void report(String terminalCode, String slot, int rawDelta, int validDelta, int dupDelta,
                       int insertedDelta, int failedDelta) {
        Active a = active.get(key(terminalCode, slot));
        if (a == null) {
            return;
        }
        if (rawDelta != 0) {
            a.raw.addAndGet(rawDelta);
        }
        if (validDelta != 0) {
            a.valid.addAndGet(validDelta);
        }
        if (dupDelta != 0) {
            a.dup.addAndGet(dupDelta);
        }
        if (insertedDelta != 0) {
            a.inserted.addAndGet(insertedDelta);
        }
        if (failedDelta != 0) {
            a.failed.addAndGet(failedDelta);
        }
    }

    /**
     * 任务收尾：status = SUCCESS / FAILED / STOPPED；失败时带 errorType（TaskErrorType 名称）与摘要。
     * 只收尾与当前活动任务匹配的 taskId，避免旧任务回调误关新任务。
     */
    public void finish(String terminalCode, String slot, String taskId, String status, String errorType,
                       String errorMessage) {
        if (taskId == null) {
            return;
        }
        String key = key(terminalCode, slot);
        Active a = active.get(key);
        if (a == null || !a.taskId.equals(taskId)) {
            return;
        }
        active.remove(key, a);
        persistFinish(a, status, errorType, errorMessage);
    }

    /** 当前进行中的 taskId（无则返回 null），供事件表关联。 */
    public String activeTaskId(String terminalCode, String slot) {
        Active a = active.get(key(terminalCode, slot));
        return a == null ? null : a.taskId;
    }

    /** 每 15 秒把进行中任务的计数快照刷到库里，避免长任务结束前 task_runs 一直是 0。 */
    @Scheduled(fixedDelay = 15000)
    public void flushActive() {
        for (Active a : active.values()) {
            try {
                repo.updateProgress(a.taskId, a.raw.get(), a.valid.get(), a.dup.get(), a.inserted.get(), a.failed.get());
            } catch (Exception ex) {
                log.debug("刷新进行中任务计数失败: {}", ex.getMessage());
            }
        }
    }

    /** 启动时把上次进程遗留的 RUNNING 任务收尾为 STOPPED（保留当前内存里刚启动的任务）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void reconcileStaleRunning() {
        try {
            List<String> keep = new ArrayList<>();
            for (Active a : active.values()) {
                keep.add(a.taskId);
            }
            int n = repo.closeStaleRunning("服务重启，未正常收尾", keep);
            if (n > 0) {
                log.info("启动收尾残留 RUNNING 任务 {} 条", n);
            }
        } catch (Exception ex) {
            log.debug("收尾残留 RUNNING 任务失败: {}", ex.getMessage());
        }
    }

    private void persistFinish(Active a, String status, String errorType, String errorMessage) {
        try {
            repo.finish(a.taskId, status, a.raw.get(), a.valid.get(), a.dup.get(), a.inserted.get(), a.failed.get(),
                    errorType, errorMessage);
        } catch (Exception ex) {
            log.debug("收尾任务日志失败: {}", ex.getMessage());
        }
    }

    private static String key(String terminalCode, String slot) {
        return terminalCode + ":" + slot;
    }
}
