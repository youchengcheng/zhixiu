package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationReceipt;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Repository
@RequiredArgsConstructor
class ConciergeOperationStore {

    private static final String OWNED = """
            SELECT id, message_id, action, state, target_id, result_json, cache_pending, preview_json, expires_at
            FROM ai_concierge_operation
            WHERE session_id = ? AND user_id = ? AND role_code = ?
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    Operation begin(long sessionId, long messageId, LoginUser user, Action action, Long targetId) {
        return begin(sessionId, messageId, user, action, targetId,
                targetId == null ? State.AWAIT_TARGET : State.READY, null, null);
    }

    Operation begin(long sessionId, long messageId, LoginUser user, Action action, Long targetId,
                    State initial, Object preview, LocalDateTime expiresAt) {
        // 先保存计划和预览。相同消息的重复请求只能恢复此前已创建的办理记录。
        jdbc.update("""
                INSERT INTO ai_concierge_operation
                    (id, session_id, message_id, user_id, role_code, action, state, target_id, preview_json, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE id = id
                """, IdWorker.getId(), sessionId, messageId, user.getUserId(), user.getRoleCode(), action.name(),
                initial.name(), targetId, preview == null ? null : encode(preview), expiresAt);
        return findMessage(sessionId, messageId, user);
    }

    Operation findMessage(long sessionId, long messageId, LoginUser user) {
        return jdbc.query(OWNED + " AND message_id = ?", this::read, sessionId, user.getUserId(), user.getRoleCode(),
                messageId).stream().findFirst().orElse(null);
    }

    Operation require(long sessionId, long operationId, LoginUser user, boolean lock) {
        // FOR UPDATE 只在事务内使用，使两次点选只能有一个真正办理。
        return jdbc.query(OWNED + " AND id = ?" + (lock ? " FOR UPDATE" : ""), this::read,
                sessionId, user.getUserId(), user.getRoleCode(), operationId)
                .stream().findFirst().orElseThrow(() -> BizException.of(ResultCode.NOT_FOUND, "办理记录不存在"));
    }

    Operation updatePreview(Operation operation, Long targetId, State state, Object preview, LocalDateTime expiresAt) {
        // 调用方持有办理行锁，目标绑定、预览和期限一起更新。
        jdbc.update("""
                UPDATE ai_concierge_operation SET target_id = ?, state = ?, preview_json = ?, expires_at = ?
                WHERE id = ?
                """, targetId, state.name(), preview == null ? null : encode(preview), expiresAt, operation.id());
        return new Operation(operation.id(), operation.messageId(), operation.action(), state, targetId,
                operation.receipt(), operation.cachePending(), preview == null ? null : json.valueToTree(preview), expiresAt);
    }

    Operation complete(Operation operation, Long targetId, Receipt result, boolean sync) {
        // 与状态机处于同一数据库事务。成功回执和业务改动一起生效。
        jdbc.update("""
                UPDATE ai_concierge_operation SET state = 'COMPLETE', target_id = ?, result_json = ?, cache_pending = ?
                WHERE id = ?
                """, targetId, encode(result), sync, operation.id());
        return new Operation(operation.id(), operation.messageId(), operation.action(), State.COMPLETE, targetId, result, sync,
                operation.preview(), operation.expiresAt());
    }

    void markSynced(long operationId) {
        jdbc.update("UPDATE ai_concierge_operation SET cache_pending = 0 WHERE id = ?", operationId);
    }

    private Operation read(ResultSet row, int index) throws SQLException {
        String result = row.getString("result_json");
        String preview = row.getString("preview_json");
        try {
            return new Operation(row.getLong("id"), row.getLong("message_id"), Action.valueOf(row.getString("action")),
                    State.valueOf(row.getString("state")), row.getObject("target_id", Long.class),
                    result == null ? null : json.readValue(result, Receipt.class), row.getBoolean("cache_pending"),
                    preview == null ? null : json.readTree(preview), row.getObject("expires_at", LocalDateTime.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法恢复办理回执", e);
        }
    }

    private String encode(Object receipt) {
        try {
            return json.writeValueAsString(receipt);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法写入办理回执", e);
        }
    }

    enum State { AWAIT_TARGET, READY, AWAIT_SCOPE, AWAIT_CONFIRM, RUNNING, COMPLETE }

    record Operation(Long id, Long messageId, Action action, State state, Long targetId, Receipt receipt,
                     boolean cachePending, JsonNode preview, LocalDateTime expiresAt) {}

    /** workerId 和 acceptedOn 供提交后任务恢复原接单榜月份，仅向界面返回 result。 */
    record Receipt(OperationReceipt result, Long workerId, LocalDate acceptedOn) {}
}
