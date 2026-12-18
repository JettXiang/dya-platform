-- 通知中心：用户级隐藏（删除只对自己生效，不影响其他用户）
CREATE TABLE notification_hides (
  notification_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  hidden_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (notification_id, user_id),
  KEY idx_notification_hides_user (user_id),
  CONSTRAINT fk_hides_notification FOREIGN KEY (notification_id) REFERENCES notifications (id) ON DELETE RESTRICT,
  CONSTRAINT fk_hides_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
