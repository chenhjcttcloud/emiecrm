package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import static com.emie.crm.service.FeishuChangeVerification.sameFields;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;

/** Only a demonstrably unsent submission can adopt new terms in place. No upload is initiated here. */
final class UnsentOrderEdit {
  private static final List<String> TERMS = List.of("items", "freight", "freeAmount", "total");

  private UnsentOrderEdit() {}

  // The editor has already read the shipment, revision and tax-transfer rows in the same transaction.
  static void requireEditable(CrmRepository db, JsonNode order, JsonNode originalApproval, JsonNode credit, boolean lock) {
    String id = order.path("id").asText();
    String suffix = lock ? " FOR UPDATE" : "";
    require(db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=? LIMIT 1" + suffix, id).isEmpty()
        && db.rows("SELECT order_id FROM jst_document_purchases WHERE order_id=? LIMIT 1" + suffix, id).isEmpty(),
        "已关联聚水潭销售或采购单据，请核对执行记录后办理变更");
    require(originalApproval != null && "APPROVED".equals(originalApproval.path("status").asText())
        && id.equals(originalApproval.path("orderId").asText()) && !originalApproval.hasNonNull("creditPush")
        && !originalApproval.hasNonNull("nativeModification") && !originalApproval.hasNonNull("nativeModificationPending")
        && !originalApproval.hasNonNull("cancelRequestedBy"), "请先核对原销售审批、变更记录或历史推单任务");
    if (!JushuitanCreditPushPolicy.optedIn(order)) {
      require(credit == null && !originalApproval.hasNonNull("creditPushPolicyVersion")
          && !JushuitanCreditPushPolicy.optedIn(originalApproval.path("orderSnapshot")), "订单已关联账期推送任务，请先核对");
      return;
    }
    requireUnsent(credit, id);
    require(!originalApproval.path("uuid").asText().isBlank()
        && originalApproval.path("uuid").equals(credit.path("approvalUuid"))
        && originalApproval.path("creditPushPolicyVersion").asInt() == JushuitanCreditPushPolicy.SUBMISSION_VERSION
        && originalApproval.path("creditPushEnvironment").equals(credit.path("environment"))
        && originalApproval.path("creditPushAccountingMode").equals(credit.path("accountingMode"))
        && JushuitanCreditPushPolicy.sameApprovedContents(credit.path("orderSnapshot"), order),
        "账期推送任务与原审批、当前订单或环境不一致，请先核对");

    // A second edit must build on the last applied change. The original sales approval remains immutable.
    if (credit.hasNonNull("orderEditApprovalId")) {
      var rows = db.rows("SELECT payload FROM feishu_order_notes_approvals WHERE id=? AND order_id=? AND status IN ('APPROVED','CONFIRMED')"
          + suffix, credit.path("orderEditApprovalId").asText(), id);
      require(rows.size() == 1, "未找到上次生效的订单修改记录");
      var previous = db.parse(rows.getFirst().get("payload").toString());
      require(authorized(previous) && "APPLIED".equals(previous.path("applicationStatus").asText())
          && credit.path("orderEditApprovalId").equals(previous.path("id")) && id.equals(previous.path("orderId").asText())
          && originalApproval.path("instanceCode").equals(previous.path("originalInstanceCode"))
          && credit.path("submissionId").equals(previous.at("/previousCreditPush/submissionId"))
          && credit.path("soId").equals(previous.at("/previousCreditPush/soId"))
          && sameFields(previous.path("proposedOrder"), OrderEditorService.project(order, TERMS)),
          "上次修改记录与当前待推单资料不一致，请先核对");
    } else {
      require(JushuitanCreditPushPolicy.sameApprovedContents(originalApproval.path("orderSnapshot"), order),
          "待推单内容与原销售审批不一致，请先核对");
    }
  }

  private static boolean authorized(JsonNode record) {
    if (!"ORDER_EDIT".equals(record.path("kind").asText()) || !record.path("confirmed").booleanValue()
        || record.path("id").asText().isBlank() || record.path("originalInstanceCode").asText().isBlank()) return false;
    if ("CONFIRMED".equals(record.path("status").asText())) {
      var creator = record.at("/auditContext/submitterAccount");
      var operator = record.path("requestedBy");
      if (record.hasNonNull("instanceCode") || creator.asText("").isBlank() || operator.asText("").isBlank()) return false;
      if ("ADMIN_CONFIRMATION".equals(record.path("source").asText()))
        return "ADMIN".equals(record.path("confirmedAs").asText())
            && "管理员".equals(record.at("/auditContext/requestRole").asText()) && !creator.equals(operator);
      return "SUBMITTER_CONFIRMATION".equals(record.path("source").asText())
          && "ORDER_CREATOR".equals(record.path("confirmedAs").asText()) && creator.equals(operator);
    }
    return "APPROVED".equals(record.path("status").asText()) && !record.path("instanceCode").asText().isBlank()
        && !record.path("instanceCode").equals(record.path("originalInstanceCode"));
  }

  private static void requireUnsent(JsonNode task, String id) {
    require(task != null && JushuitanCreditPushPolicy.isParallelJob(task)
        && !task.has("preStage") && !task.hasNonNull("preRequest")
        && Set.of("WAITING_APPROVAL", "QUEUED", "BLOCKED", "FAILED").contains(task.path("status").asText())
        && task.path("attempted").isBoolean() && !task.path("attempted").booleanValue()
        && !task.path("upstreamAttempted").asBoolean() && !task.hasNonNull("oId") && !task.path("busy").asBoolean()
        && task.path("attemptId").asText("").isEmpty() && task.path("leaseUntil").asLong() <= System.currentTimeMillis()
        && !task.hasNonNull("revisionId") && !task.hasNonNull("authorizationId") && !task.hasNonNull("shippingAddressAuthorization")
        && id.equals(task.path("orderId").asText()) && id.equals(task.at("/orderSnapshot/id").asText())
        && JushuitanOrderIdentity.valid(task.path("soId").asText(), task.path("orderSnapshot"))
        && JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(task.path("accountingMode").asText())
        && Set.of("sandbox", "production").contains(task.path("environment").asText()),
        "无法确认账期任务从未上传，请先核对原推单进度，再办理订单变更");
    var expected = JushuitanCreditPushPolicy.input(task.path("orderSnapshot"), task.path("products"))
        .put("accountingMode", JushuitanCreditPushPolicy.ACCOUNTING_MODE);
    require(sameFields(expected, task.path("input")), "推单资料与冻结订单不一致，请先核对店铺、仓库、收件信息和商品");
  }

  /** Caller holds the state lock, verified the operator or historical Feishu decision, and rechecked requireEditable. */
  static void apply(CrmRepository db, JsonNode order, JsonNode products, ObjectNode record) {
    if (!JushuitanCreditPushPolicy.optedIn(order)) return;
    String id = order.path("id").asText();
    var rows = db.rows("SELECT payload FROM jst_credit_pushes WHERE order_id=? FOR UPDATE", id);
    require(rows.size() == 1, "未找到原账期任务，请核对后重新申请");
    var task = (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
    requireUnsent(task, id);
    var snapshot = (ObjectNode) task.path("orderSnapshot");
    require(authorized(record)
        && id.equals(record.path("orderId").asText()) && record.path("environment").equals(task.path("environment"))
        && sameFields(record.path("beforeOrder"), OrderEditorService.project(snapshot, TERMS))
        && sameFields(record.path("proposedOrder"), OrderEditorService.project(order, TERMS)),
        "确认的修改与待推单内容不一致，请重新核对");
    var previous = task.deepCopy();
    for (String key : List.of("items", "freight", "total")) snapshot.set(key, order.path(key).deepCopy());
    if (snapshot.at("/approvalDraft/discounts").isArray()) {
      var discounts = snapshot.withObject("approvalDraft").putArray("discounts");
      snapshot.path("items").forEach(ignored -> discounts.add(0));
    }
    require(JushuitanCreditPushPolicy.sameApprovedContents(snapshot, order), "只能更新已核准的商品、数量、单价及运费");
    var selected = JushuitanCreditPushPolicy.products(snapshot, products);
    task.set("products", selected);
    task.withObject("input").set("items", JushuitanCreditPushPolicy.input(snapshot, selected).path("items"));
    var check = task.deepCopy();
    JushuitanCreditPushPolicy.validateIntent(check);
    require("QUEUED".equals(check.path("status").asText()), check.path("message").asText());
    // Only a new explicit confirmation authorizes immediate dispatch. Historical approvals keep their retry schedule.
    if ("CONFIRMED".equals(record.path("status").asText())) {
      task.remove("missingFields");
      task.put("status", "QUEUED").put("nextAttemptAt", 0).put("message", "修改已确认，等待推送聚水潭");
    }
    task.put("orderEditApprovalId", record.path("id").asText()).put("updatedAt", CrmRepository.now());
    require(db.jdbc().update("UPDATE jst_credit_pushes SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
        db.encode(task), id) == 1, "原推单任务已变化，请重新核对");
    record.set("previousCreditPush", previous);
  }
}
