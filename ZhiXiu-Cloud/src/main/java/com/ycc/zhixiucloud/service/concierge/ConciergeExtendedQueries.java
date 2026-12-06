package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.common.util.SecurityUtils;
import com.ycc.zhixiucloud.entity.Evaluation;
import com.ycc.zhixiucloud.entity.WorkOrder;
import com.ycc.zhixiucloud.mapper.EvaluationMapper;
import com.ycc.zhixiucloud.mapper.WorkOrderMapper;
import com.ycc.zhixiucloud.request.FeedbackQueryRequestVO;
import com.ycc.zhixiucloud.response.ConciergeResponse.Row;
import com.ycc.zhixiucloud.response.ConciergeResponse.Table;
import com.ycc.zhixiucloud.service.FeedbackService;
import com.ycc.zhixiucloud.service.MaintenanceWorkerService;
import com.ycc.zhixiucloud.service.PropertyService;
import com.ycc.zhixiucloud.service.StatisticsService;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
class ConciergeExtendedQueries {
    private static final int PAGE_SIZE = 8;
    private final FeedbackService feedback;
    private final PropertyService properties;
    private final EvaluationMapper evaluations;
    private final WorkOrderMapper orders;
    private final StatisticsService statistics;
    private final MaintenanceWorkerService workers;

    Table execute(Query query, String role, int page) {
        return switch (query.kind()) {
            case PROPERTIES -> properties(query.keyword(), role, page);
            case FEEDBACK -> feedback(query.status(), role, page);
            case EVALUATIONS -> evaluations(query.status(), role, page);
            case STATISTICS -> statistics(role, page);
            default -> throw BizException.of(ResultCode.PARAM_ERROR);
        };
    }

    private Table properties(String keyword, String role, int page) {
        if (!"OWNER".equals(role)) throw BizException.of(ResultCode.FORBIDDEN);
        // 先由原房产服务限定本人，关键字再匹配这些地址。
        var filtered = properties.listMine().stream()
                .filter(property -> keyword == null || Objects.toString(property.getFullAddress(), "")
                        .toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT))).toList();
        var rows = filtered.stream().skip((long) (page - 1) * PAGE_SIZE).limit(PAGE_SIZE)
                .map(property -> row("/owner/property", property.getFullAddress(),
                        Integer.valueOf(1).equals(property.getIsDefault()) ? "默认" : ""))
                .toList();
        return table("我的房产", List.of("房产地址", "默认"), rows, filtered.size(), page, "匹配房产", "处");
    }

    private Table feedback(String status, String role, int page) {
        var request = new FeedbackQueryRequestVO();
        request.setPageNum(page);
        request.setPageSize(PAGE_SIZE);
        if (status != null) request.setStatus(Integer.valueOf(status));
        var result = "ADMIN".equals(role) ? feedback.pageForAdmin(request) : feedback.pageMine(request);
        String path = "WORKER".equals(role) ? null : "/" + role.toLowerCase(Locale.ROOT) + "/feedback";
        // 反馈查询沿用管理端或本人权限，聊天表格只带业务内容和回复字段。
        var rows = result.getRecords().stream().map(item -> row(path, item.getTitle(), item.getContent(),
                feedbackState(item.getStatus()), item.getReply())).toList();
        return table("问题反馈", List.of("标题", "内容", "状态", "回复"), rows, result.getTotal(), page, "匹配反馈", "条");
    }

    private Table evaluations(String score, String role, int page) {
        var scope = Wrappers.<Evaluation>lambdaQuery();
        switch (role) {
            case "OWNER" -> scope.eq(Evaluation::getOwnerId, SecurityUtils.currentUserId());
            case "WORKER" -> scope.eq(Evaluation::getWorkerId, workers.requireCurrentWorker().getId());
            case "ADMIN" -> { /* 管理员沿用工单管理的全站评审权限。 */ }
            default -> throw BizException.of(ResultCode.FORBIDDEN);
        }
        if (score != null) scope.eq(Evaluation::getScore, Integer.valueOf(score));
        // 已逻辑删除的工单不返回。分页总数与明细使用完全相同的归属和星级条件。
        scope.exists("SELECT 1 FROM work_order wo WHERE wo.id = evaluation.order_id AND wo.deleted = 0");
        var result = evaluations.selectPage(new Page<>(page, PAGE_SIZE), scope
                .orderByDesc(Evaluation::getCreateTime, Evaluation::getId));
        var ids = result.getRecords().stream().map(Evaluation::getOrderId).distinct().toList();
        Map<Long, WorkOrder> workOrders = ids.isEmpty() ? Map.of() : orders.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(WorkOrder::getId, Function.identity()));
        String prefix = "/" + role.toLowerCase(Locale.ROOT) + "/order/";
        var rows = result.getRecords().stream().map(item -> {
            var order = workOrders.get(item.getOrderId());
            return row(prefix + item.getOrderId(), order == null ? null : order.getOrderNo(),
                    item.getScore(), item.getContent(), item.getCreateTime());
        }).toList();
        return table("工单评价", List.of("工单号", "星级", "评语", "评价时间"), rows,
                result.getTotal(), page, "匹配评价", "条");
    }

    private Table statistics(String role, int page) {
        List<Row> rows;
        String summary;
        if ("ADMIN".equals(role)) {
            var overview = statistics.overview();
            rows = List.of(row("/admin/dashboard", "工单总量", overview.getTotalOrders()),
                    row("/admin/dashboard", "待处理", overview.getPendingOrders()),
                    row("/admin/dashboard", "进行中", overview.getGoingOrders()),
                    row("/admin/dashboard", "已完成", overview.getCompletedOrders()),
                    row("/admin/dashboard", "平均响应分钟", overview.getAvgResponseMinutes()),
                    row("/admin/dashboard", "平均处理分钟", overview.getAvgHandleMinutes()),
                    row("/admin/dashboard", "服务平均评分", overview.getAvgScore()),
                    row("/admin/dashboard", "SLA 超时", overview.getSlaBreachedCount()),
                    row("/admin/dashboard", "AI 自助解决率", overview.getAiResolutionRate()));
            summary = "全站共有 %s 张工单，其中 %s 张已完成，%s 张进行中。"
                    .formatted(overview.getTotalOrders(), overview.getCompletedOrders(), overview.getGoingOrders());
        } else if ("WORKER".equals(role)) {
            var own = workers.statistics(workers.requireCurrentWorker().getId());
            rows = List.of(row("/worker/statistics", "接单总量", own.getTotalOrders()),
                    row("/worker/statistics", "已完成", own.getFinishOrders()),
                    row("/worker/statistics", "完工率", own.getFinishRate()),
                    row("/worker/statistics", "平均处理分钟", own.getAvgHandleMinutes()),
                    row("/worker/statistics", "平均评分", own.getAvgScore()),
                    row("/worker/statistics", "在手工单", own.getCurrentLoad()));
            summary = "你累计接单 %s 张，已完成 %s 张，目前在手 %s 张。"
                    .formatted(own.getTotalOrders(), own.getFinishOrders(), own.getCurrentLoad());
        } else {
            throw BizException.of(ResultCode.FORBIDDEN, "业主可按时间和状态统计本人工单");
        }
        return new Table("工单统计", List.of("指标", "数值"),
                rows.stream().skip((long) (page - 1) * PAGE_SIZE).limit(PAGE_SIZE).toList(), rows.size(), page,
                (long) page * PAGE_SIZE < rows.size(), summary);
    }

    private static String feedbackState(Integer status) {
        if (status == null) return "—";
        return switch (status) {
            case 0 -> "待处理";
            case 1 -> "处理中";
            case 2 -> "已处理";
            case 3 -> "已关闭";
            default -> "—";
        };
    }

    private static Table table(String title, List<String> columns, List<Row> rows, long total, int page,
                               String metric, String unit) {
        return new Table(title, columns, rows, total, page, (long) page * PAGE_SIZE < total,
                "当前权限内共有 " + total + " " + unit + metric + "。");
    }

    private static Row row(String path, Object... cells) {
        return new Row(java.util.Arrays.stream(cells).map(cell -> Objects.toString(cell, "—")).toList(), path);
    }
}
