package com.ycc.zhixiucloud.response;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.List;

public final class ConciergeResponse {

    private ConciergeResponse() {
    }

    public record Session(Long id, String title, LocalDateTime updateTime) {
    }

    /**
     * 当前角色可见的能力目录。接口不返回内部执行器、数据库列或敏感配置。
     *
     * @param version    查询规格版本
     * @param role       服务端判定的当前角色
     * @param capabilities 当前角色可用的模型工具和查询领域
     * @param operations 22 项办理动作的权限、风险和错误码基线
     */
    public record CapabilityCatalog(int version, String role, List<Capability> capabilities,
                                    List<OperationCapability> operations) {
    }

    /** 一项查询或分析能力。 */
    public record Capability(String name, String domain, String type, String description,
                             List<String> domains, List<BusinessDomain> businessDomains) {
    }

    /** 业务域及当前角色可见的字段和操作符。 */
    public record BusinessDomain(String name, String label, List<Field> fields) {
    }

    /** 可查询字段。字段名是目录标识，不映射为可拼接的数据库列名。 */
    public record Field(String name, String type, List<String> operators) {
    }

    /** 办理动作的权限与错误码基线。 */
    public record OperationCapability(String action, String label, List<String> roles,
                                      String risk, List<Integer> errorCodes) {
    }

    /**
     * 一条会话消息。
     *
     * <p>tableBlocks 只保存后端查询计划中的结果块 ID。浏览器刷新后，前端可以逐个恢复
     * 多块查询，而不需要再次让模型理解原问题。</p>
     */
    public record Message(Long id, String requestId, String content, Long orderId, String answer,
                          List<CitationItem> citations, boolean hasTable, String state, LocalDateTime createTime,
                          Link link, Long operationId, List<String> tableBlocks) {

        /** 兼容未携带结果块 ID 的既有构造调用。 */
        public Message(Long id, String requestId, String content, Long orderId, String answer,
                       List<CitationItem> citations, boolean hasTable, String state, LocalDateTime createTime,
                       Link link, Long operationId) {
            this(id, requestId, content, orderId, answer, citations, hasTable, state, createTime,
                    link, operationId, List.of());
        }

        public Message withLink(Link destination) {
            // 附加页面跳转时保留可恢复结果块，刷新历史后仍能定位每一张表。
            return new Message(id, requestId, content, orderId, answer, citations, hasTable, state, createTime,
                    destination, operationId, tableBlocks);
        }
    }

    /**
     * 一张可独立翻页的后端查询结果表。
     *
     * <p>blockId 对应查询计划中的稳定结果块。多块计划需要在同一回答下展示多张表，
     * 客户端翻页时凭该 ID 精确重查对应块，避免所有表都翻到第一块。</p>
     */
    public record Table(String title, List<String> columns, List<Row> rows, long total, int page, boolean hasMore,
                        String summary, String blockId) {

        /**
         * 兼容既有的单表构造调用。blockId 为空时由查询内核或客户端按第一块处理。
         */
        public Table(String title, List<String> columns, List<Row> rows, long total, int page, boolean hasMore,
                     String summary) {
            this(title, columns, rows, total, page, hasMore, summary, null);
        }
    }

    public record Row(List<String> cells, String path) {
    }

    public record Link(String label, String path) {
    }

    public record OperationCard(Long operationId, Long messageId, String action, String state, Long targetId,
                                List<OperationTarget> candidates, int page, boolean hasMore,
                                OperationReceipt receipt, boolean cachePending,
                                JsonNode preview, LocalDateTime expiresAt, BatchProgress batchProgress) {
    }

    public record BatchProgress(long total, long passed, long skipped, long failed) {
    }

    public record BatchItem(Long targetId, String label, String state, Integer resultCode, String resultMessage) {
    }

    public record OperationTarget(Long id, String label) {
    }

    public record OperationReceipt(String targetLabel, String text, String path) {
    }
}
