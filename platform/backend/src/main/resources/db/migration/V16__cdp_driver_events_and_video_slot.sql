-- 驱动状态事件表：驱动状态变化时落一行（启动/停止/暂停/恢复/休息/观看），供 Stage 0 时间线分析
CREATE TABLE cdp_driver_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  terminal_code VARCHAR(32) NOT NULL,
  slot VARCHAR(16) NOT NULL,
  state VARCHAR(24) NOT NULL,
  reason VARCHAR(128) NULL,
  keyword VARCHAR(128) NULL,
  created_at DATETIME(3) NOT NULL,
  INDEX idx_driver_events (terminal_code, slot, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 入库记录带槽位（search/feed）；历史数据不回填
ALTER TABLE videos ADD COLUMN slot VARCHAR(16) DEFAULT NULL AFTER terminal_code;
