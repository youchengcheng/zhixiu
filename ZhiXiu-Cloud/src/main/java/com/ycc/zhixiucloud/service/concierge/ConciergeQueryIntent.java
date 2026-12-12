package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.enums.OrderStatusEnum;
import com.ycc.zhixiucloud.common.enums.WorkStatusEnum;
import com.ycc.zhixiucloud.response.ConciergeResponse.Table;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Kind;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import com.ycc.zhixiucloud.service.concierge.ConciergeToolModel.ModelFailure;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
    private static final String LIST_PERIOD = "(?:目前|当前|现在|今天|昨天|本周|这周|上周|本月|这个月|上月|上个月|近7天|最近7天)";
    private static final Pattern REPAIR_SYMPTOM = Pattern.compile(
            "(?:故障|坏了|困人|被困|漏水|滴水|渗水|不加热|不制冷|不工作|不排水|不回充|关不紧|停运|停电|异响|异味)");
    private static final Pattern SITE_TASK = Pattern.compile(
            "(?:工单|订单|检修单|报修单|(?:发起|提交|取消|帮我|我要)报修|查询|统计|查看|列出|预约|维保记录|通知|公告|评价|接单|派单)");
    private static final Pattern REPAIR_ADVICE = Pattern.compile(
            "(?:怎么(?:办|处理|排查|做)|如何(?:处理|排查|应对)|处置方法|(?:坏了|被困|停运|漏水)[。？！?!]?$)");
    // 简单状态列表没有隐含条件，直接构造与模型工具相同的已校验查询规格。
    private static final Pattern SIMPLE_STATUS_LIST = Pattern.compile(
            "(?:请|帮我)?(?:查询|查一下|查|查看|列出)(?<mine>我|我的|本人)?(?<range>" + LIST_PERIOD + ")?"
                    + "(?<status>已完成|已经完成|待评价|已关闭|待接单|处理中|已暂停|已取消)的?"
                    + "(?:工单|检修单|报修单|维修单|订单)(?:列表|清单)?[。？?！!]?"
                    + "|(?<subject>我|我的|本人)?(?<window>" + LIST_PERIOD + ")?(?:有哪些|列一下)(?<owned>我的|本人)?"
                    + "(?<listed>已完成|已经完成|待评价|已关闭|待接单|处理中|已暂停|已取消)的?"
                    + "(?:工单|检修单|报修单|维修单|订单)[。？?！!]?");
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

        var list = simpleStatusList(content, role);
        if (list != null) return list;

        // 明确的故障咨询无需先消耗一次模型请求做分类。正文仍走真实的知识检索与生成。
        if (repairAdvice(content)) return new Decision(null, Route.KNOWLEDGE);

        // 模型只需知道当前是否有明确对象。具体页面 ID 和旧查询条件留在后端继承。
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
        // 模型返回 name 和 arguments。名称决定走哪个固定分支，参数按该分支的 Java 类型读取。
        var call = model.choose(content, context, role);
        if (call.name() == null) throw new ModelFailure();
        return switch (call.name()) {
            case ConciergeToolModel.ORDERS -> orderList(model.arguments(call, OrderArgs.class), previous);
            case ConciergeToolModel.DETAIL -> detail(model.arguments(call, DetailArgs.class), content, pageId, previous);
            case ConciergeToolModel.LOAD -> load(model.arguments(call, LoadArgs.class), previous);
            case ConciergeToolModel.EVALUATION -> new Decision(null, null, ConciergeOperationCommand.evaluation(
                    model.arguments(call, ConciergeOperationCommand.PreviewArguments.class), content, pageId));
            case ConciergeToolModel.BATCH_APPROVAL -> new Decision(null, null, new ConciergeOperationCommand(
                    ConciergeOperationCommand.Action.BATCH_APPROVE_WORKERS, null, null));
            case ConciergeToolModel.DOMAINS -> domain(model.arguments(call, DomainArgs.class));
            case ConciergeToolModel.EXTENDED -> new Decision(null, null, ConciergeOperationCommand.extended(
                    model.arguments(call, ConciergeOperationCommand.ExtensionArguments.class), content, pageId));
            case ConciergeToolModel.ROUTE -> new Decision(null,
                    Objects.requireNonNullElse(model.arguments(call, RouteArgs.class).route(), Route.UNSUPPORTED));
            default -> throw new ModelFailure();
        };
    }

    static boolean repairAdvice(String content) {
        return REPAIR_SYMPTOM.matcher(content).find() && REPAIR_ADVICE.matcher(content).find()
                && !SITE_TASK.matcher(content).find();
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

    private static Decision simpleStatusList(String content, String role) {
        var match = SIMPLE_STATUS_LIST.matcher(content.replaceAll("\\s+", ""));
        if (!match.matches()) return null;
        boolean mine = match.group("mine") != null || match.group("owned") != null || match.group("subject") != null;
        // 管理员的「我的」含义不同，交给模型继续澄清，不扩大成管理端全站查询。
        if (mine && "ADMIN".equals(role)) return null;
        String label = Objects.requireNonNullElseGet(match.group("status"), () -> match.group("listed"));
        // 师傅使用「待接单」也可能指派给自己的定向工单，保留模型对这一工作流的理解。
        if ("WORKER".equals(role) && "待接单".equals(label)) return null;
        Status status = switch (label) {
            case "已完成", "已经完成" -> Status.COMPLETED;
            case "待评价" -> Status.WAITING_EVALUATION;
            case "已关闭" -> Status.CLOSED;
            case "待接单" -> Status.PENDING;
            case "处理中" -> Status.GOING;
            case "已暂停" -> Status.PAUSED;
            case "已取消" -> Status.CANCELED;
            default -> throw new IllegalStateException("不支持的工单状态");
        };
        String when = Objects.toString(match.group("range"), Objects.toString(match.group("window"), ""));
        PeriodChoice choice = switch (when) {
            case "今天" -> PeriodChoice.TODAY;
            case "昨天" -> PeriodChoice.YESTERDAY;
            case "这周", "本周" -> PeriodChoice.THIS_WEEK;
            case "上周" -> PeriodChoice.LAST_WEEK;
            case "本月", "这个月" -> PeriodChoice.THIS_MONTH;
            case "上月", "上个月" -> PeriodChoice.LAST_MONTH;
            case "近7天", "最近7天" -> PeriodChoice.LAST_7_DAYS;
            default -> null;
        };
        // 使用同一时间规格换算相对日期，历史重查才能保持原来的范围。
        return orderList(new OrderArgs(status, choice, null, null, null, null, mine, false), null);
    }

    private static Decision domain(DomainArgs args) {
        if (args.kind() == null || !List.of(Kind.PROPERTIES, Kind.FEEDBACK, Kind.EVALUATIONS, Kind.STATISTICS)
                .contains(args.kind())) throw new ModelFailure();
        if (args.keyword() != null && (args.kind() != Kind.PROPERTIES || args.keyword().length() > 100)
                || args.feedbackStatus() != null && (args.kind() != Kind.FEEDBACK || args.feedbackStatus() < 0 || args.feedbackStatus() > 3)
                || args.score() != null && (args.kind() != Kind.EVALUATIONS || args.score() < 1 || args.score() > 5)) {
            return new Decision(null, Route.CLARIFY_QUERY);
        }
        Integer status = args.kind() == Kind.FEEDBACK ? args.feedbackStatus() : args.score();
        return new Decision(new Query(args.kind(), null, args.keyword(), status == null ? null : status.toString()), null);
    }

    private record DomainArgs(Kind kind, String keyword, Integer feedbackStatus, Integer score) {}

    private static Decision orderList(OrderArgs args, Query previous) {
        OrderFilter old = null;
        String previousStatus = null;
        if (Boolean.TRUE.equals(args.inheritPrevious())) {
            // 列表筛选只继承列表条件。对单张工单的追问统一由详情工具处理。
            if (previous == null || previous.kind() != Kind.ORDER_REPORT && previous.kind() != Kind.ORDERS
                    || singleOrder(previous) || previous.keyword() != null) {
                return new Decision(null, Route.CLARIFY_QUERY);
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
        if (worker != null && worker.length() > 50) throw new ModelFailure();
        boolean grouped = args.groupByWorker() == null ? old != null && old.grouped() : args.groupByWorker();
        boolean mine = args.mine() == null ? old != null && old.mine() : args.mine();
        // 保存的是固定查询类型、时间区间和业务条件，翻页和重查无需重新理解原话。
        return new Decision(new Query(Kind.ORDER_REPORT, null, null, status,
                new OrderFilter(milestone, range, grouped, mine, worker == null || worker.isBlank() ? null : worker),
                null), null);
    }

    private static Decision detail(DetailArgs args, String content, Long pageId, Query previous) {
        String orderNo = args.orderNo() == null ? null : args.orderNo().strip().toUpperCase(Locale.ROOT);
        Long orderId = null;
        if (orderNo != null && !orderNo.isBlank()) {
            // 模型给出的订单号必须能在本次用户原话中核实。用边界避免截取另一单的号码。
            if (!ORDER_NO.matcher(orderNo).matches() || !Pattern.compile("(?<![A-Z0-9-])"
                    + Pattern.quote(orderNo) + "(?![A-Z0-9-])", Pattern.CASE_INSENSITIVE).matcher(content).find()) {
                return new Decision(null, Route.CLARIFY_ORDER);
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
            return new Decision(null, Route.CLARIFY_ORDER);
        }
        // 默认查进度。模型指定的字段须属于详情工具支持的枚举，重复字段只取一次。
        List<DetailField> fields = args.fields() == null || args.fields().isEmpty()
                ? List.of(DetailField.PROGRESS) : args.fields();
        if (fields.size() > DetailField.values().length || fields.stream().anyMatch(Objects::isNull)) {
            throw new ModelFailure();
        }
        return new Decision(new Query(Kind.ORDER_LOOKUP, orderId, orderNo, null, null, null,
                fields.stream().distinct().toList()), null);
    }

    private static Decision load(LoadArgs args, Query previous) {
        LoadFilter old = null;
        boolean hasPreviousLoad = previous != null && previous.kind() == Kind.WORKER_LOAD && previous.loadFilter() != null;
        // 仅传工作状态的追问，在已有负载查询时沿用该查询，避免在线筛选意外扩大工单范围。
        boolean inherits = Boolean.TRUE.equals(args.inheritPrevious())
                || args.inheritPrevious() == null && args.mode() == null && args.workStatus() != null && hasPreviousLoad;
        if (inherits) {
            if (!hasPreviousLoad) {
                return new Decision(null, Route.CLARIFY_QUERY);
            }
            old = previous.loadFilter();
        }
        // 追问只改变用户本次指定的字段。例如「只看在线」保留原来的在手数和待接数条件。
        LoadMode mode = inherits && args.mode() == LoadMode.ALL ? null : args.mode();
        boolean zeroLoad = mode == null ? old != null && old.zeroLoad() : mode != LoadMode.ALL;
        boolean noPending = mode == null ? old != null && old.noPending() : mode == LoadMode.NO_WORK;
        WorkStatusEnum status = args.workStatus() == null ? old == null ? null : old.workStatus() : args.workStatus().value;
        return new Decision(new Query(Kind.WORKER_LOAD, null, null, null, null, new LoadFilter(zeroLoad, noPending, status)),
                null);
    }

    private static boolean singleOrder(Query query) {
        return query != null && (query.kind() == Kind.ORDER_LOOKUP || query.kind() == Kind.ORDER_DETAIL
                || query.kind() == Kind.ORDER_REPORT)
                && (query.orderId() != null || query.keyword() != null);
    }

    private static Period period(OrderArgs args) {
        // 相对时间以业务时区换算。本周和本月的终点分别是下周一和下月第一天。
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDate week = today.with(DayOfWeek.MONDAY);
        LocalDate month = today.withDayOfMonth(1);
        if (args.period() != PeriodChoice.CUSTOM && (args.fromDate() != null || args.toDate() != null)) {
            throw new ModelFailure();
        }
        return switch (args.period()) {
            case ALL -> null;
            case TODAY -> new Period(today, today.plusDays(1));
            case YESTERDAY -> new Period(today.minusDays(1), today);
            case THIS_WEEK -> new Period(week, week.plusWeeks(1));
            case LAST_WEEK -> new Period(week.minusWeeks(1), week);
            case THIS_MONTH -> new Period(month, month.plusMonths(1));
            case LAST_MONTH -> new Period(month.minusMonths(1), month);
            case LAST_7_DAYS -> new Period(today.minusDays(6), today.plusDays(1));
            case CUSTOM -> customPeriod(args.fromDate(), args.toDate());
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

    record Decision(Query query, Route route, ConciergeOperationCommand operation) {
        Decision(Query query, Route route) {
            this(query, route, null);
        }
    }

    record OrderArgs(Status status, PeriodChoice period, String fromDate, String toDate, String workerName,
                     Boolean groupByWorker, Boolean mine, Boolean inheritPrevious) {}

    record DetailArgs(String orderNo, Boolean useContext, List<DetailField> fields) {}

    record LoadArgs(LoadMode mode, WorkStatus workStatus, Boolean inheritPrevious) {}

    record RouteArgs(Route route) {}

    record OrderFilter(Milestone milestone, Period period, boolean grouped, boolean mine, String workerName) {}

    record LoadFilter(boolean zeroLoad, boolean noPending, WorkStatusEnum workStatus) {}

    record Period(LocalDate from, LocalDate to) {}
}
