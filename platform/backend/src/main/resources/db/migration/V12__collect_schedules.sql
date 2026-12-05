-- 定时采集规则：每个「终端 + 槽位」最多一条，到点自动启动/停止后端下滑驱动
CREATE TABLE IF NOT EXISTS collect_schedules (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  terminal_code VARCHAR(32) NOT NULL,
  slot VARCHAR(16) NOT NULL,
  weekdays VARCHAR(16) NOT NULL DEFAULT '1,2,3,4,5',
  start_time TIME NOT NULL,
  end_time TIME NOT NULL,
  keyword VARCHAR(64) DEFAULT NULL,
  enabled TINYINT NOT NULL DEFAULT 1,
  created_by VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_cs_terminal_slot (terminal_code, slot),
  KEY idx_cs_enabled (enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
