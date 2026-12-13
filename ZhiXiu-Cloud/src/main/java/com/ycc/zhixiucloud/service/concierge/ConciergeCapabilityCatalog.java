package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Kind;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Block;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Operator;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 全局 AI 管家的声明式能力目录。
 *
 * <p>目录是模型工具、查询字段、角色权限和办理错误码的唯一注册入口。模型只能看到
 * 当前角色允许的工具，后端执行前还会再次核对能力、业务域、字段和操作符。新增查询
 * 时先登记领域和字段，再由领域服务实现执行，避免继续向问答逻辑添加关键词分支。</p>
 */
@Component
public class ConciergeCapabilityCatalog {

    /** 工单列表能力，保留原工具名以兼容模型提示和已验收问答。 */
    static final String ORDERS = "list_work_orders";
    /** 单张工单详情能力。 */
    static final String DETAIL = "get_work_order_detail";
    /** 师傅负载能力。 */
    static final String LOAD = "list_worker_load";
    /** 评价草稿能力。 */
    static final String EVALUATION = "prepare_evaluation";
    /** 房产、反馈、通知等通用领域查询能力。 */
    static final String DOMAINS = "query_business_domain";
    /** 业务办理预览能力。 */
    static final String EXTENDED = "prepare_extended_operation";
    /** 师傅批量审核能力。 */
    static final String BATCH_APPROVAL = "prepare_batch_worker_approval";
    /** 非业务数据问答或澄清能力。 */
    static final String ROUTE = "respond_without_business_tool";

    private static final Set<String> ALL_ROLES = roles("OWNER", "WORKER", "ADMIN");
    private static final Set<String> ADMIN = roles("ADMIN");
    private static final Set<String> OWNER = roles("OWNER");
    private static final Set<String> WORKER = roles("WORKER");
    private static final Set<String> OWNER_WORKER = roles("OWNER", "WORKER");
    private static final Set<String> ADMIN_OWNER = roles("ADMIN", "OWNER");

    private static final String ORDER_PROPERTIES = """
            {"status":{"type":"string","enum":["ALL","COMPLETED","WAITING_EVALUATION","SUBMITTED","CLOSED","PENDING","ASSIGNED","ACCEPTED","GOING","PAUSED","TRANSFER_PENDING","CANCELED"]},
             "period":{"type":"string","enum":["ALL","TODAY","YESTERDAY","THIS_WEEK","LAST_WEEK","THIS_MONTH","LAST_MONTH","LAST_7_DAYS","CUSTOM"]},
             "fromDate":{"type":"string","description":"自定义起日，YYYY-MM-DD"},
             "toDate":{"type":"string","description":"自定义止日（包含当天），YYYY-MM-DD"},
             "workerName":{"type":"string","description":"原话指定的实际师傅姓名"},
             "groupByWorker":{"type":"boolean"},"mine":{"type":"boolean"},"inheritPrevious":{"type":"boolean"}}
            """;
    private static final String DETAIL_PROPERTIES = """
            {"orderNo":{"type":"string","description":"从原话提取的完整工单号"},
             "useContext":{"type":"boolean","description":"使用当前工单详情页、或上一条明确的单张工单"},
             "fields":{"type":"array","items":{"type":"string","enum":["ACTUAL_WORKER","EVALUATION","PROGRESS","RECOMMENDED_WORKERS"]}}}
            """;
    private static final String LOAD_PROPERTIES = """
            {"mode":{"type":"string","enum":["ALL","ZERO_LOAD","NO_WORK"]},
             "workStatus":{"type":"string","enum":["ALL","ONLINE","OFFLINE","BUSY"]},
             "inheritPrevious":{"type":"boolean"}}
            """;
    private static final String DOMAIN_PROPERTIES = """
            {"kind":{"type":"string","enum":["ORDERS","WORK_ORDER_LOGS","WORKERS","USERS","PROPERTIES","CATEGORIES","FEEDBACK","EVALUATIONS","ANNOUNCEMENTS","NOTIFICATIONS","SLA_CONFIGS","STATISTICS","OPERATION_LOGS","KNOWLEDGE","PENDING_WORKERS","WORK_STATUS","TODOS"]},
             "keyword":{"type":"string","description":"按当前业务域登记的可搜索字段匹配，不填写内部数据库列名"},
             "status":{"type":"string","description":"域内状态。工作状态/审核状态使用数字码，工单日志使用流转后状态，其他使用页面状态值"},
             "feedbackStatus":{"type":"integer","minimum":0,"maximum":3,"description":"兼容反馈状态参数"},
             "score":{"type":"integer","minimum":1,"maximum":5,"description":"兼容评价星级参数"},
             "unreadOnly":{"type":"boolean","description":"仅通知域可用"},
             "period":{"type":"string","enum":["ALL","TODAY","YESTERDAY","THIS_WEEK","LAST_WEEK","THIS_MONTH","LAST_MONTH","LAST_7_DAYS","CUSTOM"]},
             "fromDate":{"type":"string","description":"自定义起日，YYYY-MM-DD"},
             "toDate":{"type":"string","description":"自定义止日（包含当天），YYYY-MM-DD"},
             "groupBy":{"type":"string","enum":["NONE","STATUS","TYPE","CATEGORY","ROLE","WORKER","MODULE","DAY"],
                        "description":"选择当前域支持的分组；不确定时使用 NONE"},
             "countOnly":{"type":"boolean","description":"true 时只返回授权范围内的数量或分组数量"},
             "orderNo":{"type":"string","description":"仅工单日志可用的完整关联工单号"}}
            """;

    private static final String EXTENDED_PROPERTIES = """
            {"action":{"type":"string","enum":[%s]},
             "orderNo":{"type":"string"},"reference":{"type":"string"},"title":{"type":"string"},
             "body":{"type":"string"},"targetRole":{"type":"string","enum":["ALL","OWNER","WORKER"]},
             "startAt":{"type":"string"},"endAt":{"type":"string"},"affectedArea":{"type":"string"},
             "reason":{"type":"string"},"workerName":{"type":"string","maxLength":50},
             "reply":{"type":"string","maxLength":500},
             "feedbackStatus":{"type":"integer","enum":[1,2,3]}}
            """;

    private static final List<FieldDefinition> ORDER_FIELDS = List.of(
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("orderNo", "string", ALL_ROLES, Operator.EQ, Operator.CONTAINS),
            field("status", "enum", ALL_ROLES, Operator.EQ),
            field("milestone", "enum", ALL_ROLES, Operator.EQ),
            field("dateFrom", "date", ALL_ROLES, Operator.RANGE_START),
            field("dateTo", "date", ALL_ROLES, Operator.RANGE_END),
            field("workerName", "string", ADMIN_OWNER, Operator.EQ, Operator.CONTAINS),
            field("mine", "boolean", OWNER_WORKER, Operator.FLAG),
            field("groupByWorker", "boolean", ADMIN, Operator.FLAG),
            field("detailField", "enum", ALL_ROLES, Operator.EQ),
            field("activityTime", "datetime", ALL_ROLES, Operator.EQ),
            field("total", "integer", ALL_ROLES, Operator.EQ),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> ORDER_LOG_FIELDS = List.of(
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("orderNo", "string", ALL_ROLES, Operator.CONTAINS),
            field("keyword", "string", ALL_ROLES, Operator.CONTAINS),
            field("status", "enum", ALL_ROLES, Operator.EQ),
            field("type", "enum", ALL_ROLES, Operator.EQ),
            field("role", "enum", ALL_ROLES, Operator.EQ),
            field("dateFrom", "date", ALL_ROLES, Operator.RANGE_START),
            field("dateTo", "date", ALL_ROLES, Operator.RANGE_END),
            field("groupBy", "enum", ALL_ROLES, Operator.EQ),
            field("countOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("activityTime", "datetime", ALL_ROLES, Operator.EQ),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> WORKER_DIRECTORY_FIELDS = List.of(
            field("id", "integer", ADMIN, Operator.EQ),
            field("keyword", "string", ADMIN, Operator.CONTAINS),
            field("status", "enum", ADMIN, Operator.EQ),
            field("type", "enum", ADMIN, Operator.EQ),
            field("dateFrom", "date", ADMIN, Operator.RANGE_START),
            field("dateTo", "date", ADMIN, Operator.RANGE_END),
            field("groupBy", "enum", ADMIN, Operator.EQ),
            field("countOnly", "boolean", ADMIN, Operator.FLAG),
            field("count", "integer", ADMIN, Operator.EQ)
    );
    private static final List<FieldDefinition> WORKER_FIELDS = List.of(
            field("id", "integer", ADMIN, Operator.EQ),
            field("name", "string", ADMIN, Operator.EQ, Operator.CONTAINS),
            field("workerNo", "string", ADMIN, Operator.EQ, Operator.CONTAINS),
            field("workStatus", "enum", ADMIN, Operator.EQ),
            field("loadMode", "enum", ADMIN, Operator.EQ),
            field("currentLoad", "integer", ADMIN, Operator.EQ),
            field("pending", "integer", ADMIN, Operator.EQ),
            field("auditStatus", "enum", ADMIN, Operator.EQ),
            field("keyword", "string", ADMIN, Operator.CONTAINS)
    );
    private static final List<FieldDefinition> USER_FIELDS = List.of(
            field("id", "integer", ADMIN, Operator.EQ),
            field("keyword", "string", ADMIN, Operator.CONTAINS),
            field("status", "enum", ADMIN, Operator.EQ),
            field("role", "enum", ADMIN, Operator.EQ),
            field("dateFrom", "date", ADMIN, Operator.RANGE_START),
            field("dateTo", "date", ADMIN, Operator.RANGE_END),
            field("groupBy", "enum", ADMIN, Operator.EQ),
            field("countOnly", "boolean", ADMIN, Operator.FLAG),
            field("count", "integer", ADMIN, Operator.EQ)
    );
    private static final List<FieldDefinition> NOTIFICATION_FIELDS = List.of(
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("unreadOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("keyword", "string", ALL_ROLES, Operator.CONTAINS),
            field("title", "string", ALL_ROLES, Operator.CONTAINS),
            field("status", "enum", ALL_ROLES, Operator.EQ),
            field("dateFrom", "date", ALL_ROLES, Operator.RANGE_START),
            field("dateTo", "date", ALL_ROLES, Operator.RANGE_END),
            field("groupBy", "enum", ALL_ROLES, Operator.EQ),
            field("countOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("createTime", "datetime", ALL_ROLES, Operator.RANGE_START, Operator.RANGE_END),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> ANNOUNCEMENT_FIELDS = List.of(
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("title", "string", ALL_ROLES, Operator.CONTAINS),
            field("keyword", "string", ALL_ROLES, Operator.CONTAINS),
            field("status", "enum", ALL_ROLES, Operator.EQ),
            field("type", "enum", ALL_ROLES, Operator.EQ),
            field("role", "enum", ALL_ROLES, Operator.EQ),
            field("dateFrom", "date", ALL_ROLES, Operator.RANGE_START),
            field("dateTo", "date", ALL_ROLES, Operator.RANGE_END),
            field("groupBy", "enum", ALL_ROLES, Operator.EQ),
            field("countOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("publishTime", "datetime", ALL_ROLES, Operator.RANGE_START, Operator.RANGE_END),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> PROPERTY_FIELDS = List.of(
            field("id", "integer", ADMIN_OWNER, Operator.EQ),
            field("keyword", "string", ADMIN_OWNER, Operator.CONTAINS),
            field("status", "enum", ADMIN_OWNER, Operator.EQ),
            field("dateFrom", "date", ADMIN_OWNER, Operator.RANGE_START),
            field("dateTo", "date", ADMIN_OWNER, Operator.RANGE_END),
            field("groupBy", "enum", ADMIN_OWNER, Operator.EQ),
            field("countOnly", "boolean", ADMIN_OWNER, Operator.FLAG),
            field("count", "integer", ADMIN_OWNER, Operator.EQ)
    );
    private static final List<FieldDefinition> CATEGORY_FIELDS = List.of(
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("keyword", "string", ALL_ROLES, Operator.CONTAINS),
            field("status", "enum", ALL_ROLES, Operator.EQ),
            field("type", "enum", ALL_ROLES, Operator.EQ),
            field("groupBy", "enum", ALL_ROLES, Operator.EQ),
            field("countOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> FEEDBACK_FIELDS = List.of(
            field("keyword", "string", ALL_ROLES, Operator.CONTAINS),
            field("feedbackStatus", "integer", ALL_ROLES, Operator.EQ),
            field("status", "enum", ALL_ROLES, Operator.EQ),
            field("type", "enum", ALL_ROLES, Operator.EQ),
            field("role", "enum", ALL_ROLES, Operator.EQ),
            field("dateFrom", "date", ALL_ROLES, Operator.RANGE_START),
            field("dateTo", "date", ALL_ROLES, Operator.RANGE_END),
            field("groupBy", "enum", ALL_ROLES, Operator.EQ),
            field("countOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("createTime", "datetime", ALL_ROLES, Operator.EQ),
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> EVALUATION_FIELDS = List.of(
            field("score", "integer", ALL_ROLES, Operator.EQ),
            field("keyword", "string", ALL_ROLES, Operator.CONTAINS),
            field("worker", "string", ALL_ROLES, Operator.CONTAINS),
            field("id", "integer", ALL_ROLES, Operator.EQ),
            field("dateFrom", "date", ALL_ROLES, Operator.RANGE_START),
            field("dateTo", "date", ALL_ROLES, Operator.RANGE_END),
            field("groupBy", "enum", ALL_ROLES, Operator.EQ),
            field("countOnly", "boolean", ALL_ROLES, Operator.FLAG),
            field("createTime", "datetime", ALL_ROLES, Operator.RANGE_START, Operator.RANGE_END),
            field("count", "integer", ALL_ROLES, Operator.EQ)
    );
    private static final List<FieldDefinition> STATISTICS_FIELDS = List.of(
            field("metric", "enum", roles("ADMIN", "WORKER"), Operator.EQ),
            field("id", "integer", roles("ADMIN", "WORKER"), Operator.EQ),
            field("dateFrom", "date", roles("ADMIN", "WORKER"), Operator.RANGE_START),
            field("dateTo", "date", roles("ADMIN", "WORKER"), Operator.RANGE_END),
            field("groupBy", "enum", roles("ADMIN", "WORKER"), Operator.EQ),
            field("countOnly", "boolean", roles("ADMIN", "WORKER"), Operator.FLAG),
            field("count", "integer", roles("ADMIN", "WORKER"), Operator.EQ)
    );
    private static final List<FieldDefinition> SLA_FIELDS = List.of(
            field("id", "integer", ADMIN, Operator.EQ),
            field("keyword", "string", ADMIN, Operator.CONTAINS),
            field("status", "enum", ADMIN, Operator.EQ),
            field("category", "string", ADMIN, Operator.CONTAINS),
            field("groupBy", "enum", ADMIN, Operator.EQ),
            field("countOnly", "boolean", ADMIN, Operator.FLAG),
            field("count", "integer", ADMIN, Operator.EQ)
    );
    private static final List<FieldDefinition> OPERATION_LOG_FIELDS = List.of(
            field("id", "integer", ADMIN, Operator.EQ),
            field("keyword", "string", ADMIN, Operator.CONTAINS),
            field("status", "enum", ADMIN, Operator.EQ),
            field("role", "enum", ADMIN, Operator.EQ),
            field("module", "string", ADMIN, Operator.CONTAINS),
            field("dateFrom", "date", ADMIN, Operator.RANGE_START),
            field("dateTo", "date", ADMIN, Operator.RANGE_END),
            field("groupBy", "enum", ADMIN, Operator.EQ),
            field("countOnly", "boolean", ADMIN, Operator.FLAG),
            field("createTime", "datetime", ADMIN, Operator.RANGE_START, Operator.RANGE_END),
            field("count", "integer", ADMIN, Operator.EQ)
    );
    private static final List<FieldDefinition> KNOWLEDGE_FIELDS = List.of(
            field("id", "integer", ADMIN, Operator.EQ),
            field("keyword", "string", ADMIN, Operator.CONTAINS),
            field("status", "enum", ADMIN, Operator.EQ),
            field("category", "string", ADMIN, Operator.CONTAINS),
            field("dateFrom", "date", ADMIN, Operator.RANGE_START),
            field("dateTo", "date", ADMIN, Operator.RANGE_END),
            field("groupBy", "enum", ADMIN, Operator.EQ),
            field("countOnly", "boolean", ADMIN, Operator.FLAG),
            field("count", "integer", ADMIN, Operator.EQ)
    );
    private static final List<FieldDefinition> TASK_FIELDS = List.of(
            field("status", "enum", WORKER, Operator.EQ),
            field("id", "integer", WORKER, Operator.EQ),
            field("dateFrom", "date", WORKER, Operator.RANGE_START),
            field("dateTo", "date", WORKER, Operator.RANGE_END)
    );

    private static final Map<String, DomainDefinition> DOMAIN_DEFINITIONS = domains(
            domain("work_order", "工单", ALL_ROLES, ORDER_FIELDS,
                    Kind.ORDERS, Kind.ORDER_REPORT, Kind.ORDER_LOOKUP, Kind.ORDER_DETAIL),
            domain("work_order_log", "工单流转日志", ALL_ROLES, ORDER_LOG_FIELDS, Kind.WORK_ORDER_LOGS),
            domain("worker", "师傅负载", ADMIN, WORKER_FIELDS, Kind.WORKER_LOAD, Kind.PENDING_WORKERS),
            domain("worker_directory", "师傅人员目录", ADMIN, WORKER_DIRECTORY_FIELDS, Kind.WORKERS),
            domain("user_account", "用户账号", ADMIN, USER_FIELDS, Kind.USERS),
            domain("notification", "通知", ALL_ROLES, NOTIFICATION_FIELDS, Kind.NOTIFICATIONS),
            domain("announcement", "公告", ALL_ROLES, ANNOUNCEMENT_FIELDS, Kind.ANNOUNCEMENTS),
            domain("property", "房产", ADMIN_OWNER, PROPERTY_FIELDS, Kind.PROPERTIES),
            domain("category", "报修分类", ALL_ROLES, CATEGORY_FIELDS, Kind.CATEGORIES),
            domain("feedback", "问题反馈", ALL_ROLES, FEEDBACK_FIELDS, Kind.FEEDBACK),
            domain("evaluation", "维修评价", ALL_ROLES, EVALUATION_FIELDS, Kind.EVALUATIONS),
            domain("sla", "SLA 规则", ADMIN, SLA_FIELDS, Kind.SLA_CONFIGS),
            domain("statistics", "统计", roles("ADMIN", "WORKER"), STATISTICS_FIELDS, Kind.STATISTICS),
            domain("operation_log", "操作审计日志", ADMIN, OPERATION_LOG_FIELDS, Kind.OPERATION_LOGS),
            domain("knowledge", "知识库", ADMIN, KNOWLEDGE_FIELDS, Kind.KNOWLEDGE),
            domain("task", "师傅待办", WORKER, TASK_FIELDS, Kind.TODOS),
            domain("worker_status", "师傅工作状态", WORKER, TASK_FIELDS, Kind.WORK_STATUS)
    );

    private static final Map<String, CapabilityDefinition> CAPABILITIES = capabilities(
            capability(ORDERS, "work_order", CapabilityType.ANALYSIS,
                    "查询权限内的工单列表或完成统计；支持筛选状态、日期和实际接单师傅",
                    ALL_ROLES, ORDER_PROPERTIES, ""),
            capability(DETAIL, "work_order", CapabilityType.QUERY,
                    "查询某张权限内工单的实际维修师傅、评价或进度",
                    ALL_ROLES, DETAIL_PROPERTIES, ""),
            capability(LOAD, "worker", CapabilityType.ANALYSIS,
                    "查询已审核师傅的负载。NO_WORK 要求在手工单和待接派单都为零",
                    ADMIN, LOAD_PROPERTIES, ""),
            capability(EVALUATION, "evaluation", CapabilityType.OPERATION,
                    "起草可编辑的评价。只从原话提取工单号和评价内容", OWNER,
                    """
                    {"orderNo":{"type":"string"},"score":{"type":"integer","minimum":1,"maximum":5},
                     "content":{"type":"string","maxLength":500}}
                    """, ""),
            capability(BATCH_APPROVAL, "worker", CapabilityType.OPERATION,
                    "预览待审师傅批量通过，用户之后选择范围并确认", ADMIN, "{}", ""),
            capability(DOMAINS, "business_domain", CapabilityType.QUERY,
                    "查询有权限查看的房产、反馈、评价、统计、通知、公告、待审师傅、工作状态和待办",
                    ALL_ROLES, DOMAIN_PROPERTIES, ",\"required\":[\"kind\"]"),
            capability(ROUTE, "conversation", CapabilityType.ROUTE,
                    "进入已有功能、知识问答，或提示缺少上下文", ALL_ROLES,
                    """
                    {"route":{"type":"string","enum":["EXISTING","KNOWLEDGE","UNSUPPORTED","CLARIFY_ORDER","CLARIFY_QUERY"]}}
                    """, ",\"required\":[\"route\"]")
    );

    /**
     * 返回当前角色可用的静态工具定义。办理动作工具另外从 22 项动作矩阵生成。
     *
     * @param roleCode 当前登录角色
     * @return 只包含已授权工具
     */
    public List<ToolDefinition> toolDefinitionsFor(String roleCode) {
        // 先按角色过滤，模型不会看到其他角色的专用工具。扩展办理 schema 也由目录生成。
        return Stream.concat(CAPABILITIES.values().stream(), Stream.of(extendedCapability(roleCode)))
                .filter(capability -> capability.roles().contains(roleCode))
                .map(CapabilityDefinition::tool)
                .toList();
    }

    public List<CapabilityDefinition> capabilitiesFor(String roleCode) {
        // 返回值不包含执行器，只暴露名称、领域、类型和业务说明。
        return Stream.concat(CAPABILITIES.values().stream(), Stream.of(extendedCapability(roleCode)))
                .filter(capability -> capability.roles().contains(roleCode))
                .toList();
    }

    /** 按角色生成扩展办理工具，枚举之外的动作无法被模型填写。 */
    private static CapabilityDefinition extendedCapability(String role) {
        String properties = EXTENDED_PROPERTIES.formatted(extendedActionNames(role));
        ToolDefinition tool = new ToolDefinition(EXTENDED, "生成待确认的业务办理卡，要求办理时选择本工具，即使用户先要求推荐",
                properties, ",\"required\":[\"action\"]");
        return new CapabilityDefinition(EXTENDED, "operations", CapabilityType.OPERATION,
                "按当前角色权限生成业务办理预览", ALL_ROLES, tool);
    }

    /**
     * 从目录获取能力定义。
     *
     * @param name 工具或能力名
     * @return 能力定义
     */
    public CapabilityDefinition requireCapability(String name) {
        CapabilityDefinition capability = CAPABILITIES.get(name);
        if (capability == null) throw BizException.of(ResultCode.PARAM_ERROR, "未登记的 AI 查询能力");
        return capability;
    }

    /**
     * 从目录获取领域定义。
     *
     * @param name 领域名
     * @return 领域定义
     */
    public DomainDefinition requireDomain(String name) {
        DomainDefinition domain = DOMAIN_DEFINITIONS.get(name);
        if (domain == null) throw BizException.of(ResultCode.PARAM_ERROR, "未登记的 AI 查询领域");
        return domain;
    }

    /**
     * 在执行查询前同时核对能力、领域和具体查询类型。
     *
     * @param block 已保存的查询块
     * @param role  当前登录角色
     */
    public void requireAccess(Block block, String role) {
        CapabilityDefinition capability = requireCapability(block.capability());
        if (!capability.roles().contains(role)) throw BizException.of(ResultCode.FORBIDDEN);
        DomainDefinition domain = requireDomain(block.domain());
        if (!domain.roles().contains(role)) throw BizException.of(ResultCode.FORBIDDEN);
        if (block.executable() == null || !domain.kinds().contains(block.executable().kind())) {
            throw BizException.of(ResultCode.PARAM_ERROR, "查询类型与业务域不匹配");
        }
        if (ConciergeCapabilityCatalog.DOMAINS.equals(capability.name()) && block.domain().equals("business_domain")) {
            throw BizException.of(ResultCode.PARAM_ERROR, "通用查询必须绑定具体业务域");
        }
    }

    /**
     * 返回角色可见的领域及其字段目录。
     *
     * @param roleCode 当前角色
     * @return 领域清单
     */
    public List<DomainDefinition> domainsFor(String roleCode) {
        // 目录接口只暴露当前角色可以使用的领域，不返回其他角色的字段。
        return DOMAIN_DEFINITIONS.values().stream().filter(domain -> domain.roles().contains(roleCode)).toList();
    }

    /** 返回全部 22 项办理动作基线。 */
    public List<OperationDefinition> operations() {
        // 风险等级和错误码均来自统一动作枚举，工具过滤读取同一份角色集合。
        return Arrays.stream(Action.values()).map(this::operation).toList();
    }

    /** 将内部查询类型映射为声明式能力名。 */
    public static String capabilityFor(Kind kind) {
        return switch (kind) {
            case ORDERS, ORDER_REPORT -> ORDERS;
            case ORDER_LOOKUP, ORDER_DETAIL -> DETAIL;
            case WORKER_LOAD -> LOAD;
            case WORK_ORDER_LOGS, WORKERS, USERS, PROPERTIES, CATEGORIES, FEEDBACK, EVALUATIONS, STATISTICS,
                 NOTIFICATIONS, ANNOUNCEMENTS, PENDING_WORKERS, WORK_STATUS, TODOS, SLA_CONFIGS,
                 OPERATION_LOGS, KNOWLEDGE -> DOMAINS;
            case QUERY_CONTEXT, UNSUPPORTED -> ROUTE;
        };
    }

    /** 将内部查询类型映射为具体业务域。 */
    public static String domainFor(Kind kind) {
        return switch (kind) {
            case ORDERS, ORDER_REPORT, ORDER_LOOKUP, ORDER_DETAIL -> "work_order";
            case WORK_ORDER_LOGS -> "work_order_log";
            case WORKER_LOAD, PENDING_WORKERS -> "worker";
            case WORKERS -> "worker_directory";
            case USERS -> "user_account";
            case NOTIFICATIONS -> "notification";
            case ANNOUNCEMENTS -> "announcement";
            case PROPERTIES -> "property";
            case CATEGORIES -> "category";
            case FEEDBACK -> "feedback";
            case EVALUATIONS -> "evaluation";
            case SLA_CONFIGS -> "sla";
            case STATISTICS -> "statistics";
            case OPERATION_LOGS -> "operation_log";
            case KNOWLEDGE -> "knowledge";
            case TODOS -> "task";
            case WORK_STATUS -> "worker_status";
            case QUERY_CONTEXT, UNSUPPORTED -> "conversation";
        };
    }

    /** 返回角色允许的工具 enum 值，供办理预览 schema 使用。 */
    public static String extendedActionNames(String role) {
        // 保持枚举顺序，方便测试和前端稳定比较权限矩阵。
        return Arrays.stream(Action.values()).filter(Action::extended).filter(action -> action.allowedFor(role))
                .map(Action::name).map(name -> "\"" + name + "\"")
                .collect(java.util.stream.Collectors.joining(","));
    }

    private OperationDefinition operation(Action action) {
        Set<String> roles = new LinkedHashSet<>(Arrays.asList(action.role.split(",")));
        List<Integer> errors = new ArrayList<>(List.of(400, 403, 404, 409, 3001));
        if (action.order()) errors.addAll(List.of(2001, 2002));
        if (action == Action.ACCEPT_ASSIGNMENT) errors.add(2003);
        if (action == Action.CREATE_REPAIR) errors.addAll(List.of(2004, 3003));
        return new OperationDefinition(action.name(), action.label, roles, risk(action),
                errors.stream().distinct().sorted().toList());
    }

    private static String risk(Action action) {
        return switch (action) {
            case GO_ONLINE, GO_OFFLINE, READ_NOTIFICATION, READ_ALL_NOTIFICATIONS -> "L1";
            case CONFIRM_COMPLETION, ACCEPT_ASSIGNMENT, MARK_ARRIVAL, SUBMIT_EVALUATION,
                 CREATE_REPAIR, PAUSE_ORDER, RESUME_ORDER, REQUEST_TRANSFER, SUBMIT_COMPLETION -> "L2";
            case APPROVE_WORKER, BATCH_APPROVE_WORKERS, PUBLISH_ANNOUNCEMENT, WITHDRAW_ANNOUNCEMENT,
                 REPLY_FEEDBACK, ASSIGN_ORDER, REASSIGN_ORDER, REJECT_TRANSFER, CANCEL_ORDER -> "L3";
        };
    }

    private static Set<String> roles(String... values) {
        // 目录初始化后不再改变角色集合。
        return Set.copyOf(Arrays.asList(values));
    }

    private static FieldDefinition field(String name, String type, Set<String> roles, Operator... operators) {
        return new FieldDefinition(name, type, roles, Set.of(operators));
    }

    private static DomainDefinition domain(String name, String label, Set<String> roles,
                                           List<FieldDefinition> fields, Kind... kinds) {
        return new DomainDefinition(name, label, roles, fields, List.of(kinds));
    }

    private static Map<String, DomainDefinition> domains(DomainDefinition... values) {
        Map<String, DomainDefinition> result = new LinkedHashMap<>();
        for (DomainDefinition value : values) result.put(value.name(), value);
        return Map.copyOf(result);
    }

    private static CapabilityDefinition capability(String name, String domain, CapabilityType type,
                                                   String description, Set<String> roles,
                                                   String properties, String extra) {
        return new CapabilityDefinition(name, domain, type, description, roles,
                new ToolDefinition(name, description, properties, extra));
    }

    private static Map<String, CapabilityDefinition> capabilities(CapabilityDefinition... values) {
        Map<String, CapabilityDefinition> result = new LinkedHashMap<>();
        for (CapabilityDefinition value : values) result.put(value.name(), value);
        return Map.copyOf(result);
    }

    /** 能力类型决定模型应执行查询、分析还是只生成办理预览。 */
    public enum CapabilityType { QUERY, ANALYSIS, OPERATION, ROUTE }

    /** 可直接交给模型适配层构造 JSON Schema 的工具定义。 */
    public record ToolDefinition(String name, String description, String properties, String extra) {
    }

    /** 角色可见的字段及允许操作符。 */
    public record FieldDefinition(String name, String type, Set<String> roles, Set<Operator> operators) {
    }

    /** 一个业务域的名称、角色范围、字段和查询类型。 */
    public record DomainDefinition(String name, String label, Set<String> roles,
                                   List<FieldDefinition> fields, List<Kind> kinds) {
    }

    /** 一项能力的工具说明和授权角色。 */
    public record CapabilityDefinition(String name, String domain, CapabilityType type, String description,
                                       Set<String> roles, ToolDefinition tool) {
    }

    /** 22 项办理动作的权限、风险与错误码基线。 */
    public record OperationDefinition(String action, String label, Set<String> roles, String risk,
                                      List<Integer> errorCodes) {
    }
}
