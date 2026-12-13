package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.enums.OrderStatusEnum;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.common.enums.WorkStatusEnum;
import com.ycc.zhixiucloud.response.ConciergeResponse.Table;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Kind;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Block;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Filter;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Operator;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Plan;
import com.ycc.zhixiucloud.service.concierge.ConciergeToolModel.ModelFailure;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把模型选择转换为可执行、可保存的查询条件。权限身份和内部工单 ID 由服务器提供。
 *
 * <p>将相对日期在此处换算为固定区间，历史查询可以按原日期、当前权限重新执行。</p>
 */
@Component
@RequiredArgsConstructor
final class ConciergeQueryIntent {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Pattern ORDER_NO = Pattern.compile("[A-Z0-9-]{6,50}");
    private final ConciergeToolModel model;
    private final ConciergeQueries queries;

    Decision decide(String content, Long pageId, String role, Query previous) {
        // 已明确的办理命令直接进入同一鉴权与执行链路，减少模型把肯定指令误判为查询的机会。
        var explicitOperation = ConciergeOperationCommand.explicit(content, pageId);
        if (explicitOperation != null) {
            return new Decision(null, null, explicitOperation);
        }

        var preview = ConciergeOperationCommand.explicitPreview(content, pageId, role);
        if (preview != null) return new Decision(null, null, preview);

        // 推荐师傅之后的口语追问直接复用上一轮工单和重新读取的候选，避免模型猜工单号或姓名。
        var recommendation = recommendationFollowUp(content, role, previous);
        if (recommendation != null) return recommendation;

        // 模型只负责语义选择。具体页面 ID、旧查询条件和数据范围继续留在后端继承。
        String context = "角色：" + role + "；上海当前日期：" + LocalDate.now(BUSINESS_ZONE);
        if (pageId != null) context += "；页面有明确工单";
        if (previous != null) {
            context += "；上一条查询类型：" + previous.kind();
            if (singleOrder(previous)) context += "；上一条明确查询单张工单";
            if (isRecommendation(previous)) {
                var table = queries.execute(previous, 1);
                String names = table.rows().stream().map(row -> row.cells().get(0)).toList().toString();
                context += "；上一条推荐结果候选按优先级为" + names
                        + "；当前操作可沿用该推荐工单，workerName 只能从这些姓名中选择";
            }
            if (previous.kind() == Kind.WORKER_LOAD && previous.loadFilter() != null) {
                LoadFilter load = previous.loadFilter();
                context += "；上次负载模式：" + (load.noPending() ? LoadMode.NO_WORK
                        : load.zeroLoad() ? LoadMode.ZERO_LOAD : LoadMode.ALL);
            }
        }

        // 模型最多返回三个调用。全部调用都先经过目录角色过滤，再由 Java 解码具体参数。
        var calls = model.choose(content, context, role);
        var blocks = new java.util.ArrayList<Block>();
        Route route = null;
        ConciergeOperationCommand operation = null;
        for (var call : calls) {
            if (call.name() == null) throw new ModelFailure();
            switch (call.name()) {
                case ConciergeToolModel.ORDERS -> blocks.add(block(blocks.size(), orderList(
                        model.arguments(call, OrderArgs.class), previous)));
                case ConciergeToolModel.DETAIL -> blocks.add(block(blocks.size(), detail(
                        model.arguments(call, DetailArgs.class), content, pageId, previous)));
                case ConciergeToolModel.LOAD -> blocks.add(block(blocks.size(), load(
                        model.arguments(call, LoadArgs.class), previous)));
                case ConciergeToolModel.DOMAINS -> blocks.add(block(blocks.size(), domain(
                        model.arguments(call, DomainArgs.class))));
                case ConciergeToolModel.EVALUATION -> {
                    requireSingle(calls);
                    operation = ConciergeOperationCommand.evaluation(
                            model.arguments(call, ConciergeOperationCommand.PreviewArguments.class), content, pageId);
                }
                case ConciergeToolModel.BATCH_APPROVAL -> {
                    requireSingle(calls);
                    operation = new ConciergeOperationCommand(
                            ConciergeOperationCommand.Action.BATCH_APPROVE_WORKERS, null, null);
                }
                case ConciergeToolModel.EXTENDED -> {
                    requireSingle(calls);
                    operation = ConciergeOperationCommand.extended(
                            model.arguments(call, ConciergeOperationCommand.ExtensionArguments.class), content, pageId);
                }
                case ConciergeToolModel.ROUTE -> {
                    requireSingle(calls);
                    route = Objects.requireNonNullElse(model.arguments(call, RouteArgs.class).route(), Route.UNSUPPORTED);
                }
                default -> throw new ModelFailure();
            }
        }
        if (!blocks.isEmpty() && (blocks.size() > 3 || route != null || operation != null)) throw new ModelFailure();
        return new Decision(blocks.isEmpty() ? null : new Plan(ConciergeQuerySpec.VERSION, blocks), route, operation);
    }

    /** 办理和路由只允许单独出现，避免一个复合问题同时提交未知写入。 */
    private static void requireSingle(java.util.List<?> calls) {
        if (calls.size() != 1) throw new ModelFailure();
    }

    private Decision recommendationFollowUp(String content, String role, Query previous) {
        if (!"ADMIN".equals(role) || !isRecommendation(previous)) return null;
        String text = content.replaceAll("\\s+", "");
        // 只有明确表达“派给/选择/就第一个”时才把上一轮推荐变成办理，普通查询不会误触。
        if (!text.matches(".*(?:派给|就选|选择|首选|第[一二三四五六七八九十0-9]+个).*")) return null;
        Table table = queries.execute(previous, 1);
        if (table.rows().isEmpty()) return null;
        java.util.List<String> names = table.rows().stream().map(row -> row.cells().get(0)).toList();
        String worker = recommendedWorker(text, names);
        if (worker == null) return null;
        // 使用命名构造方法填入完整的 13 个字段。工单仍通过 previous.orderId()
        // 交给后端重新读取，worker 只来自上一轮已经授权的推荐结果。
        var extension = ConciergeOperationCommand.ExtensionArguments.assignment(worker);
        return new Decision(null, null, ConciergeOperationCommand.extended(
                extension, content, previous.orderId()));
    }

    private static boolean isRecommendation(Query query) {
        return query != null && query.kind() == Kind.ORDER_LOOKUP && query.orderId() != null
                && query.detailFields() != null
                && query.detailFields().contains(DetailField.RECOMMENDED_WORKERS);
    }

    private static String recommendedWorker(String text, java.util.List<String> names) {
        Matcher ordinal = Pattern.compile("第([一二三四五六七八九十0-9]+)个").matcher(text);
        if (ordinal.find()) {
            int index = ordinal(ordinal.group(1));
            return index > 0 && index <= names.size() ? names.get(index - 1) : null;
        }
        if (text.contains("首选")) return names.get(0);
        Matcher named = Pattern.compile("(?:派给|就选|选择)([^，,。！？!]{1,40})").matcher(text);
        if (!named.find()) return null;
        String token = named.group(1).replaceFirst("^推荐(?:的)?", "").replaceFirst("师傅$", "").strip();
        if (token.isBlank()) return null;
        var matches = names.stream().filter(name -> name.equals(token)
                || name.contains(token) || token.contains(name)).toList();
        // 只接受唯一姓名。重名或称呼无法唯一对应时交给用户继续澄清。
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static int ordinal(String value) {
        return switch (value) {
            case "一" -> 1;
            case "二", "两" -> 2;
            case "三" -> 3;
            case "四" -> 4;
            case "五" -> 5;
            case "六" -> 6;
            case "七" -> 7;
            case "八" -> 8;
            case "九" -> 9;
            case "十" -> 10;
            default -> {
                try {
                    yield Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    yield -1;
                }
            }
        };
    }

    private static Query domain(DomainArgs args) {
        // 通用域工具也使用白名单校验。模型只能选择目录中登记的 Kind，不能借参数拼接查询。
        List<Kind> domains = List.of(Kind.ORDERS, Kind.WORK_ORDER_LOGS, Kind.WORKERS, Kind.USERS, Kind.PROPERTIES,
                Kind.CATEGORIES, Kind.FEEDBACK, Kind.EVALUATIONS, Kind.ANNOUNCEMENTS, Kind.NOTIFICATIONS,
                Kind.SLA_CONFIGS, Kind.STATISTICS, Kind.OPERATION_LOGS, Kind.KNOWLEDGE,
                Kind.PENDING_WORKERS, Kind.WORK_STATUS, Kind.TODOS);
        if (args.kind() == null || !domains.contains(args.kind())) {
            throw BizException.of(ResultCode.PARAM_ERROR, "未登记的查询领域");
        }
        if (args.keyword() != null && args.keyword().length() > 100) {
            throw BizException.of(ResultCode.PARAM_ERROR, "查询关键字过长");
        }
        if (args.feedbackStatus() != null && (args.kind() != Kind.FEEDBACK
                || args.feedbackStatus() < 0 || args.feedbackStatus() > 3)) {
            throw BizException.of(ResultCode.PARAM_ERROR, "反馈状态不合法");
        }
        if (args.score() != null && (args.kind() != Kind.EVALUATIONS || args.score() < 1 || args.score() > 5)) {
            throw BizException.of(ResultCode.PARAM_ERROR, "评价星级不合法");
        }
        if (Boolean.TRUE.equals(args.unreadOnly()) && args.kind() != Kind.NOTIFICATIONS) {
            throw BizException.of(ResultCode.PARAM_ERROR, "未读条件只适用于通知");
        }

        String status = normalizedStatus(args);
        GroupBy group = args.groupBy() == null ? GroupBy.NONE : args.groupBy();
        // 每个业务域只开放与该表字段口径一致的聚合方式，避免 model 选择不存在的关联。
        if (!allowedGroups(args.kind()).contains(group)) {
            throw BizException.of(ResultCode.PARAM_ERROR, "该业务域不支持所选分组");
        }
        Period range = domainPeriod(args.period(), args.fromDate(), args.toDate());
        String orderNo = normalizeOrderNo(args.orderNo());
        // 关联工单号仅用于工单日志，其他域传入时明确拒绝，防止无意义关联扩大数据范围。
        if (orderNo != null && args.kind() != Kind.WORK_ORDER_LOGS) {
            throw BizException.of(ResultCode.PARAM_ERROR, "关联工单号只适用于工单日志");
        }
        return new Query(args.kind(), null, strip(args.keyword()), status, null, null, null,
                new DomainFilter(range, group, Boolean.TRUE.equals(args.countOnly()), orderNo));
    }

    private static String normalizedStatus(DomainArgs args) {
        // 兼容旧工具参数，同时允许新工具用一个 status 字段表达各域状态。
        String status = strip(args.status());
        if (args.kind() == Kind.NOTIFICATIONS && Boolean.TRUE.equals(args.unreadOnly())) status = "UNREAD";
        if (args.kind() == Kind.FEEDBACK && args.feedbackStatus() != null) {
            status = Objects.toString(args.feedbackStatus(), null);
        }
        if (args.kind() == Kind.EVALUATIONS && args.score() != null) {
            status = Objects.toString(args.score(), null);
        }
        if (status != null && status.length() > 32) {
            throw BizException.of(ResultCode.PARAM_ERROR, "查询状态过长");
        }
        return status;
    }

    private static String strip(String text) {
        // 空白值等价于未提供条件，避免生成 LIKE '%%' 之类的无意义筛选。
        return text == null || text.isBlank() ? null : text.strip();
    }

    private static String normalizeOrderNo(String value) {
        String orderNo = strip(value);
        if (orderNo == null) return null;
        orderNo = orderNo.toUpperCase(Locale.ROOT);
        if (!ORDER_NO.matcher(orderNo).matches()) {
            throw BizException.of(ResultCode.PARAM_ERROR, "关联工单号格式不合法");
        }
        return orderNo;
    }

    private static Set<GroupBy> allowedGroups(Kind kind) {
        return switch (kind) {
            case ORDERS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.DAY);
            case WORK_ORDER_LOGS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.TYPE, GroupBy.ROLE, GroupBy.DAY);
            case WORKERS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.TYPE, GroupBy.DAY);
            case USERS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.ROLE, GroupBy.DAY);
            case PROPERTIES -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.DAY);
            case CATEGORIES -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.TYPE);
            case FEEDBACK -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.TYPE, GroupBy.ROLE, GroupBy.DAY);
            case EVALUATIONS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.WORKER, GroupBy.DAY);
            case ANNOUNCEMENTS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.TYPE, GroupBy.ROLE, GroupBy.DAY);
            case NOTIFICATIONS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.DAY);
            case SLA_CONFIGS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.CATEGORY);
            case STATISTICS -> Set.of(GroupBy.NONE);
            case OPERATION_LOGS -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.ROLE, GroupBy.MODULE, GroupBy.DAY);
            case KNOWLEDGE -> Set.of(GroupBy.NONE, GroupBy.STATUS, GroupBy.CATEGORY, GroupBy.DAY);
            case PENDING_WORKERS, WORK_STATUS, TODOS -> Set.of(GroupBy.NONE);
            default -> Set.of(GroupBy.NONE);
        };
    }

    private record DomainArgs(Kind kind, String keyword, String status, Integer feedbackStatus, Integer score,
                              Boolean unreadOnly, PeriodChoice period, String fromDate, String toDate,
                              GroupBy groupBy, Boolean countOnly, String orderNo) {}

    private static Query orderList(OrderArgs args, Query previous) {
        OrderFilter old = null;
        String previousStatus = null;
        if (Boolean.TRUE.equals(args.inheritPrevious())) {
            // 列表筛选只继承列表条件。对单张工单的追问统一由详情工具处理。
            if (previous == null || previous.kind() != Kind.ORDER_REPORT && previous.kind() != Kind.ORDERS
                    || singleOrder(previous) || previous.keyword() != null) {
                throw BizException.of(ResultCode.PARAM_ERROR, "请先告诉我要筛选哪一组工单");
            }
            old = previous.orderFilter();
            previousStatus = previous.status();
        }
        // 新参数优先。追问没有提供的项从上一轮继承，ALL 等显式值可以清掉原筛选。
        Milestone milestone = args.status() == null ? old == null ? null : old.milestone() : args.status().milestone;
        String status = args.status() == null ? previousStatus : args.status().rawStatus;
        Period range = args.period() == null ? old == null ? null : old.period() : period(args);
        if (args.period() == null && (args.fromDate() != null || args.toDate() != null)) throw new ModelFailure();
        String worker = args.workerName() == null ? old == null ? null : old.workerName() : args.workerName().strip();
        if (worker != null && worker.length() > 50) {
            throw BizException.of(ResultCode.PARAM_ERROR, "师傅姓名过长");
        }
        boolean grouped = args.groupByWorker() == null ? old != null && old.grouped() : args.groupByWorker();
        boolean mine = args.mine() == null ? old != null && old.mine() : args.mine();
        // 保存固定查询类型、时间区间和业务条件，翻页和重查无需重新理解原话。
        return new Query(Kind.ORDER_REPORT, null, null, status,
                new OrderFilter(milestone, range, grouped, mine, worker == null || worker.isBlank() ? null : worker),
                null);
    }

    private static Query detail(DetailArgs args, String content, Long pageId, Query previous) {
        String orderNo = args.orderNo() == null ? null : args.orderNo().strip().toUpperCase(Locale.ROOT);
        Long orderId = null;
        if (orderNo != null && !orderNo.isBlank()) {
            // 模型给出的订单号必须能在本次用户原话中核实。这里只做格式与原文边界校验。
            if (!ORDER_NO.matcher(orderNo).matches() || !Pattern.compile("(?<![A-Z0-9-])"
                    + Pattern.quote(orderNo) + "(?![A-Z0-9-])", Pattern.CASE_INSENSITIVE).matcher(content).find()) {
                throw BizException.of(ResultCode.PARAM_ERROR, "工单号格式不正确或不是本次原话给出的号码");
            }
        } else if (Boolean.TRUE.equals(args.useContext())) {
            orderNo = null;
            // 有详情页时用本页工单。离开详情页时，只继承上一轮已经明确的单张工单。
            orderId = pageId;
            if (orderId == null && singleOrder(previous)) {
                orderId = previous.orderId();
                orderNo = previous.keyword();
            }
        }
        if (orderId == null && (orderNo == null || orderNo.isBlank())) {
            throw BizException.of(ResultCode.PARAM_ERROR, "请提供要查询的工单号，或在工单详情页提问");
        }
        // 默认查进度。模型指定的字段须属于详情工具枚举，重复字段只取一次。
        List<DetailField> fields = args.fields() == null || args.fields().isEmpty()
                ? List.of(DetailField.PROGRESS) : args.fields();
        if (fields.size() > DetailField.values().length || fields.stream().anyMatch(Objects::isNull)) {
            throw BizException.of(ResultCode.PARAM_ERROR, "工单详情字段不合法");
        }
        return new Query(Kind.ORDER_LOOKUP, orderId, orderNo, null, null, null,
                fields.stream().distinct().toList());
    }

    private static Query load(LoadArgs args, Query previous) {
        LoadFilter old = null;
        boolean hasPreviousLoad = previous != null && previous.kind() == Kind.WORKER_LOAD && previous.loadFilter() != null;
        // 仅传工作状态的追问，在已有负载查询时沿用该查询，避免在线筛选意外扩大工单范围。
        boolean inherits = Boolean.TRUE.equals(args.inheritPrevious())
                || args.inheritPrevious() == null && args.mode() == null && args.workStatus() != null && hasPreviousLoad;
        if (inherits) {
            if (!hasPreviousLoad) {
                throw BizException.of(ResultCode.PARAM_ERROR, "请先查询一组师傅，再继续筛选");
            }
            old = previous.loadFilter();
        }
        // 追问只改变用户本次指定的字段。例如「只看在线」保留原来的在手数和待接数条件。
        LoadMode mode = inherits && args.mode() == LoadMode.ALL ? null : args.mode();
        boolean zeroLoad = mode == null ? old != null && old.zeroLoad() : mode != LoadMode.ALL;
        boolean noPending = mode == null ? old != null && old.noPending() : mode == LoadMode.NO_WORK;
        WorkStatusEnum status = args.workStatus() == null ? old == null ? null : old.workStatus() : args.workStatus().value;
        return new Query(Kind.WORKER_LOAD, null, null, null, null, new LoadFilter(zeroLoad, noPending, status));
    }

    /**
     * 将已校验的可执行查询包装为 V1 计划块。
     *
     * <p>块中显式保存目录字段、操作符、排序和分页。executable 只由服务端生成，
     * 用于复用已验证的 Mapper 查询；模型无法直接填写这个对象。</p>
     */
    private static Block block(int index, Query query) {
        boolean aggregated = query.domainFilter() != null
                && (query.domainFilter().groupBy() != GroupBy.NONE || query.domainFilter().countOnly());
        String primary = switch (query.kind()) {
            case ORDER_REPORT -> query.orderFilter() != null && query.orderFilter().grouped() ? "total" : "activityTime";
            case WORKER_LOAD -> "currentLoad";
            case NOTIFICATIONS, FEEDBACK, EVALUATIONS, OPERATION_LOGS -> aggregated ? "count" : "createTime";
            case ANNOUNCEMENTS -> aggregated ? "count" : "publishTime";
            case WORK_ORDER_LOGS -> aggregated ? "count" : "activityTime";
            case ORDERS, ORDER_LOOKUP, ORDER_DETAIL -> "activityTime";
            case PROPERTIES, CATEGORIES, SLA_CONFIGS, KNOWLEDGE, STATISTICS, TODOS, WORK_STATUS,
                 PENDING_WORKERS, WORKERS, USERS -> aggregated ? "count" : "id";
            case QUERY_CONTEXT, UNSUPPORTED -> throw BizException.of(ResultCode.PARAM_ERROR, "不可执行的查询类型");
        };
        String capability = ConciergeCapabilityCatalog.capabilityFor(query.kind());
        String domain = ConciergeCapabilityCatalog.domainFor(query.kind());
        // count 和 groupBy 只是目录内公开字段，执行器仍用固定 Java 分支选择真实数据库列。
        return Block.of("block-" + (index + 1), capability, domain, filters(query),
                primary, !List.of("id").contains(primary), query);
    }

    /** 将内部查询条件展开为可审计字段，供目录校验器逐项复核。 */
    private static List<Filter> filters(Query query) {
        var result = new ArrayList<Filter>();
        add(result, "id", Operator.EQ, query.orderId());
        switch (query.kind()) {
            case ORDER_REPORT, ORDERS, ORDER_LOOKUP, ORDER_DETAIL -> {
                add(result, "orderNo", Operator.CONTAINS, query.keyword());
                add(result, "status", Operator.EQ, query.status());
                if (query.orderFilter() != null) {
                    OrderFilter filter = query.orderFilter();
                    add(result, "milestone", Operator.EQ, filter.milestone() == null ? null : filter.milestone().label);
                    add(result, "dateFrom", Operator.RANGE_START, filter.period() == null ? null : filter.period().from());
                    add(result, "dateTo", Operator.RANGE_END, filter.period() == null ? null : filter.period().to().minusDays(1));
                    add(result, "workerName", Operator.CONTAINS, filter.workerName());
                    if (filter.mine()) add(result, "mine", Operator.FLAG, true);
                    if (filter.grouped()) add(result, "groupByWorker", Operator.FLAG, true);
                }
                if (query.detailFields() != null) {
                    for (DetailField field : query.detailFields()) add(result, "detailField", Operator.EQ, field.name());
                }
            }
            case WORKER_LOAD -> {
                if (query.loadFilter() != null) {
                    LoadFilter filter = query.loadFilter();
                    add(result, "loadMode", Operator.EQ,
                            filter.noPending() ? "NO_WORK" : filter.zeroLoad() ? "ZERO_LOAD" : "ALL");
                    add(result, "workStatus", Operator.EQ,
                            filter.workStatus() == null ? null : filter.workStatus().getCode());
                }
            }
            case NOTIFICATIONS -> {
                if ("UNREAD".equals(query.status())) add(result, "unreadOnly", Operator.FLAG, true);
            }
            case FEEDBACK -> {
                add(result, "feedbackStatus", Operator.EQ, query.status());
                add(result, "keyword", Operator.CONTAINS, query.keyword());
            }
            case EVALUATIONS -> add(result, "score", Operator.EQ, query.status());
            case PROPERTIES, WORKERS, USERS, CATEGORIES, ANNOUNCEMENTS, SLA_CONFIGS, OPERATION_LOGS, KNOWLEDGE -> {
                add(result, "keyword", Operator.CONTAINS, query.keyword());
                add(result, "status", Operator.EQ, query.status());
            }
            case WORK_ORDER_LOGS -> {
                add(result, "orderNo", Operator.CONTAINS, query.domainFilter() == null ? null : query.domainFilter().orderNo());
                add(result, "status", Operator.EQ, query.status());
                add(result, "keyword", Operator.CONTAINS, query.keyword());
            }
            case STATISTICS, TODOS, WORK_STATUS, PENDING_WORKERS -> {
                // 这些域的数据范围固定按角色计算，额外条件只保留在可执行对象中。
            }
            case QUERY_CONTEXT, UNSUPPORTED -> throw BizException.of(ResultCode.PARAM_ERROR, "不可执行的查询类型");
        }
        if (query.domainFilter() != null) {
            DomainFilter filter = query.domainFilter();
            add(result, "dateFrom", Operator.RANGE_START, filter.period() == null ? null : filter.period().from());
            add(result, "dateTo", Operator.RANGE_END, filter.period() == null ? null : filter.period().to().minusDays(1));
            if (filter.groupBy() != GroupBy.NONE) add(result, "groupBy", Operator.EQ, filter.groupBy().name());
            if (filter.countOnly()) add(result, "countOnly", Operator.FLAG, true);
        }
        return result;
    }

    private static void add(List<Filter> filters, String field, Operator operator, Object value) {
        if (value != null) filters.add(new Filter(field, operator, Objects.toString(value)));
    }

    private static boolean singleOrder(Query query) {
        return query != null && (query.kind() == Kind.ORDER_LOOKUP || query.kind() == Kind.ORDER_DETAIL
                || query.kind() == Kind.ORDER_REPORT)
                && (query.orderId() != null || query.keyword() != null);
    }

    private static Period period(OrderArgs args) {
        if (args.period() == null) throw new ModelFailure();
        return period(args.period(), args.fromDate(), args.toDate());
    }

    private static Period domainPeriod(PeriodChoice choice, String fromDate, String toDate) {
        // 通用域没有时间条件时按全量处理；显式相对时间与自定义日期执行同一套上海时区换算。
        return period(choice == null ? PeriodChoice.ALL : choice, fromDate, toDate);
    }

    private static Period period(PeriodChoice choice, String fromDate, String toDate) {
        // 相对时间以业务时区换算。本周和本月的终点分别是下周一和下月第一天。
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDate week = today.with(DayOfWeek.MONDAY);
        LocalDate month = today.withDayOfMonth(1);
        if (choice != PeriodChoice.CUSTOM && (fromDate != null || toDate != null)) {
            throw new ModelFailure();
        }
        return switch (choice) {
            case ALL -> null;
            case TODAY -> new Period(today, today.plusDays(1));
            case YESTERDAY -> new Period(today.minusDays(1), today);
            case THIS_WEEK -> new Period(week, week.plusWeeks(1));
            case LAST_WEEK -> new Period(week.minusWeeks(1), week);
            case THIS_MONTH -> new Period(month, month.plusMonths(1));
            case LAST_MONTH -> new Period(month.minusMonths(1), month);
            case LAST_7_DAYS -> new Period(today.minusDays(6), today.plusDays(1));
            case CUSTOM -> customPeriod(fromDate, toDate);
        };
    }

    private static Period customPeriod(String start, String end) {
        if (start == null || end == null) throw new ModelFailure();
        try {
            LocalDate from = LocalDate.parse(start);
            LocalDate through = LocalDate.parse(end);
            if (from.getYear() < 1000 || through.getYear() > 9998 || through.isBefore(from)) throw new ModelFailure();
            // 用户给出的止日包含当天，查询条件统一使用左闭右开的日期区间。
            return new Period(from, through.plusDays(1));
        } catch (DateTimeException e) {
            throw new ModelFailure();
        }
    }

    enum Route { EXISTING, KNOWLEDGE, UNSUPPORTED, CLARIFY_ORDER, CLARIFY_QUERY }

    enum DetailField { ACTUAL_WORKER, EVALUATION, PROGRESS, RECOMMENDED_WORKERS }

    enum PeriodChoice { ALL, TODAY, YESTERDAY, THIS_WEEK, LAST_WEEK, THIS_MONTH, LAST_MONTH, LAST_7_DAYS, CUSTOM }

    enum LoadMode { ALL, ZERO_LOAD, NO_WORK }

    enum GroupBy { NONE, STATUS, TYPE, CATEGORY, ROLE, WORKER, MODULE, DAY }

    enum WorkStatus {
        ALL(null), ONLINE(WorkStatusEnum.ONLINE), OFFLINE(WorkStatusEnum.OFFLINE), BUSY(WorkStatusEnum.BUSY);

        final WorkStatusEnum value;

        WorkStatus(WorkStatusEnum value) {
            this.value = value;
        }
    }

    enum Status {
        ALL(null, null), COMPLETED(Milestone.COMPLETED, null), WAITING_EVALUATION(Milestone.WAITING_EVALUATION, null),
        SUBMITTED(Milestone.SUBMITTED, null), CLOSED(Milestone.CLOSED, null),
        PENDING(null, "PENDING"), ASSIGNED(null, "ASSIGNED"), ACCEPTED(null, "ACCEPTED"), GOING(null, "GOING"),
        PAUSED(null, "PAUSED"), TRANSFER_PENDING(null, "TRANSFER_PENDING"), CANCELED(null, "CANCELED");

        final Milestone milestone;
        final String rawStatus;

        Status(Milestone milestone, String rawStatus) {
            this.milestone = milestone;
            this.rawStatus = rawStatus;
        }
    }

    enum Milestone {
        COMPLETED("已完成", "COMPLETED", "确认完工时间", OrderStatusEnum.COMPLETED, OrderStatusEnum.CLOSED),
        WAITING_EVALUATION("待评价", "COMPLETED", "确认完工时间", OrderStatusEnum.COMPLETED),
        SUBMITTED("已提交待确认", "SUBMITTED", "提交完工时间", OrderStatusEnum.SUBMITTED),
        CLOSED("已关闭", "CLOSED", "关单时间", OrderStatusEnum.CLOSED);

        final String label;
        final String dateField;
        final String dateLabel;
        final List<String> statuses;

        Milestone(String label, String dateField, String dateLabel, OrderStatusEnum... statuses) {
            this.label = label;
            this.dateField = dateField;
            this.dateLabel = dateLabel;
            this.statuses = List.of(statuses).stream().map(OrderStatusEnum::getCode).toList();
        }
    }

    record Decision(Plan plan, Route route, ConciergeOperationCommand operation) {
        Decision(Plan plan, Route route) {
            this(plan, route, null);
        }
    }

    record OrderArgs(Status status, PeriodChoice period, String fromDate, String toDate, String workerName,
                     Boolean groupByWorker, Boolean mine, Boolean inheritPrevious) {}

    record DetailArgs(String orderNo, Boolean useContext, List<DetailField> fields) {}

    record LoadArgs(LoadMode mode, WorkStatus workStatus, Boolean inheritPrevious) {}

    record RouteArgs(Route route) {}

    record OrderFilter(Milestone milestone, Period period, boolean grouped, boolean mine, String workerName) {}

    record DomainFilter(Period period, GroupBy groupBy, boolean countOnly, String orderNo) {}

    record LoadFilter(boolean zeroLoad, boolean noPending, WorkStatusEnum workStatus) {}

    record Period(LocalDate from, LocalDate to) {}
}
