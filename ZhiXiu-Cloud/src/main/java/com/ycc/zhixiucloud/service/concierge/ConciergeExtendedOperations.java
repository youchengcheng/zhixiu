package com.ycc.zhixiucloud.service.concierge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ycc.zhixiucloud.common.exception.BizException;
import com.ycc.zhixiucloud.common.result.ResultCode;
import com.ycc.zhixiucloud.entity.Announcement;
import com.ycc.zhixiucloud.entity.Feedback;
import com.ycc.zhixiucloud.entity.Notification;
import com.ycc.zhixiucloud.mapper.AnnouncementMapper;
import com.ycc.zhixiucloud.mapper.FeedbackMapper;
import com.ycc.zhixiucloud.mapper.NotificationMapper;
import com.ycc.zhixiucloud.request.AiDraftConfirmRequestVO;
import com.ycc.zhixiucloud.request.AiSessionCreateRequestVO;
import com.ycc.zhixiucloud.request.AnnouncementSaveRequestVO;
import com.ycc.zhixiucloud.request.ConciergeRequest.ConfirmOperation;
import com.ycc.zhixiucloud.request.FeedbackReplyRequestVO;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationReceipt;
import com.ycc.zhixiucloud.response.ConciergeResponse.OperationTarget;
import com.ycc.zhixiucloud.security.LoginUser;
import com.ycc.zhixiucloud.service.AiAssistantService;
import com.ycc.zhixiucloud.service.AnnouncementService;
import com.ycc.zhixiucloud.service.FeedbackService;
import com.ycc.zhixiucloud.service.NotificationInboxService;
import com.ycc.zhixiucloud.service.WorkOrderService;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationCommand.Action;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Operation;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.Receipt;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationStore.State;
import com.ycc.zhixiucloud.service.concierge.ConciergeOperationTargets.CandidatePage;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
class ConciergeExtendedOperations {
    private static final DateTimeFormatter NOTICE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final AnnouncementMapper announcements;
    private final AnnouncementService announcementService;
    private final FeedbackMapper feedbackRecords;
    private final FeedbackService feedbackService;
    private final NotificationMapper notifications;
    private final NotificationInboxService inbox;
    private final WorkOrderService orders;
    private final AiAssistantService assistant;
    private final ConciergeOperationStore store;
    private final ConciergeOperationTargets orderTargets;
    private final ConciergeOrderActions orderActions;
    private final TransactionTemplate transactions;
    private final Validator validator;
    private final ObjectMapper json;

    Operation begin(long session, long message, LoginUser actor, ConciergeOperationCommand command, String question) {
        var args = command.extension();
        var action = command.action();
        var preview = json.createObjectNode();
        // 预览标识绑定当前展示的数据。确认接口只处理已保存的目标和草稿。
        preview.put("reviewToken", UUID.randomUUID().toString());
        if (action == Action.CREATE_REPAIR) {
            var operation = transactions.execute(tx -> {
                var existing = store.findMessage(session, message, actor);
                if (existing != null) return existing;
                var request = new AiSessionCreateRequestVO();
                request.setTitle("管家报修草稿");
                preview.put("assistantSessionId", assistant.createSession(request).getSessionId().toString());
                preview.put("question", question);
                return store.begin(session, message, actor, action, null, State.READY, preview, null);
            });
            return prepareRepair(session, operation, actor);
        }

        Long target = null;
        switch (action) {
            case PUBLISH_ANNOUNCEMENT -> {
                preview.put("title", args.title()).put("body", args.body()).put("targetRole", args.targetRole())
                        .put("startAt", args.startAt()).put("endAt", args.endAt()).put("affectedArea", args.affectedArea());
                // 计划性停水、停电等公告需要具体时段和影响范围，缺项由预览表单追问。
                preview.put("requiresSchedule", args.startAt() != null || args.endAt() != null
                        || question.matches("(?s).*(停水|停电|停气|时段|明早|明晚|明天).*"));
                target = id(args.reference());
                if (target != null) {
                    var existing = announcement(target, 0, false);
                    // 带 ID 编辑已有草稿时，以当前业务记录补足用户未指定的字段。
                    if (args.title() == null) preview.put("title", existing.getTitle());
                    if (args.body() == null) preview.put("body", existing.getContent());
                    if (args.targetRole() == null) preview.put("targetRole", existing.getTargetRole());
                    preview.set("announcementSnapshot", snapshot(existing));
                }
            }
            case WITHDRAW_ANNOUNCEMENT, READ_NOTIFICATION, REPLY_FEEDBACK -> {
                target = id(args.reference());
                // 标题用于缩小候选范围，存在同名记录时仍由用户点选。
                if (args.title() != null) {
                    String title = args.title().strip();
                    preview.put("filter", title.substring(0, Math.min(title.length(), 200)));
                }
                if (action == Action.REPLY_FEEDBACK) {
                    // 模型只能带入文字候选，最终正文和状态仍由确认表单校验后提交。
                    if (args.reply() != null) preview.put("reply", args.reply());
                    if (args.feedbackStatus() != null) preview.put("feedbackStatus", args.feedbackStatus());
                }
            }
            case PAUSE_ORDER, RESUME_ORDER, ASSIGN_ORDER, REASSIGN_ORDER, REJECT_TRANSFER,
                    CANCEL_ORDER, REQUEST_TRANSFER, SUBMIT_COMPLETION -> {
                target = orderTargets.resolve(command, actor);
                if (args.reason() != null) preview.put("reason", args.reason());
                if ((action == Action.ASSIGN_ORDER || action == Action.REASSIGN_ORDER)
                        && args.workerName() != null && !args.workerName().isBlank()) {
                    // 模型只能给出姓名线索，真正的 workerId 必须来自随后重新读取的推荐候选。
                    preview.put("requestedWorker", args.workerName().strip());
                }
            }
            default -> throw invalid("不支持此办理动作");
        }
        if (action == Action.READ_ALL_NOTIFICATIONS) {
            preview.put("title", "全部通知");
            preview.put("unreadCount", inbox.unreadCount().count());
        }
        State state = action == Action.PUBLISH_ANNOUNCEMENT || action == Action.READ_ALL_NOTIFICATIONS
                ? State.AWAIT_CONFIRM : State.AWAIT_TARGET;
        var operation = store.begin(session, message, actor, action, state == State.AWAIT_CONFIRM ? target : null,
                state, preview, state == State.AWAIT_CONFIRM ? ConciergeOperationService.now().plusMinutes(15) : null);
        return target != null && state == State.AWAIT_TARGET ? select(session, operation.id(), actor, target) : operation;
    }

    Operation prepareRepair(long session, Operation operation, LoginUser actor) {
        if (operation.state() != State.READY) return operation;
        var pending = operation.preview();
        long assistantSession = id(pending.path("assistantSessionId").asText());
        // 保留原会话 ID 后再调用模型。重试能从同一维修助手会话恢复草稿。
        var draft = assistant.prepareConciergeDraft(assistantSession, pending.path("question").asText());
        return transactions.execute(tx -> {
            var current = store.require(session, operation.id(), actor, true);
            if (current.state() != State.READY) return current;
            var prepared = json.createObjectNode();
            prepared.put("assistantSessionId", Long.toString(assistantSession));
            prepared.put("draftId", draft.getDraftId().toString());
            prepared.put("reviewToken", pending.path("reviewToken").asText());
            prepared.set("form", json.valueToTree(draft.getForm()));
            return store.updatePreview(current, null, State.AWAIT_CONFIRM, prepared, draft.getExpiresAt());
        });
    }

    Operation select(long session, long id, LoginUser actor, Long selected) {
        return transactions.execute(tx -> {
            var operation = store.require(session, id, actor, true);
            if (operation.targetId() != null && !operation.targetId().equals(selected)) {
                throw BizException.of(ResultCode.CONFLICT, "这张办理单已绑定其他目标");
            }
            if (operation.state() != State.AWAIT_TARGET) return operation;
            ObjectNode preview = operation.preview().deepCopy();
            switch (operation.action()) {
                case WITHDRAW_ANNOUNCEMENT -> {
                    var entity = announcement(selected, 1, false);
                    preview.put("title", entity.getTitle());
                    preview.put("body", entity.getContent());
                    preview.put("targetRole", entity.getTargetRole());
                    preview.set("announcementSnapshot", snapshot(entity));
                }
                case READ_NOTIFICATION -> preview.put("title", requireNotification(selected, actor).getTitle());
                case REPLY_FEEDBACK -> {
                    Feedback feedback = requireFeedback(selected);
                    preview.put("title", feedback.getTitle()).put("body", feedback.getContent());
                }
                case PAUSE_ORDER, RESUME_ORDER, ASSIGN_ORDER, REASSIGN_ORDER, REJECT_TRANSFER, CANCEL_ORDER,
                        REQUEST_TRANSFER, SUBMIT_COMPLETION -> orderActions.fillPreview(operation.action(),
                            orderTargets.requireOrder(operation.action(), selected, actor), preview);
                default -> throw invalid("此办理单不支持点选目标");
            }
            return store.updatePreview(operation, selected, State.AWAIT_CONFIRM, preview,
                    ConciergeOperationService.now().plusMinutes(15));
        });
    }

    CandidatePage candidates(Operation operation, LoginUser actor, int page) {
        String filter = operation.preview().path("filter").asText("");
        if (operation.action() == Action.WITHDRAW_ANNOUNCEMENT) {
            var rows = announcements.selectPage(new Page<>(page, 8), Wrappers.<Announcement>lambdaQuery()
                    .eq(Announcement::getStatus, 1).like(!filter.isBlank(), Announcement::getTitle, filter)
                    .orderByDesc(Announcement::getPublishTime, Announcement::getId));
            return new CandidatePage(rows.getRecords().stream().map(a -> new OperationTarget(a.getId(), a.getTitle())).toList(),
                    page, rows.getPages() > page);
        }
        if (operation.action() == Action.READ_NOTIFICATION) {
            var rows = notifications.selectPage(new Page<>(page, 8), notificationScope(actor)
                    .eq(Notification::getIsRead, 0).like(!filter.isBlank(), Notification::getTitle, filter)
                    .orderByDesc(Notification::getId));
            return new CandidatePage(rows.getRecords().stream().map(a -> new OperationTarget(a.getId(), a.getTitle())).toList(),
                    page, rows.getPages() > page);
        }
        if (operation.action() == Action.REPLY_FEEDBACK) {
            // 只列出待处理和已回复的反馈，避免模型把已关闭记录重新打开。
            var rows = feedbackRecords.selectPage(new Page<>(page, 8), Wrappers.<Feedback>lambdaQuery()
                    .in(Feedback::getStatus, 0, 1).like(!filter.isBlank(), Feedback::getTitle, filter)
                    .orderByDesc(Feedback::getId));
            return new CandidatePage(rows.getRecords().stream()
                    .map(item -> new OperationTarget(item.getId(), item.getTitle())).toList(),
                    page, rows.getPages() > page);
        }
        return orderTargets.candidates(operation.action(), actor, page);
    }

    Operation confirm(long session, Operation current, LoginUser actor, ConfirmOperation request) {
        if (current.state() == State.COMPLETE) return current;
        if (current.action() == Action.CREATE_REPAIR) return confirmRepair(session, current, actor, request);
        if (current.action() == Action.SUBMIT_COMPLETION) {
            ConciergeOperationService.requireActivePreview(current);
            requireReviewToken(current, request);
            orderActions.validateImages(request.details());
        }
        return transactions.execute(tx -> {
            var operation = store.require(session, current.id(), actor, true);
            if (operation.state() == State.COMPLETE) return operation;
            ConciergeOperationService.requireActivePreview(operation);
            requireReviewToken(operation, request);
            return switch (operation.action()) {
                case PUBLISH_ANNOUNCEMENT, WITHDRAW_ANNOUNCEMENT -> confirmAnnouncement(operation, request.details());
                case READ_NOTIFICATION -> {
                    var notification = requireNotification(operation.targetId(), actor);
                    inbox.read(notification.getId());
                    yield complete(operation, "已标记为已读：" + notification.getTitle(), "/owner/notification");
                }
                case READ_ALL_NOTIFICATIONS -> {
                    inbox.readAll();
                    // 消息中心按角色挂在不同路由下。使用当前登录角色生成入口，
                    // 保证业主、师傅和管理员都能从回执回到自己的通知页面。
                    String notificationPath = "/" + actor.getRoleCode().toLowerCase(Locale.ROOT) + "/notification";
                    yield complete(operation, "已将本人全部未读通知标记为已读。", notificationPath);
                }
                case REPLY_FEEDBACK -> {
                    // 先按前端表单类型严格解码，再使用原请求对象的 Bean Validation。
                    FeedbackReplyForm form = read(request.details(), FeedbackReplyForm.class);
                    var reply = new FeedbackReplyRequestVO();
                    reply.setReply(form.reply());
                    reply.setStatus(form.status());
                    validate(reply);
                    // 真正写入仍调用现有反馈服务，保留其状态和事务规则。
                    feedbackService.reply(operation.targetId(), reply);
                    yield complete(operation, "已回复反馈：" + operation.preview().path("title").asText(), "/admin/feedback");
                }
                case PAUSE_ORDER, RESUME_ORDER -> {
                    boolean pause = operation.action() == Action.PAUSE_ORDER;
                    String reason = request.details() == null ? null : request.details().path("reason").asText(null);
                    if (pause && (reason == null || reason.isBlank() || reason.length() > 200)) {
                        throw invalid("请填写 1–200 字的暂停原因");
                    }
                    var order = orders.changePauseForConcierge(operation.targetId(), pause ? reason.strip() : null, pause);
                    yield store.complete(operation, order.getId(), ConciergeOperationService.orderReceipt(order,
                            pause ? "已暂停" : "已恢复处理", "/worker", false), true);
                }
                case ASSIGN_ORDER, REASSIGN_ORDER, REJECT_TRANSFER, CANCEL_ORDER, REQUEST_TRANSFER, SUBMIT_COMPLETION ->
                        store.complete(operation, operation.targetId(), orderActions.confirm(operation, actor, request.details()), true);
                default -> throw invalid("此动作不支持确认");
            };
        });
    }

    private Operation confirmRepair(long session, Operation operation, LoginUser actor, ConfirmOperation request) {
        if (operation.state() != State.AWAIT_CONFIRM) throw invalid("请先生成报修草稿");
        requireReviewToken(operation, request);
        var form = read(request.details(), RepairForm.class);
        var submit = new AiDraftConfirmRequestVO();
        submit.setDraftId(id(operation.preview().path("draftId").asText()));
        submit.setPropertyId(form.propertyId());
        submit.setCategoryId(form.categoryId());
        submit.setTitle(form.title());
        submit.setDescription(form.description());
        submit.setUrgency(form.urgency());
        submit.setContactPhone(form.contactPhone());
        submit.setExpectedVisitTime(form.expectedVisitTime());
        submit.setImages(form.images());
        submit.setFaultDuration(form.faultDuration());
        submit.setAffectScope(form.affectScope());
        submit.setSafetyFlag(form.safetyFlag());
        submit.setDeviceInfo(form.deviceInfo());
        validate(submit);
        // 原确认先恢复此前已创建的工单，再检查未提交草稿的有效期。保留原会话锁的事务边界。
        return assistant.confirmDraftForConcierge(id(operation.preview().path("assistantSessionId").asText()), submit, created -> {
            var locked = store.require(session, operation.id(), actor, true);
            if (locked.state() == State.COMPLETE) return locked;
            return store.complete(locked, created.getOrderId(), new Receipt(new OperationReceipt(created.getOrderNo(),
                    "报修已提交，工单 " + created.getOrderNo() + "。", "/owner/order/" + created.getOrderId()), null, null), false);
        });
    }

    private Operation confirmAnnouncement(Operation operation, JsonNode details) {
        Long target = operation.targetId();
        boolean publish = operation.action() == Action.PUBLISH_ANNOUNCEMENT;
        Announcement current = target == null ? null : announcement(target, publish ? 0 : 1, true);
        // 行锁内比较业务内容。阅读量变化不会导致已核对的预览失效。
        if (current != null && !snapshot(current).equals(operation.preview().path("announcementSnapshot"))) {
            throw BizException.of(ResultCode.CONFLICT, "公告已被修改，请重新核对后办理");
        }
        if (publish) {
            var form = read(details, AnnouncementForm.class);
            if (form.targetRole() == null || !Set.of("ALL", "OWNER", "WORKER").contains(form.targetRole())) {
                throw invalid("请选择公告投放角色");
            }
            String body = form.body();
            if (body == null || body.isBlank() || body.length() > 10000) throw invalid("请填写不超过 10000 字的公告正文");
            boolean timing = operation.preview().path("requiresSchedule").asBoolean() || form.startAt() != null || form.endAt() != null;
            if (timing) {
                var start = parseTime(form.startAt());
                var end = parseTime(form.endAt());
                if (!start.isBefore(end) || form.affectedArea() == null || form.affectedArea().isBlank()
                        || form.affectedArea().length() > 200) {
                    throw invalid("请核对开始时间、结束时间和影响范围");
                }
                body += "\n\n时间（北京时间）：" + NOTICE_TIME.format(start) + " 至 " + NOTICE_TIME.format(end)
                        + "\n\n影响范围：" + form.affectedArea().strip();
            }
            var save = new AnnouncementSaveRequestVO();
            save.setTitle(form.title());
            save.setContent(body);
            save.setTargetRole(form.targetRole());
            if (current != null) {
                save.setType(current.getType());
                save.setIsTop(current.getIsTop());
            }
            validate(save);
            if (target == null) target = announcementService.create(save);
            else announcementService.update(target, save);
        }
        announcementService.publish(target, publish ? 1 : 0);
        return store.complete(operation, target, new Receipt(new OperationReceipt("公告 " + target,
                "公告 " + target + (publish ? " 已发布。" : " 已下架。"), "/admin/announcement"), null, null), false);
    }

    private Operation complete(Operation operation, String text, String path) {
        return store.complete(operation, operation.targetId(), new Receipt(new OperationReceipt(
                operation.preview().path("title").asText(), text, path), null, null), false);
    }

    private Announcement announcement(Long id, int status, boolean lock) {
        var query = Wrappers.<Announcement>lambdaQuery().eq(Announcement::getId, id)
                .eq(Announcement::getStatus, status);
        if (lock) query.last("FOR UPDATE");
        var current = announcements.selectOne(query);
        if (current == null) throw BizException.of(ResultCode.CONFLICT, "公告不存在或发布状态已变化");
        return current;
    }

    private ObjectNode snapshot(Announcement announcement) {
        return json.createObjectNode().put("title", announcement.getTitle()).put("body", announcement.getContent())
                .put("targetRole", announcement.getTargetRole()).put("status", announcement.getStatus())
                .put("type", announcement.getType()).put("isTop", announcement.getIsTop());
    }

    private Notification requireNotification(Long id, LoginUser actor) {
        var current = notifications.selectOne(notificationScope(actor).eq(Notification::getId, id));
        if (current == null) throw BizException.of(ResultCode.NOT_FOUND, "通知不存在");
        return current;
    }

    private Feedback requireFeedback(Long id) {
        var current = id == null ? null : feedbackRecords.selectById(id);
        if (current == null) throw BizException.of(ResultCode.NOT_FOUND, "反馈不存在");
        return current;
    }

    private static LambdaQueryWrapper<Notification> notificationScope(LoginUser actor) {
        return Wrappers.<Notification>lambdaQuery().eq(Notification::getReceiverId, actor.getUserId())
                .eq(Notification::getReceiverType, actor.getRoleCode());
    }

    private static void requireReviewToken(Operation operation, ConfirmOperation form) {
        if (form.score() != null || form.content() != null
                || !operation.preview().path("reviewToken").asText().equals(form.reviewToken())) {
            throw BizException.of(ResultCode.CONFLICT, "办理预览已变化，请重新查看并确认");
        }
    }

    private static LocalDateTime parseTime(String value) {
        try {
            return LocalDateTime.parse(value);
        } catch (java.time.DateTimeException | NullPointerException e) {
            throw invalid("请填写具体的开始和结束日期时间");
        }
    }

    private static Long id(String value) {
        if (value == null) return null;
        try {
            long parsed = Long.parseLong(value);
            if (parsed > 0) return parsed;
        } catch (NumberFormatException ignored) {
            // 超出 Long 范围的 ID 按普通参数错误返回。
        }
        throw invalid("目标编号格式不正确");
    }

    private <T> T read(JsonNode data, Class<T> type) {
        if (data == null || !data.isObject()) throw invalid("请填写办理表单");
        try {
            return json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(data.traverse(json));
        } catch (IOException e) {
            throw invalid("办理表单格式不正确");
        }
    }

    private <T> void validate(T form) {
        var violations = validator.validate(form);
        if (!violations.isEmpty()) throw invalid(violations.iterator().next().getMessage());
    }

    private static BizException invalid(String message) {
        return BizException.of(ResultCode.PARAM_ERROR, message);
    }

    private record AnnouncementForm(String title, String body, String targetRole, String startAt, String endAt,
                                    String affectedArea) {}

    private record FeedbackReplyForm(String reply, Integer status) {}

    private record RepairForm(Long propertyId, Long categoryId, String title, String description, Integer urgency,
                              String contactPhone, String expectedVisitTime, String images, String faultDuration,
                              Integer affectScope, String safetyFlag, String deviceInfo) {}
}
