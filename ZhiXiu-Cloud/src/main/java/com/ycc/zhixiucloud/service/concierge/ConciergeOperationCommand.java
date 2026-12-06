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
        if (original.strip().matches("(?:请|帮我)?给(?:个|一个)?好评[。！!]?")) {
            score = 5;
            content = "对本次维修服务感到满意。";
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
                              String targetRole, String startAt, String endAt, String affectedArea, String reason) {}

    record PreviewArguments(String orderNo, Integer score, String content) {}

    private static final String PREFIX = "(?:请(?:你)?(?:帮我)?|帮我|麻烦你?|我要|我想)?";
    private static final String ORDER = "(?:(?:工单|订单|派单)?WO[0-9]{6,24}|这张(?:工单|订单|派单)|本单|该工单|当前工单|工单|订单|派单)";
    private static final String WORKER = "(?:工号[：:]?[A-Z0-9-]{2,50}(?:的?师傅)?|这位师傅|该师傅|师傅)";
    private static final Pattern MENTIONED_ORDER =
            Pattern.compile("(?<![A-Z0-9])WO[0-9]{6,24}(?![A-Z0-9])", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORDER_CODE = Pattern.compile("(WO[0-9]{6,24})", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORKER_CODE = Pattern.compile("工号[：:]?([A-Z0-9-]{2,50})", Pattern.CASE_INSENSITIVE);

    static ConciergeOperationCommand explicit(String original, Long pageOrderId) {
        String compact = original.strip().replaceAll("\\s+", "").replaceAll("[。！!]+$", "");
        // 整句只接受明确的单项指令。问句、否定句和包含多个动作的句子交给原有分流。
        for (Action action : Action.values()) {
            if (action.command != null && action.command.matcher(compact).matches()) {
                var number = (action == Action.APPROVE_WORKER ? WORKER_CODE : ORDER_CODE).matcher(compact);
                String code = number.find() ? number.group(1).toUpperCase(Locale.ROOT) : null;
                return new ConciergeOperationCommand(action, code, action.order() ? pageOrderId : null);
            }
        }
        return null;
    }

    static ConciergeOperationCommand verify(Arguments args, String original, Long pageOrderId) {
        var command = explicit(original, pageOrderId);
        if (command == null || command.action() != args.action()) throw unclear();
        String suggested = command.action() == Action.APPROVE_WORKER ? args.workerNo() : args.orderNo();
        String unexpected = command.action() == Action.APPROVE_WORKER ? args.orderNo() : args.workerNo();
        // 模型可以指出编号，最终编号取自原话。原话没带编号时由页面或用户点选工单。
        if (unexpected != null || suggested != null && !suggested.strip().equalsIgnoreCase(command.code())) throw unclear();
        return command;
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
        CREATE_REPAIR("OWNER", "提交报修", null),
        READ_NOTIFICATION("OWNER", "标记通知已读", null),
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
                     PAUSE_ORDER, RESUME_ORDER, ASSIGN_ORDER, REASSIGN_ORDER, REJECT_TRANSFER,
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
    }

    record Arguments(Action action, String orderNo, String workerNo) {}
}
