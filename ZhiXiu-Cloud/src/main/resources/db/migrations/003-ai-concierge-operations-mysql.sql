-- 一条消息最多对应一张办理单，重试可恢复候选或已提交的回执。
CREATE TABLE IF NOT EXISTS ai_concierge_operation (
    id BIGINT NOT NULL,
    session_id BIGINT NOT NULL,
    message_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role_code VARCHAR(16) NOT NULL,
    action VARCHAR(40) NOT NULL,
    state VARCHAR(24) NOT NULL,
    target_id BIGINT DEFAULT NULL,
    result_json JSON DEFAULT NULL,
    cache_pending TINYINT NOT NULL DEFAULT 0,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_concierge_operation_message (message_id),
    KEY idx_concierge_operation_session (session_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
