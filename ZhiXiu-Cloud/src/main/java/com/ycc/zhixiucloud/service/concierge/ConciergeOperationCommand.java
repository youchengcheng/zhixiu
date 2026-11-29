package com.ycc.zhixiucloud.service.concierge;

import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;

import java.util.Locale;
import java.util.regex.Pattern;

/** 按用户原话识别或复核明确的单项办理指令。 */
record ConciergeOperationCommand(Action action, String code, Long pageOrderId) {

    private static final String PREFIX = "(?:请(?:你)?(?:帮我)?|帮我|麻烦你?|我要|我想)?";
    private static final String ORDER = "(?:(?:工单|订单|派单)?WO[0-9]{6,24}|这张(?:工单|订单|派单)|本单|该工单|当前工单|工单|订单|派单)";
    private static final String WORKER = "(?:工号[：:]?[A-Z0-9-]{2,50}(?:的?师傅)?|这位师傅|该师傅|师傅)";
    private static final Pattern ORDER_CODE = Pattern.compile("(WO[0-9]{6,24})", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORKER_CODE = Pattern.compile("工号[：:]?([A-Z0-9-]{2,50})", Pattern.CASE_INSENSITIVE);

    static ConciergeOperationCommand explicit(String original, Long pageOrderId) {
        String compact = original.strip().replaceAll("\\s+", "").replaceAll("[。！!]+$", "");
        // 整句只接受明确的单项指令。问句、否定句和包含多个动作的句子交给原有分流。
        for (Action action : Action.values()) {
            if (action.command.matcher(compact).matches()) {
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
        GO_OFFLINE("WORKER", "下线", "(?:切换为?|设为|切到)?下线");

        final String role;
        final String label;
        final Pattern command;

        Action(String role, String label, String expression) {
            this.role = role;
            this.label = label;
            // 每个动作都有独立的肯定指令。模型选错动作时，这个匹配也不会通过。
            this.command = Pattern.compile(PREFIX + expression, Pattern.CASE_INSENSITIVE);
        }

        boolean self() {
            return this == GO_ONLINE || this == GO_OFFLINE;
        }

        boolean order() {
            return !self() && this != APPROVE_WORKER;
        }
    }

    record Arguments(Action action, String orderNo, String workerNo) {}
}
