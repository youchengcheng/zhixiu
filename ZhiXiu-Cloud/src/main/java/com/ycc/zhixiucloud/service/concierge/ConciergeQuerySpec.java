package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.service.concierge.ConciergeQueries.Query;

import java.util.Arrays;
import java.util.List;

/**
 * AI 管家保存到 {@code ai_concierge_message.query_spec} 的 V1 查询计划。
 *
 * <p>计划最多包含三个结果块。每个块同时保存供模型审计的声明式条件，以及由后端
 * 转换得到的可执行查询。声明式条件只允许目录内字段和操作符，真正的数据权限仍在
 * 每次执行时根据当前登录角色重新注入。</p>
 */
public final class ConciergeQuerySpec {

    /** 当前查询规格版本。字段和结构发生变化时必须提升版本。 */
    public static final int VERSION = 1;

    private ConciergeQuerySpec() {
    }

    /**
     * 一次回答使用的有界查询计划。
     *
     * @param version 规格版本
     * @param blocks  一到三个查询块
     */
    public record Plan(int version, List<Block> blocks) {

        /** 复制列表，防止调用方在保存前替换块集合。 */
        public Plan {
            blocks = blocks == null ? List.of() : List.copyOf(blocks);
        }

        /** 快捷创建只有一个结果块的计划，兼容现有单域查询。 */
        public static Plan single(Block block) {
            // 单块仍然写入完整 V1 结构，历史数据可以走同一解析路径。
            return new Plan(VERSION, List.of(block));
        }

        /** 返回首个块的可执行查询，供旧会话追问与兼容逻辑使用。 */
        public Query primary() {
            // 空计划属于损坏数据，调用方会转换成参数错误。
            return blocks.isEmpty() ? null : blocks.get(0).executable();
        }

        /** 返回所有块的可执行查询，保持计划中的顺序。 */
        public List<Query> queries() {
            // 每项均已在保存前完成目录和字段校验。
            return blocks.stream().map(Block::executable).toList();
        }
    }

    /**
     * 查询计划中的一个结果块。
     *
     * @param id         稳定块 ID，用于多表格翻页和前端定位
     * @param capability 已登记的能力名
     * @param domain     能力所属业务域
     * @param filters    最多十个声明式筛选条件
     * @param sort       稳定排序条件
     * @param page       默认分页参数
     * @param executable 后端内部使用的可执行查询，不接受模型直接填写
     */
    public record Block(String id, String capability, String domain, List<Filter> filters,
                        List<Sort> sort, Page page, Query executable) {

        /** 过滤空集合，保证序列化和历史读取时结构稳定。 */
        public Block {
            filters = filters == null ? List.of() : List.copyOf(filters);
            sort = sort == null ? List.of() : List.copyOf(sort);
        }

        /**
         * 创建一个声明式结果块，并附加主排序字段与稳定 ID 次序。
         *
         * @param id         块 ID
         * @param capability 能力名
         * @param domain     业务域
         * @param filters    已声明的筛选条件
         * @param primary    业务主排序字段
         * @param descending 主排序是否降序
         * @param executable 后端可执行查询
         * @return 完整查询块
         */
        public static Block of(String id, String capability, String domain, List<Filter> filters,
                               String primary, boolean descending, Query executable) {
            // 所有分页查询最后都以内部 ID 排序，避免同一时间的数据跨页重复或遗漏。
            return new Block(id, capability, domain, filters,
                    List.of(new Sort(primary, descending), new Sort("id", false)),
                    new Page(1, 8), executable);
        }
    }

    /**
     * 单字段筛选。
     *
     * @param field    目录中的公开字段名
     * @param operator 允许的操作符
     * @param value    长度受限的字符串值
     */
    public record Filter(String field, Operator operator, String value) {
    }

    /** V1 允许的操作符。新的操作符必须先进入目录和校验器。 */
    public enum Operator { EQ, CONTAINS, EXISTS, RANGE_START, RANGE_END, FLAG }

    /**
     * 稳定排序声明。
     *
     * @param field      目录字段
     * @param descending 是否降序
     */
    public record Sort(String field, boolean descending) {
    }

    /**
     * 结果块分页参数。单块默认 8 行，通用上限 50 行。
     *
     * @param number 页码，从 1 开始
     * @param size   页大小
     */
    public record Page(int number, int size) {
    }

    /** 便捷构造过滤器列表，避免调用方使用可变的 Arrays.asList。 */
    static List<Filter> filters(Filter... filters) {
        // 过滤器数量最终仍由 ConciergeQueryValidator 按上限再次检查。
        return Arrays.asList(filters);
    }
}
