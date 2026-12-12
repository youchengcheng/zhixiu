package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;

import java.util.Locale;
import java.util.regex.Pattern;

/** 按用户原话识别或复核明确的单项办理指令。 */
record ConciergeOperationCommand(Action action, String code, Long pageOrderId, PreviewArguments preview, ExtensionArguments extension) {
    ConciergeOperationCommand(Action action, String code, Long pageOrderId) {
        this(action, code, pageOrderId, null, null);
    }

    // 只有预览参数可来自模型，工单号必须能在原话中定位。
    static ConciergeOperationCommand evaluation(PreviewArguments args, String original, Long pageOrderId) {
        String code = mentionedOrder(original);
        if (args.orderNo() != null && !args.orderNo().equalsIgnoreCase(code)) throw unclear();
        Integer score = args.score();
        String content = args.content();
        var explicit = GOOD_REVIEW.matcher(compact(original));
        if (explicit.matches()) {
            score = 5;
            // 用户给了反馈就原样填写，只有单说好评时才给通用文案。
            content = explicit.group("feedback") == null ? "对本次维修服务感到满意。" : explicit.group("feedback");
        }
        if (score != null && (score < 1 || score > 5) || content != null && content.length() > 500) {
            throw BizException.of(ResultCode.PARAM_ERROR, "评价草稿需要 1–5 星和至多 500 字评语");
        }
        return new ConciergeOperationCommand(Action.SUBMIT_EVALUATION, code, pageOrderId,
                new PreviewArguments(code, score, content), null);
    }

    static ConciergeOperationCommand extended(ExtensionArguments args, String original, Long pageOrderId) {
        if (args.action() == null || !args.action().extended()) throw unclear();
        String code = args.action().order() ? mentionedOrder(original) : null;
        if (args.orderNo() != null && !args.orderNo().equalsIgnoreCase(code)) throw unclear();
        // 师傅姓名只作为候选线索，错误码与字段规则保持一致，超长载荷直接拒绝。
        if (args.workerName() != null && args.workerName().strip().length() > 50) throw unclear();
        // 数字目标或工单号只能来自原话，模型不能把数据库 ID 猜进办理参数。
        if (args.reference() != null && (!args.reference().matches("[0-9]{1,19}")
                || !Pattern.compile("(?<![0-9])" + args.reference() + "(?![0-9])").matcher(original).find())) throw unclear();
        return new ConciergeOperationCommand(args.action(), code, pageOrderId, null, args);
    }

    private static String mentionedOrder(String original) {
        // 完整工单号才能绑定预览。如果同一条消息有两个不同工单，先请用户明确一张。
        var number = MENTIONED_ORDER.matcher(original);
        if (!number.find()) return null;
        String code = number.group().toUpperCase(Locale.ROOT);
        while (number.find()) {
            if (!code.equalsIgnoreCase(number.group())) {
                throw BizException.of(ResultCode.PARAM_ERROR, "请为本次办理明确指定一张工单");
            }
        }
        return code;
    }

    record ExtensionArguments(Action action, String orderNo, String reference, String title, String body,
                              String targetRole, String startAt, String endAt, String affectedArea, String reason,
                              String workerName, String reply, Integer feedbackStatus) {
        /**
         * 构造“上一轮推荐结果后派给某位师傅”的办理参数。
         *
         * <p>追问原话通常只有“派给首选”或“派给第二个”，不会再次包含工单号。
         * 工单由调用方通过 pageOrderId 传入并在后端重新鉴权，这里保持 orderNo
         * 为空，避免把上一轮文本误当成当前原话中的工单号。其余未使用的办理
         * 字段显式填 null，既表达“本动作不接收这些参数”，也避免位置参数遗漏。</p>
         */
        static ExtensionArguments assignment(String workerName) {
            return new ExtensionArguments(Action.ASSIGN_ORDER,
                    null,       // orderNo：追问原话没有重复工单号
                    null,       // reference：公告或通知 ID
                    null,       // title：公告标题
                    null,       // body：公告正文
                    null,       // targetRole：公告受众
                    null,       // startAt：公告开始时间
                    null,       // endAt：公告结束时间
                    null,       // affectedArea：公告影响范围
                    null,       // reason：办理说明
                    workerName, // workerName：上一轮推荐表已核对的姓名
                    null,       // reply：反馈回复正文
                    null);      // feedbackStatus：反馈处理状态
        }
    }

    record PreviewArguments(String orderNo, Integer score, String content) {}

    private static final String PREFIX = "(?:请(?:你)?(?:帮我)?|帮我|麻烦你?|我要|我想)?";
    private static final String ORDER = "(?:(?:工单|订单|派单)?WO[0-9]{6,24}|这张(?:暂停的|待接的)?(?:工单|订单|派单)|本人(?:的)?工单|本单|该工单|当前工单|工单|订单|派单)";
    private static final String WORKER = "(?:工号[：:]?[A-Z0-9-]{2,50}(?:的?师傅)?|这位师傅|该师傅|师傅)";
    private static final Pattern MENTIONED_ORDER =
            Pattern.compile("(?<![A-Z0-9])WO[0-9]{6,24}(?![A-Z0-9])", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORDER_CODE = Pattern.compile("(WO[0-9]{6,24})", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORKER_CODE = Pattern.compile("工号[：:]?([A-Z0-9-]{2,50})", Pattern.CASE_INSENSITIVE);

    private static final String ASSIGN_TO_WORKER = "(?:一位|一名|另一名|其他)?(?:维修)?师傅";
    private static final String CHOOSE_WORKER = "(?:[，,](?:请|先)?(?:显示|展示)(?:推荐人员|推荐(?:的)?(?:维修)?师傅)(?:供我选择(?:并确认)?|方便我选择|让我选择)?)?";
    private static final String REVIEW_ORDER = "(?:这张已完工工单|" + ORDER + ")";
    private static final Pattern GOOD_REVIEW = Pattern.compile(PREFIX
            + "(?:给" + REVIEW_ORDER + "?(?:写|打|留)?(?:个|一个)?(?:好评|(?:五星|5星)(?:评价|好评))"
            + "|为" + REVIEW_ORDER + "(?:起草|写)(?:一份|一条)?(?:五星|5星)(?:评价|好评)"
            + "(?:[，,]先展示我要核对的评价草稿)?)(?:[，,](?<feedback>师傅[^，,。！!？?]{1,120}))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ASSIGN = Pattern.compile(PREFIX
            + "(?:(?:为|给)?" + ORDER + "派单|派单" + ORDER + "?|(?:把|将)" + ORDER + "派给" + ASSIGN_TO_WORKER + ")"
            + CHOOSE_WORKER, Pattern.CASE_INSENSITIVE);
    private static final Pattern REASSIGN = Pattern.compile(PREFIX
            + "(?:改派" + ORDER + "?|(?:为|把|将)?" + ORDER + "(?:请)?改派(?:给" + ASSIGN_TO_WORKER + "|" + ASSIGN_TO_WORKER + ")?)"
            + CHOOSE_WORKER, Pattern.CASE_INSENSITIVE);
    private static final Pattern SUBMIT = Pattern.compile(PREFIX
            + "(?:(?:为)?" + ORDER + "?(?:准备)?(?:提交完工|完工提交表单)|(?:上传完工照片并)?提交" + ORDER
            + "完工|上传完工照片并提交完工)(?:[，,]我需要上传完工照片和填写处理记录[，,]确认后提交)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PAUSE = Pattern.compile(PREFIX + "(?:暂停" + ORDER
            + "|" + ORDER + "暂停)(?:[，,](?:原因是|因为)?(?<reason>[^，,。！!？?]{1,120}))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RESUME = Pattern.compile(PREFIX + "(?:恢复" + ORDER
            + "|" + ORDER + "恢复处理)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CANCEL = Pattern.compile(PREFIX + "取消" + ORDER, Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSFER = Pattern.compile(PREFIX + "申请转单"
            + "(?:[，,](?<reason>[^，,。！!？?]{1,120}))?", Pattern.CASE_INSENSITIVE);
    private static final Pattern REJECT_TRANSFER = Pattern.compile(PREFIX + "驳回" + ORDER + "?转单申请",
            Pattern.CASE_INSENSITIVE);

    static ConciergeOperationCommand explicitPreview(String original, Long pageOrderId, String role) {
        String text = compact(original);
        // 整句匹配时仅打开待确认卡。评语细节、多个请求和其他自然表述仍交给工具模型。
        if ("OWNER".equals(role) && GOOD_REVIEW.matcher(text).matches()) {
            return evaluation(new PreviewArguments(null, 5, "对本次维修服务感到满意。"), original, pageOrderId);
        }
        // 就算命中快捷预览，仍走同一鉴权、状态复查与用户确认。
        return switch (role) {
            case "ADMIN" -> {
                if (ASSIGN.matcher(text).matches()) yield preview(Action.ASSIGN_ORDER, original, pageOrderId, null);
                if (REASSIGN.matcher(text).matches()) yield preview(Action.REASSIGN_ORDER, original, pageOrderId, null);
                yield REJECT_TRANSFER.matcher(text).matches()
                        ? preview(Action.REJECT_TRANSFER, original, pageOrderId, null) : null;
            }
            case "WORKER" -> {
                var pause = PAUSE.matcher(text);
                var transfer = TRANSFER.matcher(text);
                if (pause.matches()) yield preview(Action.PAUSE_ORDER, original, pageOrderId, pause.group("reason"));
                if (transfer.matches()) {
                    yield preview(Action.REQUEST_TRANSFER, original, pageOrderId, transfer.group("reason"));
                }
                if (RESUME.matcher(text).matches()) yield preview(Action.RESUME_ORDER, original, pageOrderId, null);
                yield SUBMIT.matcher(text).matches() ? preview(Action.SUBMIT_COMPLETION, original, pageOrderId, null) : null;
            }
            case "OWNER" -> CANCEL.matcher(text).matches() ? preview(Action.CANCEL_ORDER, original, pageOrderId, null) : null;
            default -> null;
        };
    }

    private static ConciergeOperationCommand preview(Action action, String original, Long pageOrderId, String reason) {
        return extended(new ExtensionArguments(action, null, null, null, null, null, null, null, null, reason,
                        null, null, null),
                original, pageOrderId);
    }

    private static String compact(String original) {
        return original.strip().replaceAll("\\s+", "").replaceAll("[。！!]+$", "");
    }

    static ConciergeOperationCommand explicit(String original, Long pageOrderId) {
        String compact = compact(original);
        // 整句只接受明确的单项指令。缺少目标时继续生成候选，后端仍要求用户点选。
        for (Action action : Action.values()) {
            if (action.command != null && action.command.matcher(compact).matches()) {
                var number = (action == Action.APPROVE_WORKER ? WORKER_CODE : ORDER_CODE).matcher(compact);
                String code = number.find() ? number.group(1).toUpperCase(Locale.ROOT) : null;
                return new ConciergeOperationCommand(action, code, action.order() ? pageOrderId : null);
            }
        }
        return null;
    }

    private static BizException unclear() {
        return BizException.of(ResultCode.PARAM_ERROR, "请明确指定一项办理动作，例如「确认这张工单完工」");
    }

    public enum Action {
        APPROVE_WORKER("ADMIN", "通过师傅审核", "(?:通过" + WORKER + "的?审核|审核通过" + WORKER + ")"),
        CONFIRM_COMPLETION("OWNER", "确认完工", "(?:确认" + ORDER + "?完工|确认完工" + ORDER + ")"),
        ACCEPT_ASSIGNMENT("WORKER", "接受派单", "(?:接受" + ORDER + "|接下" + ORDER + "|确认接单" + ORDER + "?|接单" + ORDER + "?)"),
        MARK_ARRIVAL("WORKER", "标记到场", "(?:我已(?:经)?到场[，,]?(?:请|帮我)?(?:标记到场" + ORDER
                + "?)?|标记" + ORDER + "?到场|到场签到" + ORDER + "?)"),
        GO_ONLINE("WORKER", "上线", "(?:切换为?|设为|切到)?上线"),
        GO_OFFLINE("WORKER", "下线", "(?:切换为?|设为|切到)?下线"),
        SUBMIT_EVALUATION("OWNER", "提交评价", null),
        BATCH_APPROVE_WORKERS("ADMIN", "批量通过师傅审核", null),
        PUBLISH_ANNOUNCEMENT("ADMIN", "发布公告", null),
        WITHDRAW_ANNOUNCEMENT("ADMIN", "下架公告", null),
        REPLY_FEEDBACK("ADMIN", "回复反馈", null),
        CREATE_REPAIR("OWNER", "提交报修", null),
        READ_NOTIFICATION("OWNER", "标记通知已读", null),
        READ_ALL_NOTIFICATIONS("ADMIN,OWNER,WORKER", "标记全部通知已读", null),
        PAUSE_ORDER("WORKER", "暂停工单", null),
        RESUME_ORDER("WORKER", "恢复工单", null),
        ASSIGN_ORDER("ADMIN", "派单", null),
        REASSIGN_ORDER("ADMIN", "改派或通过转单", null),
        REJECT_TRANSFER("ADMIN", "驳回转单", null),
        CANCEL_ORDER("OWNER", "取消工单", null),
        REQUEST_TRANSFER("WORKER", "申请转单", null),
        SUBMIT_COMPLETION("WORKER", "提交完工", null);

        final String role;
        final String label;
        final Pattern command;

        Action(String role, String label, String expression) {
            this.role = role;
            this.label = label;
            // 每个动作都有独立的肯定指令。模型选错动作时，这个匹配也不会通过。
            this.command = expression == null ? null : Pattern.compile(PREFIX + expression, Pattern.CASE_INSENSITIVE);
        }

        boolean self() {
            return this == GO_ONLINE || this == GO_OFFLINE;
        }

        boolean extended() {
            return switch (this) {
                case PUBLISH_ANNOUNCEMENT, WITHDRAW_ANNOUNCEMENT, CREATE_REPAIR, READ_NOTIFICATION,
                     READ_ALL_NOTIFICATIONS, REPLY_FEEDBACK, PAUSE_ORDER, RESUME_ORDER, ASSIGN_ORDER,
                     REASSIGN_ORDER, REJECT_TRANSFER,
                     CANCEL_ORDER, REQUEST_TRANSFER, SUBMIT_COMPLETION -> true;
                default -> false;
            };
        }

        boolean order() {
            return switch (this) {
                case CONFIRM_COMPLETION, ACCEPT_ASSIGNMENT, MARK_ARRIVAL, SUBMIT_EVALUATION, PAUSE_ORDER, RESUME_ORDER,
                     ASSIGN_ORDER, REASSIGN_ORDER, REJECT_TRANSFER, CANCEL_ORDER, REQUEST_TRANSFER, SUBMIT_COMPLETION -> true;
                default -> false;
            };
        }

        boolean allowedFor(String roleCode) {
            // 一个动作可由多个角色使用，权限仍以服务端登录角色为准。
            return java.util.Arrays.asList(role.split(",")).contains(roleCode);
        }
    }

}
