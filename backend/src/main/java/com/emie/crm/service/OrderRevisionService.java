package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Retire a proven-unsent task or archive a cancelled ERP execution before editing its CRM order. */
@Service
public class OrderRevisionService {
  private static final Set<String> STOPPED = Set.of("REJECTED", "CANCELED", "DELETED");
  private static final Set<String> ACCEPTED = Set.of("ACCEPTED", "EXCEPTION", "CANCELLED");
  private static final String ROWS = "SELECT payload FROM order_revisions WHERE order_id=? ORDER BY revision_no DESC";
  private final CrmRepository db;
  private final BusinessService business;
  private final JushuitanService jst;
  private final TransactionTemplate tx;

  public OrderRevisionService(CrmRepository db, BusinessService business, JushuitanService jst,
      PlatformTransactionManager manager) {
    this.db = db; this.business = business; this.jst = jst; this.tx = new TransactionTemplate(manager);
  }

  public ObjectNode history(String orderId, Actor actor) {
    actor.require("business.read");
    var state = db.state(false);
    TaxOrderAccess.requireVisible(order(state, orderId), actor);
    var result = db.object().put("canReopen", false).put("canEditCore", false)
        .put("editMode", "BLOCKED").put("reason", "").put("nextStep", "");
    var records = records(db, orderId, false);
    var rows = result.putArray("rows");
    records.stream().filter(record -> !actor.shopRestricted() || TaxOrderAccess.visible(record.path("oldOrder"), actor))
        .forEach(record -> rows.add(publicRevision(db, record)));
    if (!records.isEmpty() && "DRAFT".equals(records.getFirst().path("status").asText())
        && (!actor.shopRestricted() || TaxOrderAccess.visible(records.getFirst().path("oldOrder"), actor))) result.set("activeRevision", publicRevision(db, records.getFirst()));
    else result.putNull("activeRevision");
    if (!actor.permissions().contains("business.write")) return result.put("reason", "当前账号没有修改订单权限");
    try {
      requireWriter(db, actor);
      if (!records.isEmpty() && "DRAFT".equals(records.getFirst().path("status").asText())) {
        requireRevisionOrder(db, order(state, orderId));
        result.put("canReopen", true).put("canEditCore", true).put("editMode", "ACTIVE_REVISION")
            .put("nextStep", "已进入修改，可保存草稿或重新提交审批");
      } else {
        var eligibility = eligible(orderId, state, false);
        boolean direct = "DIRECT".equals(eligibility.mode());
        result.put("canReopen", !direct).put("canEditCore", direct).put("editMode", direct ? "DIRECT" : "REVISION")
            .put("nextStep", direct ? "原订单尚无 ERP 执行任务，可直接修改后重新提交"
                : "UNSENT".equals(eligibility.mode()) ? "确认原任务从未上传，归档旧任务后即可修改并重新提交"
                : "核对原 ERP 单已取消且无出库及资金记录后，开始修改并重新提交");
      }
    } catch (ApiException blocked) { result.put("reason", blocked.getMessage()).put("nextStep", blocked.getMessage()); }
    return result;
  }

  public ObjectNode reopen(String orderId, JsonNode input, Actor actor) {
    requireWriter(db, actor);
    var initial = db.state(false);
    TaxOrderAccess.requireVisible(order(initial, orderId), actor);
    require(input.path("revision").isIntegralNumber() && input.path("revision").canConvertToLong()
        && input.path("revision").asLong() >= 0, "业务数据版本无效，请刷新订单后重试");
    var existing = records(db, orderId, false);
    if (!existing.isEmpty() && "DRAFT".equals(existing.getFirst().path("status").asText())) {
      return tx.execute(s -> {
        var state = db.state(true); requireWriter(db, actor);
        var current = records(db, orderId, true);
        require(!current.isEmpty() && "DRAFT".equals(current.getFirst().path("status").asText()), "修订状态已变化，请刷新订单");
        requireRevisionOrder(db, order(state, orderId));
        return response(current.getFirst(), actor);
      });
    }
    var snapshot = eligible(orderId, initial, false);
    requireVersion(input, snapshot.state());
    // No database locks are held while querying the real ERP cancellation/outbound evidence.
    if ("CANCELLED_ERP".equals(snapshot.mode())) jst.verifyCancelledCreditRevision(snapshot.shipment());
    return tx.execute(s -> {
      var state = db.state(true); requireWriter(db, actor);
      var revisions = records(db, orderId, true);
      if (!revisions.isEmpty() && "DRAFT".equals(revisions.getFirst().path("status").asText())) {
        requireRevisionOrder(db, order(state, orderId));
        return response(revisions.getFirst(), actor);
      }
      requireVersion(input, state);
      var current = eligible(orderId, state, true);
      require(snapshot.order().equals(current.order()) && snapshot.approval().equals(current.approval())
          && Objects.equals(snapshot.task(), current.task()) && Objects.equals(snapshot.shipment(), current.shipment())
          && snapshot.mode().equals(current.mode()),
          "订单、审批或聚水潭进度已变化，请刷新后重新核对取消状态");
      if ("DIRECT".equals(current.mode())) {
        var result = db.object().put("editMode", "DIRECT"); result.putNull("revision");
        result.set("state", TaxOrderAccess.visibleState(business.state(), actor)); return result;
      }
      int number = revisions.isEmpty() ? 1 : revisions.getFirst().path("revisionNo").asInt() + 1;
      var revision = db.object().put("id", "REV-" + UUID.randomUUID()).put("orderId", orderId)
          .put("revisionNo", number).put("status", "DRAFT").put("createdAt", CrmRepository.now())
          .put("createdBy", actor.name()).put("newSoId", JushuitanOrderIdentity.createRevision(current.order(), number))
          .put("oldSoId", current.task().path("soId").asText()).put("originType", current.mode());
      if ("CANCELLED_ERP".equals(current.mode())) revision.put("oldOId", current.shipment().path("oId").asLong())
          .put("cancellationVerifiedAt", CrmRepository.now());
      else if (!revisions.isEmpty()) {
        var origin = revisionOrigin(revisions.getFirst());
        if (origin != null) revision.set("executionOriginShipment", origin);
      }
      revision.set("oldOrder", current.order().deepCopy()); revision.set("oldApproval", current.approval().deepCopy());
      revision.set("oldTask", current.task().deepCopy());
      if (current.shipment() != null) revision.set("oldShipment", current.shipment().deepCopy());
      db.jdbc().update("INSERT INTO order_revisions(id,order_id,revision_no,status,payload) VALUES(?,?,?,?,?)",
          revision.path("id").asText(), orderId, number, "DRAFT", db.encode(revision));
      require(db.jdbc().update("DELETE FROM jst_credit_pushes WHERE order_id=?", orderId) == 1, "原推送任务已变化");
      if (current.shipment() != null)
        require(db.jdbc().update("DELETE FROM jst_shipments WHERE order_id=?", orderId) == 1, "原聚水潭记录已变化");
      var approval = current.approval().deepCopy();
      approval.remove(List.of("creditPush", "creditPushPolicyVersion", "creditPushProducts", "creditPushEnvironment", "creditPushAccountingMode"));
      db.jdbc().update("UPDATE feishu_order_approvals SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
          db.encode(approval), orderId);
      ((ObjectNode) state).put("revision", state.path("revision").asLong() + 1); db.state(state);
      db.audit(actor.name(), ("UNSENT".equals(current.mode()) ? "归档未发送任务并修改：" : "重开驳回订单修订：") + OrderNumbers.display(current.order()),
          db.object().put("type", "ORDER_REVISION_OPENED").put("orderId", orderId)
              .put("revisionId", revision.path("id").asText()).put("oldSoId", revision.path("oldSoId").asText())
              .put("newSoId", revision.path("newSoId").asText()));
      return response(revision, actor);
    });
  }

  private ObjectNode response(JsonNode revision, Actor actor) {
    if (actor.shopRestricted()) TaxOrderAccess.requireVisible(revision.path("oldOrder"), actor);
    var result = db.object().put("editMode", "ACTIVE_REVISION");
    result.set("state", TaxOrderAccess.visibleState(business.state(), actor));
    result.set("revision", publicRevision(db, revision)); return result;
  }

  public ObjectNode cancelApproved(String id, JsonNode input, Actor actor) {
    String reason = input.path("reason").asText("").strip();
    require(input.path("reason").isTextual() && !reason.isEmpty() && reason.length() <= 200, "请填写取消原因，最多200字");
    require(input.path("revision").isIntegralNumber() && input.path("revision").canConvertToLong(), "请刷新订单后重试");
    var snapshot = cancellationCandidate(id, input, actor, false);
    jst.verifyCancelledCreditRevision(snapshot.shipment());
    return tx.execute(transaction -> {
      var current = cancellationCandidate(id, input, actor, true);
      require(snapshot.order().equals(current.order()) && snapshot.approval().equals(current.approval())
          && snapshot.task().equals(current.task()) && snapshot.shipment().equals(current.shipment()),
          "订单、审批或聚水潭记录已变化，请刷新后重新核对");
      var creator = OrderSubmitter.requireOperator(db, id, actor);
      commitCancellation(db, current, actor.name(), actor.role(), creator.authority(actor), reason);
      return db.object().put("orderId", id).put("status", "已取消");
    });
  }

  private static void commitCancellation(CrmRepository db, Eligibility current, String operator, String role,
      String authority, String reason) {
    String id = current.order().path("id").asText();
    var state = (ObjectNode) current.state();
    var order = current.order();
    var audit = db.object().put("type", "ORDER_CANCELED").put("source", "CRM").put("orderId", id)
        .put("reason", reason).put("instanceCode", current.approval().path("instanceCode").asText())
        .put("soId", current.shipment().path("soId").asText()).put("oId", current.shipment().path("oId").asLong());
    if (current.shipment().at("/change/cancelCrm").asBoolean())
      audit.put("shipmentChangeId", current.shipment().at("/change/id").asText());
    if (appliedCancellation(current.shipment())) {
      audit.put("shipmentApprovalId", current.shipment().at("/externalApproval/id").asText())
          .put("shipmentChangeId", current.shipment().at("/change/id").asText());
    }
    audit.setAll(OrderChangeAudit.identity(db,order,role));
    audit.put("requestedBy",operator).put("operator",operator).put("confirmedAs",authority).put("stage","CONFIRMED")
        .put("signerName",FeishuChangeVerification.signerName(order)).put("actionLabel","取消销售订单");
    var before = OrderChangeAudit.scope(order).put("status",order.path("status").asText());
    audit.set("before",before);
    order.put("status", "已取消").put("approvedCancellationAt", CrmRepository.now()).put("updated", java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    audit.set("after",before.deepCopy().put("status",order.path("status").asText()));
    audit.putArray("changes").addObject().put("field","status")
        .put("before",before.path("status").asText()).put("after",order.path("status").asText());
    state.put("revision", state.path("revision").asLong() + 1);
    db.state(state);
    db.audit(operator, "取消已批准订单：" + OrderNumbers.display(order), audit);
    db.publish(new SalesTargetUpdates.Changed());
  }

  // Polling may complete a linked cancellation only with the original authorized CRM request.
  static void finishLinkedCancellation(CrmRepository db, ObjectNode shipment) {
    var change = shipment.path("change");
    if (!change.path("cancelCrm").asBoolean() || change.hasNonNull("crmResult")
        || !"CONFIRMED".equals(change.path("status").asText())
        || !"CANCELLED".equals(shipment.path("status").asText())
        || !shipment.path("externalReadVerified").asBoolean() || shipment.hasNonNull("syncError")) return;
    var journal = (ObjectNode) change;
    String id = shipment.path("orderId").asText();
    Eligibility candidate;
    try {
      var state = db.state(true);
      var creator = OrderSubmitter.load(db, List.of(id)).get(id);
      require(change.path("acknowledged").asBoolean() && "CANCEL".equals(change.path("kind").asText())
          && creator != null && creator.matchesAuthority(change, change.path("confirmedBy").asText()),
          "取消请求或身份无法核实，请原提交人或管理员核对后确认作废");
      var order = order(state, id);
      require(OrderEditorService.token(order).equals(change.path("orderVersion").asText()), "原订单已变化，请原提交人或管理员核对");
      var actual = shipment.at("/lastExternalObservation/orders/0");
      require(shipment.at("/lastExternalObservation/orders").size() == 1
          && actual.path("so_id").equals(shipment.path("soId"))
          && actual.path("o_id").asLong() == shipment.path("oId").asLong()
          && actual.path("shop_id").asLong() == shipment.at("/request/shop_id").asLong()
          && "Cancelled".equals(actual.path("status").asText()), "聚水潭取消结果不唯一或身份不一致");
      candidate = validateCancellation(db, state, order, shipment, true, true);
      require(change.path("approvalVersion").asText().equals(approvalVersion(candidate.approval())), "原飞书审批已变化");
    } catch (ApiException blocked) {
      journal.put("crmResult", "REVIEW").put("message", "聚水潭已取消，CRM 尚未作废。"+blocked.getMessage());
      return;
    }
    commitCancellation(db, candidate, change.path("operator").asText(), change.path("operatorRole").asText(),
        change.path("confirmedBy").asText(), change.path("reason").asText());
    journal.put("crmResult", "CANCELLED").put("message", "聚水潭和 CRM 订单均已取消");
  }

  private static boolean appliedCancellation(JsonNode shipment) {
    var approval = shipment.path("externalApproval");
    return "SHIPMENT_ACTION".equals(approval.path("approvalMode").asText())
        && "APPROVED".equals(approval.path("status").asText()) && "APPLIED".equals(approval.path("applicationStatus").asText())
        && "CANCEL".equals(approval.at("/action/kind").asText()) && "CANCEL".equals(shipment.at("/change/kind").asText())
        && !approval.path("id").asText().isBlank() && approval.path("id").equals(shipment.at("/change/approval/id"));
  }

  private static String approvalVersion(JsonNode approval) {
    return OrderEditorService.token(approval.<ObjectNode>deepCopy().retain("uuid", "instanceCode", "orderId"));
  }

  static void authorizeSaleCancellation(CrmRepository db, JsonNode state, ObjectNode shipment, Actor actor, ObjectNode change) {
    requireWriter(db, actor);
    var order = order(state, shipment.path("orderId").asText());
    TaxOrderAccess.requireVisible(order, actor);
    var candidate = validateCancellation(db, state, order, shipment, true, false);
    var creator = OrderSubmitter.requireOperator(db, shipment.path("orderId").asText(), actor);
    change.put("cancelCrm", true).put("confirmedBy", creator.authority(actor)).put("operatorRole",actor.role())
        .put("submitterAccount",creator.account())
        .put("orderVersion", OrderEditorService.token(order)).put("approvalVersion", approvalVersion(candidate.approval()));
  }

  private Eligibility cancellationCandidate(String id, JsonNode input, Actor actor, boolean lock) {
    var state = db.state(lock);
    requireWriter(db, actor);
    var order = order(state, id);
    TaxOrderAccess.requireVisible(order, actor);
    jst.requireCancellationOperator(id, actor);
    requireVersion(input, state);
    return validateCancellation(db, state, order, document("jst_shipments", id, lock), lock, true);
  }

  private static Eligibility validateCancellation(CrmRepository db, JsonNode state, ObjectNode order,
      ObjectNode shipment, boolean lock, boolean cancelled) {
    String id = order.path("id").asText();
    require("已批准".equals(order.path("status").asText()), "仅可取消已批准的订单");
    requireUnpaidCreditOrder(db, order);
    var approval = document(db, "feishu_order_approvals", id, lock);
    var task = document(db, "jst_credit_pushes", id, lock);
    require(approval != null && "APPROVED".equals(approval.path("status").asText())
        && id.equals(approval.path("orderId").asText()) && !approval.path("instanceCode").asText().isBlank()
        && !approval.hasNonNull("nativeModificationPending") && !approval.hasNonNull("cancelRequestedBy")
        && task != null && !approval.path("uuid").asText().isBlank()
        && approval.path("uuid").equals(task.path("approvalUuid")), "原审批或推单关联不一致，请先核对");
    require(shipment != null && shipment.path("creditFulfillment").asBoolean(), "请核对账期发货记录");
    if (cancelled) cancelledExecution(id, state, order, approval, task, shipment);
    else {
      require(Set.of("ACCEPTED","EXCEPTION").contains(shipment.path("status").asText())
          && shipment.path("shipments").isEmpty() && shipment.at("/lastExternalObservation/outbounds").isEmpty(),
          "发货状态已变化，请核对出库记录");
      requireExecutionIdentity(id, task, shipment);
    }
    require(task.path("submissionId").equals(shipment.path("submissionId"))
        && !task.path("submissionId").asText().isBlank(), "推单记录与发货记录不一致，请先核对");
    require(order.hasNonNull("paid") && shipment.path("externalReadVerified").asBoolean()
        && shipment.path("shipments").isArray() && shipment.at("/lastExternalObservation/outbounds").isArray(),
        "请先同步聚水潭取消和出库状态");
    for (var event : shipment.path("externalTimeline"))
      require(event.at("/observation/outbounds").isEmpty(), "历史记录中存在出库，不能取消");
    if (lock) FeishuOrderNotesApprovalService.requireNoPending(db, id);
    return new Eligibility(state, order, approval, task, shipment, "CANCEL");
  }

  private Eligibility eligible(String id, JsonNode state, boolean lock) {
    require(!id.isBlank() && id.length() <= 191, "订单编号无效");
    var order = order(state, id); requireRevisionOrder(db, order);
    require("草稿".equals(order.path("status").asText()), "仅审批已驳回、撤回或删除的草稿订单可重新编辑");
    var approval = document("feishu_order_approvals", id, lock);
    require(approval != null && STOPPED.contains(approval.path("status").asText())
        && !approval.path("uuid").asText().isBlank(), "请先同步确认飞书审批已驳回、撤回或删除");
    var task = document("jst_credit_pushes", id, lock);
    var shipment = document("jst_shipments", id, lock);
    if (task == null) {
      require(shipment == null && records(db, id, lock).isEmpty() && !approval.hasNonNull("creditPush"),
          "原执行任务缺失但仍有历史关联，请人工核对后再修改");
      return new Eligibility(state, order, approval, null, null, "DIRECT");
    }
    if (neverUploadedTask(task)) {
      require(id.equals(task.path("orderId").asText()) && JushuitanOrderIdentity.valid(task.path("soId").asText(), task.path("orderSnapshot"))
          && JushuitanCreditPushPolicy.sameApprovedContents(task.path("orderSnapshot"), order)
          && !task.path("environment").asText().isBlank() && task.path("policyVersion").asInt() == 2
          && "ORDER_SUBMISSION".equals(task.path("trigger").asText()) && !task.path("submissionId").asText().isBlank(),
          "未发送任务的身份或冻结资料不一致，请人工核对");
      require(shipment == null || (neverUploadedShipment(shipment)
          && id.equals(shipment.path("orderId").asText()) && task.path("soId").equals(shipment.path("soId"))
          && task.path("environment").equals(shipment.path("environment"))
          && task.path("soId").equals(shipment.path("request").path("so_id"))),
          "原推单可能已发送或正在执行，请先同步核对，不能直接修改");
      return new Eligibility(state, order, approval, task, shipment, "UNSENT");
    }
    return cancelledExecution(id, state, order, approval, task, shipment);
  }

  private static Eligibility cancelledExecution(String id, JsonNode state, ObjectNode order, ObjectNode approval,
      ObjectNode task, ObjectNode shipment) {
    require(shipment != null && shipment.path("creditFulfillment").asBoolean()
        && "CANCELLED".equals(shipment.path("status").asText())
        && "Cancelled".equals(shipment.path("nativeStatus").asText())
        && !shipment.path("busy").asBoolean() && !shipment.hasNonNull("syncError")
        && shipment.path("shipments").isEmpty() && shipment.path("lastExternalObservation").path("outbounds").isEmpty(),
        "请先在聚水潭取消原订单并同步确认，已有出库的订单不能执行此操作");
    require((!shipment.path("externalDifference").isObject() || cancelledContentDifference(shipment))
        && (!shipment.path("externalApproval").isObject() || ("已批准".equals(order.path("status").asText()) && appliedCancellation(shipment)))
        && (!shipment.path("change").isObject() || Set.of("CONFIRMED", "REJECTED").contains(shipment.path("change").path("status").asText()))
        && (!shipment.path("amendment").isObject() || Set.of("COMPLETE", "ABANDONED").contains(shipment.path("amendment").path("status").asText())),
        "原订单存在待处理变更，请先完成核对");
    requireExecutionIdentity(id, task, shipment);
    return new Eligibility(state, order, approval, task, shipment, "CANCELLED_ERP");
  }

  private static void requireExecutionIdentity(String id, ObjectNode task, ObjectNode shipment) {
    require(ACCEPTED.contains(task.path("status").asText()) && !task.path("busy").asBoolean()
        && task.path("leaseUntil").asLong() <= System.currentTimeMillis(), "原推单任务尚未完成");
    require(id.equals(task.path("orderId").asText()) && id.equals(shipment.path("orderId").asText())
        && task.path("soId").equals(shipment.path("soId")) && !task.path("soId").asText().isBlank()
        && task.path("environment").equals(shipment.path("environment"))
        && shipment.path("soId").equals(shipment.path("request").path("so_id"))
        && task.path("oId").isIntegralNumber() && task.path("oId").canConvertToLong() && task.path("oId").asLong() > 0
        && shipment.path("oId").isIntegralNumber() && shipment.path("oId").canConvertToLong()
        && task.path("oId").asLong() == shipment.path("oId").asLong(),
        "原订单的聚水潭身份不一致，请人工核对");
  }

  // A cancelled order's contents may be missing or changed in the ERP response.
  // Retiring that exact execution archives the difference, without adopting it.
  // Identity differences and pending change approvals remain blockers.
  private static boolean cancelledContentDifference(JsonNode shipment) {
    var observation = shipment.path("lastExternalObservation").path("orders");
    var actual = observation.path(0);
    return shipment.path("externalReadVerified").asBoolean()
        && Set.of("CONTENT", "INVALID").contains(shipment.path("externalDifference").path("kind").asText())
        && observation.isArray() && observation.size() == 1
        && "Cancelled".equals(actual.path("status").asText())
        && actual.path("so_id").equals(shipment.path("soId"))
        && actual.path("o_id").asLong() == shipment.path("oId").asLong()
        && (!actual.hasNonNull("shop_id") || actual.path("shop_id").asLong() == shipment.path("request").path("shop_id").asLong());
  }

  private static boolean neverUploadedTask(JsonNode task) {
    return Set.of("WAITING_APPROVAL", "QUEUED", "BLOCKED", "FAILED", "PAUSED").contains(task.path("status").asText())
        && task.path("attempted").isBoolean() && !task.path("attempted").booleanValue()
        && !task.hasNonNull("oId") && !task.path("busy").asBoolean() && task.path("attemptId").asText().isBlank()
        && task.path("leaseUntil").asLong() <= System.currentTimeMillis();
  }

  private static boolean neverUploadedShipment(JsonNode shipment) {
    return shipment.path("creditFulfillment").asBoolean() && shipment.path("upstreamAttempted").isBoolean()
        && !shipment.path("upstreamAttempted").booleanValue() && !shipment.hasNonNull("oId")
        && !shipment.path("busy").asBoolean() && Set.of("FAILED", "BLOCKED", "PAUSED").contains(shipment.path("status").asText())
        && shipment.path("shipments").isEmpty() && shipment.path("lastExternalObservation").path("outbounds").isEmpty()
        && !shipment.hasNonNull("syncError") && !shipment.hasNonNull("externalDifference")
        && !shipment.hasNonNull("externalApproval") && !shipment.hasNonNull("change") && !shipment.hasNonNull("amendment");
  }

  private ObjectNode document(String table, String id, boolean lock) {
    return document(db, table, id, lock);
  }

  private static ObjectNode document(CrmRepository db, String table, String id, boolean lock) {
    var rows = db.rows("SELECT payload FROM " + table + " WHERE order_id=?" + (lock ? " FOR UPDATE" : ""), id);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private static ObjectNode order(JsonNode state, String id) {
    for (var value : state.path("orders")) if (id.equals(value.path("id").asText())) return (ObjectNode) value;
    throw new ApiException(404, "订单不存在");
  }

  private static void requireVersion(JsonNode input, JsonNode state) {
    if (input.path("revision").asLong() != state.path("revision").asLong()) throw new ApiException(409, "数据已被其他人更新，请刷新后重试");
  }

  private static void requireWriter(CrmRepository db, Actor actor) {
    actor.require("business.read"); actor.require("business.write");
    var rows = db.rows("SELECT r.permissions,COALESCE(p.status,'启用') AS status FROM users u LEFT JOIN user_profiles p ON p.name=u.name LEFT JOIN roles r ON r.name=u.role WHERE u.name=?", actor.name());
    require(!rows.isEmpty() && "启用".equals(rows.getFirst().get("status")) && rows.getFirst().get("permissions") != null,
        "当前账户已停用或权限已变化，请重新登录");
    var permissions = new HashSet<String>(); db.parse(rows.getFirst().get("permissions").toString()).forEach(p -> permissions.add(p.asText()));
    if (!permissions.containsAll(Set.of("business.read", "business.write"))) throw new ApiException(403, "当前账号没有修改订单权限");
  }

  private static void requireRevisionOrder(CrmRepository db, JsonNode order) {
    requireUnpaidCreditOrder(db, order);
    require(Set.of("草稿", "审批中").contains(order.path("status").asText()), "修订中的订单只能保存草稿或重新提交飞书审批");
  }

  private static void requireUnpaidCreditOrder(CrmRepository db, JsonNode order) {
    require("销售订单".equals(order.path("type").asText()) && !BusinessService.isTaxDeclaration(order)
        && !order.hasNonNull("deletedAt") && !LegacyHistoryPolicy.imported(order)
        && !JushuitanDocumentService.isSettlement(order) && JushuitanCreditPushPolicy.optedIn(order),
        "仅普通国内账期销售订单可修订，不能修改订单类型或移除账期推送");
    try { require(new BigDecimal(order.path("paid").asText("0")).signum() == 0, "已有实际收款的订单不能执行此操作，请先核对资金"); }
    catch (NumberFormatException invalid) { throw new ApiException("订单实收金额无效"); }
    String id = order.path("id").asText();
    require(db.rows("SELECT id FROM receipts WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.order'))=? OR JSON_UNQUOTE(JSON_EXTRACT(payload,'$.orderId'))=? LIMIT 1", id, id).isEmpty(),
        "已有收款或财务流水的订单不能执行此操作");
    require(!BusinessService.hasActiveReceiptApproval(db, id), "有待处理收款审批的订单不能执行此操作");
    require(db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=? UNION ALL SELECT order_id FROM jst_document_purchases WHERE order_id=? LIMIT 1", id, id).isEmpty(),
        "已关联聚水潭销售或采购单据的订单不能执行此操作");
  }

  private static List<ObjectNode> records(CrmRepository db, String id, boolean lock) {
    return db.rows(ROWS + (lock ? " FOR UPDATE" : ""), id).stream()
        .map(row -> (ObjectNode) db.parse(row.get("payload").toString())).toList();
  }

  private static ObjectNode publicRevision(CrmRepository db, JsonNode record) {
    var result = db.object();
    for (String key : List.of("id", "orderId", "revisionNo", "status", "oldSoId", "oldOId", "newSoId", "createdAt", "createdBy", "submittedAt", "cancellationVerifiedAt", "originType"))
      if (record.has(key)) result.set(key, record.path(key).deepCopy());
    result.put("operator", record.path("createdBy").asText());
    result.put("approvalStatus", record.path("oldApproval").path("status").asText());
    return result;
  }

  /** Called inside the state-locked submission transaction, before the new outbox insert. */
  static void registerTask(CrmRepository db, ObjectNode task, JsonNode order) {
    var records = records(db, order.path("id").asText(), true);
    if (records.isEmpty() || !"DRAFT".equals(records.getFirst().path("status").asText())) return;
    requireRevisionOrder(db, order);
    var revision = records.getFirst();
    require(JushuitanOrderIdentity.validRevision(revision.path("newSoId").asText(), order, revision.path("revisionNo").asInt())
        && task.path("policyVersion").asInt() == 2 && "ORDER_SUBMISSION".equals(task.path("trigger").asText())
        && !task.path("submissionId").asText().isBlank() && !task.path("approvalUuid").asText().isBlank(),
        "修订提交意图缺失，请刷新后重新提交");
    task.put("soId", revision.path("newSoId").asText()).put("revisionId", revision.path("id").asText());
    revision.put("status", "SUBMITTED").put("submittedAt", CrmRepository.now())
        .put("submissionId", task.path("submissionId").asText()).put("approvalUuid", task.path("approvalUuid").asText());
    revision.set("newOrder", order.deepCopy()); revision.set("newTask", task.deepCopy());
    require(db.jdbc().update("UPDATE order_revisions SET status='SUBMITTED',payload=? WHERE id=? AND status='DRAFT'",
        db.encode(revision), revision.path("id").asText()) == 1, "修订状态已变化，请刷新后重试");
  }

  /** Every actual replacement upload must recheck the archived old ERP cancellation. */
  static JsonNode executionOrigin(CrmRepository db, String orderId, String soId) {
    var latestRows = db.rows("SELECT payload FROM order_revisions WHERE order_id=? AND revision_no=(SELECT MAX(revision_no) FROM order_revisions WHERE order_id=?)", orderId, orderId);
    if (latestRows.isEmpty()) {
      require(!JushuitanOrderIdentity.isRevision(soId), "修订档案缺失，不能推送聚水潭");
      return null;
    }
    var matches = db.rows("SELECT payload FROM order_revisions WHERE order_id=? AND status='SUBMITTED' AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.newSoId'))=? ORDER BY revision_no DESC LIMIT 1", orderId, soId);
    var latest = db.parse(latestRows.getFirst().get("payload").toString());
    require(!matches.isEmpty() && "SUBMITTED".equals(latest.path("status").asText()) && soId.equals(latest.path("newSoId").asText())
        && JushuitanOrderIdentity.validRevision(soId, latest.path("newOrder"), latest.path("revisionNo").asInt()),
        "修订执行身份或状态不一致，不能推送聚水潭");
    return revisionOrigin(latest);
  }

  private static JsonNode revisionOrigin(JsonNode revision) {
    if ("UNSENT".equals(revision.path("originType").asText())) {
      require(neverUploadedTask(revision.path("oldTask"))
          && (!revision.hasNonNull("oldShipment") || neverUploadedShipment(revision.path("oldShipment"))),
          "未发送任务的修订档案缺少安全证据，不能推送");
      if (!revision.hasNonNull("executionOriginShipment")) return null;
      return cancelledOrigin(revision.path("executionOriginShipment"));
    }
    require(Set.of("", "CANCELLED_ERP").contains(revision.path("originType").asText()), "修订来源无效，不能推送");
    return cancelledOrigin(revision.path("oldShipment"));
  }

  private static JsonNode cancelledOrigin(JsonNode shipment) {
    require(shipment.isObject() && shipment.path("creditFulfillment").asBoolean()
        && "CANCELLED".equals(shipment.path("status").asText()) && "Cancelled".equals(shipment.path("nativeStatus").asText()),
        "修订档案缺少原 ERP 取消证据，不能推送");
    return shipment.deepCopy();
  }

  static List<JsonNode> backup(CrmRepository db) {
    return db.rows("SELECT payload FROM order_revisions ORDER BY order_id,revision_no").stream()
        .map(row -> db.parse(row.get("payload").toString())).toList();
  }

  static void protectOrders(CrmRepository db, Map<String, JsonNode> orders) {
    for (var row : db.rows("SELECT order_id,status FROM order_revisions")) {
      var order = orders.get(row.get("order_id").toString());
      require(order != null && !order.hasNonNull("deletedAt") && "销售订单".equals(order.path("type").asText())
          && !BusinessService.isTaxDeclaration(order) && JushuitanCreditPushPolicy.optedIn(order),
          "有修订历史的订单不能移除、变更类型、转为海外退税或移除账期推送");
      if ("DRAFT".equals(row.get("status"))) requireRevisionOrder(db, order);
    }
  }

  static void protectRestore(CrmRepository db, JsonNode saved, Map<String, JsonNode> orders) {
    require(saved.isMissingNode() || saved.isArray(), "订单修订备份格式无效");
    var supplied = new HashMap<String, JsonNode>();
    for (var record : saved) require(!record.path("id").asText().isBlank()
        && supplied.putIfAbsent(record.path("id").asText(), record) == null, "订单修订备份编号无效或重复");
    var current = backup(db);
    for (var record : current) require(orders.containsKey(record.path("orderId").asText())
        && record.equals(supplied.get(record.path("id").asText())), "备份缺少或修改了订单修订档案，请使用最新备份");
    require(current.size() == supplied.size(), "不能从备份导入未经核实的订单修订档案");
  }

  private record Eligibility(JsonNode state, ObjectNode order, ObjectNode approval, ObjectNode task, ObjectNode shipment, String mode) {}
}
