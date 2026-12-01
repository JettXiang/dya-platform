CREATE TABLE IF NOT EXISTS cdp_terminal_hosts (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  code VARCHAR(32) NOT NULL,
  host VARCHAR(64) NOT NULL,
  seen_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_cth_code_host (code, host),
  KEY idx_cth_code_seen (code, seen_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
