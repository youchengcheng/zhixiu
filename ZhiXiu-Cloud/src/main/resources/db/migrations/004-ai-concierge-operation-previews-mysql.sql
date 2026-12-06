-- 第三批在原办理表增加可恢复的预览与有效期。旧回执保留原值。
ALTER TABLE ai_concierge_operation
    ADD COLUMN preview_json JSON DEFAULT NULL,
    ADD COLUMN expires_at DATETIME DEFAULT NULL;

-- 每项记录本批冻结的人员、顺序及确认后实际处理结果。
CREATE TABLE IF NOT EXISTS ai_concierge_operation_item (
    operation_id BIGINT NOT NULL,
    target_id BIGINT NOT NULL,
    sort_order INT NOT NULL,
    target_label VARCHAR(160) NOT NULL,
    state VARCHAR(16) NOT NULL,
    result_code INT DEFAULT NULL,
    result_message VARCHAR(255) DEFAULT NULL,
    PRIMARY KEY (operation_id, target_id),
    KEY idx_concierge_item_page (operation_id, sort_order),
    KEY idx_concierge_item_pending (operation_id, state, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
