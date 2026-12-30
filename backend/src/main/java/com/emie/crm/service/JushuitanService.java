package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class JushuitanService {
  private final CrmRepository db;
  private final JushuitanClient client;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;
  private final boolean sandbox;
  @Value("${CRM_FEISHU_APP_ID:}") private String feishuAppId = "";
  @Value("${CRM_JST_CREDIT_ACCOUNTING_MODE:}") private String creditMode = "";
  private final WarehouseProductCatalog warehouseCatalog;

  public JushuitanService(CrmRepository db, JushuitanClient client, ObjectMapper mapper,
      org.springframework.transaction.PlatformTransactionManager manager,
      @Value("${CRM_JST_ENV:sandbox}") String env) {
    this.db = db; this.client = client; this.mapper = mapper;
    this.tx = new TransactionTemplate(manager);
    require(Set.of("sandbox", "production").contains(env), "聚水潭环境配置无效");
    sandbox = env.equals("sandbox");
    warehouseCatalog = new WarehouseProductCatalog(mapper, env, params -> data(client.query("/open/inventory/query", params)));
  }

  public Object config() { return Map.of("configured", client.configured(), "environment", sandbox ? "sandbox" : "production", "changesEnabled", client.changesEnabled(), "cancellationEnabled", client.cancellationEnabled(), "uploadsEnabled", client.uploadsEnabled(), "authorization", client.authorizationStatus()); }

  public List<JsonNode> list() {
    var records = shipmentRecords();
    JsonNode state = records.stream().anyMatch(r -> r.path("externalDifference").isObject()) ? db.state(false) : null;
    return records.stream().map(r -> publicRecord(r, state)).toList();
  }

  // Order list and export use compact projections of these freshly loaded
  // records. They do not need to rebuild full external-change proposals.
  List<JsonNode> orderListRecords() {
    var records = shipmentRecords();
    for (var record : records) {
      var approval = record.path("externalApproval");
      if (staleShipmentAuthorization(record, approval))
        ((ObjectNode) approval).put("applicationStatus", "STALE");
    }
    return records;
  }

  private static boolean staleShipmentAuthorization(JsonNode record, JsonNode approval) {
    return "SHIPMENT_ACTION".equals(approval.path("approvalMode").asText())
        && "AUTHORIZED".equals(approval.path("applicationStatus").asText())
        && !approval.path("baselineEditVersion").equals(record.path("editVersion"));
  }

  private List<JsonNode> shipmentRecords() {
    return db.rows("SELECT payload FROM jst_shipments ORDER BY updated_at DESC").stream()
        .map(r -> db.parse(r.get("payload").toString())).toList();
  }

  public List<JsonNode> list(Actor actor) {
    actor.require("business.read");
    var records = shipmentRecords();
    if (records.isEmpty()) return List.of();
    var state = db.state(false);
    if (actor.shopRestricted()) {
      var visible = TaxOrderAccess.visibleIds(state, actor);
      records = records.stream().filter(record -> visible.contains(record.path("orderId").asText())
          && JushuitanOrderAccess.shipmentAllowed(record, actor)).toList();
    }
    return applicants(records, state, actor);
  }

  // Display the real creator even when a different administrator has the same action rights.
  // The original Feishu applicant is displayed only for historical context.
  private List<JsonNode> applicants(List<JsonNode> records, JsonNode state, Actor actor) {
    if (records.isEmpty()) return List.of();
    var orders = new HashMap<String, JsonNode>();
    for (var order : state.path("orders"))
      if (!order.hasNonNull("deletedAt")) orders.put(order.path("id").asText(), order);
    var identities = FeishuChangeVerification.identities(db, feishuAppId);
    var submitters = OrderSubmitter.load(db, records.stream().map(row -> row.path("orderId").asText()).toList());
    var params = new ArrayList<Object>();
    params.add(feishuAppId);
    for (var record : records) params.add(record.path("orderId").asText());
    var sql = """
        SELECT a.order_id, p.display_name
        FROM feishu_order_approvals a
        LEFT JOIN feishu_identities i ON i.app_id=?
          AND BINARY i.open_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.openId'))
        LEFT JOIN user_profiles p ON p.name=i.user_name
        WHERE a.status='APPROVED' AND a.order_id IN (
        """ + String.join(",", Collections.nCopies(records.size(), "?")) + ")";
    var applicants = new HashMap<String, String>();
    for (var row : db.rows(sql, params.toArray()))
      applicants.put(row.get("order_id").toString(), Objects.toString(row.get("display_name"), ""));
    var results = new ArrayList<JsonNode>();
    for (var record : records) {
      var view = (ObjectNode) publicRecord(record, state);
      String id = record.path("orderId").asText();
      var order = orders.get(id);
      String name = order == null ? "" : FeishuChangeVerification.signerName(order);
      boolean eligible = order != null && applicants.containsKey(id)
          && actor.permissions().containsAll(Set.of("business.read", "business.write"))
          && "已批准".equals(order.path("status").asText()) && TaxOrderAccess.visible(order, actor)
          && JushuitanOrderAccess.shipmentAllowed(record, actor);
      var creator = submitters.get(id);
      boolean isCreator = creator != null && creator.isCreator(actor);
      boolean authorized = creator != null && creator.canAct(actor);
      var identity = identities.byAccount().get(actor.name());
      boolean bound = eligible && identity != null && identity.matches(actor.name());
      boolean canConfirm = bound && authorized;
      view.put("signerName", name).put("canSubmitForOrder", canConfirm)
          .put("canEditOrder", bound && (isCreator || FeishuChangeVerification.administrator(actor)));
      view.put("canEditSalesItems",eligible && authorized);
      boolean settlement = "AWAITING_FUNDS".equals(record.at("/amendment/status").asText());
      view.put("canContinueAmendment",eligible && record.at("/amendment/submitterConfirmed").booleanValue()
          && (settlement ? actor.permissions().containsAll(Set.of("payment.write","order.approve")) : authorized));
      OrderSubmitter.annotate(view, creator);
      if (view.path("externalDifference") instanceof ObjectNode diff) {
        boolean direct = JushuitanConfirmation.CONFIRM.equals(diff.path("approvalMode").asText());
        diff.put("signerName", name).put("isOrderSubmitter", isCreator).put("canSubmitForOrder",
            direct ? eligible && authorized : canConfirm && !JushuitanConfirmation.REVIEW.equals(diff.path("approvalMode").asText()));
        OrderSubmitter.annotate(diff, creator);
        if (!applicants.getOrDefault(id, "").isBlank()) diff.put("originalApplicantName", applicants.get(id));
      }
      if (view.path("externalApproval") instanceof ObjectNode summary) {
        var frozen = record.path("externalApproval");
        summary.put("canRetryOriginal", canConfirm && "FAILED".equals(frozen.path("status").asText())
            && frozen.path("confirmed").isBoolean() && frozen.path("confirmed").asBoolean()
            && actor.name().equals(frozen.path("requestedBy").asText())
            && identity.openId().equals(frozen.path("openId").asText()));
      }
      results.add(view);
    }
    return results;
  }

  private ObjectNode shipmentForActor(String orderId, Actor actor) {
    if (actor.shopRestricted()) JushuitanOrderAccess.requireOrder(db.state(false), orderId, actor);
    var record = load(orderId, false);
    JushuitanOrderAccess.requireShipment(record, actor);
    return record;
  }

  void requireShipmentAccess(String orderId, Actor actor) {
    if (actor.shopRestricted()) shipmentForActor(orderId, actor);
  }

  private JsonNode publicRecord(JsonNode node) {
    return publicRecord(node, null);
  }

  JsonNode editorRecord(JsonNode record, JsonNode state, Actor actor) {
    return record == null || !record.isObject() ? null : applicants(List.of(record), state, actor).getFirst();
  }

  private JsonNode publicRecord(JsonNode node, JsonNode state) {
    ObjectNode result = node.deepCopy();
    result.remove(List.of("snapshot", "busy", "startedAt"));
    if (node.path("externalApproval").isObject()) {
      var approval = node.path("externalApproval");
      var summary = approvalSummary(approval);
      if (staleShipmentAuthorization(node, approval))
        summary.put("applicationStatus", "STALE").put("applicationMessage", "发货进度已变化，须重新核对后提交审批");
      result.set("externalApproval", summary);
    }
    if (node.path("externalApprovalHistory").isArray()) {
      var history = result.putArray("externalApprovalHistory");
      node.path("externalApprovalHistory").forEach(value -> history.add(approvalSummary(value)));
    }
    if (state != null && !node.hasNonNull("externalApproval")
        && Set.of("INVALID", "IDENTITY").contains(node.at("/externalDifference/kind").asText())) {
      var difference = (ObjectNode) result.path("externalDifference");
      difference.put("creditApprovalEligible", false).put("approvalMode", JushuitanConfirmation.REVIEW)
          .put("creditApprovalMessage", difference.at("/blockedReasons/0").asText("请重新核对聚水潭订单明细"));
    } else if (JushuitanConfirmation.applies(node)) {
      // Polling and internal refreshes need only the observation. Interactive views supply the business state.
      if (state == null) return result;
      var difference = (ObjectNode) result.path("externalDifference");
      try {
        var order = ExternalCreditChange.order(state, node.path("orderId").asText());
        if (JushuitanConfirmation.excess(node, order).signum() > 0) difference.put("financeReview", true);
        var execution = JushuitanConfirmation.candidate(mapper, node, state, sandbox ? "sandbox" : "production");
        difference.set("effectiveOrder", execution);
        // Keep the original reasons in the observation, not in the actionable view.
        difference.put("status", "PENDING").putArray("blockedReasons");
        difference.put("creditApprovalEligible", true).put("approvalMode", JushuitanConfirmation.CONFIRM)
            .put("creditApprovalMessage", "原提交人或管理员确认后更新执行明细及应收，实收不变");
      } catch (ApiException blocked) {
        difference.put("status", "BLOCKED").putArray("blockedReasons").add(blocked.getMessage());
        difference.put("creditApprovalEligible", false).put("approvalMode", JushuitanConfirmation.REVIEW)
            .put("creditApprovalMessage", blocked.getMessage());
      }
    } else if (result.path("externalDifference").isObject() && (state != null || node.path("creditFulfillment").asBoolean())) {
      var difference = (ObjectNode) result.path("externalDifference");
      try {
        var proposal = ExternalCreditChange.proposal(mapper, node, state == null ? db.state(false) : state, sandbox ? "sandbox" : "production");
        difference.put("creditApprovalEligible", true).put("approvalMode", proposal.mode()).put("creditApprovalMessage", switch (proposal.mode()) {
          case "REMARK_ONLY" -> "通过后仅同步发货备注，保留原订单、出库和收款记录";
          case "REVIEW_ONLY" -> "通过后仍需核对仓库、售后和财务处理，不自动改商品、应收或实收";
          case "FULL_PAYMENT" -> "通过后须核对采纳，差额须按实际补收或退款流水登记";
          default -> "通过后更新当前执行与应收，实收不变";
        });
      } catch (ApiException blocked) {
        difference.put("creditApprovalEligible", false).put("creditApprovalMessage", blocked.getMessage());
      }
    }
    return result;
  }

  private ObjectNode approvalSummary(JsonNode approval) {
    var result = mapper.createObjectNode();
    for (String field : List.of("id", "orderId", "changeId", "fingerprint", "status", "applicationStatus", "instanceCode",
        "requestedBy", "reason", "approvalMode", "actionLabel", "createdAt", "updatedAt", "decidedAt", "appliedAt", "reviewedAt", "message", "applicationMessage"))
      if (approval.has(field)) result.set(field, approval.path(field).deepCopy());
    result.put("originalVersion", approval.path("id").asText());
    result.put("canRetryOriginal", false);
    if (CreditOrderEdit.requested(approval) || "AMEND".equals(approval.at("/action/kind").asText())) {
      var fields = List.of("items", "total", "freight", "freeAmount");
      result.set("beforeOrder", OrderEditorService.project(approval.path("beforeOrder"), fields));
      result.set("proposedOrder", OrderEditorService.project(approval.path("effectiveOrder"), fields));
    }
    return result;
  }

  ObjectNode externalApprovalRecord(String orderId, boolean lock) { return load(orderId, lock); }
  void storeExternalApproval(ObjectNode record) { store(record); }
  JsonNode externalApprovalPublic(ObjectNode record) { return publicRecord(record); }

  JsonNode shipmentResponse(JsonNode record, Actor actor) {
    // Only interactive responses carry per-user submission permissions.
    var stored = shipmentForActor(record.path("orderId").asText(), actor);
    require(stored != null, "订单已更新，请刷新");
    return applicants(List.of(stored), db.state(false), actor).getFirst();
  }

  /** Called only in the approval service's transaction after a fresh ERP read and verified native decision. */
  JsonNode applyApprovedExternalChange(String orderId, ObjectNode frozenApproval) {
    var state = (ObjectNode) db.state(true);
    var record = load(orderId, true);
    require(record != null, "聚水潭执行记录已不存在");
    var approval = record.path("externalApproval");
    require(approval.isObject() && approval.path("id").equals(frozenApproval.path("id"))
        && approval.path("uuid").equals(frozenApproval.path("uuid"))
        && "APPROVED".equals(approval.path("status").asText())
        && !approval.path("instanceCode").asText().isBlank() && approval.path("formVerified").asBoolean(),
        "须先核验本次飞书变更审批通过结果及冻结表单");
    if (Set.of("APPLIED", "REVIEWED", "AUTHORIZED").contains(approval.path("applicationStatus").asText())) return publicRecord(record, state);
    var difference = record.path("externalDifference");
    boolean orderEdit = CreditOrderEdit.requested(approval);
    if (!orderEdit) require(approval.path("changeId").equals(difference.path("id"))
        && approval.path("fingerprint").equals(difference.path("fingerprint")), "聚水潭已再次修改，原变更审批不能覆盖新内容");
    var order = requireOriginalUnchanged(orderId, state, approval);
    String environment = sandbox ? "sandbox" : "production";
    var proposal = orderEdit
        ? new ExternalCreditChange.Proposal(CreditOrderEdit.match(mapper, record, state, approval, environment), "EXECUTION")
        : ExternalCreditChange.proposal(mapper, record, state, environment);
    if (!orderEdit) require(proposal.mode().equals(approval.path("approvalMode").asText("EXECUTION")), "履约进度已变化，请重新核对变更审批");
    var effective = proposal.effective();
    String hash = ApprovedCreditExecution.executionHash(effective);
    require(hash.equals(ApprovedCreditExecution.executionHash(approval.path("effectiveOrder"))),
        "当前执行内容与飞书冻结审批不一致，请重新核对");
    String appliedAt = CrmRepository.now();
    var applied = (ObjectNode) approval;
    if ("REVIEW_ONLY".equals(proposal.mode()) || "FULL_PAYMENT".equals(proposal.mode())) {
      boolean review = "REVIEW_ONLY".equals(proposal.mode());
      String message = review ? "飞书审批已通过，待仓库、售后及财务跟进，原订单、应收与实收均未修改"
          : "飞书审批已通过，待核对采纳并按实际流水登记差额";
      applied.put("applicationStatus", review ? "REVIEWED" : "AUTHORIZED").put("reviewedAt", appliedAt)
          .put("applicationMessage", message).put("updatedAt", appliedAt);
      var summary = approvalSummary(applied);
      externalEvent(record, review ? "REVIEWED" : "AUTHORIZED", "飞书审批", difference, summary);
      event(record, message);
      store(record);
      return publicRecord(record, state);
    }
    applied.put("applicationStatus", "APPLIED").put("appliedAt", appliedAt).put("updatedAt", appliedAt);
    applied.remove("applicationMessage");
    var marker = approvalSummary(applied).put("source", "FEISHU_EXTERNAL_CHANGE").put("executionHash", hash);
    // The approval retains the CRM proposal ID. The receipt authority binds to the confirmed ERP observation.
    if (orderEdit) marker.put("changeId", difference.path("id").asText()).put("fingerprint", difference.path("fingerprint").asText());
    if ("REMARK_ONLY".equals(proposal.mode())) {
      ((ObjectNode) record.path("request")).put("remark", difference.at("/after/remark").asText());
      var confirmed = (ObjectNode) difference;
      confirmed.set("approval", marker);
      confirmed.put("confirmedAt", appliedAt).put("confirmedBy", applied.path("requestedBy").asText())
          .put("confirmationReason", applied.path("reason").asText());
      archiveExternal(record, confirmed, "CONFIRMED");
      record.remove("externalDifference");
      event(record, "飞书审批已通过，仅同步发货备注，原订单、出库及收款记录保持不变");
      store(record);
      return publicRecord(record, state);
    }
    require("EXECUTION".equals(proposal.mode()), "未知的变更审批类型");
    return commitCreditExecution(state, record, order, effective, marker, applied.path("requestedBy").asText(),
        applied.path("reason").asText());
  }

  private ObjectNode requireOriginalUnchanged(String orderId, JsonNode state, JsonNode approval) {
    var order = ExternalCreditChange.order(state, orderId);
    require(order.path("id").equals(approval.path("orderId")) && "已批准".equals(order.path("status").asText()),
        "原审批与当前订单不符");
    var original = (ObjectNode) order.deepCopy();
    require(approval.path("originalOrderSnapshot").isObject(), "原订单审批快照缺失");
    var frozen = (ObjectNode) approval.path("originalOrderSnapshot").deepCopy();
    original.remove("updated"); frozen.remove("updated");
    require(FeishuChangeVerification.sameFields(original, frozen) && FeishuChangeVerification.sameFields(order.path("paid"), approval.path("paidSnapshot")),
        "原订单或实际已收金额已变化，请重新核对后审批");
    var originalApprovals = db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", orderId);
    require(originalApprovals.size() == 1, "原订单飞书审批记录缺失");
    var originalApproval = db.parse(originalApprovals.getFirst().get("payload").toString());
    require("APPROVED".equals(originalApproval.path("status").asText())
        && order.path("id").equals(originalApproval.path("orderId"))
        && order.path("id").equals(approval.at("/originalApprovalSnapshot/orderId"))
        && !originalApproval.path("uuid").asText().isBlank()
        && !originalApproval.path("instanceCode").asText().isBlank()
        && !originalApproval.hasNonNull("nativeModificationPending") && !originalApproval.hasNonNull("cancelRequestedBy")
        && originalApproval.path("instanceCode").equals(approval.path("originalApprovalSnapshot").path("instanceCode"))
        && originalApproval.path("uuid").equals(approval.path("originalApprovalSnapshot").path("uuid")),
        "原订单审批已变化，不能采纳旧变更结果");
    FeishuOrderNotesApprovalService.requireNoPending(db, orderId);
    requireNoPendingReceipt(orderId);
    return order;
  }

  private ObjectNode authorized(ObjectNode record, JsonNode state, String mode) {
    var approval = record.path("externalApproval");
    require(mode.equals(approval.path("approvalMode").asText())
        && "APPROVED".equals(approval.path("status").asText()) && approval.path("formVerified").asBoolean()
        && "AUTHORIZED".equals(approval.path("applicationStatus").asText())
        && !approval.path("instanceCode").asText().isBlank() && !approval.path("id").asText().isBlank(),
        "请先发起飞书变更审批，审批通过后再处理");
    requireOriginalUnchanged(record.path("orderId").asText(), state, approval);
    return (ObjectNode) approval;
  }

  private void consumeAction(ObjectNode record, JsonNode state, JsonNode input, ObjectNode operation) {
    var approval = authorized(record, state, "SHIPMENT_ACTION");
    require(("AMEND".equals(input.path("kind").asText()) == operation.has("newSoId"))
        && approval.path("baselineEditVersion").equals(record.path("editVersion"))
        && FeishuChangeVerification.sameFields(approval.path("action"), input), "发货变更与已批准内容不一致，请重新核对");
    approval.put("applicationStatus", "APPLIED").put("appliedAt", CrmRepository.now())
        .put("updatedAt", CrmRepository.now()).put("applicationMessage", "已发起执行，请以发货详情中的实际结果为准");
    operation.set("approval", approvalSummary(approval));
  }

  void requireNoPendingReceipt(String orderId) {
    for (var row : db.rows("""
        SELECT payload FROM feishu_receipt_approvals
        WHERE status IN ('QUEUED','SUBMITTING','UNKNOWN','PENDING')
           OR (status='APPROVED' AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.booked')),'false')<>'true')
        """)) {
      var receipt = db.parse(row.get("payload").toString());
      for (var allocation : receipt.path("allocations"))
        require(!orderId.equals(allocation.path("orderId").asText()), "订单已有未完成收款审批，请先处理原收款申请");
    }
  }

  /** Canonical differences store decimals as text. Shipment status consumes numeric request quantities. */
  private static void updateExecutionRequest(ObjectNode record, JsonNode after) {
    var baseline = (ObjectNode) record.path("request").deepCopy();
    for (String key : List.of("pay_amount", "freight", "free_amount"))
      baseline.put(key, new java.math.BigDecimal(after.path(key).asText()));
    baseline.put("wms_co_id", after.path("wms_co_id").asLong());
    var items = baseline.putArray("items");
    for (var line : after.path("items")) {
      var item = (ObjectNode) line.deepCopy();
      for (String key : List.of("qty", "price", "amount"))
        item.put(key, new java.math.BigDecimal(line.path(key).asText()));
      items.add(item);
    }
    for (String key : JushuitanOrderDifference.TEXT) baseline.set(key, after.path(key).deepCopy());
    record.set("request", baseline);
  }

  /** Commit the ERP baseline, receipt authority and immutable journal in one transaction. */
  JsonNode commitCreditExecution(ObjectNode state, ObjectNode record, ObjectNode order, ObjectNode effective,
      ObjectNode marker, String operator, String reason) {
    String orderId = order.path("id").asText();
    String appliedAt = marker.path("appliedAt").asText();
    var difference = record.path("externalDifference");
    require(marker.path("changeId").equals(difference.path("id"))
        && marker.path("fingerprint").equals(difference.path("fingerprint")), "聚水潭变更版本已更新，请重新核对");
    var beforeExecution = record.path("effectiveOrder").isObject() ? record.path("effectiveOrder").deepCopy() : order.deepCopy();
    updateExecutionRequest(record, difference.path("after"));
    record.set("effectiveOrder", effective);
    record.set("executionApproval", marker.deepCopy());
    boolean direct = JushuitanConfirmation.confirmed(record);
    var confirmed = (ObjectNode) difference;
    if (direct) {
      confirmed.set("effectiveOrder", effective.deepCopy());
      if (record.path("externalApproval").isObject())
        record.withArray("externalApprovalHistory").add(record.remove("externalApproval"));
      record.put("status", JushuitanShipmentSummary.status(record.at("/lastExternalObservation/orders"),
          record.path("shipments"), record.at("/request/items")));
    }
    confirmed.set("approval", marker.deepCopy());
    confirmed.put("confirmedAt", appliedAt).put("confirmedBy", operator).put("confirmationReason", reason);
    archiveExternal(record, confirmed, "CONFIRMED");
    record.remove("externalDifference");
    require(ApprovedCreditExecution.trusted(record, order), "变更执行凭据未完整保存");
    state.put("revision", state.path("revision").asLong() + 1);
    order.put("updated", java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    db.state(state);
    boolean nativeEdit = NativeModificationSync.SOURCE.equals(marker.path("source").asText());
    event(record, direct ? "聚水潭变更已确认，已更新执行明细和应收，实收不变" : nativeEdit ? "飞书修改已通过，已自动核对并更新当前执行和应收，实收不变"
        : "飞书变更审批已通过，当前执行与应收已更新；实收保持不变");
    store(record);
    var detail = db.object().put("orderId",orderId).put("recordId",orderId);
    if (!direct && !nativeEdit && CreditOrderEdit.requested(record.path("externalApproval"))) {
      detail.setAll(OrderChangeAudit.details(record.path("externalApproval"), "CONFIRMED"));
    } else {
      var approval = record.path("externalApproval");
      if (!direct && !nativeEdit && approval.hasNonNull("approvalMode"))
        detail.setAll(OrderChangeAudit.details(approval,"CONFIRMED"));
      detail.put("stage","CONFIRMED").put("orderNumber",OrderNumbers.display(order)).put("reason",reason);
      if (direct) {
        detail.setAll(OrderChangeAudit.identity(db,order,marker.path("operatorRole").asText()));
        detail.put("operator",operator).put("requestedBy",operator).put("confirmedAs",marker.path("confirmedAs").asText());
      }
      OrderChangeAudit.execution(detail,order,beforeExecution,effective);
    }
    detail.put("type","ORDER_EXECUTION_CHANGE").put("source",marker.path("source").asText());
    detail.set("approval", OrderEditorService.project(marker,List.of("id","status","source","instanceCode","changeId","executionHash")));
    db.audit(direct ? operator : "飞书审批", (direct ? "确认聚水潭变更并更新应收：" : nativeEdit ? "飞书修改自动同步并更新应收：" : "账期订单变更审批通过并更新应收：") + OrderNumbers.display(order), detail);
    return publicRecord(record, state);
  }

  // Called only after checking visibility of the current CRM order. The caller projects display fields.
  JsonNode orderShipment(String id, Actor actor) {
    var record = load(id, false);
    return record != null && id.equals(record.path("orderId").asText())
        && JushuitanOrderAccess.shipmentAllowed(record, actor) ? record : null;
  }

  private ObjectNode load(String id, boolean lock) {
    var rows = db.rows("SELECT payload FROM jst_shipments WHERE order_id=?" + (lock ? " FOR UPDATE" : ""), id);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private void store(ObjectNode record) {
    var previous = load(record.path("orderId").asText(), false);
    if(previous!=null)for(String field:List.of("externalTimeline","externalChanges","externalApprovalHistory"))preserveExternalHistory(previous,record,field);
    if (previous == null || !editState(previous).equals(editState(record)))
      record.put("editVersion", UUID.randomUUID().toString());
    else record.put("editVersion", previous.path("editVersion").asText(previous.path("updatedAt").asText()));
    record.put("updatedAt", CrmRepository.now());
    var approval = record.path("externalApproval");
    if (previous != null && staleShipmentAuthorization(record, approval)
        && approval.path("id").equals(previous.at("/externalApproval/id"))
        && !staleShipmentAuthorization(previous, previous.path("externalApproval"))) {
      var stale = approval.<ObjectNode>deepCopy().put("applicationStatus","STALE");
      db.audit("系统","发货进度变化，原授权已失效：" + record.path("orderId").asText(), OrderChangeAudit.details(stale,"APPLICATION"));
    }
    OrderChangeAudit.shipmentTransitions(db, previous, record);
    var recordedEvents = new HashSet<String>();
    if(previous!=null)previous.path("externalTimeline").forEach(e->recordedEvents.add(e.path("id").asText()));
    for(var entry:record.path("externalTimeline"))if(!recordedEvents.contains(entry.path("id").asText())) {
      var detail = OrderChangeAudit.externalEvent(record,entry);
      db.audit(entry.path("operator").asText(),"聚水潭外部变更["+entry.path("type").asText()+"]："+record.path("orderId").asText()+" / "+entry.path("changeId").asText(), detail);
    }
    db.jdbc().update("UPDATE jst_shipments SET payload=?,updated_at=CURRENT_TIMESTAMP WHERE order_id=?", db.encode(record), record.path("orderId").asText());
  }

  private void preserveExternalHistory(JsonNode previous,ObjectNode record,String field) {
    if(!previous.path(field).isArray())return;
    var merged=(ArrayNode)previous.path(field).deepCopy();var known=new HashMap<String,JsonNode>();
    for(var entry:merged)known.put(entry.path("id").asText(),entry);
    for(var entry:record.path(field)){
      String id=entry.path("id").asText();require(!id.isBlank(),"变更日志缺少记录编号");
      if(known.containsKey(id))require(known.get(id).equals(entry),"已保存的变更日志不能修改");
      else {merged.add(entry.deepCopy());known.put(id,entry);}
    }
    record.set(field,merged);
  }

  private ObjectNode editState(JsonNode record) {
    var value = mapper.createObjectNode();
    for (String key : List.of("soId", "oId", "status", "creditFulfillment", "accountingMode", "request", "effectiveOrder", "change", "amendment", "externalDifference"))
      value.set(key, record.path(key));
    value.put("oId", record.path("oId").asLong());
    return value;
  }

  private void event(ObjectNode record, String message) {
    ArrayNode log = record.withArray("events");
    log.addObject().put("time", CrmRepository.now()).put("message", message);
    while (log.size() > 50) log.remove(0);
  }

  private JsonNode data(JsonNode response) {
    require(response.path("code").asInt(-1) == 0, "聚水潭接口未成功（代码 " + response.path("code").asText() + "），请检查接口权限及数据");
    return response.path("data");
  }

  public Object shops() {
    return shops(true);
  }

  public ArrayNode shops(boolean uploadOnly, Actor actor) {
    var rows = shops(uploadOnly);
    if (!actor.shopRestricted()) return rows;
    var result = mapper.createArrayNode();
    String environment = sandbox ? "sandbox" : "production";
    for (var row : rows) if (actor.scope().allows(environment, row.path("id").asText())) result.add(row);
    return result;
  }

  public java.util.List<Long> preapprovalShops(JsonNode visible) {
    return client.preapprovalShops(visible);
  }

  public ArrayNode shops(boolean uploadOnly) {
    ArrayNode shops = mapper.createArrayNode();
    for (int page = 1; page <= 100; page++) {
      JsonNode result = data(client.query("/open/shops/query", Map.of("page_index", page, "page_size", 100)));
      for (var shop : result.path("datas")) {
        String id = JushuitanDocumentService.shopIdentifier(shop.path("shop_id"));
        if (id.isEmpty() || (uploadOnly && "0".equals(id))) continue;
        if (!uploadOnly || Set.of("商家自有商城", "线下店铺", "B2B").contains(shop.path("shop_site").asText()))
          shops.addObject().put("id", Long.parseLong(id)).put("name", shop.path("shop_name").asText());
      }
      if (!result.path("has_next").asBoolean()) return shops;
    }
    throw new ApiException("店铺数量过多，请联系管理员配置");
  }

  public JsonNode warehouses() {
    var result = mapper.createArrayNode();
    for (var row : activeWarehouses()) {
      result.addObject().put("id", row.path("wms_co_id").asLong()).put("name", row.path("name").asText())
          .put("main", row.path("is_main").asBoolean());
    }
    return result;
  }

  private List<JsonNode> activeWarehouses() {
    var result = new ArrayList<JsonNode>();
    for (int page = 1; page <= 100; page++) {
      var response = data(client.query("/open/wms/partner/query", Map.of("page_index", page, "page_size", 100)));
      require(response.path("datas").isArray(), "仓库接口返回格式异常");
      for (var row : response.path("datas")) {
        if (row.hasNonNull("status") && !row.path("status").asText().equals("生效")) continue;
        if (row.path("wms_co_id").asLong() > 0) result.add(row);
      }
      if (!response.path("has_next").asBoolean()) return result;
    }
    throw new ApiException("仓库列表过多，请联系管理员");
  }

  public ArrayNode logisticsCatalog(long warehouseId) {
    require(warehouseId > 0, "请先选择有效的发货仓库");
    var warehouses = activeWarehouses();
    var warehouse = requireWarehouse(warehouses, warehouseId);
    var names = logisticsNames(warehouseId);
    ArrayNode companies = mapper.createArrayNode();
    if (names.isEmpty()) return companies;
    var mainNames = mainLogisticsNames(warehouses, warehouse);
    names.forEach((code, name) -> {
      var company = companies.addObject().put("code", code).put("name", name);
      String label = mainNames.get(code);
      if (label != null && !label.equals(name)) company.put("displayName", label);
    });
    return companies;
  }

  // The main warehouse supplies labels only. Its catalog never authorizes a shipment.
  private Map<String, String> mainLogisticsNames(List<JsonNode> warehouses, JsonNode selected) {
    String companyId = selected.path("co_id").asText("");
    if (selected.path("is_main").asBoolean() || !companyId.matches("[1-9][0-9]*")) return Map.of();
    long mainId = 0;
    for (var row : warehouses) {
      if (!row.path("is_main").asBoolean() || !companyId.equals(row.path("co_id").asText())) continue;
      long id = row.path("wms_co_id").asLong();
      if (mainId != 0 && mainId != id) return Map.of();
      mainId = id;
    }
    if (mainId == 0 || mainId == selected.path("wms_co_id").asLong()) return Map.of();
    try {
      return logisticsNames(mainId);
    } catch (ApiException unavailable) {
      // Keep the validated branch directory usable if the optional main lookup fails.
      return Map.of();
    }
  }

  private Map<String, String> logisticsNames(long warehouseId) {
    var names = new LinkedHashMap<String, String>();
    for (int page = 1; page <= 100; page++) {
      var result = data(client.query("/open/logisticscompany/query", Map.of("wms_co_id", warehouseId, "page_index", page, "page_size", 50)));
      require(result.path("datas").isArray() && result.path("has_next").isBoolean(), "物流公司接口返回格式异常，请稍后重试或由仓库安排物流");
      for (var row : result.path("datas")) {
        require(row.path("lc_id").isTextual() && row.path("lc_name").isTextual(), "物流公司目录缺少有效编码或名称");
        String code = JushuitanLogistics.text(row.path("lc_id"), 100, "物流公司编码");
        String name = JushuitanLogistics.text(row.path("lc_name"), 191, "物流公司名称");
        require(!code.isBlank() && !name.isBlank(), "物流公司目录缺少有效编码或名称");
        String previous = names.putIfAbsent(code, name);
        require(previous == null || previous.equals(name), "物流公司目录出现同编码不同名称，请在聚水潭核对配置");
      }
      if (!result.path("has_next").booleanValue()) return names;
    }
    throw new ApiException("物流公司目录分页未完成，请稍后重试或由仓库安排物流");
  }

  void requireLogistics(ObjectNode request) {
    if (!request.has("lc_id") && !request.has("logistics_company")) return;
    require(request.path("lc_id").isTextual() && request.path("logistics_company").isTextual(), "请完整选择有效的物流公司");
    String code = JushuitanLogistics.text(request.path("lc_id"), 100, "物流公司编码");
    String name = JushuitanLogistics.text(request.path("logistics_company"), 191, "物流公司名称");
    require(!code.isEmpty() && !name.isEmpty(), "请完整选择有效的物流公司");
    var warehouse = request.path("wms_co_id");
    require(warehouse.isIntegralNumber() && warehouse.canConvertToLong() && warehouse.asLong() > 0, "请选择有效的发货仓库");
    requireWarehouse(warehouse.longValue());
    require(name.equals(logisticsNames(warehouse.longValue()).get(code)),
        "所选物流公司在该仓库未配置或名称已变化，请核对聚水潭目录后重新提交");
  }

  public JsonNode warehouseProducts(long warehouseId) {
    require(warehouseId > 0, "请先选择有效的发货仓库");
    var warehouse = requireWarehouse(warehouseId);
    return mapper.createObjectNode().put("warehouseId", Long.toString(warehouseId))
        .put("warehouseName", warehouse.path("name").asText())
        .set("items", warehouseCatalog.read(warehouseId, db.products()));
  }

  public JsonNode inventory(String sku, long warehouseId) {
    require(!sku.isBlank() && sku.length() <= 40 && !sku.contains(","), "SKU编码无效");
    require(warehouseId > 0, "请先手工选择发货仓库");
    requireWarehouse(warehouseId);
    return inventoryAt(sku, warehouseId);
  }

  private JsonNode requireWarehouse(long id) {
    return requireWarehouse(activeWarehouses(), id);
  }

  private JsonNode requireWarehouse(List<JsonNode> warehouses, long id) {
    for (var row : warehouses) if (row.path("wms_co_id").asLong() == id) return row;
    throw new ApiException("所选仓库不存在或未生效，请刷新仓库列表");
  }

  private JsonNode inventoryAt(String sku, long warehouseId) {
    var rows = data(client.query("/open/inventory/query", Map.of("sku_ids", sku, "wms_co_id", warehouseId,
        "has_lock_qty", true, "page_index", 1, "page_size", 100))).path("inventorys");
    require(rows.isArray(), "仓库库存查询结果无效，请重新查询");
    for (var row : rows)
      require(!row.has("wms_co_id") || Long.toString(warehouseId).equals(row.path("wms_co_id").asText()),
          "库存记录与所选仓库不符，请重新查询");
    return rows;
  }

  /** Fetch every page before updating. Search import never disables unrelated SKUs. */
  public JsonNode syncProducts(Actor actor, JsonNode input) {
    actor.require("business.write");
    String keyword = input.path("keyword").asText("").trim();
    String mode = input.path("mode").asText("sku");
    require(keyword.length() <= 100 && Set.of("sku", "name").contains(mode), "商品查询条件无效");
    var remote = mapper.createArrayNode();
    var scope = new HashSet<String>();
    var queries = new ArrayList<Map<String, Object>>();
    if (!keyword.isBlank()) {
      if (mode.equals("sku")) {
        require(keyword.length() <= 40 && !keyword.contains(","), "请填写一个有效聚水潭SKU");
        scope.add(keyword);
      }
      queries.add(Map.of(mode.equals("sku") ? "sku_ids" : "name", keyword));
    } else {
      for (var product : db.products())
        if (product.path("source").asText().equals("jushuitan")
            && product.path("jstEnvironment").asText().equals(sandbox ? "sandbox" : "production"))
          scope.add(product.path("jstSku").asText());
      require(!scope.isEmpty(), "请先输入聚水潭SKU或商品名称查询并同步");
      var skus = new ArrayList<>(scope);
      for (int i = 0; i < skus.size(); i += 20)
        queries.add(Map.of("sku_ids", String.join(",", skus.subList(i, Math.min(i + 20, skus.size())))));
    }
    for (var filter : queries) {
      boolean complete = false;
      for (int page = 1; page <= 1000; page++) {
        var params = new HashMap<String, Object>(filter);
        params.put("page_index", page); params.put("page_size", 100);
        var response = data(client.query("/open/sku/query", params));
        require(response.path("datas").isArray(), "商品接口返回格式异常，保留原商品目录");
        remote.addAll((ArrayNode) response.path("datas"));
        if (!response.path("has_next").asBoolean()) { complete = true; break; }
      }
      require(complete, "商品查询超出同步上限，保留原商品目录");
    }
    for (var row : remote) scope.add(row.path("sku_id").asText());
    return tx.execute(status -> {
      var current = db.state(true);
      require(current != null && current.isObject(), "请先初始化CRM业务数据");
      ObjectNode state = current.deepCopy();
      state.set("products", JushuitanCatalog.merge(mapper, state.path("products"), remote, sandbox ? "sandbox" : "production", scope));
      state.put("productSource", "jushuitan").put("productsSyncedAt", CrmRepository.now());
      state.put("revision", state.path("revision").asLong() + 1);
      db.state(state); db.audit(actor.name(), "从聚水潭查询同步商品：" + remote.size() + "项");
      return TaxOrderAccess.visibleState(state, actor);
    });
  }

  private void validateSkus(ObjectNode request) {
    requireWarehouse(request.path("wms_co_id").asLong());
    requireLogistics(request);
    // A stock row alone is insufficient: deleted products may still have historical stock.
    for (var item : request.path("items")) {
      String sku = item.path("sku_id").asText();
      var info = data(client.query("/open/sku/query", Map.of("sku_ids", sku, "page_index", 1, "page_size", 100)));
      JsonNode match = null;
      for (var product : info.path("datas"))
        if (product.path("sku_id").asText().equals(sku) && product.path("enabled").asInt() == 1) match = product;
      require(match != null && !match.path("i_id").asText().isBlank(), "SKU " + sku + " 不存在、未启用或缺少款式编码");
      ((ObjectNode) item).put("i_id", match.path("i_id").asText()).put("shop_i_id", match.path("i_id").asText());
      ((ObjectNode) item).put("name", match.path("name").asText());
      // Stock remains a remote snapshot; CRM never deducts or adjusts it locally.
      boolean found = false;
      for (var stock : inventoryAt(sku, request.path("wms_co_id").asLong()))
        if (stock.path("sku_id").asText().equals(sku)) found = true;
      require(found, "SKU " + sku + " 在所选仓库暂无库存记录，请检查聚水潭库存");
    }
    requireUploadShop(request.path("shop_id").asLong());
  }

  // Draft ownership alone does not qualify a shop for a new ERP upload.
  void checkPlannedUploadShop(String shopId) {
    if (client.configured() && client.uploadsEnabled()) requireUploadShop(Long.parseLong(shopId));
  }

  private void requireUploadShop(long shopId) {
    boolean validShop = false;
    for (var shop : data(client.query("/open/shops/query", Map.of("shop_ids", List.of(shopId), "page_index", 1, "page_size", 10))).path("datas"))
      if (shop.path("shop_id").asLong() == shopId
          && Set.of("商家自有商城", "线下店铺", "B2B").contains(shop.path("shop_site").asText())) validShop = true;
    require(validShop, "店铺不存在或不支持订单上传");
  }

  /** Shared read-only preflight; the credit outbox owns its separate payment mapping and lease. */
  public void validateCreditRequest(ObjectNode request) { validateSkus(request); }

  public synchronized JsonNode submit(String orderId, JsonNode input, Actor actor) {
    actor.require("business.write"); actor.require("order.approve");
    require(client.configured(), "尚未配置聚水潭云端服务");
    require(client.uploadsEnabled(), "当前为只读连接，订单推送尚未启用");
    ObjectNode record = tx.execute(s -> {
      var state = db.state(true); // Serializes with CRM edits and other submissions.
      JsonNode order = null;
      for (var candidate : state.path("orders")) if (candidate.path("id").asText().equals(orderId)) order = candidate;
      require(order != null, "订单不存在");
      TaxOrderAccess.requireVisible(order, actor);
      if (actor.shopRestricted() && input.has("shopId"))
        actor.scope().requireShop(JushuitanDocumentService.shopIdentifier(input.path("shopId")));
      LegacyHistoryPolicy.requireShipmentReady(db, order);
      require(!BusinessService.isTaxDeclaration(order), "海外退税订单已分流海外，国内不能推送聚水潭");
      require(!JushuitanDocumentService.isSettlement(order), "聚水潭补录结算单已在 ERP 发货，无需再次推送");
      require(db.rows(JushuitanDocumentService.SALES_BY_ORDER, sandbox ? "sandbox" : "production", orderId).isEmpty(),
          "该 CRM 订单已手工关联聚水潭销售单，请核对后再提交");
      var prior = load(orderId, true);
      JushuitanOrderAccess.requireShipment(prior, actor);
      require(prior == null || !prior.path("creditFulfillment").asBoolean(), "账期订单请通过自动推送记录核对或重试，不能另行提交发货");
      require(db.rows("SELECT order_id FROM jst_credit_pushes WHERE order_id=?", orderId).isEmpty(),
          "该订单已登记自动账期推送，请在订单详情核对原单进度");
      for (var approval : db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", orderId))
        require(!db.parse(approval.get("payload").toString()).path("creditPush").isObject(), "该订单已登记自动账期推送，请在订单详情核对进度");
      if (prior != null) {
        require(prior.path("environment").asText().equals(sandbox ? "sandbox" : "production"), "该订单已绑定另一聚水潭环境");
        require(prior.path("status").asText().equals("FAILED"), "该订单已提交，请先同步状态核对，不要重复推送");
        require(!prior.path("busy").asBoolean(), "订单正在处理，请稍后");
        if (!prior.path("upstreamAttempted").asBoolean()) {
          require(!prior.path("request").has("lc_id") || JushuitanLogistics.selection(order.path("approvalDraft")).carrier(),
              "原请求已指定物流公司，但订单缺少对应计划，请人工核对原单，不能默默改为仓库安排");
          prior.set("request", JushuitanOrderMapper.build(mapper, order, state.path("products"), input, prior.path("soId").asText(), sandbox));
        }
        prior.put("status", "SUBMITTING").put("busy", true).put("startedAt", Instant.now().toEpochMilli());
        event(prior, "重新提交原始订单，沿用原聚水潭订单号"); store(prior); return prior;
      }
      String soId = JushuitanOrderIdentity.create(order);
      var request = JushuitanOrderMapper.build(mapper, order, state.path("products"), input, soId, sandbox);
      var next = db.object().put("orderId", orderId).put("soId", soId).put("environment", sandbox ? "sandbox" : "production")
          .put("status", "SUBMITTING").put("busy", true).put("startedAt", Instant.now().toEpochMilli())
          .put("createdAt", CrmRepository.now()).put("updatedAt", CrmRepository.now()).put("operator", actor.name());
      next.set("request", request); next.set("snapshot", order.deepCopy());
      event(next, "已登记发货请求，正在校验店铺及商品");
      db.jdbc().update("INSERT INTO jst_shipments(order_id,payload) VALUES(?,?)", orderId, db.encode(next));
      db.audit(actor.name(), "提交聚水潭发货：" + orderId);
      return next;
    });
    boolean uploading = false;
    try {
      var request = (ObjectNode) record.path("request");
      validateSkus(request);
      JushuitanOrderIdentity.requireUnused(client, mapper, request);
      tx.executeWithoutResult(s -> { record.set("request", request); store(record); });
      uploading = true;
      record.put("upstreamAttempted", true);
      tx.executeWithoutResult(s -> {
        var current = db.state(true);
        JsonNode currentOrder = null;
        for (var order : current.path("orders"))
          if (orderId.equals(order.path("id").asText())) currentOrder = order;
        require(currentOrder != null, "订单已不存在，请核对发货请求");
        TaxOrderAccess.requireVisible(currentOrder, actor);
        LegacyHistoryPolicy.requireShipmentReady(db, currentOrder);
        store(record);
      });
      var result = client.upload(mapper.createArrayNode().add(request));
      JsonNode match = null;
      for (var row : result.path("data").path("datas")) if (row.path("so_id").asText().equals(record.path("soId").asText())) match = row;
      if (match == null) for (var row : result.path("datas")) if (row.path("so_id").asText().equals(record.path("soId").asText())) match = row;
      if (match != null && match.path("issuccess").asBoolean() && match.path("o_id").asLong() > 0) {
        record.put("oId", match.path("o_id").asLong()).put("status", "ACCEPTED").put("message", "聚水潭已接单，待同步审核及发货状态");
      } else if (match != null && !match.path("issuccess").asBoolean() && match.path("o_id").asLong() == 0) {
        record.put("status", "FAILED").put("message", "聚水潭拒绝订单（" + safe(match.path("msg").asText()) + "）");
      } else {
        record.put("status", "UNKNOWN").put("message", "推送结果待核对，请同步状态后再处理");
      }
    } catch (Exception e) {
      record.put("status", uploading ? "UNKNOWN" : "FAILED").put("message", e instanceof ApiException ? e.getMessage() : "接口处理失败，请同步核对订单");
    }
    record.put("busy", false); event(record, record.path("message").asText());
    tx.executeWithoutResult(s -> store(record));
    return publicRecord(record);
  }

  static final Map<String, String> RECIPIENT_FIELDS = Map.of(
      "name", "receiver_name", "phone", "receiver_mobile", "province", "receiver_state",
      "city", "receiver_city", "district", "receiver_district", "address", "receiver_address");

  boolean nativeChangesEnabled() { return client.changesEnabled(); }

  // Called only for an intent reserved with the verified approval and shipment under row locks.
  synchronized void dispatchNativeChange(String orderId, String changeId) {
    var record = load(orderId, false);
    if (record == null || !record.path("busy").asBoolean() || !changeId.equals(record.at("/change/id").asText())) return;
    var change = (ObjectNode) record.path("change");
    require(change.hasNonNull("nativeInstanceCode") && "PENDING".equals(change.path("status").asText())
        && Set.of("ADDRESS", "REMARK").contains(change.path("kind").asText()), "飞书修改任务已变化，请重新同步");
    boolean address = "ADDRESS".equals(change.path("kind").asText());
    ObjectNode biz = change.path("target").deepCopy();
    biz.put("o_id", record.path("oId").asLong());
    if (address) biz.put("shop_id", record.at("/request/shop_id").asLong());
    sendChange(change, address ? "/open/jushuitan/orderaddress/update" : "/open/jushuitan/order/remark/upload", biz);
    tx.executeWithoutResult(s -> {
      db.lockState();
      var current = load(orderId, true);
      if (current == null || !changeId.equals(current.at("/change/id").asText())
          || !"PENDING".equals(current.at("/change/status").asText())) return;
      current.put("busy", false).set("change", change);
      if ("REJECTED".equals(change.path("status").asText())) archiveChange(current);
      event(current, change.path("message").asText());
      store(current);
    });
  }

  // This endpoint constructs a cancellation itself. No caller-selected shipment action
  // or approval fields may inherit the authority to cancel a sale.
  public synchronized JsonNode cancelSale(String orderId, JsonNode input, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    require(input.path("confirmed").isBoolean() && input.path("confirmed").booleanValue()
        && input.path("reason").isTextual() && !input.path("version").asText("").isBlank(),
        "请核对订单，填写原因并确认取消");
    var state = db.state(false);
    JushuitanOrderAccess.requireOrder(state, orderId, actor);
    requireCancellationOperator(orderId, actor);
    var action = db.object().put("kind", "CANCEL").put("reason", input.path("reason").textValue())
        .put("version", input.path("version").asText());
    return shipmentResponse(change(orderId, action, actor, ChangeSource.SALE_CANCELLATION), actor);
  }

  FeishuChangeVerification.Identities submitterIdentities() {
    return FeishuChangeVerification.identities(db, feishuAppId);
  }

  void requireCancellationOperator(String orderId, Actor actor) {
    OrderSubmitter.requireOpenId(db, feishuAppId, orderId, actor);
  }

  private enum ChangeSource { APPROVAL, AMENDMENT, SALE_CANCELLATION, CONFIRMED_EDIT }

  synchronized JsonNode change(String orderId, JsonNode input, Actor actor) {
    return change(orderId, input, actor, ChangeSource.APPROVAL);
  }

  private JsonNode change(String orderId, JsonNode input, Actor actor, ChangeSource source) {
    boolean cancelCrm = source == ChangeSource.SALE_CANCELLATION;
    actor.require("business.write");
    boolean directEdit = source == ChangeSource.CONFIRMED_EDIT;
    if (directEdit) OrderSubmitter.requireOperator(db,orderId,actor);
    else if (!cancelCrm) actor.require("order.approve");
    require(client.configured(), "尚未配置聚水潭云端服务");
    require(client.changesEnabled() || ((cancelCrm || directEdit) && client.cancellationEnabled()), "订单变更服务尚未启用，请先开通接口权限并更新云端网关");
    String kind = input.path("kind").asText();
    require(Set.of("ADDRESS", "REMARK", "CANCEL").contains(kind), "请选择收件信息、发货备注或取消订单；商品金额变更尚未开放");
    String reason = input.path("reason").asText().trim();
    require(!reason.isBlank() && reason.length() <= 200, "请填写变更原因（不超过200字）");
    var record = shipmentForActor(orderId, actor);
    requireNoExternalDifference(record);
    require(record != null && record.path("oId").asLong() > 0, "请先同步确认聚水潭已接单");
    require(record.path("environment").asText().equals(sandbox ? "sandbox" : "production"), "订单环境不一致");
    require(!record.path("busy").asBoolean(), "订单正在处理，请稍后核对");
    require(!record.path("amendment").isObject() || Set.of("COMPLETE", "ABANDONED").contains(record.path("amendment").path("status").asText())
        || (kind.equals("CANCEL") && record.path("amendment").path("status").asText().equals("DRAFT")), "请先完成关联变更单");
    require(!Set.of("PENDING", "UNKNOWN").contains(record.path("change").path("status").asText()), "上次变更尚未核对，请先同步状态");
    require(record.path("editVersion").asText(record.path("updatedAt").asText()).equals(input.path("version").asText()), "订单进度已变化，请关闭后重新打开再操作");
    ObjectNode target = db.object();
    if (kind.equals("ADDRESS")) {
      for (var field : RECIPIENT_FIELDS.entrySet()) {
        String value = input.path("recipient").path(field.getKey()).asText().trim();
        require(!value.isBlank() && value.length() <= (field.getKey().equals("address") ? 200 : 50), "请完整填写收件信息");
        target.put(field.getValue(), value);
      }
      require(target.path("receiver_mobile").asText().matches("[0-9+() -]{7,30}"), "收件电话格式无效");
    } else if (kind.equals("REMARK")) {
      JushuitanOrderMapper.warehouseRemark(input.path("remark"), false, 400);
      target.put("remark", JushuitanOrderMapper.warehouseRemark(input.path("remark"), sandbox, 500));
    }
    // Fetch authoritative order and outbound records immediately before the mutation.
    var params = db.object().put("shop_id", record.path("request").path("shop_id").asLong());
    params.putArray("so_ids").add(record.path("soId").asText());
    var orders = pages("/open/orders/single/query", params.deepCopy(), "orders");
    require(orders.size() == 1 && orders.get(0).path("o_id").asLong() == record.path("oId").asLong(), "订单已拆分、合并或查询结果不唯一，请人工核对");
    require(JushuitanOrderDifference.detectWithCatalog(mapper, record, orders, db::products, sandbox ? "sandbox" : "production") == null, "聚水潭订单内容发生变化，请先同步并确认外部变更");
    require(sameOrderContents(orders.get(0), record.path("request")), "聚水潭商品或金额与CRM发货快照不一致，可能已合单或人工改动，请先核对");
    String upstreamStatus = orders.get(0).path("status").asText();
    var allowed = kind.equals("CANCEL")
        ? Set.of("WaitPay", "Delivering", "Question", "WaitConfirm", "WaitFConfirm", "WaitOuterSent")
        : Set.of("WaitPay", "Question", "WaitConfirm", "WaitFConfirm");
    require(allowed.contains(upstreamStatus), "聚水潭当前状态不允许该变更，请先处理仓库流程");
    require(pages("/open/orders/out/simple/query", params.deepCopy(), "datas").isEmpty(), "订单已生成出库记录，请先核对仓库，不能直接变更");
    if (cancelCrm || directEdit) {
      var actual = orders.get(0);
      if (directEdit)
        require(actual.path("send_date").asText("").isBlank() && Set.of("WaitConfirm","WaitFConfirm","Question").contains(upstreamStatus)
            && actual.path("wms_co_id").asLong()==record.at("/request/wms_co_id").asLong(), "原单已进入仓库流程或仓库已变化，不能换单");
      require(actual.path("so_id").equals(record.path("soId"))
          && actual.path("shop_id").asLong() == record.at("/request/shop_id").asLong()
          && pages("/open/orders/out/simple/query", params.deepCopy().put("archive", true), "datas").isEmpty(),
          "聚水潭身份不符或已有归档出库，不能取消");
    }
    ObjectNode biz = target.deepCopy();
    String path;
    if (kind.equals("CANCEL")) {
      path = "/open/jushuitan/orderbyoid/cancel";
      biz.putArray("o_ids").add(record.path("oId").asLong());
      biz.put("cancel_type", "不需要了").put("remark", reason);
    } else {
      biz.put("o_id", record.path("oId").asLong());
      if (kind.equals("ADDRESS")) biz.put("shop_id", record.path("request").path("shop_id").asLong());
      path = kind.equals("ADDRESS") ? "/open/jushuitan/orderaddress/update" : "/open/jushuitan/order/remark/upload";
    }
    var change = db.object().put("id", UUID.randomUUID().toString()).put("kind", kind).put("status", "PENDING")
        .put("reason", reason).put("operator", actor.name()).put("createdAt", CrmRepository.now());
    change.set("target", target); change.set("before", record.path("request").deepCopy());
    // Serialize against other CRM instances as well as this service instance.
    tx.executeWithoutResult(s -> {
      JushuitanOrderAccess.requireOrder(db.state(true), orderId, actor);
      var current = load(orderId, true);
      require(current != null && current.path("updatedAt").equals(record.path("updatedAt")) && !current.path("busy").asBoolean(), "订单已变化，请重新核对");
      JushuitanOrderAccess.requireShipment(current, actor);
      if (source == ChangeSource.AMENDMENT || directEdit) {
        if (directEdit) {
          require(current.at("/amendment/submitterConfirmed").booleanValue()
              && current.at("/amendment/id").equals(record.at("/amendment/id")), "改单身份已变化");
          verifyConfirmedEdit(db.state(true),current,current.path("amendment"),actor);
          var amendment = current.path("amendment");
          change.put("submitterConfirmed",true).put("executedBy",actor.name())
              .put("requestedBy",amendment.path("operator").asText())
              .put("operatorRole",amendment.path("operatorRole").asText())
              .put("confirmedAs",amendment.path("confirmedAs").asText("ORDER_CREATOR"))
              .put("submitterAccount",amendment.path("submitterAccount").asText(amendment.path("operator").asText()))
              .put("confirmationId",amendment.path("confirmationId").asText());
        }
        require("CANCEL".equals(kind) && "DRAFT".equals(current.at("/amendment/status").asText()),
            "已批准的关联换单已变化");
        if (current.at("/amendment/approval").isObject()) change.set("approval", current.at("/amendment/approval").deepCopy());
      } else {
        var state = db.state(true);
        if (cancelCrm) {
          requireCancellationOperator(orderId, actor);
          require("CANCEL".equals(kind) && current.equals(record), "发货记录已变化，请刷新后核对");
          var prior = current.path("externalApproval");
          if (prior.isObject()) {
            require(Set.of("REJECTED", "CANCELED", "DELETED").contains(prior.path("status").asText())
                || Set.of("APPLIED", "REVIEWED").contains(prior.path("applicationStatus").asText()),
                "已有变更审批，请先完成核对");
            record.withArray("externalApprovalHistory").add(record.remove("externalApproval"));
          }
          OrderRevisionService.authorizeSaleCancellation(db, state, current, actor, change);
        } else consumeAction(record, state, input, change);
      }
      record.set("change", change); record.put("busy", true).put("startedAt", Instant.now().toEpochMilli());
      store(record);
    });
    sendChange(change, path, biz);
    record.put("busy", false); record.set("change", change);
    event(record, change.path("message").asText());
    tx.executeWithoutResult(s -> store(record));
    if (!change.path("status").asText().equals("REJECTED")) return sync(orderId);
    archiveChange(record);
    tx.executeWithoutResult(s -> store(record));
    return publicRecord(record);
  }

  private void sendChange(ObjectNode change, String path, ObjectNode biz) {
    try {
      var response = client.mutate(change.path("id").asText(), path, biz);
      // Explicit business rejection is final; transport/ambiguous outcomes remain unresolved.
      boolean rejected = (response.has("issuccess") && !response.path("issuccess").asBoolean())
          || response.path("code").asInt(-1) != 0
          || (response.path("data").has("issuccess") && !response.path("data").path("issuccess").asBoolean());
      if (rejected) change.put("status", "REJECTED").put("message", "聚水潭拒绝变更，请检查接口权限和订单状态：" + safe(response.path("msg").asText() + " " + response.path("data").path("msg").asText()));
      else {
        if (change.path("cancelCrm").asBoolean()) {
          boolean accepted = response.path("code").isIntegralNumber() && response.path("code").longValue() == 0;
          for (var item : response.at("/data/datas"))
            if (item.has("issuccess") && !item.path("issuccess").asBoolean()) accepted = false;
          change.put("acknowledged", accepted);
        }
        change.put("message", "变更已发送，等待查询核对实际结果");
      }
    } catch (Exception e) {
      change.put("status", "UNKNOWN").put("message", "变更结果待核对，请同步状态，勿重复提交");
    }
  }

  private boolean sameOrderContents(JsonNode actual, JsonNode expected) {
    if (!actual.path("items").isArray() || !actual.hasNonNull("pay_amount")) return false;
    if (!JushuitanCreditPushPolicy.sameFreight(actual, expected)) return false;
    if (actual.path("pay_amount").decimalValue().compareTo(expected.path("pay_amount").decimalValue()) != 0) return false;
    var wanted = new HashMap<String, java.math.BigDecimal>(); var found = new HashMap<String, java.math.BigDecimal>();
    for (var item : expected.path("items")) wanted.merge(item.path("sku_id").asText(), item.path("qty").decimalValue(), java.math.BigDecimal::add);
    for (var item : actual.path("items")) {
      if (JushuitanOrderDifference.replacedHistory(item)) continue;
      if ("Replaced".equals(item.path("item_status").asText())) return false;
      found.merge(item.path("sku_id").asText(), item.path("qty").decimalValue(), java.math.BigDecimal::add);
    }
    return wanted.keySet().equals(found.keySet()) && wanted.entrySet().stream()
        .allMatch(e -> e.getValue().compareTo(found.get(e.getKey())) == 0);
  }

  private void archiveChange(ObjectNode record) {
    var change = (ObjectNode) record.path("change");
    if (!change.path("archived").asBoolean()) {
      change.put("archived", true);
      record.withArray("changes").add(change.deepCopy());
    }
  }

  private void reconcileChange(ObjectNode record, JsonNode orders) {
    if (!record.path("change").isObject() || orders.size() != 1) return;
    var change = (ObjectNode) record.path("change");
    if (!Set.of("PENDING", "UNKNOWN").contains(change.path("status").asText())) return;
    var actual = orders.get(0);
    if (actual.path("o_id").asLong() != record.path("oId").asLong()) return;
    boolean matches = true;
    if (change.path("kind").asText().equals("CANCEL")) matches = actual.path("status").asText().equals("Cancelled");
    else for (var fields = change.path("target").fields(); fields.hasNext();) {
      var field = fields.next();
      matches &= actual.path(field.getKey()).asText().equals(field.getValue().asText());
    }
    if (!matches) {
      change.put("message", "尚未查询到一致的变更结果，请稍后同步；仍不一致时需人工核对，禁止重复提交");
      return;
    }
    // A native Feishu change must still pass complete form reconciliation. Until then
    // leave the previous request intact so this observation produces a real ERP diff.
    if (!change.path("kind").asText().equals("CANCEL") && !change.hasNonNull("nativeInstanceCode"))
      ((ObjectNode) record.path("request")).setAll((ObjectNode) change.path("target"));
    change.put("status", "CONFIRMED").put("confirmedAt", CrmRepository.now()).put("message", "聚水潭已核对，变更生效");
    archiveChange(record); event(record, "聚水潭订单变更已核对生效：" + change.path("kind").asText());
  }

  /** Original CRM order/receipts remain immutable; the linked amendment owns its difference ledger. */
  synchronized JsonNode amend(String orderId, JsonNode input, Actor actor) {
    actor.require("business.write"); actor.require("order.approve");
    require(!input.has("manualCancellation") || input.path("manualCancellation").isBoolean(), "取消方式无效");
    boolean manualCancellation = input.path("manualCancellation").asBoolean();
    require(client.uploadsEnabled(), "订单推送尚未启用");
    if (!manualCancellation) require(client.changesEnabled(), "请先开通订单变更服务");
    var record = shipmentForActor(orderId, actor);
    requireNoExternalDifference(record);
    require(record == null || !record.path("creditFulfillment").asBoolean(), "账期订单商品和金额变更须重新核对审批及应收，请勿使用全款换单流程");
    require(record != null && record.path("editVersion").asText(record.path("updatedAt").asText()).equals(input.path("version").asText()), "订单已变化，请重新打开");
    require(record.path("environment").asText().equals(sandbox ? "sandbox" : "production"), "订单环境不一致");
    require(record.path("oId").asLong() > 0 && !record.path("soId").asText().isBlank(), "请先同步确认聚水潭已接单");
    require(!record.path("amendment").isObject() || Set.of("COMPLETE", "ABANDONED").contains(record.path("amendment").path("status").asText()), "已有未完成的关联变更单，请继续处理");
    require(!Set.of("PENDING", "UNKNOWN").contains(record.path("change").path("status").asText()), "上次变更结果待核对");
    String reason = input.path("reason").asText().trim();
    require(!reason.isBlank() && reason.length() <= 160, "请填写变更原因（不超过160字）");
    var state = db.state(false);
    ObjectNode effective = record.path("effectiveOrder").isObject() ? record.path("effectiveOrder").deepCopy() : record.path("snapshot").deepCopy();
    var before = effective.deepCopy();
    effective.set("items", input.path("items").deepCopy());
    java.math.BigDecimal total = java.math.BigDecimal.ZERO;
    try {
      for (var item : effective.path("items")) total = total.add(new java.math.BigDecimal(item.path("qty").asText()).multiply(new java.math.BigDecimal(item.path("price").asText())));
    } catch (Exception e) { throw new ApiException("商品数量或单价无效"); }
    total = total.setScale(2, java.math.RoundingMode.HALF_UP).add(BusinessService.freight(effective));
    require(total.signum() > 0 && total.compareTo(new java.math.BigDecimal("999999999999.99")) <= 0, "变更后订单金额无效或超限");
    effective.put("total", total).put("paid", total);
    String nextSo = "CRM-" + UUID.randomUUID().toString().replace("-", "");
    var warehouse = input.has("warehouseId") ? input.path("warehouseId") : record.path("request").path("wms_co_id");
    require(warehouse.isIntegralNumber() && warehouse.canConvertToLong() && warehouse.asLong() > 0, "请选择新单发货仓库");
    var requestInput = db.object().put("shopId", record.path("request").path("shop_id").asLong())
        .put("warehouseId", warehouse.asLong());
    var recipient = requestInput.putObject("recipient");
    RECIPIENT_FIELDS.forEach((key, value) -> recipient.set(key, record.path("request").path(value)));
    requestInput.set("items", input.path("mappings"));
    var request = JushuitanOrderMapper.build(mapper, effective, state.path("products"), requestInput, nextSo, sandbox);
    // Validate products/shop before touching the old warehouse order.
    validateSkus(request);
    var delta = total.subtract(new java.math.BigDecimal(before.path("total").asText()));
    var amendment = db.object().put("id", "BG-" + UUID.randomUUID().toString()).put("status", "DRAFT")
        .put("reason", reason).put("operator", actor.name()).put("createdAt", CrmRepository.now())
        .put("oldSoId", record.path("soId").asText()).put("oldOId", record.path("oId").asLong())
        .put("difference", delta).put("transferred", new java.math.BigDecimal(before.path("total").asText())).put("newSoId", nextSo);
    amendment.set("before", before); amendment.set("effectiveOrder", effective); amendment.set("request", request);
    if (manualCancellation) {
      requireCancelledForReplacement(record, amendment);
      amendment.put("manualCancellation", true).put("cancellationVerifiedAt", CrmRepository.now());
      markOldOrderCancelled(amendment);
      record.put("status", "CANCELLED").put("message", "旧聚水潭订单已核对取消");
      event(record, "已核对聚水潭手工取消旧发货单");
    }
    tx.executeWithoutResult(s -> {
      JushuitanOrderAccess.requireOrder(db.state(true), orderId, actor);
      var current = load(orderId, true);
      require(current != null && current.path("updatedAt").equals(record.path("updatedAt"))
          && current.path("editVersion").equals(record.path("editVersion")) && !current.path("busy").asBoolean(), "订单已变化，请重试");
      JushuitanOrderAccess.requireShipment(current, actor);
      consumeAction(record, db.state(true), input, amendment);
      record.set("amendment", amendment); store(record);
    });
    return manualCancellation ? publicRecord(record) : cancelForAmendment(orderId, actor);
  }

  /** Prepare the exact replacement without holding DB locks across network calls. */
  ObjectNode prepareConfirmedEdit(JsonNode state, ObjectNode record, JsonNode before, ObjectNode effective,
      JsonNode original, Actor actor, String reason) {
    require(client.configured() && client.uploadsEnabled(), "请先启用聚水潭上传服务");
    boolean manual = "CANCELLED".equals(record.path("status").asText());
    require(manual || client.cancellationEnabled() || client.changesEnabled(), "聚水潭取消接口尚未启用，原单保持不变");
    ObjectNode intent;
    if (record.path("creditFulfillment").asBoolean()) {
      requireAccounting();
      intent = CreditReplacement.draft(mapper, state, record, before, effective, original, actor.name(), reason, sandbox);
    } else {
      var prior = record.path("request");
      var input = JushuitanCreditPushPolicy.input(effective, state.path("products"));
      input.put("shopId", prior.path("shop_id").asLong()).put("warehouseId", prior.path("wms_co_id").asLong());
      var recipient = input.putObject("recipient");
      RECIPIENT_FIELDS.forEach((k,v) -> recipient.set(k, prior.path(v)));
      var old = record.path("soId").asText();
      int revision = JushuitanOrderIdentity.isRevision(old) ? Integer.parseInt(old.substring(old.indexOf("-R")+2)) : 0;
      String next = JushuitanOrderIdentity.createRevision(effective, revision+1);
      var settled = effective.deepCopy().put("paid", effective.path("total").decimalValue());
      var request = JushuitanOrderMapper.build(mapper, settled, state.path("products"), input, next, sandbox);
      request.put("remark", prior.path("remark").asText(""));
      for (String field : List.of("shop_buyer_id","lc_id","logistics_company"))
        require(prior.path(field).equals(request.path(field)), "原单买家或物流资料不一致，不能直接修改");
      var total = new java.math.BigDecimal(before.path("total").asText());
      require(total.compareTo(prior.path("pay_amount").decimalValue())==0, "原单金额与发货快照不符");
      intent = db.object().put("id","BG-"+UUID.randomUUID()).put("status","DRAFT").put("reason",reason)
          .put("operator",actor.name()).put("createdAt",CrmRepository.now()).put("manualCancellation",manual)
          .put("oldSoId",old).put("oldOId",record.path("oId").asLong()).put("newSoId",next)
          .put("transferred",total).put("difference",settled.path("total").decimalValue().subtract(total));
      intent.set("before",before.deepCopy()); intent.set("effectiveOrder",settled); intent.set("request",request);
    }
    intent.put("submitterConfirmed",true).put("operatorRole",actor.role()).put("originalUuid",original.path("uuid").asText());
    intent.put("contractVersion", OrderEditorService.token(ExternalCreditChange.order(state,record.path("orderId").asText())));
    validateSkus((ObjectNode)intent.path("request"));
    CreditReplacement.requireUnused(client, mapper, intent);
    if (manual) {
      requireCancelledForReplacement(record,intent);
      markOldOrderCancelled(intent);
    }
    return intent;
  }

  private void requireAccounting() {
    require(JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(creditMode), "聚水潭账期挂账推送未启用，原单保持不变");
  }

  // Called only in the confirmation transaction after rechecking the actor, version, goods and current receipts.
  void saveConfirmedEdit(ObjectNode record, ObjectNode intent, String confirmationId, Actor actor) {
    String id=record.path("orderId").asText();
    var creator=OrderSubmitter.requireOperator(db,id,actor);
    require(db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?",id).isEmpty()
        && db.rows("SELECT order_id FROM jst_document_purchases WHERE order_id=?",id).isEmpty(),"已关联聚水潭单据，不能另行推送");
    if (CreditReplacement.isCredit(intent)) CreditReplacement.requireTask(db,record);
    require(intent.path("oldSoId").equals(record.path("soId")) && intent.path("oldOId").asLong()==record.path("oId").asLong(),
        "原发货记录已变化，请重新核对");
    if (record.path("externalApproval").isObject()) record.withArray("externalApprovalHistory").add(record.remove("externalApproval"));
    intent.put("confirmationId",confirmationId).put("confirmedAs",creator.authority(actor))
        .put("submitterAccount",creator.account());
    record.set("amendment",intent);
    event(record,(creator.isCreator(actor)?"原提交人":"管理员")+"已确认商品修改，换单执行号 "+intent.path("newSoId").asText());
    store(record);
  }

  private void verifyConfirmedEdit(JsonNode state, ObjectNode record, JsonNode amendment, Actor actor) {
    String id=record.path("orderId").asText();
    var order=ExternalCreditChange.order(state,id);
    TaxOrderAccess.requireVisible(order,actor);
    JushuitanOrderAccess.requireShipment(record,actor);
    require("已批准".equals(order.path("status").asText()) && OrderEditorService.token(order).equals(amendment.path("contractVersion").asText())
        && amendment.path("oldSoId").equals(record.path("soId")) && amendment.path("oldOId").asLong()==record.path("oId").asLong()
        && !record.hasNonNull("externalApproval") && !record.hasNonNull("externalDifference"),"原单或收款已变化，不能继续换单");
    var creator=OrderSubmitter.load(db,List.of(id)).get(id);
    String operator=amendment.path("operator").asText();
    var confirmations=db.rows("SELECT payload FROM order_edit_confirmations WHERE id=? AND order_id=? AND actor_name=? AND status='CONFIRMED' FOR UPDATE",
        amendment.path("confirmationId").asText(),id,operator);
    require(creator!=null && !operator.isBlank() && confirmations.size()==1,"未找到建单或换单确认记录");
    var confirmation=db.parse(confirmations.getFirst().get("payload").toString());
    // A different authorized user can resume the same operation. Never change who confirmed it.
    require(confirmation.path("amendmentId").equals(amendment.path("id"))
        && creator.matchesConfirmation(amendment,confirmation),"换单确认身份或原提交人已变化，请重新核对");
    var approvals=db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=? AND status='APPROVED' FOR UPDATE",id);
    require(approvals.size()==1,"原销售审批状态已变化");
    var original=db.parse(approvals.getFirst().get("payload").toString());
    require(original.path("uuid").equals(amendment.path("originalUuid")) && !original.hasNonNull("nativeModificationPending")
        && !original.hasNonNull("cancelRequestedBy"),"原审批绑定或进度已变化");
    FeishuOrderNotesApprovalService.requireNoPending(db,id);
    requireNoPendingReceipt(id);
    require(db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?",id).isEmpty()
        && db.rows("SELECT order_id FROM jst_document_purchases WHERE order_id=?",id).isEmpty(),"已关联聚水潭单据，不能另行推送");
    if (CreditReplacement.isCredit(amendment)) {
      requireAccounting();
      CreditReplacement.requireTask(db,record);
    }
  }

  synchronized JsonNode dispatchConfirmedEdit(String id,String operation,Actor actor) {
    var record=shipmentForActor(id,actor);
    require(record!=null && operation.equals(record.at("/amendment/id").asText()) && record.at("/amendment/submitterConfirmed").booleanValue(),
        "本次换单已变化，请重新核对");
    if ("AWAITING_FUNDS".equals(record.at("/amendment/status").asText())) return publicRecord(record);
    return continueAmendment(id,db.object().put("amendmentId",operation),actor);
  }

  private JsonNode cancelForAmendment(String orderId, Actor actor) {
    var record = load(orderId, false);
    var amendment = (ObjectNode) record.path("amendment");
    var input = db.object().put("kind", "CANCEL").put("version", record.path("editVersion").asText(record.path("updatedAt").asText()))
        .put("reason", "关联变更单 " + amendment.path("id").asText());
    boolean direct = amendment.path("submitterConfirmed").booleanValue();
    var result = change(orderId, input, actor, direct ? ChangeSource.CONFIRMED_EDIT : ChangeSource.AMENDMENT);
    record = load(orderId, false); amendment = (ObjectNode) record.path("amendment");
    if (!"DRAFT".equals(amendment.path("status").asText())) return publicRecord(record);
    if (result.path("change").path("status").asText().equals("CONFIRMED"))
      markOldOrderCancelled(amendment);
    else if (!result.path("change").path("status").asText().equals("REJECTED")) amendment.put("status", "WAIT_CANCEL");
    var saved = record; tx.executeWithoutResult(s -> {
      db.lockState();
      var current=load(orderId,true);
      require(current.path("editVersion").equals(saved.path("editVersion")), "取消进度已变化，请重新核对");
      store(saved);
    });
    return publicRecord(record);
  }

  public JsonNode continueAmendmentForActor(String id, JsonNode input, Actor actor) {
    actor.require("business.read");
    return shipmentResponse(continueAmendment(id, input, actor), actor);
  }

  public synchronized JsonNode continueAmendment(String orderId, JsonNode input, Actor actor) {
    actor.require("business.write");
    var record = shipmentForActor(orderId, actor);
    boolean direct = record!=null && record.at("/amendment/submitterConfirmed").booleanValue();
    boolean credit = direct && CreditReplacement.isCredit(record.path("amendment"));
    if (direct) {
      actor.require("business.read");
      require(record.at("/amendment/id").equals(input.path("amendmentId")), "请刷新后核对本次换单");
      if ("AWAITING_FUNDS".equals(record.at("/amendment/status").asText())) {
        actor.require("order.approve"); actor.require("payment.write");
      } else OrderSubmitter.requireOperator(db,orderId,actor);
    } else actor.require("order.approve");
    requireNoExternalDifference(record);
    require(record == null || record.path("creditFulfillment").asBoolean()==credit, "账期订单不能使用全款换单流程");
    require(record != null && record.path("amendment").isObject(), "没有关联变更单");
    require(record.path("environment").asText().equals(sandbox ? "sandbox" : "production"), "订单环境不一致");
    require(!record.path("busy").asBoolean(), "正在处理，请先同步核对");
    var amendment = (ObjectNode) record.path("amendment");
    if (!amendment.path("manualCancellation").asBoolean() && !direct)
      require(client.changesEnabled(), "请先开通订单变更服务");
    reconcileCancelledAmendment(record);
    String stage = amendment.path("status").asText();
    require(!Set.of("COMPLETE", "ABANDONED").contains(stage), "变更单已结束");
    if (input.path("abandon").asBoolean()) {
      require(stage.equals("DRAFT") && !Set.of("PENDING", "UNKNOWN").contains(record.path("change").path("status").asText()), "已取消或结果待核对的变更单不能放弃");
      amendment.put("status", "ABANDONED").put("executedBy", actor.name()); var abandoned = record;
      tx.executeWithoutResult(s -> {
        db.lockState();
        var current=load(orderId,true);
        require(current!=null && !current.path("busy").asBoolean() && current.path("editVersion").equals(abandoned.path("editVersion"))
            && current.path("updatedAt").equals(abandoned.path("updatedAt")), "变更进度已更新，无法放弃");
        store(abandoned);
      });
      return publicRecord(record);
    }
    if (stage.equals("DRAFT")) {
      require(client.uploadsEnabled(), "订单推送尚未启用");
      if (!direct) return cancelForAmendment(orderId,actor);
      if (credit) requireAccounting();
      validateFrozenReplacement(amendment);
      cancelForAmendment(orderId,actor);
      record=shipmentForActor(orderId,actor);
      amendment=(ObjectNode)record.path("amendment");
      stage=amendment.path("status").asText();
      if (!stage.equals("READY")) return publicRecord(record);
    }
    if (stage.equals("WAIT_CANCEL")) {
      var synced=sync(orderId);
      if (!direct || !"READY".equals(synced.at("/amendment/status").asText())) return synced;
      return continueAmendment(orderId,input,actor);
    }
    // Reconcile a previous upload before any retry. Identity and payload never change.
    if (Set.of("UNKNOWN", "SUBMITTING").contains(stage)) {
      if (direct) return sync(orderId);
      sync(orderId);
      record = load(orderId, false);
      if (record.path("amendment").path("status").asText().equals("COMPLETE")) return publicRecord(record);
      amendment = (ObjectNode) record.path("amendment");
      require(!record.has("syncError") && !amendment.path("conflict").asBoolean(), "新单查询失败或内容不一致，请人工核对，不能重试推送");
      require(Instant.now().toEpochMilli() - amendment.path("startedAt").asLong() > 300000, "推送结果待核对，至少五分钟后再核对并重试原单号");
    }
    require(client.uploadsEnabled(), "订单推送尚未启用");
    if (direct) require(Set.of("READY","AWAITING_FUNDS","FAILED").contains(stage),"换单状态无法继续，请先核对");
    if (!credit && amendment.path("difference").decimalValue().signum() != 0 && !amendment.has("settlement")) {
      actor.require("payment.write");
      java.math.BigDecimal amount;
      try { amount = new java.math.BigDecimal(input.path("amount").asText()); }
      catch (Exception e) { throw new ApiException("请登记已实际完成的补收或退款金额"); }
      require(amount.compareTo(amendment.path("difference").decimalValue().abs()) == 0, "登记金额须与变更差额完全一致");
      String method = input.path("method").asText().trim(), reference = input.path("reference").asText().trim();
      require(!reference.isBlank() && reference.length() <= 100, "请填写银行/支付流水号（不超过100字）");
      require(!method.equals("预收款核销") && !db.rows("SELECT id FROM payment_methods WHERE name=? AND status='启用'", method).isEmpty(), "请选择已启用的收退款方式（暂不支持预收款核销）");
      amendment.set("settlement", db.object().put("id", UUID.randomUUID().toString())
          .put("amount", amendment.path("difference").decimalValue()).put("method", method).put("reference", reference)
          .put("operator", actor.name()).put("time", CrmRepository.now()));
    }
    if (direct) validateFrozenReplacement(amendment);
    else validateSkus(amendment.path("request").deepCopy());
    requireCancelledForReplacement(record, amendment);
    var saved = record; var intent = amendment;
    tx.executeWithoutResult(s -> {
      JushuitanOrderAccess.requireOrder(db.state(true), orderId, actor);
      var current = load(orderId, true);
      require(current != null && current.path("updatedAt").equals(saved.path("updatedAt")) && !current.path("busy").asBoolean(), "变更单已由其他操作更新");
      if (direct) {
        require(current.path("editVersion").equals(saved.path("editVersion"))
            && current.at("/amendment/id").equals(intent.path("id")), "换单进度已变化，请重新核对");
        verifyConfirmedEdit(db.state(true),current,intent,actor);
      }
      if (intent.has("settlement")) {
        var receipt = (ObjectNode) intent.path("settlement").deepCopy();
        receipt.put("order", orderId).put("customerId", intent.path("effectiveOrder").path("customerId").asText())
            .put("customer", intent.path("effectiveOrder").path("customer").asText()).put("type", "订单变更")
            .put("amendmentId", intent.path("id").asText());
        db.receipt(receipt); // Same stable receipt ID on upload retries; never duplicate the cash entry.
      }
      intent.put("status", "SUBMITTING").put("executedBy", actor.name()).put("startedAt", Instant.now().toEpochMilli());
      saved.put("busy", true).put("startedAt", Instant.now().toEpochMilli()); store(saved);
    });
    if (credit) CreditReplacement.upload(client, mapper, amendment);
    else try {
      var response = client.upload(mapper.createArrayNode().add(amendment.path("request")));
      JsonNode match = null;
      var rows = response.path("data").path("datas").isArray() ? response.path("data").path("datas") : response.path("datas");
      for (var row : rows) if (row.path("so_id").equals(amendment.path("request").path("so_id"))) match = row;
      if (match != null && match.path("issuccess").asBoolean() && match.path("o_id").asLong() > 0)
        amendment.put("newOId", match.path("o_id").asLong()).put("status", "UNKNOWN").put("message", "新单已接收，等待回查核对");
      else if (match != null && match.has("issuccess") && !match.path("issuccess").asBoolean() && match.path("o_id").asLong() == 0)
        amendment.put("status", "FAILED").put("message", "新单被拒绝，请修复接口权限或商品状态后继续；已登记的差额不会重复记账");
      else amendment.put("status", "UNKNOWN").put("message", "新单结果待核对，禁止另建重复变更单");
    } catch (Exception e) { amendment.put("status", "UNKNOWN").put("message", "新单结果待核对，禁止另建重复变更单"); }
    record.put("busy", false); tx.executeWithoutResult(s -> {
      db.lockState();
      var current=load(orderId,true);
      if (current.path("editVersion").equals(saved.path("editVersion"))) store(saved);
    });
    return sync(orderId);
  }

  /** Read-only evidence check shared by rejected credit-order revisions and their eventual uploads. */
  public void verifyCancelledCreditRevision(JsonNode origin) {
    require(client.configured(), "尚未配置聚水潭云端服务");
    require(origin != null && origin.path("creditFulfillment").asBoolean()
        && origin.path("environment").asText().equals(sandbox ? "sandbox" : "production"), "原账期订单或聚水潭环境不一致");
    var identity = db.object().put("oldSoId", origin.path("soId").asText()).put("oldOId", origin.path("oId").asLong());
    requireCancelledForReplacement(origin, identity);
  }

  private void requireCancelledForReplacement(JsonNode record, JsonNode amendment) {
    long shopId = record.path("request").path("shop_id").asLong();
    String oldSoId = amendment.path("oldSoId").asText();
    long oldOrderId = amendment.path("oldOId").asLong();
    require(shopId > 0 && !oldSoId.isBlank() && oldOrderId > 0
        && record.path("soId").asText().equals(oldSoId) && record.path("oId").asLong() == oldOrderId,
        "原单关联已变化，请先核对");
    var params = db.object().put("shop_id", shopId);
    params.putArray("so_ids").add(oldSoId);
    var oldOrders = pages("/open/orders/single/query", params.deepCopy(), "orders");
    if (oldOrders.isEmpty())
      oldOrders = pages("/open/orders/single/query", params.deepCopy().put("archive", true), "orders");
    var old = oldOrders.path(0);
    require(oldOrders.size() == 1 && old.path("o_id").asLong() == oldOrderId
        && old.path("so_id").asText().equals(oldSoId) && (!old.hasNonNull("shop_id") || old.path("shop_id").asLong() == shopId)
        && old.path("status").asText().equals("Cancelled"), "旧订单尚未确认取消或不唯一，禁止推送新单");
    if (amendment.path("submitterConfirmed").booleanValue())
      require(old.path("send_date").asText("").isBlank() && old.path("shop_id").asLong()==shopId && old.path("wms_co_id").asLong()==record.at("/request/wms_co_id").asLong()
          && JushuitanOrderDifference.detectWithCatalog(mapper,record,oldOrders,db::products,sandbox?"sandbox":"production")==null,
          "已取消的原单店铺、仓库、商品或收货资料发生变化，请先核对");
    for (boolean archive : List.of(false, true))
      require(pages("/open/orders/out/simple/query", params.deepCopy().put("archive", archive), "datas").isEmpty(),
          "旧单有出库记录，需人工核对");
  }

  private void validateFrozenReplacement(ObjectNode amendment) {
    ObjectNode check=amendment.path("request").deepCopy();
    validateSkus(check);
    require(FeishuChangeVerification.sameFields(check,amendment.path("request")), "商品或物流资料变化，不能推送旧请求");
    CreditReplacement.requireUnused(client,mapper,amendment);
  }

  private void markOldOrderCancelled(ObjectNode amendment) {
    if (CreditReplacement.isCredit(amendment)) { CreditReplacement.ready(amendment); return; }
    amendment.put("status", amendment.path("difference").decimalValue().signum() == 0 ? "READY" : "AWAITING_FUNDS");
  }

  private boolean reconcileCancelledAmendment(ObjectNode record) {
    var amendment = record.path("amendment"); var change = record.path("change");
    if (amendment.isObject() && Set.of("DRAFT", "WAIT_CANCEL").contains(amendment.path("status").asText())
        && change.path("kind").asText().equals("CANCEL") && change.path("status").asText().equals("CONFIRMED")
        && record.path("soId").equals(amendment.path("oldSoId"))
        && record.path("oId").asLong() == amendment.path("oldOId").asLong()
        && change.path("reason").asText().contains(amendment.path("id").asText())) {
      markOldOrderCancelled((ObjectNode) amendment);
      return true;
    }
    return false;
  }

  private void reconcileAmendment(ObjectNode record) {
    if (!record.path("amendment").isObject()) return;
    var amendment = (ObjectNode) record.path("amendment");
    String stage = amendment.path("status").asText();
    if (reconcileCancelledAmendment(record)) return;
    if (!Set.of("UNKNOWN", "SUBMITTING").contains(stage)) return;
    var params = db.object().put("shop_id", amendment.path("request").path("shop_id").asLong());
    params.putArray("so_ids").add(amendment.path("newSoId").asText());
    var orders = pages("/open/orders/single/query", params, "orders");
    if (CreditReplacement.isCredit(amendment)) {
      if (CreditReplacement.reconcile(mapper,record,orders)) event(record,"账期换单已回查生效，实收不变");
      return;
    }
    if (orders.isEmpty()) return;
    if (orders.size() != 1) {
      amendment.put("conflict", true).put("message", "新单查询结果不唯一，请人工核对"); return;
    }
    var actual = orders.get(0);
    if (!actual.path("so_id").asText().equals(amendment.path("newSoId").asText()) || actual.path("o_id").asLong() <= 0
        || !Set.of("WaitPay", "WaitConfirm", "WaitFConfirm", "Question", "Delivering", "Sent", "WaitOuterSent").contains(actual.path("status").asText())) return;
    if (amendment.path("submitterConfirmed").booleanValue()) {
      if (actual.path("o_id").asLong()==amendment.path("oldOId").asLong()
          || (amendment.has("newOId") && actual.path("o_id").asLong()!=amendment.path("newOId").asLong())
          || actual.path("shop_id").asLong()!=amendment.at("/request/shop_id").asLong()
          || actual.path("wms_co_id").asLong()!=amendment.at("/request/wms_co_id").asLong()
          || "WaitPay".equals(actual.path("status").asText())
          || !JushuitanOrderDifference.canonical(mapper,actual,amendment.path("request"),true)
             .equals(JushuitanOrderDifference.canonical(mapper,amendment.path("request"),amendment.path("request"),false))) {
        amendment.put("conflict",true).put("message","新单身份、仓库或内容不符，请人工核对"); return;
      }
      amendment.set("oldRequest",record.path("request").deepCopy());
    }
    if (!sameOrderContents(actual, amendment.path("request"))) {
      amendment.put("conflict", true).put("message", "新单商品或金额与变更单不一致，请人工核对"); return;
    }
    record.put("soId", amendment.path("newSoId").asText()).put("oId", actual.path("o_id").asLong());
    record.set("request", amendment.path("request").deepCopy()); record.set("effectiveOrder", amendment.path("effectiveOrder").deepCopy());
    record.remove("change");
    amendment.put("status", "COMPLETE").put("newOId", actual.path("o_id").asLong()).put("completedAt", CrmRepository.now())
        .put("message", "旧发货单已取消，差额已登记，新订单已回查生效");
    record.withArray("amendments").add(amendment.deepCopy());
    event(record, "关联变更单已生效：" + amendment.path("id").asText());
  }

  private void requireNoExternalDifference(JsonNode record) {
    require(record == null || !record.path("externalDifference").isObject(), "存在聚水潭外部变更，请先同步并确认差异，再操作订单");
  }

  private void externalEvent(ObjectNode record, String type, String operator, JsonNode difference, JsonNode details) {
    var entry=db.object().put("id",UUID.randomUUID().toString()).put("type",type).put("time",CrmRepository.now())
        .put("operator",operator).put("operatorSource",Set.of("DETECTED","SUPERSEDED","RESOLVED").contains(type)?"SYSTEM_OBSERVER":"CRM_USER")
        .put("orderId",record.path("orderId").asText()).put("soId",record.path("soId").asText())
        .put("oId",record.path("oId").asLong()).put("environment",record.path("environment").asText())
        .put("changeId",difference.path("id").asText()).put("changeSource","JUSHUITAN")
        .put("erpOperatorKnown",false);
    if (Set.of("REVIEWED","AUTHORIZED").contains(type) || NativeModificationSync.SOURCE.equals(difference.at("/approval/source").asText()))
      entry.put("operatorSource", "SYSTEM_OBSERVER");
    entry.set("difference",difference.deepCopy());
    entry.set("baselineBefore",difference.has("baselineBefore")?difference.path("baselineBefore").deepCopy():record.path("request").deepCopy());
    if(record.has("lastExternalObservation"))entry.set("observation",record.path("lastExternalObservation").deepCopy());
    if(details!=null)entry.set("details",details.deepCopy());
    // This is the durable change journal, distinct from the 50-entry polling message list.
    record.withArray("externalTimeline").add(entry);
  }

  private void observeExternal(ObjectNode record, JsonNode orders, JsonNode outs) {
    var observation=db.object().put("observedAt",CrmRepository.now()).put("source","JUSHUITAN_ORDER_QUERY")
        .put("coverage","查询返回的业务字段快照；不代表聚水潭完整操作日志");
    var snapshots=observation.putArray("orders");
    for(var order:orders) {
      var snapshot=db.object();
      for(String key:List.of("o_id","so_id","shop_id","wms_co_id","status","modified","ts","pay_amount","freight","free_amount"))
        if(order.has(key))snapshot.set(key,order.path(key).deepCopy());
      for(String key:JushuitanOrderDifference.TEXT)if(order.has(key))snapshot.set(key,order.path(key).deepCopy());
      var items=snapshot.putArray("items");
      for(var item:order.path("items")) {
        var line=db.object();
        for(String key:List.of("sku_id","shop_sku_id","outer_oi_id","oi_id","name","qty","price","base_price","amount","item_status","src_combine_sku_id","sku_type"))
          if(item.has(key))line.set(key,item.path(key).deepCopy());
        items.add(line);
      }
      snapshots.add(snapshot);
    }
    var outbound=observation.putArray("outbounds");
    for(var out:outs){var copy=db.object();for(String key:List.of("io_id","o_id","status","io_date","modified","l_id","logistics_company","items"))if(out.has(key))copy.set(key,out.path(key).deepCopy());outbound.add(copy);}
    record.set("lastExternalObservation",observation);
  }

  public JsonNode externalHistory(String orderId, Actor actor) {
    actor.require("business.read");
    var record = shipmentForActor(orderId, actor);
    require(record != null, "该订单没有聚水潭记录");
    var result=db.object().put("version",1).put("exportedAt",CrmRepository.now()).put("orderId",orderId)
        .put("environment",record.path("environment").asText()).put("soId",record.path("soId").asText()).put("oId",record.path("oId").asLong())
        .put("coverage","CRM已观测的差异及处理过程；不是聚水潭全部操作日志，未返回的ERP操作人不推断");
    for(String field:List.of("snapshot","effectiveOrder","request","externalDifference","externalChanges","externalTimeline","lastExternalObservation"))
      if(record.has(field))result.set(field,record.path(field).deepCopy());
    return result;
  }

  private void archiveExternal(ObjectNode record, ObjectNode difference, String status) {
    var entry=difference.deepCopy();entry.put("status",status).put("closedAt",CrmRepository.now());
    record.withArray("externalChanges").add(entry);
    String operator=status.equals("CONFIRMED")?difference.path("confirmedBy").asText():"SYSTEM";
    externalEvent(record,status,operator,entry,null);
  }

  private void detectExternalDifference(ObjectNode record, JsonNode orders, JsonNode outs) {
    observeExternal(record,orders,outs);
    if (Set.of("PENDING","UNKNOWN").contains(record.path("change").path("status").asText())) return;
    if (record.path("amendment").isObject() && !Set.of("COMPLETE","ABANDONED").contains(record.path("amendment").path("status").asText())) return;
    var diff=JushuitanOrderDifference.detectWithCatalog(mapper,record,orders,db::products,sandbox ? "sandbox" : "production");
    var previous=record.path("externalDifference");
    if (diff==null) {
      if (previous.isObject()) {archiveExternal(record,(ObjectNode)previous,"RESOLVED");record.remove("externalDifference");}
      return;
    }
    if (record.path("creditFulfillment").asBoolean() && diff.path("coreChanged").asBoolean())
      diff.withArray("blockedReasons").add("账期订单商品或金额变更须重新核对审批及应收，不能按全款差额流程直接采纳");
    if(diff.path("coreChanged").asBoolean() && (!outs.isEmpty() || Set.of("PARTIAL","SHIPPED").contains(record.path("status").asText())))
      diff.withArray("blockedReasons").add("已生成出库记录或已经发货，商品和金额差异需人工处理仓库/售后，不能直接采纳");
    var fingerprintData=diff.deepCopy();
    if(!diff.path("kind").asText().equals("CONTENT")){
      var observed=record.path("lastExternalObservation").path("orders").deepCopy();
      for(var order:observed)if(order.isObject())((ObjectNode)order).remove(List.of("modified","ts"));
      fingerprintData.set("observedOrders",observed);
    }
    String fingerprint=UUID.nameUUIDFromBytes(db.encode(fingerprintData).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    if(previous.path("fingerprint").asText().equals(fingerprint)) return;
    String nextId="EXT-"+UUID.randomUUID();
    if(previous.isObject()){((ObjectNode)previous).put("supersededBy",nextId);archiveExternal(record,(ObjectNode)previous,"SUPERSEDED");}
    diff.put("id",nextId).put("fingerprint",fingerprint).put("detectedAt",CrmRepository.now())
        .put("status",diff.path("blockedReasons").isEmpty()?"PENDING":"BLOCKED");
    diff.set("baselineBefore",record.path("request").deepCopy());
    record.set("externalDifference",diff);
    externalEvent(record,"DETECTED","SYSTEM",diff,null);
    event(record,"检测到聚水潭订单内容差异，等待人工核对");
  }

  /** Accept an ERP-side edit locally; never upload, cancel, or pay via the ERP API. */
  public synchronized JsonNode confirmExternal(String orderId, JsonNode input, Actor actor) {
    // Reject out-of-scope calls before the failure-audit path can mutate a shipment.
    requireShipmentAccess(orderId, actor);
    boolean direct = input.isObject() && input.size() == 3 && input.has("id") && input.has("fingerprint") && input.has("version");
    if (direct) {
      actor.require("business.read");
      actor.require("business.write");
      OrderSubmitter.requireOperator(db, orderId, actor);
    }
    try {
      return direct ? confirmObserved(orderId, input, actor) : confirmExternalOnce(orderId, input, actor);
    }
    catch(RuntimeException error){
      // Rejected/rolled-back attempts have their own transaction, never a cash entry.
      if(actor.permissions().contains("business.write"))try{
        tx.executeWithoutResult(s->{
          JushuitanOrderAccess.requireOrder(db.state(true), orderId, actor);
          var record=load(orderId,true);
          JushuitanOrderAccess.requireShipment(record, actor);
          if(record==null || !record.path("environment").asText().equals(sandbox?"sandbox":"production"))return;
          var details=db.object().put("requestedChangeId",input.path("id").asText().substring(0,Math.min(80,input.path("id").asText().length())))
              .put("reason",input.path("reason").asText().substring(0,Math.min(200,input.path("reason").asText().length())))
              .put("result",error instanceof ApiException?error.getMessage():"保存失败，确认和流水未完成，请核对后重试");
          var attempt=details.putObject("attempt");
          for(String field:List.of("id","fingerprint","version","reason","amount","method","reference"))if(input.has(field)){
            String value=input.path(field).isValueNode()?input.path(field).asText():input.path(field).toString();
            attempt.put(field,value.substring(0,Math.min(field.equals("reason")?200:120,value.length())));
          }
          externalEvent(record,"ATTEMPT_FAILED",actor.name(),record.path("externalDifference"),details);store(record);
        });
      }catch(RuntimeException auditFailure){error.addSuppressed(auditFailure);}
      throw error;
    }
  }

  private static boolean alreadyConfirmed(JsonNode record, JsonNode input, Actor actor) {
    var marker = record.path("executionApproval");
    return JushuitanConfirmation.confirmed(record) && "CONFIRMED".equals(marker.path("status").asText())
        && actor.name().equals(marker.path("confirmedBy").asText()) && input.path("id").equals(marker.path("changeId"))
        && input.path("fingerprint").equals(marker.path("fingerprint")) && input.path("version").equals(marker.path("version"));
  }

  private static void requireObservedVersion(JsonNode record, JsonNode input) {
    var change = record.path("externalDifference");
    require(JushuitanConfirmation.applies(record) && input.path("id").equals(change.path("id"))
        && input.path("fingerprint").equals(change.path("fingerprint")) && input.path("version").equals(record.path("editVersion")),
        "聚水潭内容或进度已变化，请重新核对聚水潭后再确认");
  }

  private JsonNode confirmObserved(String orderId, JsonNode input, Actor actor) {
    for (String key : List.of("id", "fingerprint", "version"))
      require(input.path(key).isTextual() && !input.path(key).asText().isBlank(), "缺少变更版本，请重新核对聚水潭");
    var prior = shipmentForActor(orderId, actor);
    require(prior != null && orderId.equals(prior.path("orderId").asText()), "订单执行记录已不存在");
    if (alreadyConfirmed(prior, input, actor)) return shipmentResponse(prior, actor);
    requireObservedVersion(prior, input);
    // The browser supplies only the version it saw. Always read the contents from JST again.
    var fresh = sync(orderId, false, true);
    var result = tx.execute(s -> {
      var state = (ObjectNode) db.state(true);
      var record = load(orderId, true);
      require(record != null && orderId.equals(record.path("orderId").asText()), "订单记录已不存在");
      JushuitanOrderAccess.requireOrder(state, orderId, actor);
      JushuitanOrderAccess.requireShipment(record, actor);
      var creator = OrderSubmitter.requireOperator(db, orderId, actor);
      if (alreadyConfirmed(record, input, actor)) return record;
      require(record.path("updatedAt").equals(fresh.path("updatedAt")), "订单状态已更新，请重新核对聚水潭");
      requireObservedVersion(record, input);
      var rows = db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=? AND status='APPROVED' FOR UPDATE", orderId);
      require(rows.size() == 1, "需先完成原销售订单审批");
      var original = db.parse(rows.getFirst().get("payload").toString());
      require(orderId.equals(original.path("orderId").asText()) && "APPROVED".equals(original.path("status").asText())
          && !original.path("uuid").asText().isBlank() && !original.path("instanceCode").asText().isBlank()
          && (!record.path("creditFulfillment").asBoolean() || original.path("uuid").equals(record.path("approvalUuid")))
          && !original.hasNonNull("nativeModificationPending") && !original.hasNonNull("cancelRequestedBy")
          && !Set.of("PENDING", "SYNCING", "REVIEW").contains(original.at("/nativeModification/applicationStatus").asText()),
          "原订单审批已变更或有未完成的修改、撤回，请先核对");
      FeishuOrderNotesApprovalService.requireNoPending(db, orderId);
      requireNoPendingReceipt(orderId);
      var order = ExternalCreditChange.order(state, orderId);
      var effective = JushuitanConfirmation.candidate(mapper, record, state, sandbox ? "sandbox" : "production");
      var marker = JushuitanConfirmation.marker(mapper, record, original, effective, actor.name());
      marker.put("confirmedAs",creator.authority(actor)).put("operatorRole",actor.role());
      return commitCreditExecution(state, record, order, effective, marker, actor.name(),
          (creator.isCreator(actor) ? "建单人" : "管理员") + "确认聚水潭变更");
    });
    return shipmentResponse(result, actor);
  }

  private JsonNode confirmExternalOnce(String orderId, JsonNode input, Actor actor) {
    actor.require("business.write");actor.require("order.approve");
    var prior=load(orderId,false);require(prior!=null,"该订单尚未提交聚水潭");
    require(prior.path("environment").asText().equals(sandbox?"sandbox":"production"),"订单环境不一致");
    for(var history:prior.path("externalChanges"))
      if(history.path("id").asText().equals(input.path("id").asText()) && history.path("status").asText().equals("CONFIRMED"))return publicRecord(prior);
    // Fresh authoritative read before any approval, receipt or baseline update.
    sync(orderId);
    var preview=load(orderId,false);
    if(preview!=null && preview.path("externalDifference").path("kind").asText().equals("CONTENT")
        && !preview.path("externalDifference").path("before").path("wms_co_id").equals(preview.path("externalDifference").path("after").path("wms_co_id")))
      requireWarehouse(preview.path("externalDifference").path("after").path("wms_co_id").asLong());
    var result=tx.execute(s -> {
      JushuitanOrderAccess.requireOrder(db.state(true), orderId, actor);
      var record=load(orderId,true);require(record!=null,"订单记录已不存在");
      JushuitanOrderAccess.requireShipment(record, actor);
      for(var history:record.path("externalChanges"))
        if(history.path("id").asText().equals(input.path("id").asText()) && history.path("status").asText().equals("CONFIRMED"))return record;
      require(!record.has("syncError") && record.path("externalReadVerified").asBoolean(),"同步失败或未找到订单，不能确认外部变更");
      require(!record.path("busy").asBoolean(),"订单正在处理，请稍后核对");
      require(!record.path("amendment").isObject() || Set.of("COMPLETE","ABANDONED").contains(record.path("amendment").path("status").asText()),"请先完成CRM关联变更单");
      require(!Set.of("PENDING","UNKNOWN").contains(record.path("change").path("status").asText()),"CRM变更结果尚未核对");
      var candidate=record.path("externalDifference");
      require(candidate.isObject() && candidate.path("id").asText().equals(input.path("id").asText())
          && candidate.path("fingerprint").asText().equals(input.path("fingerprint").asText())
          && record.path("editVersion").asText().equals(input.path("version").asText()),"聚水潭内容或进度已变化，请刷新后重新确认");
      require(!candidate.path("status").asText().equals("BLOCKED") && candidate.path("blockedReasons").isEmpty(),"该差异不能直接采纳，请先处理提示的问题");
      var diff=(ObjectNode)candidate;
      require(!record.path("creditFulfillment").asBoolean(), "账期订单变更须经飞书审批，不能直接采纳");
      var approval = authorized(record, db.state(true), "FULL_PAYMENT");
      require(approval.path("changeId").equals(diff.path("id")) && approval.path("fingerprint").equals(diff.path("fingerprint")),
          "当前差异与已批准的变更不一致，须重新核对审批");
      require(!NativeModificationSync.closed(record), "已有出库记录，请先人工核对仓库和售后");
      String reason=input.path("reason").asText().trim();require(!reason.isBlank()&&reason.length()<=200,"请填写核对原因（不超过200字）");
      var delta=new java.math.BigDecimal(diff.path("difference").asText());
      boolean firstApproval=!diff.has("approvedAt");
      if(firstApproval)diff.put("approvedAt",CrmRepository.now()).put("approvedBy",actor.name()).put("reason",reason);
      if(delta.signum()!=0 && !input.hasNonNull("amount")) {
        diff.put("status","AWAITING_FUNDS");
        if(firstApproval)externalEvent(record,"APPROVED",actor.name(),diff,db.object().put("result","核准完成，等待实际补收或退款登记"));
        store(record);db.audit(actor.name(),"核准聚水潭外部变更，等待实际差额流水："+diff.path("id").asText());return record;
      }
      if(firstApproval)externalEvent(record,"APPROVED",actor.name(),diff,null);
      if(delta.signum()!=0) {
        actor.require("payment.write");
        java.math.BigDecimal amount;
        try{amount=new java.math.BigDecimal(input.path("amount").asText());}catch(Exception e){throw new ApiException("请登记已实际完成的补收或退款金额");}
        require(amount.compareTo(delta.abs())==0,"登记金额须与外部变更差额完全一致");
        String method=input.path("method").asText().trim(),reference=input.path("reference").asText().trim();
        require(!reference.isBlank()&&reference.length()<=100,"请填写银行/支付流水号");
        require(!method.equals("预收款核销")&&!db.rows("SELECT id FROM payment_methods WHERE name=? AND status='启用'",method).isEmpty(),"请选择已启用的收退款方式");
        var order=diff.path("effectiveOrder");var receipt=db.object().put("id",diff.path("id").asText()+"-FUNDS").put("order",orderId)
            .put("customerId",order.path("customerId").asText()).put("customer",order.path("customer").asText()).put("type","订单变更")
            .put("amendmentId",diff.path("id").asText()).put("amount",delta).put("method",method).put("reference",reference)
            .put("operator",actor.name()).put("time",CrmRepository.now());
        db.receipt(receipt);diff.set("settlement",receipt.deepCopy());
        externalEvent(record,"SETTLEMENT_RECORDED",actor.name(),diff,null);
      }
      updateExecutionRequest(record, diff.path("after"));
      if(diff.path("coreChanged").asBoolean()) {
        var effective=(ObjectNode)diff.path("effectiveOrder").deepCopy();effective.set("paid",effective.path("total"));
        record.set("effectiveOrder",effective);
      }
      approval.put("applicationStatus","APPLIED").put("appliedAt",CrmRepository.now()).put("updatedAt",CrmRepository.now()).remove("applicationMessage");
      diff.set("approval", approvalSummary(approval));
      diff.put("confirmedAt",CrmRepository.now()).put("confirmedBy",actor.name()).put("confirmationReason",reason);
      archiveExternal(record,diff,"CONFIRMED");record.remove("externalDifference");
      event(record,"已确认聚水潭外部变更："+diff.path("id").asText());store(record);
      db.audit(actor.name(),"确认聚水潭外部变更："+orderId+" / "+diff.path("id").asText()+" / "+reason);
      return record;
    });
    return shipmentResponse(publicRecord(result), actor);
  }

  private String safe(String text) { return text.replaceAll("[\\r\\n]", " ").substring(0, Math.min(200, text.length())); }

  ArrayNode pages(String path, ObjectNode request, String key) {
    ArrayNode rows = mapper.createArrayNode();
    for (int page = 1; page <= 20; page++) {
      request.put("page_index", page).put("page_size", 50);
      var result = data(client.query(path, request));
      require(result.path(key).isArray(), "聚水潭返回的查询数据格式异常");
      for (var row : result.path(key)) rows.add(row);
      if (!result.path("has_next").asBoolean()) return rows;
    }
    throw new ApiException("分页未完成，本次状态未覆盖，请稍后重试");
  }

  public synchronized JsonNode sync(String orderId, Actor actor) {
    actor.require("business.write");
    requireShipmentAccess(orderId, actor);
    return shipmentResponse(sync(orderId), actor);
  }

  public synchronized JsonNode sync(String orderId) {
    return sync(orderId, false, false);
  }

  synchronized JsonNode syncNativeModification(String orderId) {
    return sync(orderId, true, true);
  }

  private JsonNode sync(String orderId, boolean nativeEdit, boolean requireFresh) {
    ObjectNode record = load(orderId, false);
    require(record != null, "该订单尚未提交聚水潭");
    require(record.path("environment").asText().equals(sandbox ? "sandbox" : "production"), "当前环境与订单绑定环境不一致");
    require(!record.path("busy").asBoolean() || Instant.now().toEpochMilli() - record.path("startedAt").asLong() > 120000,
        "订单正在推送，请稍后同步");
    String originalUpdatedAt = record.path("updatedAt").asText();
    String originalEditVersion = record.path("editVersion").asText();
    record.put("externalReadVerified",false);
    try {
      reconcileAmendment(record);
      var params = db.object().put("shop_id", record.path("request").path("shop_id").asLong());
      params.putArray("so_ids").add(record.path("soId").asText());
      var orders = pages("/open/orders/single/query", params, "orders");
      // Cancelled credit orders may already have moved to the ERP archive.
      // Never replace an active result or use archive lookup for an unbound upload.
      if (orders.isEmpty() && record.path("creditFulfillment").asBoolean() && record.path("oId").asLong() > 0
          && !record.path("confirmedRejected").asBoolean())
        orders = pages("/open/orders/single/query", params.deepCopy().put("archive", true), "orders");
      if (orders.isEmpty()) {
        if (record.path("creditFulfillment").asBoolean() && record.path("confirmedRejected").asBoolean()
            && "FAILED".equals(record.path("status").asText()))
          record.put("message", "聚水潭已明确拒绝原账期单，可由有权限人员核对后沿用原请求重试");
        else if (record.path("creditFulfillment").asBoolean() && record.path("upstreamAttempted").asBoolean())
          record.put("status", "UNKNOWN").put("message", "原账期单暂未查询到，保留原单号继续核对，不会另建订单");
        else if (Instant.now().toEpochMilli() - record.path("startedAt").asLong() > 60000
            && Set.of("UNKNOWN", "SUBMITTING", "FAILED").contains(record.path("status").asText()))
          record.put("status", "FAILED").put("message", "本次查询未找到订单，可沿用原单号重试");
        else record.put("message", "本次查询未找到订单，保留原状态，请稍后再次核对");
      } else {
        if (orders.size() == 1) record.put("nativeStatus", orders.get(0).path("status").asText());
        else record.remove("nativeStatus");
        reconcileChange(record, orders);
        if (record.path("amendment").path("status").asText().equals("WAIT_CANCEL")) reconcileAmendment(record);
        var outs = pages("/open/orders/out/simple/query", params, "datas");
        if (nativeEdit || (record.path("creditFulfillment").asBoolean() && orders.size() == 1
            && "Cancelled".equals(orders.get(0).path("status").asText())))
          outs.addAll(pages("/open/orders/out/simple/query", params.deepCopy().put("archive", true), "datas"));
        record.set("shipments", JushuitanShipmentSummary.shipments(mapper, outs, orders));
        var actualWarehouses = mapper.createArrayNode();
        boolean warehouseMismatch = false;
        for (var upstream : orders) {
          long actual = upstream.path("wms_co_id").asLong();
          if (actual > 0) {
            actualWarehouses.add(actual);
            if (record.path("request").path("wms_co_id").asLong() > 0
                && actual != record.path("request").path("wms_co_id").asLong()) warehouseMismatch = true;
          }
        }
        record.set("actualWarehouseIds", actualWarehouses);
        record.put("warehouseMismatch", warehouseMismatch);
        var summary = JushuitanShipmentSummary.status(orders, record.path("shipments"), record.path("request").path("items"));
        record.put("status", summary);
        if (orders.size()==1 && (record.path("oId").asLong()==0 || record.path("oId").asLong()==orders.get(0).path("o_id").asLong()))
          record.put("oId", orders.get(0).path("o_id").asLong());
        detectExternalDifference(record, orders, outs);
        record.put("externalReadVerified",true);
        String message = summary.equals("EXCEPTION") ? orders.get(0).path("question_desc").asText("聚水潭订单异常") : "已同步聚水潭最新状态";
        if (warehouseMismatch) message = "发货仓库与CRM手工选择不一致，请在聚水潭核对后再发货；" + message;
        record.put("message", safe(message));
      }
      record.put("busy", false).put("lastSyncedAt", CrmRepository.now());
      record.remove("syncError");
      event(record, record.path("message").asText());
    } catch (Exception e) {
      record.put("syncError", e instanceof ApiException ? e.getMessage() : "同步暂未完成，已保留上次状态");
      event(record, record.path("syncError").asText());
    }
    var saved = tx.execute(s -> {
      db.lockState();
      var current = load(orderId, true);
      if (current == null || !current.path("updatedAt").asText().equals(originalUpdatedAt)
          || !current.path("editVersion").asText().equals(originalEditVersion)) return current;
      if (CreditReplacement.isCredit(record.path("amendment"))
          && "COMPLETE".equals(record.at("/amendment/status").asText())
          && !"COMPLETE".equals(current.at("/amendment/status").asText())) {
        CreditReplacement.commitTask(db,(ObjectNode)db.state(true),record);
      }
      OrderRevisionService.finishLinkedCancellation(db, record);
      store(record); return record;
    });
    require(saved != null, "订单同步记录已不存在");
    if (requireFresh) require(saved == record, "核对期间聚水潭订单有更新，稍后重新核对");
    return publicRecord(saved);
  }

  @Scheduled(fixedDelayString = "${CRM_JST_POLL_MS:60000}", initialDelay = 30000)
  public void poll() {
    if (!client.configured()) return;
    // Rotate oldest checked records, bounding each polling cycle.
    for (var row : db.rows("SELECT order_id,payload FROM jst_shipments WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.environment'))=? ORDER BY updated_at LIMIT 10", sandbox ? "sandbox" : "production")) {
      var record = db.parse(row.get("payload").toString());
      if (!record.path("environment").asText().equals(sandbox ? "sandbox" : "production")) continue;
      try { sync(row.get("order_id").toString()); } catch (Exception ignored) { /* Next poll reconciles interrupted attempts. */ }
    }
  }
}
