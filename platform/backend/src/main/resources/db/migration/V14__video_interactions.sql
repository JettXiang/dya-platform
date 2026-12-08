-- 养号互动记录：先落独立表，不依赖视频是否已入库，解决互动早于入库的竞态
CREATE TABLE IF NOT EXISTS video_interactions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  aweme_id VARCHAR(32) NOT NULL,
  type VARCHAR(16) NOT NULL,
  terminal_code VARCHAR(32) DEFAULT NULL,
  slot VARCHAR(16) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_vi_aweme_type (aweme_id, type),
  KEY idx_vi_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
