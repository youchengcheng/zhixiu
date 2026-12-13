package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Kind;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueryIntent.Milestone;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueryIntent.OrderFilter;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Block;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Filter;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Operator;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Plan;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证 AI 查询计划在进入业务执行前的目录和角色边界。
 *
 * <p>这些用例直接覆盖最近发现的低权限角色字段校验问题，并固定未知字段、
 * 管理员专用能力和结果块数量上限的行为。</p>
 */
class ConciergeQueryValidatorTest {

    private final ConciergeQueryValidator validator =
            new ConciergeQueryValidator(new ConciergeCapabilityCatalog());

    @Test
    void ownerCompletedOrderPlanPassesWithoutAdminOnlyFlag() {
        // 缺省布尔值表示 false，业主计划不应写入仅管理员可见的 groupByWorker 字段。
        Query executable = new Query(Kind.ORDER_REPORT, null, null, "COMPLETED",
                new OrderFilter(Milestone.COMPLETED, null, false, false, null), null);
        Block block = Block.of("block-1", ConciergeCapabilityCatalog.ORDERS, "work_order",
                List.of(new Filter("status", Operator.EQ, "COMPLETED"),
                        new Filter("milestone", Operator.EQ, "已完成")),
                "activityTime", true, executable);

        assertDoesNotThrow(() -> validator.validate(Plan.single(block), "OWNER"));
    }

    @Test
    void ownerCannotInjectAdminOnlyGroupingFlag() {
        // 即使攻击者篡改历史 JSON，也不能把管理员分组字段塞进业主查询。
        Query executable = new Query(Kind.ORDER_REPORT, null, null, "COMPLETED",
                new OrderFilter(Milestone.COMPLETED, null, false, false, null), null);
        Block block = Block.of("block-1", ConciergeCapabilityCatalog.ORDERS, "work_order",
                List.of(new Filter("groupByWorker", Operator.FLAG, "false")),
                "activityTime", true, executable);

        BizException failure = assertThrows(BizException.class,
                () -> validator.validate(Plan.single(block), "OWNER"));
        assertEquals(ResultCode.PARAM_ERROR.getCode(), failure.getCode());
    }

    @Test
    void unknownFieldIsRejectedBeforeExecution() {
        // 字段白名单不依赖 SQL 拼接，未登记字段会在查询内核入口直接失败。
        Query executable = new Query(Kind.NOTIFICATIONS, null, null, null);
        Block block = Block.of("block-1", ConciergeCapabilityCatalog.DOMAINS, "notification",
                List.of(new Filter("database_password", Operator.EQ, "x")),
                "createTime", true, executable);

        BizException failure = assertThrows(BizException.class,
                () -> validator.validate(Plan.single(block), "OWNER"));
        assertEquals(ResultCode.PARAM_ERROR.getCode(), failure.getCode());
    }

    @Test
    void workerLoadCapabilityIsAdminOnly() {
        // 师傅负载在目录层绑定 ADMIN，业主即使构造同名块也会收到无权限错误。
        Query executable = new Query(Kind.WORKER_LOAD, null, null, null, null,
                new ConciergeQueryIntent.LoadFilter(false, true, null));
        Block block = Block.of("block-1", ConciergeCapabilityCatalog.LOAD, "worker",
                List.of(), "currentLoad", false, executable);

        BizException failure = assertThrows(BizException.class,
                () -> validator.validate(Plan.single(block), "OWNER"));
        assertEquals(ResultCode.FORBIDDEN.getCode(), failure.getCode());
    }

    @Test
    void planIsLimitedToThreeBlocks() {
        // 上限保证一次问答的模型识别、Mapper 查询和前端表格数量都有明确边界。
        Block block = notificationBlock("block-%d");
        Plan plan = new Plan(ConciergeQuerySpec.VERSION, List.of(
                withId(block, "block-1"), withId(block, "block-2"),
                withId(block, "block-3"), withId(block, "block-4")));

        BizException failure = assertThrows(BizException.class,
                () -> validator.validate(plan, "OWNER"));
        assertEquals(ResultCode.PARAM_ERROR.getCode(), failure.getCode());
    }

    private static Block notificationBlock(String pattern) {
        Query executable = new Query(Kind.NOTIFICATIONS, null, null, "UNREAD");
        return Block.of(pattern, ConciergeCapabilityCatalog.DOMAINS, "notification",
                List.of(new Filter("unreadOnly", Operator.FLAG, "true")),
                "createTime", true, executable);
    }

    private static Block withId(Block source, String id) {
        // Block 是 record，替换 ID 时保留其余已构造的筛选、排序和执行条件。
        return new Block(id, source.capability(), source.domain(), source.filters(), source.sort(),
                source.page(), source.executable());
    }
}
