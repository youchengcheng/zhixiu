package com.ycc.zhixiucloud.service.concierge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.PageResult;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.request.ConciergeRequest.Scope;
import com.ycc.zhixiucloud.response.ConciergeResponse.BatchItem;
import com.ycc.zhixiucloud.response.ConciergeResponse.BatchProgress;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationReceipt;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.service.MaintenanceWorkerService;
import com.ycc.zhixiucloud.service.concierge.ConciergeBatchApprovalStore.FirstPage;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Operation;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Receipt;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.State;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.function.Consumer;

@Service
@Slf4j
@RequiredArgsConstructor
class ConciergeBatchApprovalService {

    private final ConciergeOperationStore operations;
    private final ConciergeBatchApprovalStore items;
    private final MaintenanceWorkerService workers;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    Operation start(long sessionId, long messageId, LoginUser actor) {
        return transactions.execute(tx -> operations.begin(sessionId, messageId, actor, Action.BATCH_APPROVE_WORKERS,
                null, State.AWAIT_SCOPE, items.firstPage(), null));
    }

    Operation select(long session, long id, LoginUser actor, Scope scope) {
        return transactions.execute(tx -> {
            var operation = requireBatch(session, id, actor, true);
            if (operation.state() != State.AWAIT_SCOPE) {
                // 接口重试沿用原快照。换范围必须重新发起预览。
                if (operation.preview().path("scope").asText().equals(scope.name())) return operation;
                throw BizException.of(ResultCode.CONFLICT, "本次审核范围已固定");
            }
            if (scope == Scope.FIRST_PAGE) {
                var firstPage = json.convertValue(operation.preview(), FirstPage.class);
                items.freezePage(id, firstPage.workers());
            } else {
                items.freezeAll(id);
            }
            if (items.progress(id).total() == 0) {
                throw BizException.of(ResultCode.CONFLICT, "当前没有可确认的审核人员");
            }
            return operations.updatePreview(operation, null, State.AWAIT_CONFIRM, Map.of("scope", scope),
                    ConciergeOperationService.now().plusMinutes(15));
        });
    }

    PageResult<BatchItem> page(long session, long id, LoginUser actor, int page, int size) {
        var operation = requireBatch(session, id, actor, false);
        if (operation.state() == State.AWAIT_SCOPE) {
            throw BizException.of(ResultCode.CONFLICT, "请先选择审核范围");
        }
        return items.page(id, page, size);
    }

    BatchProgress progress(Operation operation) {
        return operation.state() == State.AWAIT_SCOPE ? null : items.progress(operation.id());
    }

    Operation confirm(long session, long id, LoginUser actor, Consumer<Operation> progress) {
        var running = transactions.execute(tx -> {
            var operation = requireBatch(session, id, actor, true);
            if (operation.state() == State.COMPLETE || operation.state() == State.RUNNING) return operation;
            ConciergeOperationService.requireActivePreview(operation);
            return operations.updatePreview(operation, null, State.RUNNING, operation.preview(), operation.expiresAt());
        });
        if (running.state() == State.COMPLETE) return running;
        progress.accept(running);

        // 每一项自己提交。连接断开时，下次确认从仍为 PENDING 的人员恢复。
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
        int processed = 0;
        while (System.nanoTime() < deadline) {
            Long[] attempted = new Long[1];
            try {
                running = transactions.execute(tx -> {
                    var operation = requireBatch(session, id, actor, true);
                    if (operation.state() == State.COMPLETE) return operation;
                    attempted[0] = items.nextPending(id);
                    if (attempted[0] == null) return finish(operation);
                    // 待审条件更新和本项回执在同一事务，异常时一起回滚。
                    boolean passed = workers.tryApprovePendingForConcierge(attempted[0]);
                    items.finishItem(id, attempted[0], passed ? "PASSED" : "SKIPPED", null,
                            passed ? "审核通过" : "已处理或档案已不可用");
                    if (passed) log.info("管家批量审核通过，operationId={}, operatorId={}, workerId={}",
                            id, actor.getUserId(), attempted[0]);
                    return operation;
                });
            } catch (BizException | DataIntegrityViolationException e) {
                if (attempted[0] == null) throw e;
                // 单条数据约束或业务校验异常已回滚，另开事务记录失败，后续条目仍可执行。
                // 连接故障、死锁等临时异常由外层返回重试提示，原待处理项保持 PENDING。
                int code = e instanceof BizException business ? business.getCode() : ResultCode.CONFLICT.getCode();
                log.warn("管家批量审核单项失败，operationId={}, workerId={}, code={}", id, attempted[0], code);
                transactions.executeWithoutResult(tx -> {
                    requireBatch(session, id, actor, true);
                    items.finishItem(id, attempted[0], "FAILED", code, "审核失败，请查看师傅管理页面");
                });
            }
            if (running.state() == State.COMPLETE) return running;
            if (++processed % 5 == 0) progress.accept(running);
        }
        return requireBatch(session, id, actor, false);
    }

    private Operation finish(Operation operation) {
        var result = items.progress(operation.id());
        String text = "审核结束。通过 %d 人，跳过 %d 人，失败 %d 人。"
                .formatted(result.passed(), result.skipped(), result.failed());
        return operations.complete(operation, null,
                new Receipt(new OperationReceipt("固定审核名单", text, "/admin/worker"), null, null), false);
    }

    private Operation requireBatch(long session, long id, LoginUser actor, boolean lock) {
        var operation = operations.require(session, id, actor, lock);
        if (operation.action() != Action.BATCH_APPROVE_WORKERS) {
            throw BizException.of(ResultCode.PARAM_ERROR, "这张办理单没有批量审核名单");
        }
        if (!Action.BATCH_APPROVE_WORKERS.role.equals(actor.getRoleCode())) throw BizException.of(ResultCode.FORBIDDEN);
        return operation;
    }
}
