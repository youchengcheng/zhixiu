package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.PageResult;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.request.ConciergeRequest.Chat;
import com.ycc.zhixiucloud.request.PageRequestVO;
import com.ycc.zhixiucloud.response.CitationItem;
import com.ycc.zhixiucloud.response.ConciergeResponse.Message;
import com.ycc.zhixiucloud.response.ConciergeResponse.Session;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Block;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Page;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Plan;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Sort;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * AI 管家会话、消息和版本化查询计划的持久化入口。
 *
 * <p>{@code query_spec} 继续复用现有 JSON 字段，不新增数据库列。新数据保存 V1 Plan，
 * 读取时会识别旧版单查询 JSON 并转换为单块计划，保证已提交的历史会话仍可重查。</p>
 */
@Repository
@RequiredArgsConstructor
public class ConciergeStore {

    private static final String OWNER = "user_id = ? AND role_code = ?";
    private static final String MESSAGES = """
            SELECT id, request_id, user_content, context_order_id, answer, citations, query_spec, state, create_time,
                (SELECT op.id FROM ai_concierge_operation op WHERE op.message_id = ai_concierge_message.id) operation_id
            FROM ai_concierge_message WHERE session_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public Session create(LoginUser user, String title) {
        long id = IdWorker.getId();
        String name = StringUtils.hasText(title) ? title.strip() : "新对话";
        jdbc.update("""
                INSERT INTO ai_concierge_session (id, user_id, role_code, title) VALUES (?, ?, ?, ?)
                """, id, user.getUserId(), user.getRoleCode(), name);
        return requireSession(id, user);
    }

    public PageResult<Session> list(LoginUser user, PageRequestVO page) {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM ai_concierge_session WHERE " + OWNER,
                Long.class, user.getUserId(), user.getRoleCode());
        List<Session> rows = jdbc.query("""
                SELECT id, title, update_time FROM ai_concierge_session WHERE
                """ + OWNER + " ORDER BY update_time DESC, id DESC LIMIT ? OFFSET ?",
                this::session, user.getUserId(), user.getRoleCode(), page.getPageSize(), offset(page));
        return result(page, total, rows);
    }

    public Session requireSession(long id, LoginUser user) {
        return jdbc.query("SELECT id, title, update_time FROM ai_concierge_session WHERE id = ? AND " + OWNER,
                this::session, id, user.getUserId(), user.getRoleCode()).stream().findFirst()
                .orElseThrow(() -> BizException.of(ResultCode.NOT_FOUND, "会话不存在"));
    }

    public PageResult<Message> history(long sessionId, PageRequestVO page, UnaryOperator<Message> enrich) {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM ai_concierge_message WHERE session_id = ?",
                Long.class, sessionId);
        List<Message> rows = jdbc.query(MESSAGES + " ORDER BY id DESC LIMIT ? OFFSET ?",
                (result, index) -> enrich.apply(stored(result).message()), sessionId, page.getPageSize(), offset(page));
        return result(page, total, rows);
    }

    public SavedMessage requireMessage(long sessionId, long id) {
        return jdbc.query(MESSAGES + " AND id = ?", (row, index) -> stored(row), sessionId, id)
                .stream().findFirst().orElseThrow(() -> BizException.of(ResultCode.NOT_FOUND, "消息不存在"));
    }

    public SavedMessage findRequest(long sessionId, String requestId) {
        return jdbc.query(MESSAGES + " AND request_id = ?", (row, index) -> stored(row), sessionId, requestId)
                .stream().findFirst().orElse(null);
    }

    public Query previousQuery(long sessionId, long beforeMessageId) {
        // 只取当前消息之前最近一次已完成的查询，排除当前重试、澄清和知识问答。
        Plan plan = jdbc.query("""
                        SELECT query_spec FROM ai_concierge_message
                        WHERE session_id = ? AND id < ? AND state = 'COMPLETE' AND query_spec IS NOT NULL
                        ORDER BY id DESC LIMIT 1
                        """, (row, index) -> decodePlan(row.getString("query_spec")), sessionId, beforeMessageId)
                .stream().findFirst().orElse(null);
        // 追问继承沿用首个块，复合问题的完整计划仍保存在该消息中。
        return plan == null ? null : plan.primary();
    }

    public long start(long sessionId, Chat chat) {
        long id = IdWorker.getId();
        transactions.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO ai_concierge_message
                      (id, session_id, request_id, user_content, context_order_id, state)
                    VALUES (?, ?, ?, ?, ?, 'PENDING')
                    """, id, sessionId, chat.requestId().toString(), chat.content().strip(), chat.orderId());
            String stripped = chat.content().strip();
            int end = stripped.offsetByCodePoints(0, Math.min(32, stripped.codePointCount(0, stripped.length())));
            jdbc.update("""
                    UPDATE ai_concierge_session
                    SET title = CASE WHEN title = '新对话' THEN ? ELSE title END, update_time = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """, stripped.substring(0, end), sessionId);
        });
        return id;
    }

    public void finish(long sessionId, long id, String answer, List<CitationItem> citations, Plan plan) {
        // 查询保存完整 V1 单块或多块计划。知识答复的正文与引用继续走各自字段。
        String citationsJson = citations.isEmpty() ? null : encode(citations);
        String queryJson = plan == null ? null : encode(plan);
        transactions.executeWithoutResult(status -> {
            jdbc.update("""
                    UPDATE ai_concierge_message SET answer = ?, citations = ?, query_spec = ?, state = 'COMPLETE'
                    WHERE id = ? AND session_id = ?
                    """, answer, citationsJson, queryJson, id, sessionId);
            jdbc.update("UPDATE ai_concierge_session SET update_time = CURRENT_TIMESTAMP WHERE id = ?", sessionId);
        });
    }

    public void fail(long id) {
        jdbc.update("UPDATE ai_concierge_message SET state = 'FAILED' WHERE id = ? AND state <> 'COMPLETE'", id);
    }

    private SavedMessage stored(ResultSet row) throws SQLException {
        String query = row.getString("query_spec");
        String citations = row.getString("citations");
        List<CitationItem> items = citations == null ? List.of() : decode(citations);
        Plan plan = query == null ? null : decodePlan(query);
        // 有 query_spec 的消息返回可重查标记，实际数据在再次鉴权后读取。
        // 历史消息带上计划块 ID，前端刷新后可以逐块重查，而不是只恢复第一个表格。
        List<String> tableBlocks = plan == null ? List.of() : plan.blocks().stream().map(block -> block.id()).toList();
        var message = new Message(row.getLong("id"), row.getString("request_id"), row.getString("user_content"),
                row.getObject("context_order_id", Long.class), plan == null ? row.getString("answer") : null,
                items, plan != null,
                row.getString("state"), row.getObject("create_time", LocalDateTime.class), null,
                row.getObject("operation_id", Long.class), tableBlocks);
        return new SavedMessage(message, plan);
    }

    private Session session(ResultSet row, int index) throws SQLException {
        return new Session(row.getLong("id"), row.getString("title"), row.getObject("update_time", LocalDateTime.class));
    }

    private static long offset(PageRequestVO page) {
        return ((long) page.getPageNum() - 1) * page.getPageSize();
    }

    private static <T> PageResult<T> result(PageRequestVO page, long total, List<T> rows) {
        return PageResult.of(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<T>(page.getPageNum(), page.getPageSize(), total).setRecords(rows));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("管家消息序列化失败", e);
        }
    }

    private <T> T decode(String value) {
        try {
            return json.readValue(value, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("管家历史数据读取失败", e);
        }
    }

    /**
     * 解码新计划或旧版 Query。
     *
     * <p>旧记录没有 version 和 blocks。转换为单块计划时按查询类型补目录元数据，
     * 执行仍走原有的经过鉴权 Mapper。</p>
     */
    private Plan decodePlan(String value) {
        try {
            JsonNode root = json.readTree(value);
            if (root != null && root.has("version") && root.has("blocks")) {
                return json.treeToValue(root, Plan.class);
            }
            Query legacy = json.treeToValue(root, Query.class);
            Block block = Block.of("block-1", ConciergeCapabilityCatalog.capabilityFor(legacy.kind()),
                    ConciergeCapabilityCatalog.domainFor(legacy.kind()), List.of(), "id", false, legacy);
            return Plan.single(block);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("管家查询历史读取失败", e);
        }
    }

    /** 消息及其可重查计划。旧调用方仍可通过 query() 取得首个可执行条件。 */
    public record SavedMessage(Message message, Plan plan) {

        public Query query() {
            return plan == null ? null : plan.primary();
        }
    }
}
