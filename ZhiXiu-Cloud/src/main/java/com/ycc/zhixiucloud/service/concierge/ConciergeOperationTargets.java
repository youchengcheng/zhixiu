package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ycc.zhixiucloud.common.enums.AuditStatusEnum;
import com.ycc.zhixiucloud.common.enums.OrderStatusEnum;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.entity.MaintenanceWorker;
import com.ycc.zhixiucloud.entity.WorkOrder;
import com.ycc.zhixiucloud.mapper.MaintenanceWorkerMapper;
import com.ycc.zhixiucloud.mapper.WorkOrderMapper;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationTarget;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.service.MaintenanceWorkerService;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
class ConciergeOperationTargets {

    private static final int PAGE_SIZE = 8;
    private final WorkOrderMapper orders;
    private final MaintenanceWorkerMapper workerRecords;
    private final MaintenanceWorkerService workers;

    Long resolve(ConciergeOperationCommand command, LoginUser actor) {
        Action action = command.action();
        if (action.self()) return workers.requireCurrentWorker().getId();
        if (action == Action.APPROVE_WORKER && command.code() != null) {
            var worker = workerRecords.selectOne(pendingWorkers().eq(MaintenanceWorker::getWorkerNo, command.code()));
            if (worker == null) throw unavailable();
            return worker.getId();
        }
        if (action.order() && (command.code() != null || command.pageOrderId() != null)) {
            // 用户明确给出的工单号优先于浮窗所在页面。
            var scope = orderScope(action, actor);
            if (command.code() != null) scope.eq(WorkOrder::getOrderNo, command.code());
            else scope.eq(WorkOrder::getId, command.pageOrderId());
            var order = orders.selectOne(scope);
            if (order == null) throw unavailable();
            return order.getId();
        }
        // 由用户选择目标，即使查询结果只有一条。
        return null;
    }

    CandidatePage candidates(Action action, LoginUser actor, int page) {
        if (action == Action.APPROVE_WORKER) {
            var result = workerRecords.selectPage(new Page<>(page, PAGE_SIZE),
                    pendingWorkers().orderByAsc(MaintenanceWorker::getWorkerNo, MaintenanceWorker::getId));
            return new CandidatePage(result.getRecords().stream()
                    .map(worker -> new OperationTarget(worker.getId(), "工号 " + worker.getWorkerNo())).toList(),
                    page, result.getPages() > page);
        }
        var result = orders.selectPage(new Page<>(page, PAGE_SIZE),
                orderScope(action, actor).orderByDesc(WorkOrder::getId));
        return new CandidatePage(result.getRecords().stream()
                .map(order -> new OperationTarget(order.getId(), order.getOrderNo() + " · " + order.getTitle())).toList(),
                page, result.getPages() > page);
    }

    void requireEligible(Action action, Long target, LoginUser actor) {
        // 候选或页面可能已过期，提交时重新检查角色、归属和当前状态。
        boolean eligible = switch (action) {
            case APPROVE_WORKER -> workerRecords.exists(pendingWorkers().eq(MaintenanceWorker::getId, target));
            case GO_ONLINE, GO_OFFLINE -> workers.requireCurrentWorker().getId().equals(target);
            case CONFIRM_COMPLETION, ACCEPT_ASSIGNMENT, MARK_ARRIVAL, SUBMIT_EVALUATION, PAUSE_ORDER, RESUME_ORDER ->
                    orders.exists(orderScope(action, actor).eq(WorkOrder::getId, target));
            default -> false;
        };
        if (!eligible) throw unavailable();
    }

    WorkOrder requireOrder(Action action, Long id, LoginUser actor) {
        var order = orders.selectOne(orderScope(action, actor).eq(WorkOrder::getId, id));
        if (order == null) throw unavailable();
        return order;
    }

    WorkOrder lockOrder(Action action, Long id, LoginUser actor) {
        var order = orders.selectOne(orderScope(action, actor).eq(WorkOrder::getId, id).last("FOR UPDATE"));
        if (order == null) throw unavailable();
        return order;
    }

    private LambdaQueryWrapper<WorkOrder> orderScope(Action action, LoginUser actor) {
        var scope = Wrappers.<WorkOrder>lambdaQuery();
        return switch (action) {
            case CONFIRM_COMPLETION -> scope.eq(WorkOrder::getOwnerId, actor.getUserId())
                    .eq(WorkOrder::getStatus, OrderStatusEnum.SUBMITTED.getCode());
            case SUBMIT_EVALUATION -> scope.eq(WorkOrder::getOwnerId, actor.getUserId())
                    .eq(WorkOrder::getStatus, OrderStatusEnum.COMPLETED.getCode());
            case ACCEPT_ASSIGNMENT -> scope.eq(WorkOrder::getAssignedWorkerId, workers.requireCurrentWorker().getId())
                    .eq(WorkOrder::getStatus, OrderStatusEnum.ASSIGNED.getCode());
            case PAUSE_ORDER, RESUME_ORDER -> scope.eq(WorkOrder::getAcceptedWorkerId, workers.requireCurrentWorker().getId())
                    .eq(WorkOrder::getStatus, (action == Action.PAUSE_ORDER ? OrderStatusEnum.GOING : OrderStatusEnum.PAUSED).getCode());
            case ASSIGN_ORDER -> scope.eq(WorkOrder::getStatus, OrderStatusEnum.PENDING.getCode());
            case REASSIGN_ORDER -> scope.in(WorkOrder::getStatus, OrderStatusEnum.ASSIGNED.getCode(),
                    OrderStatusEnum.ACCEPTED.getCode(), OrderStatusEnum.TRANSFER_PENDING.getCode());
            case REJECT_TRANSFER -> scope.eq(WorkOrder::getStatus, OrderStatusEnum.TRANSFER_PENDING.getCode());
            case CANCEL_ORDER -> scope.eq(WorkOrder::getOwnerId, actor.getUserId())
                    .in(WorkOrder::getStatus, OrderStatusEnum.PENDING.getCode(), OrderStatusEnum.ASSIGNED.getCode(),
                            OrderStatusEnum.ACCEPTED.getCode(), OrderStatusEnum.GOING.getCode());
            case REQUEST_TRANSFER, SUBMIT_COMPLETION -> scope
                    .eq(WorkOrder::getAcceptedWorkerId, workers.requireCurrentWorker().getId())
                    .eq(WorkOrder::getStatus, OrderStatusEnum.GOING.getCode());
            case MARK_ARRIVAL -> scope.eq(WorkOrder::getAcceptedWorkerId, workers.requireCurrentWorker().getId())
                    .eq(WorkOrder::getStatus, OrderStatusEnum.ACCEPTED.getCode());
            default -> throw new IllegalArgumentException("该动作不接受工单目标");
        };
    }

    private static LambdaQueryWrapper<MaintenanceWorker> pendingWorkers() {
        return Wrappers.<MaintenanceWorker>lambdaQuery()
                .eq(MaintenanceWorker::getAuditStatus, AuditStatusEnum.PENDING.getCode());
    }

    private static BizException unavailable() {
        return BizException.of(ResultCode.CONFLICT, "目标已处理、状态已变化或当前账号无权办理");
    }

    record CandidatePage(List<OperationTarget> rows, int page, boolean hasMore) {}
}
