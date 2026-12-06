package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ycc.zhixiucloud.common.constant.RedisKeys;
import com.ycc.zhixiucloud.common.enums.OrderStatusEnum;
import com.ycc.zhixiucloud.common.enums.WorkStatusEnum;
import com.ycc.zhixiucloud.entity.MaintenanceWorker;
import com.ycc.zhixiucloud.entity.WorkOrder;
import com.ycc.zhixiucloud.mapper.MaintenanceWorkerMapper;
import com.ycc.zhixiucloud.mapper.WorkOrderMapper;
import com.ycc.zhixiucloud.service.OrderCacheService;
import com.ycc.zhixiucloud.service.MaintenanceWorkerService;
import com.ycc.zhixiucloud.service.WorkerPresenceService;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

@Service
@RequiredArgsConstructor
class ConciergeOperationEffects {

    private static final int RANK_TTL_DAYS = 60;
    private static final DefaultRedisScript<Long> RANK_ONCE = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[2]) ~= 0 then return 0 end
            redis.call('ZINCRBY', KEYS[1], 1, ARGV[1])
            redis.call('SET', KEYS[2], '1', 'EX', ARGV[2])
            redis.call('EXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);
    private final WorkOrderMapper orders;
    private final MaintenanceWorkerMapper workers;
    private final OrderCacheService cache;
    private final MaintenanceWorkerService workerService;
    private final WorkerPresenceService presence;
    private final StringRedisTemplate redis;

    void synchronize(Operation operation) {
        if (operation.action().self()) {
            // 与后续状态更新按档案行锁串行，使旧回执的收尾不会覆盖一个更新的状态。
            var worker = workers.selectOne(Wrappers.<MaintenanceWorker>lambdaQuery()
                    .eq(MaintenanceWorker::getId, operation.targetId()).last("FOR UPDATE"));
            // 恢复时使用数据库中的现状，避免再次应用一条早已被改写的在线指令。
            if (worker != null && (Integer.valueOf(WorkStatusEnum.ONLINE.getCode()).equals(worker.getWorkStatus())
                    || Integer.valueOf(WorkStatusEnum.BUSY.getCode()).equals(worker.getWorkStatus()))) {
                presence.online(worker.getId(), worker.getWorkStatus(), worker.getCurrentLoad());
            } else {
                presence.offline(operation.targetId());
            }
            return;
        }

        var order = orders.selectOne(Wrappers.<WorkOrder>lambdaQuery()
                .eq(WorkOrder::getId, operation.targetId()).last("FOR UPDATE"));
        if (order != null) {
            // 订单可能在上一轮失败后已进入下一状态。从当前数据库记录重建缓存。
            if (OrderStatusEnum.PENDING.getCode().equals(order.getStatus())) cache.addToPendingPool(order, null);
            else cache.removeFromPendingPool(order.getId());
            cache.cacheStatus(order);
            Long workerId = order.getAcceptedWorkerId();
            if (workerId != null) {
                if (operation.action() == Action.SUBMIT_EVALUATION) {
                    // 重试使用最新数据库评分。师傅行锁防止旧回执覆盖新评价的评分榜。
                    var worker = workers.selectOne(Wrappers.<MaintenanceWorker>lambdaQuery()
                            .eq(MaintenanceWorker::getId, workerId).last("FOR UPDATE"));
                    if (worker != null) workerService.syncScoreRank(workerId, worker.getAvgScore());
                } else {
                    var worker = workers.selectById(workerId);
                    presence.touch(workerId, worker == null ? null : worker.getCurrentLoad());
                }
            }
        }
        if (operation.action() == Action.ACCEPT_ASSIGNMENT) increaseRankOnce(operation);
    }

    private void increaseRankOnce(Operation operation) {
        var receipt = operation.receipt();
        LocalDate accepted = receipt.acceptedOn();
        // 过期的历史接单不重建已清理的榜单，月度归属由原始接受时间决定。
        if (accepted.isBefore(LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(RANK_TTL_DAYS))) return;
        String key = RedisKeys.of(RedisKeys.WORKER_ORDER_RANK, RedisKeys.monthSuffix(accepted));
        String marker = RedisKeys.of(RedisKeys.AI_CONCIERGE_RANK_ONCE, operation.id());
        // 标记与加分由同一 Redis 脚本完成。即使 MySQL 的同步标记未更新，也不会重复加分。
        Long result = redis.execute(RANK_ONCE, List.of(key, marker), receipt.workerId().toString(),
                Long.toString(RANK_TTL_DAYS * 86400L));
        if (result == null) throw new IllegalStateException("接单榜同步无返回值");
    }
}
