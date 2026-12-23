-- 每日质量巡检：候选池积压/滞留、昨日人工抽检覆盖率与准确率、关键词异常
CREATE TABLE IF NOT EXISTS quality_inspections (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  inspect_date DATE NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'OK',
  alert_count INT NOT NULL DEFAULT 0,
  alerts_json MEDIUMTEXT NULL,
  metrics_json MEDIUMTEXT NULL,
  summary VARCHAR(1000) NULL,
  triggered_by VARCHAR(32) NOT NULL DEFAULT 'schedule',
  generated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_quality_inspections_date (inspect_date),
  INDEX idx_quality_inspections_generated (generated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
