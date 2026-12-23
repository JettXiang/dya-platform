-- P1 质量治理：候选池质量分、人工抽检批次、选词加权与连续低产自动停用
ALTER TABLE videos
  ADD COLUMN quality_score INT DEFAULT NULL AFTER ai_signal;

ALTER TABLE search_keywords
  ADD COLUMN weight DECIMAL(6,2) NOT NULL DEFAULT 1.00 AFTER enabled,
  ADD COLUMN low_yield_streak INT NOT NULL DEFAULT 0 AFTER weight,
  ADD COLUMN auto_disabled_at DATETIME(3) DEFAULT NULL AFTER low_yield_streak,
  ADD COLUMN auto_disable_reason VARCHAR(255) DEFAULT NULL AFTER auto_disabled_at,
  ADD COLUMN last_evaluated_run_id BIGINT NOT NULL DEFAULT 0 AFTER auto_disable_reason,
  ADD COLUMN weight_updated_at DATETIME(3) DEFAULT NULL AFTER last_evaluated_run_id;

-- 历史任务不参与自动停用，避免上线即批量停词；只评估上线后新完成的搜索任务
UPDATE search_keywords
SET last_evaluated_run_id = COALESCE((SELECT COALESCE(MAX(id), 0) FROM task_runs), 0);

CREATE TABLE IF NOT EXISTS video_candidates (
  id BIGINT NOT NULL AUTO_INCREMENT,
  aweme_id VARCHAR(32) NOT NULL,
  title VARCHAR(512) DEFAULT NULL,
  cover_url VARCHAR(1024) DEFAULT NULL,
  source_url VARCHAR(1024) DEFAULT NULL,
  author_sec_uid VARCHAR(128) DEFAULT NULL,
  author_nickname VARCHAR(128) DEFAULT NULL,
  mix_id VARCHAR(64) DEFAULT NULL,
  mix_name VARCHAR(255) DEFAULT NULL,
  has_mix TINYINT NOT NULL DEFAULT 0,
  has_ai TINYINT NOT NULL DEFAULT 0,
  ai_signal TINYINT NOT NULL DEFAULT 0,
  aigc_label_type INT DEFAULT NULL,
  aweme_create_time DATETIME DEFAULT NULL,
  aweme_type INT DEFAULT NULL,
  digg_count BIGINT NOT NULL DEFAULT 0,
  comment_count BIGINT NOT NULL DEFAULT 0,
  share_count BIGINT NOT NULL DEFAULT 0,
  collect_count BIGINT NOT NULL DEFAULT 0,
  quality_score INT NOT NULL DEFAULT 0,
  score_detail VARCHAR(512) DEFAULT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'CANDIDATE',
  slot VARCHAR(16) DEFAULT NULL,
  search_keyword VARCHAR(128) DEFAULT NULL,
  keyword_hit TINYINT DEFAULT NULL,
  collected_by VARCHAR(64) DEFAULT NULL,
  terminal_code VARCHAR(32) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  promoted_at DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_candidate_aweme (aweme_id),
  KEY idx_candidate_status_score (status, quality_score),
  KEY idx_candidate_keyword (search_keyword),
  KEY idx_candidate_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS video_spot_checks (
  id BIGINT NOT NULL AUTO_INCREMENT,
  check_date DATE NOT NULL,
  video_id BIGINT NOT NULL,
  aweme_id VARCHAR(32) NOT NULL,
  title VARCHAR(512) DEFAULT NULL,
  cover_url VARCHAR(1024) DEFAULT NULL,
  source_url VARCHAR(1024) DEFAULT NULL,
  author_nickname VARCHAR(128) DEFAULT NULL,
  mix_name VARCHAR(255) DEFAULT NULL,
  has_ai TINYINT DEFAULT NULL,
  ai_signal TINYINT DEFAULT NULL,
  aigc_label_type INT DEFAULT NULL,
  search_keyword VARCHAR(128) DEFAULT NULL,
  keyword_hit TINYINT DEFAULT NULL,
  slot VARCHAR(16) DEFAULT NULL,
  quality_score INT DEFAULT NULL,
  verdict VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  reason VARCHAR(255) DEFAULT NULL,
  checked_by VARCHAR(64) DEFAULT NULL,
  checked_at DATETIME(3) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_spot_date_aweme (check_date, aweme_id),
  KEY idx_spot_date_verdict (check_date, verdict)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
