package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.common.util.SecurityUtils;
import com.ycc.zhixiucloud.response.ConciergeResponse.Table;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Block;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Plan;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 有界查询计划和统一证据包的执行内核。
 *
 * <p>每次执行前都会使用当前登录角色重新校验目录与数据范围。单块查询出现业务异常时
 * 原样向上返回，保持既有 SSE 错误语义。多块查询中单个块失败不会吞掉其他已授权结果，
 * 但若所有块都失败，仍返回第一个业务异常。</p>
 */
@Component
@RequiredArgsConstructor
class ConciergeQueryKernel {

    private final ConciergeQueryValidator validator;
    private final ConciergeQueries queries;

    /** 执行默认第一页，供聊天主流程使用。 */
    Evidence execute(Plan plan) {
        return execute(plan, 1);
    }

    /**
     * 执行整个计划并组装摘要和结果块。
     *
     * @param plan 通过目录编译的 V1 计划
     * @param page 所有块共用的页码
     * @return 后端事实证据包
     */
    Evidence execute(Plan plan, int page) {
        String role = SecurityUtils.currentRoleCode();
        validator.validate(plan, role);
        List<BlockEvidence> evidence = new ArrayList<>();
        BizException firstFailure = null;
        for (Block block : plan.blocks()) {
            try {
                // 每次执行都读取当前登录用户，历史重查沿用同一套权限。
                Table table = queries.execute(block.executable(), page);
                // 每个结果块携带稳定 ID。前端同时收到多张表时，可按块分别翻页和替换数据。
                table = withBlockId(table, block.id());
                evidence.add(new BlockEvidence(block.id(), table, null, null));
            } catch (BizException failure) {
                if (firstFailure == null) firstFailure = failure;
                if (plan.blocks().size() == 1) throw failure;
                evidence.add(new BlockEvidence(block.id(), null, failure.getCode(), failure.getMessage()));
            }
        }
        if (evidence.stream().noneMatch(item -> item.table() != null)) throw firstFailure;
        return new Evidence(plan, evidence, summary(evidence));
    }

    /**
     * 只执行指定结果块，供历史表格翻页。
     *
     * @param plan     V1 计划
     * @param blockId  稳定块 ID
     * @param page     页码
     * @return 单个结果表格
     */
    Table executeBlock(Plan plan, String blockId, int page) {
        String role = SecurityUtils.currentRoleCode();
        validator.validate(plan, role);
        Block block = plan.blocks().stream().filter(item -> item.id().equals(blockId)).findFirst()
                .orElseThrow(() -> BizException.of(ResultCode.NOT_FOUND, "查询结果块不存在"));
        // 单块重查仍重新校验计划，防止历史 JSON 被修改后绕过权限。
        return withBlockId(queries.execute(block.executable(), page), block.id());
    }

    /**
     * 给领域查询返回的表格附加计划块 ID。
     *
     * <p>领域查询只负责生成数据，不需要知道自己在完整计划中的位置。由统一执行内核
     * 补充 blockId，可以避免每个查询实现重复维护协议字段。</p>
     */
    private static Table withBlockId(Table table, String blockId) {
        return new Table(table.title(), table.columns(), table.rows(), table.total(), table.page(),
                table.hasMore(), table.summary(), blockId);
    }

    private static String summary(List<BlockEvidence> evidence) {
        // 摘要全部来自数据库结果，模型只在既有评语场景中追加一句受控概括。
        return evidence.stream().map(item -> item.table() != null ? item.table().summary()
                        : "查询「" + item.blockId() + "」失败：" + item.message())
                .filter(text -> text != null && !text.isBlank())
                .collect(Collectors.joining("\n\n"));
    }

    /** 一个查询块的执行结果。 */
    record BlockEvidence(String blockId, Table table, Integer errorCode, String message) {
    }

    /** 一次问答的全部查询证据。 */
    record Evidence(Plan plan, List<BlockEvidence> blocks, String summary) {

        /** 当前计划实际返回的表格，保持块顺序。 */
        List<Table> tables() {
            // 失败块不生成表格，但会在统一摘要中写明原因。
            return blocks.stream().map(BlockEvidence::table).filter(java.util.Objects::nonNull).toList();
        }
    }
}
