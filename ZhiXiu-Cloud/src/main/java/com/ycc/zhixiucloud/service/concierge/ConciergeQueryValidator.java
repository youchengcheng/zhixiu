package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.service.concierge.ConciergeCapabilityCatalog.CapabilityDefinition;
import com.ycc.zhixiucloud.service.concierge.ConciergeCapabilityCatalog.DomainDefinition;
import com.ycc.zhixiucloud.service.concierge.ConciergeCapabilityCatalog.FieldDefinition;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;
import com.ycc.zhixiucloud.service.concierge.ConciergeQueryIntent.DetailField;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Block;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Filter;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Page;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Plan;
import com.ycc.zhixiucloud.service.concierge.ConciergeQuerySpec.Sort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 对 V1 查询计划执行结构和授权校验。
 *
 * <p>校验发生在保存历史和每次执行之前，因此旧会话被篡改或业务目录调整后也会重新
 * 受阻。模型给出的文本只作为参数值处理，本类不执行 SQL，也不接受数据库列名。</p>
 */
@Component
@RequiredArgsConstructor
class ConciergeQueryValidator {

    private static final int MAX_BLOCKS = 3;
    private static final int MAX_FILTERS = 10;
    private static final int MAX_SORTS = 4;
    private static final int MAX_VALUE_LENGTH = 120;
    private static final int MAX_PAGE_SIZE = 50;
    private static final Pattern SAFE_BLOCK_ID = Pattern.compile("[a-z0-9-]{1,24}");
    // 控制字符只可能来自异常载荷；中文、常见空格和标点均允许。
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\p{Cntrl}&&[^\\r\\n\\t]]");
    // 查询值会输出到 HTML 语境，拒绝明显标签载荷，避免后续展示层误用 innerHTML。
    private static final Pattern MARKUP = Pattern.compile("(?i)<\\s*/?\\s*(?:script|iframe|object|embed|svg|math)");

    private final ConciergeCapabilityCatalog catalog;

    /**
     * 校验整个计划。任何块失败都会阻止该次查询，避免未经校验的数据进入历史。
     *
     * @param plan 一到三个块的 V1 计划
     * @param role 当前登录角色，来自服务端安全上下文
     */
    void validate(Plan plan, String role) {
        if (plan == null || plan.version() != ConciergeQuerySpec.VERSION) {
            throw invalid("不支持的查询规格版本");
        }
        if (plan.blocks().isEmpty() || plan.blocks().size() > MAX_BLOCKS) {
            throw invalid("单个问题最多执行三个查询结果块");
        }
        Set<String> ids = new HashSet<>();
        for (Block block : plan.blocks()) {
            validateBlock(block, role);
            if (!ids.add(block.id())) throw invalid("查询结果块 ID 不能重复");
        }
    }

    /** 校验单个结果块，供历史表格按块重查时复用。 */
    void validateBlock(Block block, String role) {
        if (block == null || !SAFE_BLOCK_ID.matcher(Objects.toString(block.id(), "")).matches()) {
            throw invalid("查询结果块 ID 不合法");
        }
        CatalogAccess access = access(block, role);
        validateFilters(block.filters(), access.domain(), role);
        validateSort(block.sort(), access.domain(), role);
        validatePage(block.page());
        validateExecutable(block.executable(), role);
    }

    private CatalogAccess access(Block block, String role) {
        // 目录校验覆盖未知能力、跨角色工具和领域不匹配三类越权。
        catalog.requireAccess(block, role);
        CapabilityDefinition capability = catalog.requireCapability(block.capability());
        DomainDefinition domain = catalog.requireDomain(block.domain());
        return new CatalogAccess(capability, domain);
    }

    private void validateFilters(List<Filter> filters, DomainDefinition domain, String role) {
        if (filters == null || filters.size() > MAX_FILTERS) {
            throw invalid("查询条件最多十个");
        }
        for (Filter filter : filters) {
            if (filter == null || filter.field() == null || filter.operator() == null) {
                throw invalid("查询条件格式不完整");
            }
            FieldDefinition field = domain.fields().stream()
                    .filter(item -> item.name().equals(filter.field()) && item.roles().contains(role))
                    .findFirst()
                    .orElseThrow(() -> invalid("字段不属于当前业务域或当前角色不可见"));
            if (!field.operators().contains(filter.operator())) {
                throw invalid("字段不支持该查询操作符");
            }
            validateText(filter.value(), MAX_VALUE_LENGTH);
        }
    }

    private void validateSort(List<Sort> sort, DomainDefinition domain, String role) {
        if (sort == null || sort.isEmpty() || sort.size() > MAX_SORTS) {
            throw invalid("查询排序配置不合法");
        }
        for (Sort item : sort) {
            if (item == null || domain.fields().stream().noneMatch(field ->
                    field.name().equals(item.field()) && field.roles().contains(role))) {
                throw invalid("排序字段不属于当前业务域或当前角色不可见");
            }
        }
        Sort stable = sort.get(sort.size() - 1);
        if (!"id".equals(stable.field()) || stable.descending()) {
            throw invalid("分页查询必须以 ID 升序作为最终排序");
        }
    }

    private static void validatePage(Page page) {
        if (page == null || page.number() < 1 || page.size() < 1 || page.size() > MAX_PAGE_SIZE) {
            throw invalid("分页参数不合法");
        }
    }

    private void validateExecutable(Query query, String role) {
        if (query == null || query.kind() == null) throw invalid("查询块缺少执行条件");
        validateText(query.keyword(), 100);
        validateText(query.status(), 32);
        if (query.orderId() != null && query.orderId() <= 0) throw invalid("工单 ID 不合法");
        if (query.orderFilter() != null) {
            validateText(query.orderFilter().workerName(), 50);
            if (query.orderFilter().mine() && !List.of("OWNER", "WORKER").contains(role)) {
                throw BizException.of(ResultCode.FORBIDDEN);
            }
            if (query.orderFilter().grouped() && !"ADMIN".equals(role)) {
                throw BizException.of(ResultCode.FORBIDDEN);
            }
        }
        List<DetailField> fields = query.detailFields();
        if (fields != null) {
            if (fields.size() > DetailField.values().length || fields.stream().anyMatch(Objects::isNull)) {
                throw invalid("工单详情字段不合法");
            }
            if (fields.contains(DetailField.RECOMMENDED_WORKERS) && !"ADMIN".equals(role)) {
                throw BizException.of(ResultCode.FORBIDDEN);
            }
        }
    }

    private static void validateText(String value, int maxLength) {
        if (value == null) return;
        if (value.length() > maxLength) throw invalid("查询参数超过长度限制");
        if (CONTROL_CHARACTERS.matcher(value).find() || MARKUP.matcher(value).find()) {
            throw invalid("查询参数包含不允许的字符");
        }
    }

    private static BizException invalid(String message) {
        return BizException.of(ResultCode.PARAM_ERROR, message);
    }

    private record CatalogAccess(CapabilityDefinition capability, DomainDefinition domain) {
    }
}
