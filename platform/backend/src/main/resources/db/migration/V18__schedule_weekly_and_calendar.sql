-- 每周固定上班日规则（1=周一 ... 7=周日，逗号分隔）与排班日历例外（法定节假日 / 补班日）

CREATE TABLE weekly_schedules (
  account_id BIGINT NOT NULL,
  weekdays VARCHAR(32) NOT NULL DEFAULT '',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (account_id),
  CONSTRAINT fk_weekly_schedules_account FOREIGN KEY (account_id) REFERENCES accounts (id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE schedule_calendar (
  `date` DATE NOT NULL,
  kind ENUM('holiday','workday') NOT NULL,
  name VARCHAR(64) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
