package com.ycc.zhixiucloud.service.concierge;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ycc.zhixiucloud.common.enums.WorkStatusEnum;
import com.ycc.zhixiucloud.common.result.PageResult;
import com.ycc.zhixiucloud.request.ConciergeRequest.ConfirmOperation;
import com.ycc.zhixiucloud.request.ConciergeRequest.SelectOperation;
import com.ycc.zhixiucloud.request.EvaluateRequestVO;
import com.ycc.zhixiucloud.response.ConciergeResponse.BatchItem;
import com.ycc.zhixiucloud.service.EvaluationService;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.entity.WorkOrder;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationCard;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationReceipt;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.service.AssignService;
import com.ycc.zhixiucloud.service.MaintenanceWorkerService;
import com.ycc.zhixiucloud.service.WorkOrderService;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Operation;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Receipt;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.State;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationTargets.CandidatePage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import org.springframework.transaction.TransactionDefinition;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.Objects;

@Service
@Slf4j
@RequiredArgsConstructor
class ConciergeOperationService {

    private final ConciergeOperationStore store;
    private final ConciergeOperationTargets targets;
    private final ConciergeOperationEffects effects;
    private final TransactionTemplate transactions;
    private final AssignService assignments;
    private final WorkOrderService orders;
    private final MaintenanceWorkerService workers;
    private final EvaluationService evaluations;
    private final ConciergeBatchApprovalService batches;
    private final ConciergeExtendedOperations extensions;

    OperationCard start(long sessionId, long messageId, LoginUser actor, ConciergeOperationCommand command, String question) {
        requireRole(command.action(), actor);
        if (command.action().extended()) {
            return card(extensions.begin(sessionId, messageId, actor, command, question), actor, 1);
        }
        if (command.action() == Action.BATCH_APPROVE_WORKERS) {
            return card(batches.start(sessionId, messageId, actor), actor, 1);
        }
        Long target = targets.resolve(command, actor);
        if (command.action() == Action.SUBMIT_EVALUATION) {
            var operation = store.begin(sessionId, messageId, actor, command.action(), null,
                    State.AWAIT_TARGET, evaluationPreview(command), null);
            return target == null ? card(operation, actor, 1) : execute(sessionId, operation.id(), actor, target);
        }
        Operation operation = store.begin(sessionId, messageId, actor, command.action(), target);
        return execute(sessionId, operation.id(), actor, null);
    }

    OperationCard resume(long sessionId, long messageId, LoginUser actor) {
        Operation operation = store.findMessage(sessionId, messageId, actor);
        if (operation == null) return null;
        if (operation.action() == Action.CREATE_REPAIR && operation.state() == State.READY) {
            return card(extensions.prepareRepair(sessionId, operation, actor), actor, 1);
        }
        return execute(sessionId, operation.id(), actor, null);
    }

    OperationCard view(long sessionId, long operationId, LoginUser actor, int page) {
        return card(store.require(sessionId, operationId, actor, false), actor, page);
    }

    OperationCard select(long sessionId, long operationId, LoginUser actor, SelectOperation selection) {
        if (selection.scope() != null) {
            return card(batches.select(sessionId, operationId, actor, selection.scope()), actor, 1);
        }
        var operation = store.require(sessionId, operationId, actor, false);
        requireRole(operation.action(), actor);
        return operation.action().extended()
                ? card(extensions.select(sessionId, operationId, actor, selection.targetId()), actor, 1)
                : execute(sessionId, operationId, actor, selection.targetId());
    }

    PageResult<BatchItem> items(long sessionId, long operationId, LoginUser actor, int page, int size) {
        return batches.page(sessionId, operationId, actor, page, size);
    }

    OperationCard confirm(long session, long id, LoginUser actor, ConfirmOperation form, Consumer<OperationCard> progress) {
        var current = store.require(session, id, actor, false);
        requireRole(current.action(), actor);
        if (current.action().extended()) {
            return card(synchronize(session, extensions.confirm(session, current, actor, form), actor), actor, 1);
        }
        if (form.details() != null || form.reviewToken() != null) throw invalidConfirmation();
        if (current.action() == Action.BATCH_APPROVE_WORKERS) {
            if (form.score() != null || form.content() != null) throw invalidConfirmation();
            return card(batches.confirm(session, id, actor, item -> progress.accept(card(item, actor, 1))), actor, 1);
        }
        if (current.action() != Action.SUBMIT_EVALUATION) throw invalidConfirmation();

        // 与普通评价同用 READ_COMMITTED。并行评价相同师傅时，评分计算可见上一事务的提交。
        var evaluationTransaction = new TransactionTemplate(Objects.requireNonNull(transactions.getTransactionManager()));
        evaluationTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Operation completed = evaluationTransaction.execute(tx -> {
            var operation = store.require(session, id, actor, true);
            if (operation.state() == State.COMPLETE) return operation;
            requireActivePreview(operation);
            if (form.score() == null) throw BizException.of(ResultCode.PARAM_ERROR, "请选择 1–5 星");
            targets.requireOrder(operation.action(), operation.targetId(), actor);
            var request = new EvaluateRequestVO();
            request.setScore(form.score());
            request.setContent(form.content());
            // 只接收用户最终星级和文字。工单由预览绑定，业务写入与回执一并提交。
            WorkOrder order = evaluations.submitForConcierge(operation.targetId(), request);
            return store.complete(operation, order.getId(), orderReceipt(order, "已提交评价", "/owner", false), true);
        });
        return card(synchronize(session, Objects.requireNonNull(completed), actor), actor, 1);
    }

    static void requireActivePreview(Operation operation) {
        if (operation.state() != State.AWAIT_CONFIRM || operation.expiresAt() == null
                || !now().isBefore(operation.expiresAt())) {
            throw BizException.of(ResultCode.CONFLICT, "办理预览不可确认或已过期，请重新生成");
        }
    }

    static LocalDateTime now() {
        return LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
    }

    private static BizException invalidConfirmation() {
        return BizException.of(ResultCode.PARAM_ERROR, "确认参数与办理动作不匹配");
    }

    private static LinkedHashMap<String, Object> evaluationPreview(ConciergeOperationCommand command) {
        var form = new LinkedHashMap<String, Object>();
        form.put("score", command.preview().score());
        form.put("content", command.preview().content());
        return form;
    }

    private OperationCard execute(long sessionId, long operationId, LoginUser actor, Long selection) {
        Operation current = transactions.execute(status -> {
            Operation operation = store.require(sessionId, operationId, actor, true);
            requireRole(operation.action(), actor);
            // 办理完成后绑定原目标。重复提交可以读原回执，换成另一张工单则拒绝。
            if (operation.targetId() != null && selection != null && !operation.targetId().equals(selection)) {
                throw BizException.of(ResultCode.CONFLICT, "这张办理单已绑定其他目标");
            }
            if (operation.state() == State.COMPLETE) return operation;
            if (operation.action().extended()) return operation;
            if (operation.action() == Action.BATCH_APPROVE_WORKERS) {
                if (selection != null) throw invalidConfirmation();
                return operation;
            }
            if (operation.action() == Action.SUBMIT_EVALUATION) {
                if (operation.state() != State.AWAIT_TARGET || selection == null) return operation;
                var order = targets.requireOrder(operation.action(), selection, actor);
                ObjectNode preview = operation.preview().deepCopy();
                preview.put("orderNo", order.getOrderNo());
                // 期限从目标明确并可核对草稿时起算。
                return store.updatePreview(operation, selection, State.AWAIT_CONFIRM, preview, now().plusMinutes(15));
            }
            Long target = operation.state() == State.AWAIT_TARGET ? selection : operation.targetId();
            if (target == null) return operation;
            targets.requireEligible(operation.action(), target, actor);
            Receipt receipt = perform(operation.action(), target, actor);
            return store.complete(operation, target, receipt, operation.action() != Action.APPROVE_WORKER);
        });
        // 提交业务与回执以后才同步 Redis。失败保留待同步标记，并正常交付业务回执。
        return card(synchronize(sessionId, Objects.requireNonNull(current), actor), actor, 1);
    }

    private Operation synchronize(long sessionId, Operation operation, LoginUser actor) {
        if (!operation.cachePending()) return operation;
        try {
            return transactions.execute(status -> {
                Operation current = store.require(sessionId, operation.id(), actor, true);
                if (current.cachePending()) {
                    effects.synchronize(current);
                    store.markSynced(current.id());
                }
                return new Operation(current.id(), current.messageId(), current.action(), current.state(),
                        current.targetId(), current.receipt(), false, current.preview(), current.expiresAt());
            });
        } catch (RuntimeException e) {
            log.warn("管家办理已提交，Redis 同步待重试，operationId={}", operation.id(), e);
            return operation;
        }
    }

    private Receipt perform(Action action, Long id, LoginUser actor) {
        return switch (action) {
            case APPROVE_WORKER -> {
                var worker = workers.approvePendingForConcierge(id);
                String label = "工号 " + worker.getWorkerNo();
                log.info("管家审核通过：operatorId={}, workerId={}", actor.getUserId(), id);
                yield new Receipt(new OperationReceipt(label, label + " 的师傅审核已通过。", "/admin/worker"), id, null);
            }
            case GO_ONLINE, GO_OFFLINE -> {
                int workStatus = action == Action.GO_ONLINE ? WorkStatusEnum.ONLINE.getCode() : WorkStatusEnum.OFFLINE.getCode();
                var worker = workers.switchStatusForConcierge(workStatus);
                String label = "工号 " + worker.getWorkerNo();
                yield new Receipt(new OperationReceipt(label, "你已" + action.label + "。", "/worker/workbench"), id, null);
            }
            case CONFIRM_COMPLETION -> orderReceipt(orders.confirmForConcierge(id), "已确认完工", "/owner", false);
            case ACCEPT_ASSIGNMENT -> orderReceipt(assignments.acceptForConcierge(id), "已接受派单", "/worker", true);
            case MARK_ARRIVAL -> orderReceipt(orders.arriveForConcierge(id), "已标记到场", "/worker", false);
            default -> throw invalidConfirmation();
        };
    }

    static Receipt orderReceipt(WorkOrder order, String result, String prefix, boolean accepted) {
        String number = order.getOrderNo();
        return new Receipt(new OperationReceipt(number, "工单 " + number + " " + result + "。",
                prefix + "/order/" + order.getId()), order.getAcceptedWorkerId(),
                accepted ? order.getAcceptedTime().toLocalDate() : null);
    }

    private OperationCard card(Operation operation, LoginUser actor, int page) {
        CandidatePage candidates = operation.state() == State.AWAIT_TARGET
                ? operation.action().extended() ? extensions.candidates(operation, actor, page)
                    : targets.candidates(operation.action(), actor, page)
                : new CandidatePage(List.of(), 1, false);
        boolean expired = operation.state() == State.AWAIT_CONFIRM && !now().isBefore(operation.expiresAt());
        var preview = operation.state() == State.AWAIT_TARGET || expired || operation.state() == State.COMPLETE
                ? null : operation.preview();
        if (preview != null && operation.action().extended()) {
            // 草稿会话、原公告快照和工单版本仅用于后端确认。前端收到可核对的字段。
            ObjectNode publicPreview = preview.deepCopy();
            publicPreview.remove(List.of("assistantSessionId", "draftId", "question", "announcementSnapshot", "orderVersion"));
            preview = publicPreview;
        }
        return new OperationCard(operation.id(), operation.messageId(), operation.action().name(),
                expired ? "EXPIRED" : operation.state().name(), operation.targetId(), candidates.rows(), candidates.page(),
                candidates.hasMore(), operation.receipt() == null ? null : operation.receipt().result(),
                operation.cachePending(), preview, operation.expiresAt(),
                operation.action() == Action.BATCH_APPROVE_WORKERS ? batches.progress(operation) : null);
    }

    private static void requireRole(Action action, LoginUser actor) {
        // 动作目录允许一个能力声明多个角色；最终仍以服务端登录角色为准。
        if (!action.allowedFor(actor.getRoleCode())) throw BizException.of(ResultCode.FORBIDDEN);
    }
}
