package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.enums.WorkStatusEnum;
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

import java.util.List;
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

    OperationCard start(long sessionId, long messageId, LoginUser actor, ConciergeOperationCommand command) {
        requireRole(command.action(), actor);
        Long target = targets.resolve(command, actor);
        Operation operation = store.begin(sessionId, messageId, actor, command.action(), target);
        return execute(sessionId, operation.id(), actor, null);
    }

    OperationCard resume(long sessionId, long messageId, LoginUser actor) {
        Operation operation = store.findMessage(sessionId, messageId, actor);
        return operation == null ? null : execute(sessionId, operation.id(), actor, null);
    }

    OperationCard view(long sessionId, long operationId, LoginUser actor, int page) {
        return card(store.require(sessionId, operationId, actor, false), actor, page);
    }

    OperationCard select(long sessionId, long operationId, LoginUser actor, Long target) {
        return execute(sessionId, operationId, actor, target);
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
                        current.targetId(), current.receipt(), false);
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
        };
    }

    private static Receipt orderReceipt(WorkOrder order, String result, String prefix, boolean accepted) {
        String number = order.getOrderNo();
        return new Receipt(new OperationReceipt(number, "工单 " + number + " " + result + "。",
                prefix + "/order/" + order.getId()), order.getAcceptedWorkerId(),
                accepted ? order.getAcceptedTime().toLocalDate() : null);
    }

    private OperationCard card(Operation operation, LoginUser actor, int page) {
        CandidatePage candidates = operation.state() == State.AWAIT_TARGET
                ? targets.candidates(operation.action(), actor, page) : new CandidatePage(List.of(), 1, false);
        return new OperationCard(operation.id(), operation.messageId(), operation.action().name(),
                operation.state().name(), operation.targetId(), candidates.rows(), candidates.page(), candidates.hasMore(),
                operation.receipt() == null ? null : operation.receipt().result(), operation.cachePending());
    }

    private static void requireRole(Action action, LoginUser actor) {
        if (!action.role.equals(actor.getRoleCode())) throw BizException.of(ResultCode.FORBIDDEN);
    }
}
