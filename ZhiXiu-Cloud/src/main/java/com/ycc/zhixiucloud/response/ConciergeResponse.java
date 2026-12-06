package com.ycc.zhixiucloud.response;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.List;

public final class ConciergeResponse {

    private ConciergeResponse() {
    }

    public record Session(Long id, String title, LocalDateTime updateTime) {
    }

    public record Message(Long id, String requestId, String content, Long orderId, String answer,
                          List<CitationItem> citations, boolean hasTable, String state, LocalDateTime createTime,
                          Link link, Long operationId) {

        public Message withLink(Link destination) {
            return new Message(id, requestId, content, orderId, answer, citations, hasTable, state, createTime,
                    destination, operationId);
        }
    }

    public record Table(String title, List<String> columns, List<Row> rows, long total, int page, boolean hasMore,
                        String summary) {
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
