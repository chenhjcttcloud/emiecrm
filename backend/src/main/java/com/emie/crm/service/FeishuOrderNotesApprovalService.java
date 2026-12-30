package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Notes, historical Feishu edits and directly confirmed edits share a serialized journal.
 * Rows without a kind are notes. Shipment-bound product edits use the ERP workflow. */
@Service
public class FeishuOrderNotesApprovalService {
  private static final Logger LOG = LoggerFactory.getLogger(FeishuOrderNotesApprovalService.class);
  private static final Set<String> FIELDS = Set.of("reason", "note", "attachments", "requestId", "baseOrderEtag", "confirmed");
  private static final Set<String> EDIT_FIELDS = Set.of("reason", "items", "freight", "requestId", "baseOrderEtag", "confirmed");
  private static final List<String> TERMS = List.of("items", "freight", "freeAmount", "total");
  @Value("${CRM_JST_ENV:sandbox}") private String environment = "sandbox";
  private static final Set<String> ACTIVE = Set.of("QUEUED", "SUBMITTING", "UNKNOWN", "PENDING");
  private static final List<String> PUBLIC = List.of("id", "orderId", "status", "applicationStatus", "reason", "message",
      "instanceCode", "createdAt", "appliedAt", "requestedBy", "proposedNote", "originalApplicantName");
  private static final String REQUESTS = "SELECT payload FROM feishu_order_notes_approvals WHERE order_id=?";
  private static final String LATEST = REQUESTS + " ORDER BY seq DESC LIMIT 1";
  private static final String EDITS = REQUESTS + " AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.kind'))='ORDER_EDIT' ORDER BY seq DESC";
  private static final String NOTES = REQUESTS + " AND JSON_EXTRACT(payload,'$.kind') IS NULL ORDER BY seq DESC LIMIT 1";

  private static boolean edit(JsonNode record) {
    return record != null && "ORDER_EDIT".equals(record.path("kind").asText());
  }
  private final CrmRepository db;
  private final OrderEditorService editor;
  private final BusinessService business;
  private final AuthService auth;
  private final OrderScopeService scopes;
  private final FeishuApprovalClient client;
  private final FeishuChangeVerification verification;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;
  private final AsyncTaskExecutor executor;

  public FeishuOrderNotesApprovalService(CrmRepository db, OrderEditorService editor, BusinessService business,
      AuthService auth, OrderScopeService scopes, FeishuApprovalClient client, ObjectMapper mapper,
      PlatformTransactionManager manager, @Qualifier("applicationTaskExecutor") AsyncTaskExecutor executor) {
    this.db = db;
    this.editor = editor;
    this.business = business;
    this.auth = auth;
    this.scopes = scopes;
    this.client = client;
    this.verification = new FeishuChangeVerification(db, client, mapper);
    this.mapper = mapper;
    this.tx = new TransactionTemplate(manager);
    this.executor = executor;
  }

  static boolean pending(JsonNode record) {
    return record != null && (ACTIVE.contains(record.path("status").asText())
        || ("APPROVED".equals(record.path("status").asText())
            && Set.of("PENDING", "APPLY_BLOCKED").contains(record.path("applicationStatus").asText())));
  }

  /** Called by other change workflows while holding the state lock. */
  static void requireNoPending(CrmRepository db, String orderId) {
    requireNoPending(db, orderId, true);
  }

  static void requireNoPending(CrmRepository db, String orderId, boolean lock) {
    var rows = db.rows(LATEST + (lock ? " FOR UPDATE" : ""), orderId);
    if (rows.isEmpty()) return;
    var latest = db.parse(rows.getFirst().get("payload").toString());
    require(!pending(latest), edit(latest) ? "订单修改审批尚未结束，请先同步审批结果" : "备注和附件变更审批尚未结束，请先同步审批结果");
  }

  private ObjectNode read(String sql, Object... args) {
    var rows = db.rows(sql, args);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  public JsonNode get(String id, Actor actor) {
    actor.require("business.read");
    var state = db.state(false);
    var order = editor.requiredOrder(state, id, actor);
    var current = read(LATEST, id);
    var result = (ObjectNode) summary(order, state, edit(current) ? read(NOTES, id) : current, actor);
    if (edit(current) || (current != null && read(EDITS + " LIMIT 1", id) != null)) result.put("hasOrderEdits", true);
    if (edit(current) && pending(current))
      result.put("canSubmit", false).put("message", "订单修改审批尚未结束，请先同步审批结果");
    return result;
  }

  private ObjectNode editSummary(JsonNode record) {
    var result = OrderEditorService.project(record, PUBLIC);
    if (record.hasNonNull("source")) result.put("source", record.path("source").asText());
    if (record.hasNonNull("confirmedAs")) result.put("confirmedAs", record.path("confirmedAs").asText());
    result.put("requestedBy", record.path("requesterDisplayName").asText(record.path("requestedBy").asText()));
    for (String key : List.of("beforeOrder", "proposedOrder", "productNames"))
      result.set(key, record.path(key).deepCopy());
    return result;
  }

  public JsonNode getEdit(String id, Actor actor) {
    actor.require("business.read");
    var state = db.state(false);
    var order = editor.requiredOrder(state, id, actor);
    var history = db.array();
    for (var row : db.rows(EDITS, id)) history.add(editSummary(db.parse(row.get("payload").toString())));
    ObjectNode result = history.isEmpty() ? db.object().put("status", "NONE") : (ObjectNode) history.remove(0);
    result.set("history", history);
    result.put("environment", environment);
    var creator = OrderSubmitter.load(db, List.of(id)).get(id);
    OrderSubmitter.annotate(result, creator);
    result.put("canSubmit", false).put("canConfirm", false).put("signerName", FeishuChangeVerification.signerName(order));
    try {
      var context = editor.changeContext(order, false, true);
      requireOrderAccess(order, context.original(), actor);
      require(creator != null, "未找到可核实的建单记录，请联系管理员核对提交人");
      require(creator.canAct(actor), "仅原提交人或管理员可修改订单");
      require(!pending(read(LATEST, id)), "已有变更审批正在处理，请先在订单详情同步结果");
      result.put("canSubmit", true).put("canConfirm", true).put("baseOrderEtag", context.etag());
    } catch (ApiException blocked) {
      result.put("blockedReason", blocked.getMessage());
    }
    return result;
  }

  private JsonNode summary(JsonNode order, JsonNode state, ObjectNode current, Actor actor) {
    var summary = current == null ? db.object().put("status", "NONE") : OrderEditorService.project(current, PUBLIC);
    String orderId = order.path("id").asText();
    OrderSubmitter.annotate(summary, OrderSubmitter.load(db, List.of(orderId)).get(orderId));
    summary.put("canSubmit", false).put("signerName", FeishuChangeVerification.signerName(order));
    if (current != null) {
      summary.put("requestedBy", current.path("requesterDisplayName").asText(current.path("requestedBy").asText()));
      summary.put("attachmentCount", current.path("attachments").size());
      try {
        business.requireVisibleAttachments(current.path("attachments"), actor, state);
        summary.set("proposedAttachments", current.path("attachments").deepCopy());
      } catch (ApiException hidden) {
        // Images may have become restricted after submission.
      }
      if (pending(current)) return summary;
    }
    try {
      var context = editor.notesContext(order, false);
      summary.put("originalApplicantName", applicantName(context.original()));
      requireAccess(order, context.original(), actor);
      verification.requireConfirmation(order, actor, true);
      summary.put("canSubmit", true);
    } catch (ApiException blocked) {
      if (!summary.hasNonNull("message")) summary.put("message", blocked.getMessage());
    }
    return summary;
  }

  private String applicantName(JsonNode record) {
    var rows = db.rows("""
        SELECT COALESCE(NULLIF(p.display_name,''), i.user_name) AS applicant FROM feishu_identities i
        LEFT JOIN user_profiles p ON p.name=i.user_name WHERE i.app_id=? AND BINARY i.open_id=BINARY ?
        """, client.appId(), record.path("openId").asText());
    return rows.size() == 1 ? rows.getFirst().get("applicant").toString()
        : record.path("submittedBy").asText(record.path("requestedBy").asText());
  }

  private static void requireOrderAccess(JsonNode order, JsonNode original, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    TaxOrderAccess.requireVisible(order, actor);
    if (original.path("orderSnapshot").isObject()) TaxOrderAccess.requireVisible(original.path("orderSnapshot"), actor);
  }

  private void requireAccess(JsonNode order, JsonNode original, Actor actor) {
    requireOrderAccess(order, original, actor);
    require(client.ready(order.path("type").asText()), "该订单类型的飞书审批尚未配置完成");
  }

  private ObjectNode prior(Actor actor, String openId, String request, String hash) {
    var prior = read("SELECT payload FROM feishu_order_notes_approvals WHERE actor_name=? AND request_id=?", actor.name(), request);
    if (prior != null && !openId.equals(prior.path("openId").asText()))
      throw new ApiException(403, "变更发起人的飞书账号已变化，请核对原申请");
    if (prior != null && !hash.equals(prior.path("requestHash").asText()))
      throw new ApiException(409, "该请求编号已用于其他变更，请刷新后重试");
    return prior;
  }

  public JsonNode submit(String id, JsonNode input, Actor actor) {
    return submit(id, input, actor, false);
  }

  public JsonNode submitEdit(String id, JsonNode input, Actor actor) {
    return submit(id, input, actor, true);
  }

  private static void validateRequest(String id, JsonNode input, boolean edit) {
    require(BooleanNode.TRUE.equals(input.get("confirmed")), "请核对变更内容并由本人确认后提交");
    var fields = edit ? EDIT_FIELDS : FIELDS;
    require(input.isObject() && input.size() == fields.size(), "请提交完整的变更内容");
    input.fieldNames().forEachRemaining(key -> require(fields.contains(key),
        edit ? "订单修改申请只能修改商品明细和运费" : "变更申请只能修改备注和附件"));
    String request = input.path("requestId").asText();
    OrderEditorService.identity(id, request);
    String reason = input.path("reason").asText().strip();
    require(input.path("reason").isTextual() && !reason.isBlank() && reason.length() <= 200, "请填写变更原因（不超过200字）");
    if (!edit) {
      require(input.path("note").isTextual() && input.path("attachments").isArray(), "备注和附件格式无效");
      require(input.path("note").asText().length() <= 5000 && input.path("attachments").size() <= 10,
          "备注不能超过5000字，附件不能超过10张");
    }
  }

  private String operatorLabel(Actor actor) {
    var rows = db.rows("SELECT display_name FROM user_profiles WHERE BINARY name=BINARY ?", actor.name());
    if (!rows.isEmpty() && rows.getFirst().get("display_name") instanceof String label && !label.isBlank()) return label.strip();
    return actor.name();
  }

  /** The confirmation endpoint owns the preview. Recheck authority, version and credit task
   * under the state lock and commit terms, dispatch intent and audit in the same transaction. */
  public ObjectNode confirmEdit(String id, JsonNode input, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    validateRequest(id, input, true);
    String request = input.path("requestId").asText();
    String hash = OrderEditorService.token(db.object().put("orderId", id).set("request", input));
    return tx.execute(s -> {
      var state = db.state(true);
      var order = (ObjectNode) editor.requiredOrder(state, id, actor);
      var creator = OrderSubmitter.requireOperator(db, id, actor);
      boolean own = creator.isCreator(actor);
      var prior = read("SELECT payload FROM feishu_order_notes_approvals WHERE actor_name=? AND request_id=? FOR UPDATE",
          actor.name(), request);
      if (prior != null) {
        if (!edit(prior) || !"CONFIRMED".equals(prior.path("status").asText())
            || !hash.equals(prior.path("requestHash").asText()) || !"APPLIED".equals(prior.path("applicationStatus").asText()))
          throw new ApiException(409, "该请求编号已用于其他变更，请刷新后重试");
        return editSummary(prior);
      }
      requireNoPending(db, id);
      var context = editor.changeContext(order, true, true);
      requireOrderAccess(order, context.original(), actor);
      requireVersion(context, input);
      var record = db.object().put("id", "OEC-" + UUID.randomUUID()).put("orderId", id)
          .put("requestHash", hash).put("baseOrderEtag", context.etag()).put("reason", input.path("reason").asText().strip())
          .put("source", own ? "SUBMITTER_CONFIRMATION" : "ADMIN_CONFIRMATION")
          .put("confirmed", true).put("confirmedAs", creator.authority(actor))
          .put("requestedBy", actor.name()).put("requesterDisplayName", own ? creator.label() : operatorLabel(actor))
          .put("signerName", FeishuChangeVerification.signerName(order))
          .put("originalInstanceCode", context.original().path("instanceCode").asText())
          .put("status", "CONFIRMED").put("createdAt", CrmRepository.now());
      prepareEdit(record, order, state.path("products"), input, context.original());
      OrderChangeAudit.capture(db, actor, order, record, null, state.path("products"));
      applyTerms(order, state.path("products"), record);
      saveApplication(state, order, record);
      record.put("message", JushuitanCreditPushPolicy.optedIn(order)
          ? "订单修改已生效，已加入聚水潭推送队列" : "订单明细和应收已更新");
      require(db.jdbc().update("""
          INSERT INTO feishu_order_notes_approvals(id,order_id,actor_name,request_id,status,payload)
          VALUES(?,?,?,?,'CONFIRMED',?)
          """, record.path("id").asText(), id, actor.name(), request, db.encode(record)) == 1, "订单修改记录保存失败");
      db.audit(actor.name(), (own ? "提交人确认修改订单：" : "管理员确认修改订单：") + OrderNumbers.display(order),
          OrderChangeAudit.details(record, "CONFIRMED"));
      return editSummary(record);
    });
  }

  private ObjectNode prepareEdit(ObjectNode record, JsonNode order, JsonNode products, JsonNode input, JsonNode original) {
    require(!JushuitanCreditPushPolicy.optedIn(order)
        || environment.equals(original.path("creditPushEnvironment").asText()), "原审批与当前聚水潭环境不一致");
    var candidate = ApprovedOrderEdit.propose(mapper, order, products, input, environment);
    record.put("kind", "ORDER_EDIT").put("environment", environment);
    record.set("beforeOrder", OrderEditorService.project(order, TERMS));
    record.set("proposedOrder", OrderEditorService.project(candidate, TERMS));
    record.set("productNames", productNames(products, order, candidate));
    return candidate;
  }

  private JsonNode submit(String id, JsonNode input, Actor actor, boolean edit) {
    actor.require("business.read");
    actor.require("business.write");
    validateRequest(id, input, edit);
    String request = input.path("requestId").asText();
    String reason = input.path("reason").asText().strip();
    String hash = OrderEditorService.token(db.object().put("orderId", id).set("request", input));
    var before = db.state(false);
    var order = editor.requiredOrder(before, id, actor);
    var duplicate = prior(actor, verification.requireConfirmation(order, actor, true).openId(), request, hash);
    if (duplicate != null) return edit ? editSummary(duplicate) : summary(order, before, duplicate, actor);
    var initial = editor.changeContext(order, false, edit);
    requireAccess(order, initial.original(), actor);
    requireVersion(initial, input);
    String code = client.approvalCode(order.path("type").asText());
    var definition = client.definition(code);
    boolean queued = Boolean.TRUE.equals(tx.execute(s -> {
      var state = db.state(true);
      var locked = editor.requiredOrder(state, id, actor);
      var confirmation = verification.requireConfirmation(locked, actor, true);
      String openId = confirmation.openId();
      if (prior(actor, openId, request, hash) != null) return false;
      requireNoPending(db, id);
      var context = editor.changeContext(locked, true, edit);
      requireVersion(context, input);
      var original = context.original();
      requireAccess(locked, original, actor);
      var record = db.object().put("id", (edit ? "OEA-" : "ONA-") + UUID.randomUUID()).put("orderId", id)
          .put("requestHash", hash).put("baseOrderEtag", context.etag()).put("reason", reason)
          .put("confirmed", true).put("confirmedAs", confirmation.confirmedAs()).put("signerName", FeishuChangeVerification.signerName(locked))
          .put("requestedBy", actor.name()).put("openId", openId).put("uuid", UUID.randomUUID().toString())
          .put("approvalCode", code).put("originalInstanceCode", original.path("instanceCode").asText())
          .put("originalOpenId", original.path("openId").asText()).put("originalApplicantName", applicantName(original))
          .put("status", "QUEUED").put("applicationStatus", "PENDING").put("createdAt", CrmRepository.now());
      record.put("requesterDisplayName", applicantName(record));
      if (edit) {
        var products = state.path("products");
        var candidate = prepareEdit(record, locked, products, input, original);
        record.set("form", FeishuSalesApprovalForm.buildOrderEdit(mapper, definition, locked, candidate, products,
            reason, verification.ownerOpenId(locked, definition), false));
      } else {
        var images = input.path("attachments");
        business.requireVisibleAttachments(images, actor, state);
        business.receiptEvidence(images);
        require(!locked.path("note").asText("").equals(input.path("note").asText())
            || !(images.isEmpty() && locked.path("attachments").isEmpty() || images.equals(locked.path("attachments"))),
            "备注和附件没有变化，无需发起审批");
        record.put("previousNote", locked.path("note").asText("")).put("proposedNote", input.path("note").asText());
        record.set("previousAttachments", locked.path("attachments").deepCopy());
        record.set("attachments", images.deepCopy());
        record.set("form", form(locked, original, state.path("products"), definition, record));
      }
      OrderChangeAudit.capture(db, actor, locked, record, null, state.path("products"));
      record.set("formOptions", verification.formOptions(definition));
      db.jdbc().update("""
          INSERT INTO feishu_order_notes_approvals(id,order_id,actor_name,request_id,status,payload)
          VALUES(?,?,?,?,'QUEUED',?)
          """, record.path("id").asText(), id, actor.name(), request, db.encode(record));
      db.audit(actor.name(), (edit ? "发起订单修改审批：" : "发起订单备注和附件变更审批：") + OrderNumbers.display(locked), OrderChangeAudit.details(record, "REQUESTED"));
      return true;
    }));
    if (queued) dispatch(id);
    return edit ? getEdit(id, actor) : get(id, actor);
  }

  private ObjectNode productNames(JsonNode products, JsonNode before, JsonNode after) {
    var catalog = db.object();
    for (var order : List.of(before, after)) {
      for (var product : JushuitanCreditPushPolicy.products(order, products))
        catalog.set(product.path("id").asText(), OrderEditorService.project(product, List.of("name", "model", "jstSku")));
    }
    return catalog;
  }

  private static void requireVersion(OrderEditorService.NotesContext context, JsonNode request) {
    if (!context.etag().equals(request.path("baseOrderEtag").asText()))
      throw new ApiException(409, "订单或关联审批已变化，请刷新后重新核对");
  }

  private ArrayNode form(JsonNode order, JsonNode original, JsonNode products, JsonNode definition, ObjectNode record) {
    ObjectNode snapshot = order.deepCopy();
    // Templates for prepayments may have a collection voucher field. A CRM image is not
    // a new collection voucher. List the exact proposed files, reviewed in the CRM, instead.
    snapshot.remove("attachments");
    if (JushuitanDocumentService.isSettlement(order) && original.at("/orderSnapshot/settlement/sales").isArray())
      snapshot.withObject("settlement").set("sales", original.at("/orderSnapshot/settlement/sales").deepCopy());
    ObjectNode input = snapshot.path("approvalDraft").isObject() ? snapshot.path("approvalDraft").deepCopy() : db.object();
    if (PrepaymentPaymentDetails.hasDetails(snapshot)) input.set("paymentDetails", snapshot.path("paymentDetails").deepCopy());
    var form = FeishuSalesApprovalForm.build(mapper, definition, snapshot, products, input,
        verification.ownerOpenId(order, definition));
    String note = "CRM 订单备注和附件变更审批（仅修改 CRM 备注和附件，金额和实收不变，不重新发货）"
        + "\n订单编号：" + OrderNumbers.display(order) + "\n变更编号：" + record.path("id").asText()
        + "\n申请原因：" + record.path("reason").asText()
        + "\n原备注：" + record.path("previousNote").toString()
        + "\n拟改为：" + record.path("proposedNote").toString()
        + "\n原附件：" + describe(record.path("previousAttachments"))
        + "\n拟改为：" + describe(record.path("attachments"))
        + "\n附件原图请在 CRM 对应订单的备注和附件变更申请中核对。";
    require(note.length() <= 5000, "变更说明过长，请精简备注或附件名称");
    JsonNode widgets = definition.path("form");
    if (widgets.isTextual()) widgets = db.parse(widgets.asText());
    boolean found = false;
    for (var widget : widgets) if ("备注".equals(widget.path("name").asText().strip())) {
      for (var field : form) if (widget.path("id").equals(field.path("id"))) {
        ((ObjectNode) field).put("value", note);
        found = true;
      }
    }
    require(found, "飞书审批模板缺少备注字段，无法完整展示变更内容");
    return form;
  }

  private static String describe(JsonNode images) {
    if (images.isEmpty()) return "无";
    var names = new StringJoiner("、");
    for (var image : images) {
      String url = image.path("url").asText();
      String fingerprint = url.startsWith(AssetService.PREFIX) ? url.substring(AssetService.PREFIX.length(), Math.min(url.length(), AssetService.PREFIX.length() + 12)) : "";
      names.add(image.path("name").toString() + "（" + fingerprint + "）");
    }
    return names + "\n附件清单校验值：" + OrderEditorService.token(images);
  }

  private void auditDelivery(JsonNode record, String stage) {
    db.audit("系统", "订单变更审批提交状态：" + stage + " / " + record.path("orderId").asText(),
        OrderChangeAudit.details(record, stage));
  }

  private void persist(ObjectNode record) {
    require(db.jdbc().update("""
        UPDATE feishu_order_notes_approvals SET status=?,instance_code=?,payload=?,updated_at=CURRENT_TIMESTAMP(3)
        WHERE id=? AND order_id=?
        """, record.path("status").asText(), record.path("instanceCode").asText(null), db.encode(record),
        record.path("id").asText(), record.path("orderId").asText()) == 1, "变更审批已变化，请刷新后核对");
  }

  private ObjectNode validateFrozen(JsonNode state, ObjectNode record) {
    var actor = verification.requester(record.path("requestedBy").asText(), auth, scopes);
    var order = editor.requiredOrder(state, record.path("orderId").asText(), actor);
    var context = editor.changeContext(order, true, edit(record));
    requireVersion(context, record);
    var original = context.original();
    requireAccess(order, original, actor);
    String openId = verification.actorOpenId(actor);
    if (record.has("confirmed") || "QUEUED".equals(record.path("status").asText())) {
      require(BooleanNode.TRUE.equals(record.get("confirmed")), "请本人重新核对并确认变更");
      verification.verifyConfirmation(order, actor, record, true);
    } else {
      // Only reconcile a decision already sent under the previous authorization policy.
      require("APPROVED".equals(record.path("status").asText())
          && ("管理员".equals(actor.role()) || openId.equals(original.path("openId").asText())),
          "原申请发起人的权限已变化，未修改订单");
    }
    require(record.path("originalOpenId").asText().equals(original.path("openId").asText())
        && record.path("originalInstanceCode").equals(original.path("instanceCode"))
        && record.path("openId").asText().equals(openId)
        && record.path("approvalCode").asText().equals(client.approvalCode(order.path("type").asText())),
        "原订单审批、飞书账号或模板已变化，未修改订单");
    if (edit(record)) {
      var products = state.path("products");
      var candidate = ApprovedOrderEdit.propose(mapper, order, products, record.path("proposedOrder"), environment);
      require(environment.equals(record.path("environment").asText())
          && FeishuChangeVerification.sameFields(record.path("beforeOrder"), OrderEditorService.project(order, TERMS))
          && FeishuChangeVerification.sameFields(record.path("proposedOrder"), OrderEditorService.project(candidate, TERMS))
          && record.path("productNames").equals(productNames(products, order, candidate)), "商品或订单内容已变化");
    } else {
      business.requireVisibleAttachments(record.path("attachments"), actor, state);
      business.receiptEvidence(record.path("attachments"));
    }
    return (ObjectNode) order;
  }

  private void dispatch(String id) {
    try {
      executor.execute(() -> {
        try { sendQueued(id); }
        catch (RuntimeException error) { LOG.warn("Order notes approval dispatch deferred for {} ({})", id, error.getClass().getSimpleName()); }
      });
    } catch (TaskRejectedException rejected) {
      LOG.warn("Order notes approval queued for scheduler: {}", id);
    }
  }

  void sendQueued(String id) {
    var claimed = tx.execute(s -> {
      var state = db.state(true);
      var record = read(LATEST + " FOR UPDATE", id);
      if (record == null || !"QUEUED".equals(record.path("status").asText())) return null;
      try {
        validateFrozen(state, record);
      } catch (ApiException changed) {
        record.put("status", "STALE").put("applicationStatus", "STALE").put("message", changed.getMessage());
        persist(record);
        auditDelivery(record, "STALE");
        return null;
      }
      record.put("status", "SUBMITTING").put("leaseUntil", System.currentTimeMillis() + 120_000L);
      persist(record);
      return record;
    });
    if (claimed == null) return;
    String code;
    try {
      code = client.create(claimed.path("approvalCode").asText(), claimed.path("openId").asText(),
          claimed.path("uuid").asText(), (ArrayNode) claimed.path("form"));
      require(code != null && !code.isBlank(), "飞书未返回审批编号");
    } catch (FeishuApprovalClient.Rejected rejected) {
      finishCreate(claimed, "FAILED", "", rejected.getMessage());
      return;
    } catch (RuntimeException uncertain) {
      finishCreate(claimed, "UNKNOWN", "", "飞书提交结果待核对，请同步原申请，不会重复发起");
      return;
    }
    finishCreate(claimed, "PENDING", code, "");
  }

  private void finishCreate(ObjectNode claimed, String status, String code, String message) {
    tx.executeWithoutResult(s -> {
      var record = read(LATEST + " FOR UPDATE", claimed.path("orderId").asText());
      if (record == null || !record.path("id").equals(claimed.path("id"))
          || !"SUBMITTING".equals(record.path("status").asText())) return;
      record.remove("leaseUntil");
      record.put("status", status);
      if ("FAILED".equals(status)) record.put("applicationStatus", "NOT_APPLICABLE");
      if (!code.isBlank()) record.put("instanceCode", code);
      if (message != null && !message.isBlank()) record.put("message", message);
      persist(record);
      if ("FAILED".equals(status) || "UNKNOWN".equals(status)) auditDelivery(record,status);
    });
  }

  public JsonNode flow(String id, Actor actor) {
    actor.require("business.read");
    editor.requiredOrder(db.state(false), id, actor);
    return verification.flow(read(NOTES, id));
  }

  public JsonNode editFlow(String id, Actor actor) {
    actor.require("business.read");
    editor.requiredOrder(db.state(false), id, actor);
    return verification.flow(read(EDITS + " LIMIT 1", id));
  }

  public JsonNode syncEdit(String id, Actor actor) {
    actor.require("business.read");
    editor.requiredOrder(db.state(false), id, actor);
    synchronize(id, true);
    return getEdit(id, actor);
  }

  public JsonNode sync(String id, Actor actor) {
    actor.require("business.read");
    editor.requiredOrder(db.state(false), id, actor);
    synchronize(id, false);
    return get(id, actor);
  }

  private void synchronize(String id, Boolean editOnly) {
    var expected = read(LATEST, id);
    if (!pending(expected) || (editOnly != null && editOnly != edit(expected))) return;
    String status = expected.path("status").asText();
    if ("QUEUED".equals(status)) { sendQueued(id); return; }
    if ("SUBMITTING".equals(status) && expected.path("leaseUntil").asLong() > System.currentTimeMillis()) return;
    boolean recover = "UNKNOWN".equals(status) || "SUBMITTING".equals(status);
    JsonNode instance;
    try {
      instance = client.instance(expected.path(recover ? "uuid" : "instanceCode").asText());
    } catch (FeishuApprovalClient.NotFound missing) {
      if (!recover) throw missing;
      finishCreate(expected, "UNKNOWN", "", "飞书暂未返回该申请，请继续同步原审批");
      return;
    }
    verification.verifyInstance(expected, instance, recover);
    String decision = instance.path("status").asText();
    require(Set.of("PENDING", "APPROVED", "REJECTED", "CANCELED", "DELETED").contains(decision), "飞书返回未知审批状态，请稍后核对");
    tx.executeWithoutResult(s -> {
      // Serialize decisions with writes to the original order and with new proposals.
      JsonNode state = "APPROVED".equals(decision) ? db.state(true) : null;
      var record = read(LATEST + " FOR UPDATE", id);
      if (!pending(record) || !record.path("id").equals(expected.path("id"))
          || ("APPROVED".equals(record.path("status").asText()) && !"APPROVED".equals(decision))) return;
      verification.verifyInstance(record, instance, record.path("instanceCode").asText().isBlank());
      var oldStatus = record.path("status");
      var oldApplication = record.path("applicationStatus");
      record.put("status", decision).put("instanceCode", instance.path("instance_code").asText());
      record.remove(List.of("leaseUntil", "message"));
      if ("APPROVED".equals(decision)) {
        if (!verification.formMatches(record, instance.path("form")))
          record.put("applicationStatus", "APPLY_BLOCKED").put("message", "飞书返回的表单与原申请不一致，未修改订单，请核对后同步");
        else applyApproved(state, record);
      } else if (!"PENDING".equals(decision)) record.put("applicationStatus", "NOT_APPLICABLE");
      persist(record);
      if (!"PENDING".equals(decision) && (!oldStatus.equals(record.path("status"))
          || !oldApplication.equals(record.path("applicationStatus"))))
        db.audit("飞书审批", (edit(record) ? "订单修改审批结果：" : "订单备注和附件变更审批结果：") + decision + " / " + id, OrderChangeAudit.details(record, "DECISION"));
    });
  }

  private void applyApproved(JsonNode state, ObjectNode record) {
    ObjectNode order;
    try {
      order = validateFrozen(state, record);
    } catch (ApiException changed) {
      record.put("applicationStatus", "STALE").put("message", changed.getMessage() + "，原变更未应用，请重新核对");
      return;
    }
    if (edit(record)) {
      try {
        applyTerms(order, state.path("products"), record);
      } catch (ApiException changed) {
        record.put("applicationStatus", "STALE").put("message", changed.getMessage() + "，原变更未应用，请重新核对");
        return;
      }
    } else {
      if (!order.path("note").asText("").equals(record.path("proposedNote").asText()))
        order.put("note", record.path("proposedNote").asText());
      if (!order.path("attachments").isEmpty() || !record.path("attachments").isEmpty())
        order.set("attachments", record.path("attachments").deepCopy());
    }
    saveApplication(state, order, record);
  }

  private void applyTerms(ObjectNode order, JsonNode products, ObjectNode record) {
    var proposed = record.path("proposedOrder");
    for (String key : List.of("items", "freight", "total")) order.set(key, proposed.path(key).deepCopy());
    // The original row discounts remain in the original approval snapshot. New lines use net unit prices.
    if (order.at("/approvalDraft/discounts").isArray()) {
      var discounts = order.withObject("approvalDraft").putArray("discounts");
      order.path("items").forEach(ignored -> discounts.add(0));
    }
    UnsentOrderEdit.apply(db, order, products, record);
  }

  private void saveApplication(JsonNode state, ObjectNode order, ObjectNode record) {
    order.put("updated", LocalDateTime.now(ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    ((ObjectNode) state).put("revision", state.path("revision").asLong() + 1);
    db.state(state);
    record.put("applicationStatus", "APPLIED").put("appliedAt", CrmRepository.now());
  }

  @Scheduled(initialDelay = 30_000, fixedDelay = 60_000)
  public void pollPending() {
    for (var row : db.rows("""
        SELECT order_id FROM feishu_order_notes_approvals
        WHERE status IN ('QUEUED','SUBMITTING','UNKNOWN','PENDING')
           OR (status='APPROVED' AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.applicationStatus'))='APPLY_BLOCKED')
        ORDER BY updated_at LIMIT 50
        """)) {
      String id = row.get("order_id").toString();
      try { synchronize(id, null); }
      catch (RuntimeException error) { LOG.warn("Order notes approval sync deferred for {} ({})", id, error.getClass().getSimpleName()); }
    }
  }
}
