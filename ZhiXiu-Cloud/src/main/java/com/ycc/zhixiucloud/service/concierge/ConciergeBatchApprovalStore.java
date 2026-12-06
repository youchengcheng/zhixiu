package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ycc.zhixiucloud.common.result.PageResult;
import com.ycc.zhixiucloud.response.ConciergeResponse.BatchItem;
import com.ycc.zhixiucloud.response.ConciergeResponse.BatchProgress;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationTarget;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
@RequiredArgsConstructor
class ConciergeBatchApprovalStore {

    private static final String PENDING_WORKERS = " FROM maintenance_worker WHERE audit_status = 0 AND deleted = 0 ";
    private static final String ITEMS = " FROM ai_concierge_operation_item WHERE operation_id = ? ";
    private final JdbcTemplate jdbc;

    FirstPage firstPage() {
        // 首页的 ID 与审核总数在同一个事务快照内读取。
        long total = jdbc.queryForObject("SELECT COUNT(*)" + PENDING_WORKERS, Long.class);
        var workers = jdbc.query("SELECT id, worker_no" + PENDING_WORKERS + "ORDER BY worker_no, id LIMIT 8",
                (row, n) -> new OperationTarget(row.getLong("id"), "工号 " + row.getString("worker_no")));
        return new FirstPage(total, workers);
    }

    void freezePage(long operationId, List<OperationTarget> displayed) {
        for (int i = 0; i < displayed.size(); i++) {
            var worker = displayed.get(i);
            // 从服务器已保存的首页取编号和名称，浏览器只提交范围。
            jdbc.update("""
                    INSERT INTO ai_concierge_operation_item
                    (operation_id, target_id, sort_order, target_label, state) VALUES (?, ?, ?, ?, 'PENDING')
                    """, operationId, worker.id(), i + 1, worker.label());
        }
    }

    void freezeAll(long operationId) {
        // 选择“全部”时一次性冻结匹配名单，后续翻页和审核都读取这张明细表。
        jdbc.update("""
                INSERT INTO ai_concierge_operation_item
                (operation_id, target_id, sort_order, target_label, state)
                SELECT ?, id, ROW_NUMBER() OVER (ORDER BY worker_no, id), CONCAT('工号 ', worker_no), 'PENDING'
                """ + PENDING_WORKERS, operationId);
    }

    Long nextPending(long operationId) {
        return jdbc.queryForList("SELECT target_id" + ITEMS + "AND state = 'PENDING' ORDER BY sort_order LIMIT 1",
                Long.class, operationId).stream().findFirst().orElse(null);
    }

    void finishItem(long operationId, long targetId, String state, Integer code, String message) {
        jdbc.update("""
                UPDATE ai_concierge_operation_item SET state = ?, result_code = ?, result_message = ?
                WHERE operation_id = ? AND target_id = ? AND state = 'PENDING'
                """, state, code, message, operationId, targetId);
    }

    BatchProgress progress(long operationId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total, COUNT(CASE WHEN state = 'PASSED' THEN 1 END) AS passed,
                       COUNT(CASE WHEN state = 'SKIPPED' THEN 1 END) AS skipped,
                       COUNT(CASE WHEN state = 'FAILED' THEN 1 END) AS failed
                """ + ITEMS, (row, n) -> new BatchProgress(row.getLong("total"), row.getLong("passed"),
                row.getLong("skipped"), row.getLong("failed")), operationId);
    }

    PageResult<BatchItem> page(long operationId, int page, int size) {
        long total = jdbc.queryForObject("SELECT COUNT(*)" + ITEMS, Long.class, operationId);
        var records = jdbc.query("SELECT target_id, target_label, state, result_code, result_message"
                        + ITEMS + "ORDER BY sort_order LIMIT ? OFFSET ?", (row, n) -> new BatchItem(
                        row.getLong("target_id"), row.getString("target_label"), row.getString("state"),
                        row.getObject("result_code", Integer.class), row.getString("result_message")),
                operationId, size, (long) (page - 1) * size);
        return PageResult.of(new Page<BatchItem>(page, size, total).setRecords(records));
    }

    record FirstPage(long total, List<OperationTarget> workers) {}
}
