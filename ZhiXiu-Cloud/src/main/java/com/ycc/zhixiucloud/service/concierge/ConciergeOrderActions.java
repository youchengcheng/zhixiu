package com.ycc.zhixiucloud.service.concierge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.entity.WorkOrder;
import com.ycc.zhixiucloud.request.AssignOrderRequestVO;
import com.ycc.zhixiucloud.request.CancelOrderRequestVO;
import com.ycc.zhixiucloud.request.ReassignOrderRequestVO;
import com.ycc.zhixiucloud.request.SubmitOrderRequestVO;
import com.ycc.zhixiucloud.request.TransferOrderRequestVO;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.response.RecommendWorkerResponseVO;
import com.ycc.zhixiucloud.service.AssignService;
import com.ycc.zhixiucloud.service.FileService;
import com.ycc.zhixiucloud.service.WorkOrderService;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Operation;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Receipt;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
class ConciergeOrderActions {
    private final WorkOrderService orders;
    private final AssignService assignments;
    private final FileService files;
    private final ConciergeOperationTargets targets;
    private final ObjectMapper json;

    void fillPreview(Action action, WorkOrder order, ObjectNode preview) {
        preview.put("orderNo", order.getOrderNo());
        if (dispatch(action)) {
            // 推荐师傅来自原推荐服务。将可选 ID 与当前工单版本一并冻结。
            preview.put("orderVersion", order.getVersion());
            List<RecommendWorkerResponseVO> workers = assignments.recommendWorkers(order.getId());
            preview.set("workers", json.valueToTree(workers));
            preselectWorker(preview, workers);
        }
    }

    private static void preselectWorker(ObjectNode preview, List<RecommendWorkerResponseVO> workers) {
        String requested = preview.path("requestedWorker").asText("").strip();
        if (requested.isBlank()) return;
        // “审计师傅”中的“师傅”只是称呼，匹配时忽略它，姓名本身仍按推荐结果核对。
        String needle = requested.endsWith("师傅") ? requested.substring(0, requested.length() - 2).strip() : requested;
        List<RecommendWorkerResponseVO> matches = workers.stream()
                .filter(worker -> worker.getRealName() != null && (worker.getRealName().equals(needle)
                        || worker.getRealName().contains(needle) || needle.contains(worker.getRealName())))
                .toList();
        if (matches.size() == 1) {
            // 姓名唯一时才预选。重名人员仍要求用户从候选中点选，避免派给同名但不同工号的师傅。
            preview.put("workerId", matches.get(0).getWorkerId());
            return;
        }
        if (matches.size() > 1) preview.put("workerSelectionHint", "有重名师傅，请在确认卡中按匹配分和在手工单核对后选择");
    }

    void validateImages(JsonNode form) {
        var images = form == null ? null : form.get("finishImages");
        if (images == null || !images.isTextual() || images.asText().length() > 1000) {
            throw invalid("请上传完工照片");
        }
        String[] urls = images.asText().split(",", -1);
        if (urls.length < 1 || urls.length > 3) throw invalid("请上传 1–3 张完工照片");
        // 对象存储检查在业务事务外发起，照片失败时无需占用工单锁。
        for (String url : urls) files.requireOrderImage(url);
    }

    Receipt confirm(Operation operation, LoginUser actor, JsonNode form) {
        Action action = operation.action();
        // 办理单锁处理重复确认，工单锁处理其他窗口或业务页面的更新。
        WorkOrder order = targets.lockOrder(action, operation.targetId(), actor);
        String reason = form == null ? null : form.path("reason").asText(null);
        Long id = order.getId();
        String result;
        switch (action) {
            case ASSIGN_ORDER, REASSIGN_ORDER -> {
                assign(operation, order, form, checkedReason(reason, 200, false));
                result = action == Action.ASSIGN_ORDER ? "已派单" : "已改派";
            }
            case REJECT_TRANSFER -> {
                orders.rejectTransferForConcierge(id, checkedReason(reason, 200, true));
                result = "已驳回转单";
            }
            case CANCEL_ORDER -> {
                var request = new CancelOrderRequestVO();
                request.setCancelReason(checkedReason(reason, 200, false));
                orders.cancelByOwner(id, request);
                result = "已取消";
            }
            case REQUEST_TRANSFER -> {
                var request = new TransferOrderRequestVO();
                request.setTransferReason(checkedReason(reason, 200, true));
                orders.transfer(id, request);
                result = "已提交转单申请";
            }
            case SUBMIT_COMPLETION -> {
                var request = new SubmitOrderRequestVO();
                request.setProcessNote(checkedReason(reason, 1000, true));
                request.setFinishImages(form.path("finishImages").asText());
                orders.submit(id, request);
                result = "已提交完工，等待业主确认";
            }
            default -> throw invalid("此办理单不支持确认");
        }
        return ConciergeOperationService.orderReceipt(order, result, "/" + actor.getRoleCode().toLowerCase(java.util.Locale.ROOT), false);
    }

    private void assign(Operation operation, WorkOrder order, JsonNode form, String reason) {
        if (!operation.preview().path("orderVersion").asText().equals(String.valueOf(order.getVersion()))) {
            throw BizException.of(ResultCode.CONFLICT, "工单已变化，请重新生成派单预览");
        }
        String workerId = form == null ? "" : form.path("workerId").asText();
        boolean listed = false;
        for (JsonNode worker : operation.preview().path("workers")) {
            if (worker.path("workerId").asText().equals(workerId)) {
                listed = true;
                break;
            }
        }
        if (!listed || workerId.isBlank()) throw invalid("请选择本次预览中的推荐师傅");
        // 原派单服务再次校验师傅可派状态，并使用原分布式锁与工单状态机。
        if (operation.action() == Action.ASSIGN_ORDER) {
            var request = new AssignOrderRequestVO();
            request.setWorkerId(Long.valueOf(workerId));
            request.setRemark(reason);
            assignments.assign(order.getId(), request);
        } else {
            var request = new ReassignOrderRequestVO();
            request.setWorkerId(Long.valueOf(workerId));
            request.setRemark(reason);
            assignments.reassign(order.getId(), request);
        }
    }

    private static boolean dispatch(Action action) {
        return action == Action.ASSIGN_ORDER || action == Action.REASSIGN_ORDER;
    }

    private static String checkedReason(String reason, int max, boolean required) {
        String value = reason == null ? "" : reason.strip();
        if (value.length() > max || required && value.isEmpty()) {
            throw invalid("请填写不超过 " + max + " 字的办理说明");
        }
        return value.isEmpty() ? null : value;
    }

    private static BizException invalid(String text) {
        return BizException.of(ResultCode.PARAM_ERROR, text);
    }
}
