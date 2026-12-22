-- 任务级执行日志：每次任务（驱动启动 keyword → 换词/停止/受阻）一条汇总；事件明细继续写 cdp_driver_events
CREATE TABLE IF NOT EXISTS task_runs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_id VARCHAR(48) NOT NULL,
  terminal_code VARCHAR(64) NOT NULL,
  slot VARCHAR(16) NOT NULL,
  task_type VARCHAR(16) NOT NULL,
  keyword VARCHAR(128) NULL,
  start_time DATETIME(3) NOT NULL,
  end_time DATETIME(3) NULL,
  status VARCHAR(16) NOT NULL,
  raw_count INT NOT NULL DEFAULT 0,
  valid_count INT NOT NULL DEFAULT 0,
  dup_count INT NOT NULL DEFAULT 0,
  inserted_count INT NOT NULL DEFAULT 0,
  insert_failed_count INT NOT NULL DEFAULT 0,
  error_type VARCHAR(32) NULL,
  error_message VARCHAR(255) NULL,
  app_version VARCHAR(32) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_task_runs_task_id (task_id),
  INDEX idx_task_runs_start (start_time),
  INDEX idx_task_runs_terminal (terminal_code, slot, start_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 事件表补证据字段：关联任务、异常分类、HTTP 状态码、耗时、出口 IP（预留列，取值来源后续接出口探测）
ALTER TABLE cdp_driver_events
  ADD COLUMN task_id VARCHAR(48) NULL AFTER terminal_code,
  ADD COLUMN error_type VARCHAR(32) NULL AFTER reason,
  ADD COLUMN http_status INT NULL AFTER error_type,
  ADD COLUMN duration_ms BIGINT NULL AFTER http_status,
  ADD COLUMN exit_ip VARCHAR(64) NULL AFTER duration_ms,
  ADD INDEX idx_driver_events_task (task_id);
