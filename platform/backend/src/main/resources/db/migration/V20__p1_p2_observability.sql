-- P1/P2：告警分级与去重、终端资源监控、账号级熔断、每日运行报告、部署记录

-- 通知/告警：分级（P0-P3）、处置状态、合并计数、处理人
ALTER TABLE notifications
  ADD COLUMN alert_key VARCHAR(128) NULL AFTER kind,
  ADD COLUMN severity VARCHAR(8) NULL AFTER alert_key,
  ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'PENDING' AFTER severity,
  ADD COLUMN occurrences INT NOT NULL DEFAULT 1 AFTER status,
  ADD COLUMN last_seen_at DATETIME(3) NULL AFTER occurrences,
  ADD COLUMN recovered_at DATETIME(3) NULL AFTER last_seen_at,
  ADD COLUMN handled_by VARCHAR(64) NULL AFTER recovered_at,
  ADD COLUMN handle_note VARCHAR(255) NULL AFTER handled_by,
  ADD INDEX idx_notifications_alert (alert_key, status);

-- 终端资源指标：由采集端代理在每分钟 announce 时附带上报
ALTER TABLE cdp_terminals
  ADD COLUMN cpu_pct DECIMAL(5,1) NULL AFTER note,
  ADD COLUMN mem_pct DECIMAL(5,1) NULL AFTER cpu_pct,
  ADD COLUMN disk_pct DECIMAL(5,1) NULL AFTER mem_pct,
  ADD COLUMN metrics_at DATETIME(3) NULL AFTER disk_pct;

-- 终端在线采样：巡检每 5 分钟一条，用于算终端在线率（与任务运行时长分开统计）
CREATE TABLE IF NOT EXISTS terminal_online_samples (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  terminal_code VARCHAR(64) NOT NULL,
  online TINYINT NOT NULL,
  sampled_at DATETIME(3) NOT NULL,
  INDEX idx_tos_code_time (terminal_code, sampled_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 账号级熔断：当天限流/验证码/502 达 2 次当天停采；连续 2 天被限则次日降级不再自动拉起
CREATE TABLE IF NOT EXISTS account_breakers (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  terminal_code VARCHAR(64) NOT NULL,
  owner_code VARCHAR(64) NULL,
  breaker_date DATE NOT NULL,
  reason VARCHAR(255) NULL,
  tripped_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  released_at DATETIME(3) NULL,
  UNIQUE KEY uk_breaker_terminal_date (terminal_code, breaker_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 每日运行报告（前一自然日）
CREATE TABLE IF NOT EXISTS daily_reports (
  report_date DATE PRIMARY KEY,
  payload MEDIUMTEXT NOT NULL,
  generated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 版本与部署记录（轻量版：只记录，部署流程靠约定执行）
CREATE TABLE IF NOT EXISTS app_deployments (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  version VARCHAR(32) NOT NULL,
  commit_id VARCHAR(64) NULL,
  build_time VARCHAR(32) NULL,
  deploy_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  deployer VARCHAR(64) NULL,
  test_result VARCHAR(255) NULL,
  deploy_status VARCHAR(24) NOT NULL DEFAULT 'SUCCESS',
  rollback_version VARCHAR(32) NULL,
  note VARCHAR(255) NULL,
  INDEX idx_deploy_time (deploy_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
