package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.common.util.SecurityUtils;
import com.ycc.zhixiucloud.entity.Announcement;
import com.ycc.zhixiucloud.entity.Evaluation;
import com.ycc.zhixiucloud.entity.Feedback;
import com.ycc.zhixiucloud.entity.MaintenanceWorker;
import com.ycc.zhixiucloud.entity.Notification;
import com.ycc.zhixiucloud.entity.OperationLog;
import com.ycc.zhixiucloud.entity.Property;
import com.ycc.zhixiucloud.entity.RepairCategory;
import com.ycc.zhixiucloud.entity.RepairKnowledge;
import com.ycc.zhixiucloud.entity.Role;
import com.ycc.zhixiucloud.entity.SlaConfig;
import com.ycc.zhixiucloud.entity.User;
import com.ycc.zhixiucloud.entity.WorkOrder;
import com.ycc.zhixiucloud.mapper.AnnouncementMapper;
import com.ycc.zhixiucloud.mapper.ConciergeQueryMapper;
import com.ycc.zhixiucloud.mapper.ConciergeQueryMapper.OrderLogGroup;
import com.ycc.zhixiucloud.mapper.ConciergeQueryMapper.OrderLogRow;
import com.ycc.zhixiucloud.mapper.ConciergeQueryMapper.OrderLogScope;
import com.ycc.zhixiucloud.mapper.EvaluationMapper;
import com.ycc.zhixiucloud.mapper.FeedbackMapper;
import com.ycc.zhixiucloud.mapper.MaintenanceWorkerMapper;
import com.ycc.zhixiucloud.mapper.NotificationMapper;
import com.ycc.zhixiucloud.mapper.OperationLogMapper;
import com.ycc.zhixiucloud.mapper.PropertyMapper;
import com.ycc.zhixiucloud.mapper.RepairCategoryMapper;
import com.ycc.zhixiucloud.mapper.RepairKnowledgeMapper;
import com.ycc.zhixiucloud.mapper.RoleMapper;
import com.ycc.zhixiucloud.mapper.SlaConfigMapper;
import com.ycc.zhixiucloud.mapper.UserMapper;
import com.ycc.zhixiucloud.mapper.WorkOrderMapper;
import com.ycc.zhixiucloud.response.ConciergeResponse.Row;
import com.ycc.zhixiucloud.response.ConciergeResponse.Table;
import com.ycc.zhixiucloud.service.MaintenanceWorkerService;
import com.ycc.zhixiucloud.service.StatisticsService;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueryIntent.DomainFilter;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueryIntent.GroupBy;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueryIntent.Period;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 全局 AI 管家的只读业务域执行器。
 *
 * <p>模型只输出语义条件，本类负责再次注入当前账号范围和固定查询字段。所有表名、
 * 字段名和关联方向均来自 Java 常量，模型无法传入 SQL。密码、身份证原文、审计参数、
 * IP、Token 和内部配置不会进入结果行，也不会发送给摘要模型。</p>
 */
@Service
@RequiredArgsConstructor
class ConciergeExtendedQueries {

    private static final int PAGE_SIZE = 8;
    private static final Set<String> ALL_ROLES = Set.of("OWNER", "WORKER", "ADMIN");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final FeedbackMapper feedback;
    private final PropertyMapper properties;
    private final EvaluationMapper evaluations;
    private final WorkOrderMapper orders;
    private final MaintenanceWorkerMapper workers;
    private final UserMapper users;
    private final RoleMapper roles;
    private final RepairCategoryMapper categories;
    private final AnnouncementMapper announcements;
    private final NotificationMapper notifications;
    private final SlaConfigMapper slaConfigs;
    private final OperationLogMapper operationLogs;
    private final RepairKnowledgeMapper knowledge;
    private final MaintenanceWorkerService workerService;
    private final StatisticsService statistics;
    private final ConciergeQueryMapper reports;

    Table execute(Query query, String role, int page) {
        // 每个分支都从登录角色重新计算数据范围，历史消息中的旧条件不能扩大权限。
        return switch (query.kind()) {
            case WORK_ORDER_LOGS -> workOrderLogs(query, role, page);
            case WORKERS -> workerDirectory(query, role, page);
            case USERS -> userAccounts(query, role, page);
            case PROPERTIES -> propertyTable(query, role, page);
            case CATEGORIES -> categoryTable(query, role, page);
            case FEEDBACK -> feedbackTable(query, role, page);
            case EVALUATIONS -> evaluationTable(query, role, page);
            case ANNOUNCEMENTS -> announcementTable(query, role, page);
            case NOTIFICATIONS -> notificationTable(query, role, page);
            case SLA_CONFIGS -> slaTable(query, role, page);
            case STATISTICS -> statisticsTable(query, role, page);
            case OPERATION_LOGS -> operationLogTable(query, role, page);
            case KNOWLEDGE -> knowledgeTable(query, role, page);
            default -> throw BizException.of(ResultCode.PARAM_ERROR);
        };
    }

    /**
     * 工单流转日志通过工单归属做关联鉴权。业主只看自己工单，师傅只看派给自己或自己实际接单的工单。
     */
    private Table workOrderLogs(Query query, String role, int page) {
        DomainFilter filter = domainFilter(query);
        Long ownerId = "OWNER".equals(role) ? SecurityUtils.currentUserId() : null;
        Long workerId = "WORKER".equals(role) ? SecurityUtils.requireWorkerId() : null;
        if (!ALL_ROLES.contains(role)) throw BizException.of(ResultCode.FORBIDDEN);
        OrderLogScope scope = new OrderLogScope(ownerId, workerId,
                filter.orderNo(), query.status(), query.keyword(), start(filter.period()), end(filter.period()),
                filter.groupBy().name());

        if (filter.groupBy() != GroupBy.NONE) {
            long groups = reports.orderLogGroupCount(scope);
            List<OrderLogGroup> rows = groups == 0 ? List.of()
                    : reports.orderLogGroups(scope, PAGE_SIZE, offset(page));
            return new Table("工单日志（分组）", List.of("分组", "数量"),
                    rows.stream().map(item -> row(null, logGroupLabel(item.groupKey()), item.total())).toList(),
                    groups, page, page * PAGE_SIZE < groups,
                    summary("工单日志", reports.orderLogTotal(scope), "条", groups, filter.groupBy()));
        }

        long total = reports.orderLogTotal(scope);
        if (filter.countOnly()) return countTable("工单日志数量", "/admin/log", total);
        List<OrderLogRow> rows = total == 0 ? List.of()
                : reports.orderLogRows(scope, PAGE_SIZE, offset(page));
        List<Row> result = rows.stream().map(item -> row(rolePath(role, "order/" + item.orderId()), item.orderNo(),
                actionLabel(item.action()), operatorLabel(item.operatorType(), item.operatorName()),
                statusLabel(item.toStatus()), shorten(item.remark()), date(item.activityTime()))).toList();
        return new Table("工单流转日志", List.of("工单号", "动作", "操作人", "流转后状态", "备注", "时间"),
                result, total, page, page * PAGE_SIZE < total,
                detectedSummary("工单日志", total, "条", role));
    }

    private Table workerDirectory(Query query, String role, int page) {
        requireRole(role, "ADMIN");
        DomainFilter filter = domainFilter(query);
        QueryWrapper<MaintenanceWorker> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        applyCommon(wrapper, filter, "create_time");
        addWorkerKeyword(wrapper, query.keyword());
        addWorkerStatus(wrapper, query.status());
        Map<Long, User> userMap = userMap(workers.selectList(wrapper.clone()).stream()
                .map(MaintenanceWorker::getUserId).toList());
        return mappedTable(workers, wrapper, filter, "师傅人员目录", page,
                List.of("工号", "姓名", "技能", "工作状态", "审核状态", "负载", "评分", "手机号"),
                item -> {
                    User user = userMap.get(item.getUserId());
                    return row("/admin/worker", item.getWorkerNo(), user == null ? "—" : user.getRealName(),
                            item.getSkillTags(), workStatus(item.getWorkStatus()), auditStatus(item.getAuditStatus()),
                            item.getCurrentLoad(), score(item.getAvgScore()),
                            maskPhone(user == null ? null : user.getPhone()));
                },
                "create_time", groupColumn(filter.groupBy(), "work_status", "audit_status", null), this::workerGroupLabel,
                "位师傅", "当前管理员可见的师傅目录。");
    }

    private Table userAccounts(Query query, String role, int page) {
        requireRole(role, "ADMIN");
        DomainFilter filter = domainFilter(query);
        QueryWrapper<User> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        applyCommon(wrapper, filter, "create_time");
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("username", keyword).or().like("real_name", keyword)
                    .or().like("phone", keyword));
        }
        if (query.status() != null) wrapper.eq("status", integer(query.status(), "账号状态"));
        Map<Long, Role> roleMap = roles.selectList(Wrappers.<Role>lambdaQuery()).stream()
                .collect(Collectors.toMap(Role::getId, Function.identity()));
        return mappedTable(users, wrapper, filter, "用户账号", page,
                List.of("用户名", "姓名", "角色", "状态", "手机号", "最近登录"),
                item -> row("/admin/owner", item.getUsername(), safe(item.getRealName()),
                        roleMap.containsKey(item.getRoleId()) ? roleMap.get(item.getRoleId()).getRoleName() : null,
                        Integer.valueOf(1).equals(item.getStatus()) ? "正常" : "停用",
                        maskPhone(item.getPhone()), date(item.getLastLoginTime())),
                "create_time", groupColumn(filter.groupBy(), "status", "role_id", null), this::userGroupLabel,
                "个账号", "当前管理员可见的用户账号，敏感凭据字段已排除。");
    }

    private Table propertyTable(Query query, String role, int page) {
        if (!List.of("ADMIN", "OWNER").contains(role)) throw BizException.of(ResultCode.FORBIDDEN);
        DomainFilter filter = domainFilter(query);
        QueryWrapper<Property> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        if ("OWNER".equals(role)) wrapper.eq("owner_id", SecurityUtils.currentUserId());
        applyCommon(wrapper, filter, "create_time");
        if (query.status() != null) wrapper.eq("status", integer(query.status(), "房产状态"));
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("full_address", keyword).or().like("community", keyword)
                    .or().like("building", keyword).or().like("room", keyword));
        }
        return mappedTable(properties, wrapper, filter, "房产", page,
                "ADMIN".equals(role) ? List.of("地址", "业主", "面积", "默认", "状态", "创建时间")
                        : List.of("地址", "面积", "默认", "状态", "创建时间"),
                item -> {
                    User owner = "ADMIN".equals(role) ? users.selectById(item.getOwnerId()) : null;
                    return "ADMIN".equals(role)
                            ? row("/admin/owner", item.getFullAddress(), owner == null ? "—" : owner.getRealName(),
                            item.getAreaSize(), yesNo(item.getIsDefault()), enabled(item.getStatus()), date(item.getCreateTime()))
                            : row("/owner/property", item.getFullAddress(), item.getAreaSize(), yesNo(item.getIsDefault()),
                            enabled(item.getStatus()), date(item.getCreateTime()));
                },
                "create_time", groupColumn(filter.groupBy(), "status", null, null), this::enabledGroupLabel,
                "处房产", "OWNER".equals(role) ? "当前仅查询本人名下房产。" : "当前管理员可见全站房产。");
    }

    private Table categoryTable(Query query, String role, int page) {
        DomainFilter filter = domainFilter(query);
        QueryWrapper<RepairCategory> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        if (!"ADMIN".equals(role)) wrapper.eq("status", 1);
        if (query.status() != null && "ADMIN".equals(role)) {
            wrapper.eq("status", integer(query.status(), "分类状态"));
        }
        if (query.keyword() != null) wrapper.like("name", query.keyword());
        applyCommon(wrapper, filter, "create_time");
        Map<Long, String> names = categories.selectList(Wrappers.<RepairCategory>lambdaQuery()
                        .eq(RepairCategory::getDeleted, 0)).stream()
                .collect(Collectors.toMap(RepairCategory::getId, RepairCategory::getName));
        return mappedTable(categories, wrapper, filter, "报修分类", page,
                List.of("分类", "上级分类", "排序", "状态", "创建时间"),
                item -> row("/" + role.toLowerCase(Locale.ROOT) + "/order/create", item.getName(),
                        names.get(item.getParentId()), item.getSort(), enabled(item.getStatus()), date(item.getCreateTime())),
                "create_time", groupColumn(filter.groupBy(), "status",
                        "CASE WHEN parent_id IS NULL THEN 'ROOT' ELSE 'CHILD' END", null), this::categoryGroupLabel,
                "个分类", "ROOT/CHILD 表示一级/二级分类。");
    }

    private Table feedbackTable(Query query, String role, int page) {
        DomainFilter filter = domainFilter(query);
        QueryWrapper<Feedback> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        if (!"ADMIN".equals(role)) wrapper.eq("user_id", SecurityUtils.currentUserId());
        applyCommon(wrapper, filter, "create_time");
        if (query.status() != null) wrapper.eq("status", integer(query.status(), "反馈状态"));
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("title", keyword).or().like("content", keyword).or().like("type", keyword));
        }
        return mappedTable(feedback, wrapper, filter, "问题反馈", page,
                List.of("标题", "类型", "状态", "内容摘要", "回复摘要", "提交时间"),
                item -> row("ADMIN".equals(role) ? "/admin/feedback" : null, item.getTitle(), item.getType(),
                        feedbackStatus(item.getStatus()), shorten(item.getContent()), shorten(item.getReply()),
                        date(item.getCreateTime())),
                "create_time", groupColumn(filter.groupBy(), "status", "type", "user_role"), this::feedbackGroupLabel,
                "条反馈", "ADMIN".equals(role) ? "当前管理员可见全站反馈。" : "当前仅查询本人提交的反馈。");
    }

    private Table evaluationTable(Query query, String role, int page) {
        DomainFilter filter = domainFilter(query);
        QueryWrapper<Evaluation> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        if ("OWNER".equals(role)) wrapper.eq("owner_id", SecurityUtils.currentUserId());
        if ("WORKER".equals(role)) wrapper.eq("worker_id", SecurityUtils.requireWorkerId());
        applyCommon(wrapper, filter, "create_time");
        if (query.status() != null) wrapper.eq("score", integer(query.status(), "评价星级"));
        if (query.keyword() != null) wrapper.like("content", query.keyword());
        wrapper.exists("SELECT 1 FROM work_order wo WHERE wo.id = evaluation.order_id AND wo.deleted = 0");
        return mappedTable(evaluations, wrapper, filter, "工单评价", page,
                List.of("工单号", "系", "星级", "评语", "评价时间"),
                item -> row("/" + role.toLowerCase(Locale.ROOT) + "/order/" + item.getOrderId(), "—",
                        item.getScore(), shorten(item.getContent()), date(item.getCreateTime())),
                "create_time", groupColumn(filter.groupBy(), "score", "worker_id", null), this::evaluationGroupLabel,
                "条评价", "评价仅来自未删除工单，并按当前角色归属过滤。");
    }

    private Table announcementTable(Query query, String role, int page) {
        DomainFilter filter = domainFilter(query);
        QueryWrapper<Announcement> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        if (!"ADMIN".equals(role)) {
            wrapper.eq("status", 1).and(item -> item.eq("target_role", "ALL").or().eq("target_role", role));
        }
        applyCommon(wrapper, filter, "COALESCE(publish_time, create_time)");
        if (query.status() != null && "ADMIN".equals(role)) wrapper.eq("status", integer(query.status(), "公告状态"));
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("title", keyword).or().like("content", keyword).or().like("type", keyword));
        }
        String path = "/" + role.toLowerCase(Locale.ROOT) + "/announcement";
        return mappedTable(announcements, wrapper, filter, "公告", page,
                List.of("标题", "类型", "受众", "状态", "置顶", "发布时间"),
                item -> row(path, item.getTitle(), item.getType(), targetRole(item.getTargetRole()),
                        Integer.valueOf(1).equals(item.getStatus()) ? "已发布" : "草稿/下架",
                        yesNo(item.getIsTop()), date(item.getPublishTime())),
                "publish_time", groupColumn(filter.groupBy(), "status", "type", "target_role"),
                this::announcementGroupLabel, "条公告",
                "ADMIN".equals(role) ? "当前管理员可见全部公告。" : "当前仅返回已发布且受众命中本人角色的公告。");
    }

    private Table notificationTable(Query query, String role, int page) {
        DomainFilter filter = domainFilter(query);
        QueryWrapper<Notification> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0).eq("receiver_id", SecurityUtils.currentUserId());
        applyCommon(wrapper, filter, "create_time");
        if (query.status() != null) {
            switch (query.status().toUpperCase(Locale.ROOT)) {
                case "UNREAD" -> wrapper.eq("is_read", 0);
                case "READ" -> wrapper.eq("is_read", 1);
                default -> wrapper.eq("is_read", integer(query.status(), "通知阅读状态"));
            }
        }
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("title", keyword).or().like("content", keyword));
        }
        return mappedTable(notifications, wrapper, filter, "我的通知", page,
                List.of("标题", "内容摘要", "状态", "阅读时间", "创建时间"),
                item -> row("/" + role.toLowerCase(Locale.ROOT) + "/notification", item.getTitle(),
                        shorten(item.getContent()), Integer.valueOf(1).equals(item.getIsRead()) ? "已读" : "未读",
                        date(item.getReadTime()), date(item.getCreateTime())),
                "create_time", groupColumn(filter.groupBy(), "is_read", null, null), this::readGroupLabel,
                "条通知", "所有查询都以当前登录账号为接收人。");
    }

    private Table slaTable(Query query, String role, int page) {
        requireRole(role, "ADMIN");
        DomainFilter filter = domainFilter(query);
        QueryWrapper<SlaConfig> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        applyCommon(wrapper, filter, "create_time");
        if (query.status() != null) wrapper.eq("enabled", integer(query.status(), "SLA 状态"));
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("safety_flag", keyword).or().like("escalate_to", keyword));
        }
        return mappedTable(slaConfigs, wrapper, filter, "SLA 规则", page,
                List.of("报修分类", "紧急程度", "安全隐患", "响应分钟", "处理分钟", "升级对象", "状态"),
                item -> row("/admin/sla", categoryNameFor(item.getCategoryId()), item.getUrgency(), safe(item.getSafetyFlag()),
                        item.getResponseTimeout(), item.getHandleTimeout(), item.getEscalateTo(),
                        Integer.valueOf(1).equals(item.getEnabled()) ? "启用" : "禁用"),
                "create_time", groupColumn(filter.groupBy(), "enabled", "category_id", null),
                this::enabledGroupLabel, "条规则", "当前管理员可见全部 SLA 规则。");
    }

    private Table statisticsTable(Query query, String role, int page) {
        if (!List.of("ADMIN", "WORKER").contains(role)) throw BizException.of(ResultCode.FORBIDDEN);
        DomainFilter filter = domainFilter(query);
        if (filter.period() != null || filter.countOnly()) {
            QueryWrapper<WorkOrder> wrapper = authorizedOrders(role);
            if (filter.period() != null) {
                wrapper.ge("create_time", start(filter.period())).lt("create_time", end(filter.period()));
            }
            List<Map<String, Object>> grouped = orders.selectMaps(wrapper.clone()
                    .select("status", "COUNT(*) AS total").groupBy("status"));
            long total = grouped.stream().mapToLong(this::countValue).sum();
            if (filter.countOnly()) {
                return countTable("工单统计数量", "/" + role.toLowerCase(Locale.ROOT) + "/statistics", total);
            }
            long completed = grouped.stream().filter(item -> List.of("COMPLETED", "CLOSED")
                            .contains(text(value(item, "status")))).mapToLong(this::countValue).sum();
            long going = grouped.stream().filter(item -> List.of("ACCEPTED", "GOING", "PAUSED", "SUBMITTED")
                    .contains(text(value(item, "status")))).mapToLong(this::countValue).sum();
            long pending = total - completed - going;
            List<Row> rows = List.of(row("/" + role.toLowerCase(Locale.ROOT) + "/statistics", "工单总量", total),
                    row("/" + role.toLowerCase(Locale.ROOT) + "/statistics", "已完成", completed),
                    row("/" + role.toLowerCase(Locale.ROOT) + "/statistics", "进行/待确认", going),
                    row("/" + role.toLowerCase(Locale.ROOT) + "/statistics", "待处理/其他", pending));
            return new Table("工单统计", List.of("指标", "数值"), rows, rows.size(), page, false,
                    "按报修创建时间统计，当前权限内共有 " + total + " 张工单，其中已完成 " + completed + " 张。");
        }
        List<Row> rows;
        String summary;
        if ("ADMIN".equals(role)) {
            var overview = statistics.overview();
            rows = List.of(row("/admin/statistics", "工单总量", overview.getTotalOrders()),
                    row("/admin/statistics", "待处理", overview.getPendingOrders()),
                    row("/admin/statistics", "进行中", overview.getGoingOrders()),
                    row("/admin/statistics", "已完成", overview.getCompletedOrders()),
                    row("/admin/statistics", "平均响应分钟", overview.getAvgResponseMinutes()),
                    row("/admin/statistics", "平均处理分钟", overview.getAvgHandleMinutes()),
                    row("/admin/statistics", "服务平均评分", overview.getAvgScore()),
                    row("/admin/statistics", "SLA 超时", overview.getSlaBreachedCount()),
                    row("/admin/statistics", "AI 自助解决率", overview.getAiResolutionRate()));
            summary = "全站共有 " + overview.getTotalOrders() + " 张工单，其中 " + overview.getCompletedOrders()
                    + " 张已完成，" + overview.getGoingOrders() + " 张进行中。";
        } else {
            var own = workerService.statistics(SecurityUtils.requireWorkerId());
            rows = List.of(row("/worker/statistics", "接单总量", own.getTotalOrders()),
                    row("/worker/statistics", "已完成", own.getFinishOrders()),
                    row("/worker/statistics", "完工率", own.getFinishRate()),
                    row("/worker/statistics", "平均处理分钟", own.getAvgHandleMinutes()),
                    row("/worker/statistics", "平均评分", own.getAvgScore()),
                    row("/worker/statistics", "在手工单", own.getCurrentLoad()));
            summary = "你累计接单 " + own.getTotalOrders() + " 张，已完成 " + own.getFinishOrders()
                    + " 张，目前在手 " + own.getCurrentLoad() + " 张。";
        }
        List<Row> paged = rows.stream().skip(offset(page)).limit(PAGE_SIZE).toList();
        return new Table("工单统计", List.of("指标", "数值"), paged, rows.size(), page,
                page * PAGE_SIZE < rows.size(), summary);
    }

    private Table operationLogTable(Query query, String role, int page) {
        requireRole(role, "ADMIN");
        DomainFilter filter = domainFilter(query);
        QueryWrapper<OperationLog> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        applyCommon(wrapper, filter, "create_time");
        if (query.status() != null) wrapper.eq("result", integer(query.status(), "审计结果"));
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("username", keyword).or().like("module", keyword)
                    .or().like("action", keyword).or().like("url", keyword));
        }
        return mappedTable(operationLogs, wrapper, filter, "操作审计日志", page,
                List.of("操作人", "角色", "模块", "动作", "结果", "耗时(ms)", "时间"),
                item -> row("/admin/log", maskName(item.getUsername()), item.getRole(), item.getModule(),
                        item.getAction(), Integer.valueOf(1).equals(item.getResult()) ? "成功" : "失败",
                        item.getCostTime(), date(item.getCreateTime())),
                "create_time", groupColumn(filter.groupBy(), "result", "role", "module"),
                this::auditGroupLabel, "条审计日志", "请求参数、IP、URL 和错误堆栈不进入 AI 结果。");
    }

    private Table knowledgeTable(Query query, String role, int page) {
        requireRole(role, "ADMIN");
        DomainFilter filter = domainFilter(query);
        QueryWrapper<RepairKnowledge> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        applyCommon(wrapper, filter, "update_time");
        if (query.status() != null) wrapper.eq("status", integer(query.status(), "知识状态"));
        if (query.keyword() != null) {
            String keyword = query.keyword();
            wrapper.and(item -> item.like("title", keyword).or().like("content", keyword).or().like("tags", keyword));
        }
        return mappedTable(knowledge, wrapper, filter, "知识库", page,
                List.of("分类", "标签", "状态", "向量化", "版本", "更新时间"),
                item -> row("/admin/knowledge", categoryNameFor(item.getCategoryId()), item.getTags(),
                        Integer.valueOf(1).equals(item.getStatus()) ? "启用" : "禁用",
                        Integer.valueOf(1).equals(item.getVectorized()) ? "已向量化" : "未向量化",
                        item.getVersion(), date(item.getUpdateTime())),
                "update_time", groupColumn(filter.groupBy(), "status", "category_id", null),
                this::knowledgeGroupLabel, "条知识", "当前管理员可查询知识元数据，正文仅在摘要中截断展示。");
    }

    /**
     * 单表通用分页。明细、分组和总数从同一个已注入权限的 wrapper 派生，保证口径一致。
     */
    private <T> Table mappedTable(BaseMapper<T> mapper, QueryWrapper<T> filters, DomainFilter filter,
                                  String title, int page, List<String> columns, Function<T, Row> converter,
                                  String orderColumn, String groupExpression,
                                  Function<String, String> groupLabels, String unit, String scopeDescription) {
        if (filter.groupBy() != GroupBy.NONE) {
            QueryWrapper<T> grouped = filters.clone();
            grouped.select(groupExpression + " AS group_key", "COUNT(*) AS total")
                    .groupBy(groupExpression).orderByDesc("total").orderByAsc("group_key");
            List<Map<String, Object>> maps = mapper.selectMaps(grouped);
            long groups = maps.size();
            List<Row> rows = maps.stream().skip(offset(page)).limit(PAGE_SIZE)
                    .map(item -> row(null, groupLabels.apply(text(value(item, "group_key"))),
                            value(item, "total"))).toList();
            long total = mapper.selectCount(filters);
            return new Table(title + "（分组）", List.of("分组", "数量"), rows, groups, page,
                    page * PAGE_SIZE < groups, scopeDescription + "共 " + total + " " + unit
                    + "，分为 " + groups + " 组。");
        }
        long total = mapper.selectCount(filters);
        if (filter.countOnly()) return countTable(title + "数量", null, total);
        Page<T> result = mapper.selectPage(new Page<>(page, PAGE_SIZE), filters.clone()
                .orderByDesc(orderColumn).orderByAsc("id"));
        List<Row> rows = result.getRecords().stream().map(converter).toList();
        return new Table(title, columns, rows, total, page, page * PAGE_SIZE < total,
                total == 0 ? "当前权限范围内没有匹配的" + title + "。"
                        : scopeDescription + "共 " + total + " " + unit + "。");
    }

    private QueryWrapper<WorkOrder> authorizedOrders(String role) {
        QueryWrapper<WorkOrder> wrapper = Wrappers.query();
        wrapper.eq("deleted", 0);
        if ("OWNER".equals(role)) wrapper.eq("owner_id", SecurityUtils.currentUserId());
        if ("WORKER".equals(role)) {
            Long workerId = SecurityUtils.requireWorkerId();
            wrapper.and(item -> item.eq("accepted_worker_id", workerId).or().eq("assigned_worker_id", workerId));
        }
        return wrapper;
    }

    private static void applyCommon(QueryWrapper<?> wrapper, DomainFilter filter, String timeColumn) {
        if (filter.period() != null) {
            wrapper.apply("(" + timeColumn + " >= {0} AND " + timeColumn + " < {1})",
                    start(filter.period()), end(filter.period()));
        }
    }

    private void addWorkerKeyword(QueryWrapper<MaintenanceWorker> wrapper, String keyword) {
        if (keyword == null) return;
        List<Long> userIds = users.selectList(Wrappers.<User>lambdaQuery()
                        .select(User::getId).eq(User::getDeleted, 0)
                        .and(item -> item.like(User::getUsername, keyword).or().like(User::getRealName, keyword)
                                .or().like(User::getPhone, keyword))).stream().map(User::getId).toList();
        wrapper.and(item -> {
            item.like("worker_no", keyword).or().like("skill_tags", keyword);
            if (!userIds.isEmpty()) item.or().in("user_id", userIds);
        });
    }

    private static void addWorkerStatus(QueryWrapper<MaintenanceWorker> wrapper, String status) {
        if (status == null) return;
        String normalized = status.toUpperCase(Locale.ROOT);
        switch (normalized) {
            case "PENDING", "待审核" -> wrapper.eq("audit_status", 0);
            case "APPROVED", "通过" -> wrapper.eq("audit_status", 1);
            case "REJECTED", "驳回" -> wrapper.eq("audit_status", 2);
            default -> wrapper.eq("work_status", integer(status, "师傅工作状态"));
        }
    }

    private Map<Long, User> userMap(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        return users.selectBatchIds(ids.stream().filter(Objects::nonNull).distinct().toList()).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
    }

    private static String groupColumn(GroupBy group, String status, String type, String roleOrModule) {
        return switch (group) {
            case STATUS -> status;
            case TYPE -> type;
            case ROLE, MODULE -> roleOrModule;
            case CATEGORY -> "category_id";
            case WORKER -> "worker_id";
            case DAY -> "DATE(create_time)";
            case NONE -> "id";
        };
    }

    private String workerGroupLabel(String value) {
        return value == null ? "未记录" : switch (value) {
            case "0" -> "审核中/待审核";
            case "1" -> "在线/通过";
            case "2" -> "离线/驳回";
            case "3" -> "忙碌";
            case "4" -> "禁用";
            default -> value;
        };
    }

    private String userGroupLabel(String value) {
        if (value == null) return "未记录";
        return switch (value) {
            case "0" -> "停用";
            case "1" -> "正常/业主";
            case "2" -> "师傅";
            case "3" -> "管理员";
            default -> value;
        };
    }

    private String feedbackGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "0" -> "待处理";
            case "1" -> "处理中";
            case "2" -> "已处理";
            case "3" -> "已关闭";
            case "OWNER" -> "业主";
            case "WORKER" -> "师傅";
            default -> value;
        };
    }

    private String evaluationGroupLabel(String value) {
        if (value == null) return "未记录";
        return value.matches("[1-5]") ? value + " 星" : value;
    }

    private String announcementGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "0" -> "草稿/下架";
            case "1" -> "已发布";
            case "ALL" -> "全部角色";
            case "OWNER" -> "业主";
            case "WORKER" -> "师傅";
            default -> value;
        };
    }

    private String readGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "0" -> "未读";
            case "1" -> "已读";
            default -> value;
        };
    }

    private String enabledGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "0" -> "禁用";
            case "1" -> "启用";
            default -> value;
        };
    }

    private String categoryGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "ROOT" -> "一级分类";
            case "CHILD" -> "二级分类";
            case "0" -> "禁用";
            case "1" -> "启用";
            default -> value;
        };
    }

    private String auditGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "0" -> "失败";
            case "1" -> "成功";
            case "OWNER" -> "业主";
            case "WORKER" -> "师傅";
            case "ADMIN" -> "管理员";
            default -> value;
        };
    }

    private String knowledgeGroupLabel(String value) {
        return switch (Objects.toString(value, "")) {
            case "0" -> "禁用";
            case "1" -> "启用";
            default -> value;
        };
    }

    private static String logGroupLabel(String value) {
        if (value == null) return "未记录";
        if (value.matches("\\d{4}-\\d{2}-\\d{2}")) return value;
        return switch (value) {
            case "OWNER" -> "业主";
            case "WORKER" -> "师傅";
            case "ADMIN" -> "管理员";
            case "SYSTEM" -> "系统";
            case "CREATE", "ASSIGN", "ACCEPT", "ARRIVE", "PAUSE", "RESUME", "TRANSFER",
                 "SYSTEM_SUBMIT", "SUBMIT", "COMPLETE", "CANCEL" -> actionLabel(value);
            default -> statusLabel(value);
        };
    }

    private static String actionLabel(String action) {
        return switch (Objects.toString(action, "")) {
            case "CREATE" -> "创建工单";
            case "ASSIGN" -> "派单";
            case "ACCEPT" -> "接单";
            case "ARRIVE" -> "到场";
            case "PAUSE" -> "暂停";
            case "RESUME" -> "恢复";
            case "TRANSFER" -> "转单";
            case "SYSTEM_SUBMIT", "SUBMIT" -> "提交完工";
            case "COMPLETE" -> "确认完工";
            case "CANCEL" -> "取消";
            default -> action;
        };
    }

    private static String operatorLabel(String type, String name) {
        String label = switch (Objects.toString(type, "")) {
            case "OWNER" -> "业主";
            case "WORKER" -> "师傅";
            case "ADMIN" -> "管理员";
            case "SYSTEM" -> "系统";
            default -> type;
        };
        return name == null ? label : label + ":" + maskName(name);
    }

    private static String feedbackStatus(Integer status) {
        if (status == null) return "—";
        return switch (status) {
            case 0 -> "待处理";
            case 1 -> "处理中";
            case 2 -> "已处理";
            case 3 -> "已关闭";
            default -> "—";
        };
    }

    private static String workStatus(Integer status) {
        if (status == null) return "—";
        return switch (status) {
            case 0 -> "审核中";
            case 1 -> "在线";
            case 2 -> "离线";
            case 3 -> "忙碌";
            case 4 -> "禁用";
            default -> "—";
        };
    }

    private static String auditStatus(Integer status) {
        if (status == null) return "—";
        return switch (status) {
            case 0 -> "待审核";
            case 1 -> "已通过";
            case 2 -> "已驳回";
            default -> "—";
        };
    }

    private static String targetRole(String role) {
        return switch (Objects.toString(role, "")) {
            case "ALL" -> "全部角色";
            case "OWNER" -> "业主";
            case "WORKER" -> "师傅";
            default -> role;
        };
    }

    private static String statusLabel(String status) {
        return switch (Objects.toString(status, "")) {
            case "PENDING" -> "待处理";
            case "ASSIGNED" -> "已派单";
            case "ACCEPTED" -> "已接单";
            case "GOING" -> "进行中";
            case "PAUSED" -> "已暂停";
            case "TRANSFER_PENDING" -> "转单待处理";
            case "SUBMITTED" -> "待确认完工";
            case "COMPLETED" -> "已完成";
            case "CLOSED" -> "已关闭";
            case "CANCELED" -> "已取消";
            default -> status;
        };
    }

    private static String enabled(Integer status) {
        return Integer.valueOf(1).equals(status) ? "启用" : "禁用";
    }

    private static String yesNo(Integer status) {
        return Integer.valueOf(1).equals(status) ? "是" : "否";
    }

    private static String score(BigDecimal value) {
        return value == null ? "—" : value.stripTrailingZeros().toPlainString();
    }

    private static String safe(String value) {
        return value == null ? "—" : value;
    }

    private static String shorten(String value) {
        if (value == null) return "—";
        int count = value.codePointCount(0, value.length());
        if (count <= 80) return value;
        return value.substring(0, value.offsetByCodePoints(0, 80)) + "…";
    }

    private static String date(LocalDateTime value) {
        return value == null ? null : value.format(MINUTE);
    }

    private static String date(LocalDate value) {
        return value == null ? "—" : value.format(DAY);
    }

    private String evaluationWorkerName(Long workerId) {
        if (workerId == null) return "—";
        MaintenanceWorker worker = workers.selectById(workerId);
        if (worker == null) return "—";
        User user = users.selectById(worker.getUserId());
        return user == null ? "—" : user.getRealName();
    }

    private String categoryNameFor(Long categoryId) {
        if (categoryId == null) return "全局/未关联";
        RepairCategory category = categories.selectById(categoryId);
        return category == null ? "未关联" : category.getName();
    }

    private static String maskName(String value) {
        if (!StringUtils.hasText(value)) return "—";
        if (value.length() <= 1) return value;
        return value.charAt(0) + "**";
    }

    private static String maskPhone(String value) {
        if (!StringUtils.hasText(value) || value.length() < 7) return value;
        return value.substring(0, 3) + "****" + value.substring(value.length() - 4);
    }

    private static LocalDateTime start(Period period) {
        return period == null ? null : period.from().atStartOfDay();
    }

    private static LocalDateTime end(Period period) {
        return period == null ? null : period.to().atStartOfDay();
    }

    private static DomainFilter domainFilter(Query query) {
        return query.domainFilter() == null
                ? new DomainFilter(null, GroupBy.NONE, false, null) : query.domainFilter();
    }

    private static long offset(int page) {
        return (long) (page - 1) * PAGE_SIZE;
    }

    private static Table countTable(String title, String path, long count) {
        return new Table(title, List.of("统计项", "数量"),
                List.of(new Row(List.of("当前授权范围", Long.toString(count)), path)), count, 1, false,
                "当前权限范围内共有 " + count + " 条匹配记录。");
    }

    private static String detectedSummary(String title, long total, String unit, String role) {
        String scope = "OWNER".equals(role) ? "本人范围" : "WORKER".equals(role) ? "本人任务范围" : "管理员范围";
        return "当前" + scope + "共有 " + total + " " + unit + title + "。";
    }

    private static String summary(String title, long total, String unit, long groups, GroupBy groupBy) {
        return "当前权限范围内共有 " + total + " " + unit + title + "，按"
                + groupBy.name().toLowerCase(Locale.ROOT) + "分为 " + groups + " 组。";
    }

    private static String rolePath(String role, String suffix) {
        return "/" + role.toLowerCase(Locale.ROOT) + "/" + suffix;
    }

    private static void requireRole(String actual, String expected) {
        if (!expected.equals(actual)) throw BizException.of(ResultCode.FORBIDDEN);
    }

    private static int integer(String value, String label) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw BizException.of(ResultCode.PARAM_ERROR, label + "必须是数字");
        }
    }

    private long countValue(Map<String, Object> value) {
        Object total = value(value, "total");
        return total instanceof Number number ? number.longValue() : Long.parseLong(Objects.toString(total, "0"));
    }

    private static Object value(Map<String, Object> map, String key) {
        if (map == null) return null;
        return map.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(key))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private static String text(Object value) {
        return value == null ? null : Objects.toString(value);
    }

    private static Row row(String path, Object... cells) {
        return new Row(Arrays.stream(cells).map(cell -> Objects.toString(cell, "—")).toList(), path);
    }
}
