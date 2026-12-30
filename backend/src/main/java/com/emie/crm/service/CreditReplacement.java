package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A confirmed replacement changes fulfillment and receivables, never a cash receipt. */
final class CreditReplacement {
  private static final String MODE = JushuitanCreditPushPolicy.ACCOUNTING_MODE;
  private static final Set<String> LIVE = Set.of("WaitConfirm", "WaitFConfirm", "Question", "Delivering", "Sent", "WaitOuterSent");

  private CreditReplacement() {}

  static boolean isCredit(JsonNode amendment) {
    return amendment.path("creditReplacement").booleanValue();
  }

  static ObjectNode draft(ObjectMapper mapper, JsonNode state, JsonNode record, JsonNode before, JsonNode effective,
      JsonNode originalApproval, String operator, String reason, boolean sandbox) {
    String env = sandbox ? "sandbox" : "production";
    var order = ExternalCreditChange.order(state, record.path("orderId").asText());
    boolean manual = "CANCELLED".equals(record.path("status").asText());
    require(!operator.isBlank() && !reason.isBlank() && reason.length() <= 200, "请核对操作人和修改原因");
    require(record.path("creditFulfillment").booleanValue() && MODE.equals(record.path("accountingMode").asText())
        && JushuitanCreditPushPolicy.sameApprovedContents(record.path("snapshot"), order)
        && JushuitanOrderIdentity.valid(record.path("soId").asText(), order)
        && "APPROVED".equals(originalApproval.path("status").asText())
        && originalApproval.path("orderId").equals(order.path("id")) && !originalApproval.path("uuid").asText().isBlank()
        && originalApproval.path("uuid").equals(record.path("approvalUuid"))
        && !originalApproval.path("instanceCode").asText().isBlank(), "请核对原账期订单、销售审批和聚水潭关联");
    ShipmentChangeProposal.verifyShipment(mapper, state, (ObjectNode) record, env, "ORDER_EDIT", manual);
    for (var event : record.path("externalTimeline"))
      require(event.at("/observation/outbounds").isEmpty(), "旧订单有出库历史，请先联系仓库核对");
    var current = ShipmentChangeProposal.currentOrder(state, (ObjectNode) record);
    require(FeishuChangeVerification.sameFields(current, before), "执行明细已更新，请重新确认");
    var next = ApprovedOrderEdit.propose(mapper, current, state.path("products"), effective, env);
    require(FeishuChangeVerification.sameFields(next, effective), "改单内容已变化，请重新确认");
    require(!next.has("freeAmount") || new BigDecimal(next.path("freeAmount").asText()).signum() == 0,
        "含整单优惠的账期订单需人工核对");
    next.put("freeAmount", 0);

    var prior = record.path("request");
    String oldSo = record.path("soId").asText();
    int revision = JushuitanOrderIdentity.isRevision(oldSo) ? Integer.parseInt(oldSo.substring(oldSo.indexOf("-R") + 2)) : 0;
    String so = JushuitanOrderIdentity.createRevision(order, revision + 1);
    var input = JushuitanCreditPushPolicy.input(next, state.path("products"));
    input.put("shopId", prior.path("shop_id").asLong()).put("warehouseId", prior.path("wms_co_id").asLong());
    var recipient = input.putObject("recipient");
    JushuitanService.RECIPIENT_FIELDS.forEach((key, field) -> {
      if (!prior.path(field).asText("").isBlank()) recipient.set(key, prior.path(field));
    });
    var request = JushuitanOrderMapper.buildCredit(mapper, next, state.path("products"), input, so, sandbox);
    // A previous, confirmed address or warehouse remark change takes precedence over the original draft.
    request.put("remark", prior.path("remark").asText(""));
    for (String field : List.of("shop_buyer_id", "lc_id", "logistics_company"))
      require(request.path(field).equals(prior.path(field)), "原订单买家或物流资料已变化，请先核对");
    var oldTerms = JushuitanOrderDifference.canonical(mapper, prior, prior, false);
    var newTerms = JushuitanOrderDifference.canonical(mapper, request, request, false);
    for (String field : JushuitanOrderDifference.TEXT)
      require(oldTerms.path(field).equals(newTerms.path(field)), "不允许在商品改单时修改发货资料");
    require(!oldTerms.equals(newTerms), "合并相同商品和单价后执行内容没有变化");
    var total = new BigDecimal(before.path("total").asText());
    require(total.compareTo(new BigDecimal(oldTerms.path("pay_amount").asText())) == 0, "旧单应付与执行明细不一致");

    var amendment = mapper.createObjectNode().put("id", "BG-" + UUID.randomUUID()).put("status", "DRAFT")
        .put("creditReplacement", true).put("manualCancellation", manual).put("createdAt", CrmRepository.now())
        .put("operator", operator).put("reason", reason).put("oldSoId", oldSo).put("oldOId", record.path("oId").asLong())
        .put("newSoId", so).put("difference", next.path("total").decimalValue().subtract(total));
    amendment.set("originalApproval", OrderEditorService.project(originalApproval, List.of("orderId", "uuid", "instanceCode")));
    amendment.set("before", before.deepCopy());
    amendment.set("effectiveOrder", next);
    amendment.set("request", request);
    return amendment;
  }

  static void ready(ObjectNode amendment) {
    require(isCredit(amendment) && Set.of("DRAFT", "WAIT_CANCEL").contains(amendment.path("status").asText()),
        "请先核对旧订单取消进度");
    amendment.put("status", "READY").put("cancellationVerifiedAt", CrmRepository.now());
  }

  static void requireUnused(JushuitanClient client, ObjectMapper mapper, JsonNode amendment) {
    var request = amendment.path("request");
    String so = amendment.path("newSoId").asText();
    require((isCredit(amendment) || amendment.path("submitterConfirmed").booleanValue())
        && !so.equals(amendment.path("oldSoId").asText())
        && JushuitanOrderIdentity.valid(so, amendment.path("effectiveOrder")) && so.equals(request.path("so_id").asText())
        && request.path("shop_id").asLong() > 0, "新订单的店铺或单号无效");
    for (boolean archive : List.of(false, true)) {
      var params = mapper.createObjectNode().put("shop_id", request.path("shop_id").asLong())
          .put("archive", archive).put("page_index", 1).put("page_size", 50);
      params.putArray("so_ids").add(so);
      var result = client.query("/open/orders/single/query", params);
      require(result != null && result.path("code").isIntegralNumber() && result.path("code").canConvertToInt()
          && result.path("code").intValue() == 0 && result.at("/data/orders").isArray()
          && result.at("/data/has_next").isBoolean() && !result.at("/data/has_next").booleanValue()
          && result.at("/data/orders").isEmpty(), "新执行单号已存在或回查不完整，不能重复推送");
    }
  }

  /** The caller has durably reserved SUBMITTING. Query-only recovery must never call upload again. */
  static void upload(JushuitanClient client, ObjectMapper mapper, ObjectNode amendment) {
    require(isCredit(amendment) && "SUBMITTING".equals(amendment.path("status").asText())
        && !amendment.path("cancellationVerifiedAt").asText().isBlank() && !amendment.hasNonNull("newOId")
        && amendment.path("newSoId").equals(amendment.at("/request/so_id")), "旧单取消或新单推送进度未确认");
    amendment.put("status", "UNKNOWN").put("message", "新单推送结果待核对，只查询原执行单号，不重复发送");
    try {
      var result = client.upload(mapper.createArrayNode().add(amendment.path("request").deepCopy()));
      var rows = result.at("/data/datas").isArray() ? result.at("/data/datas") : result.path("datas");
      var row = rows.path(0);
      if (!result.path("code").isIntegralNumber() || !result.path("code").canConvertToInt() || result.path("code").intValue() != 0
          || !rows.isArray() || rows.size() != 1 || !row.path("so_id").equals(amendment.path("newSoId"))
          || !row.path("issuccess").isBoolean() || !row.path("o_id").isIntegralNumber() || !row.path("o_id").canConvertToLong()) return;
      if (row.path("issuccess").booleanValue() && row.path("o_id").longValue() > 0)
        amendment.put("newOId", row.path("o_id").longValue()).put("message", "聚水潭已接收新单，等待回查核对");
      else if (!row.path("issuccess").booleanValue() && row.path("o_id").longValue() == 0)
        amendment.put("status", "FAILED").put("message", "聚水潭拒绝新单，请核对后沿用原执行单号重试");
    } catch (RuntimeException uncertain) {
      // Neither a timeout nor a malformed receipt authorizes another write.
    }
  }

  private static boolean matches(JsonNode row, JsonNode amendment, ObjectMapper mapper) {
    var request = amendment.path("request");
    if (!row.path("so_id").equals(amendment.path("newSoId")) || !row.path("o_id").isIntegralNumber()
        || !row.path("o_id").canConvertToLong() || row.path("o_id").longValue() <= 0
        || row.path("o_id").longValue() == amendment.path("oldOId").asLong()
        || (amendment.hasNonNull("newOId") && row.path("o_id").longValue() != amendment.path("newOId").asLong())
        || row.path("shop_id").asLong() != request.path("shop_id").asLong()
        || row.path("wms_co_id").asLong() != request.path("wms_co_id").asLong()
        || !LIVE.contains(row.path("status").asText()) || !row.path("paid_amount").isNumber()
        || row.path("paid_amount").decimalValue().compareTo(request.path("pay_amount").decimalValue()) != 0) return false;
    for (var item : row.path("items")) {
      if (JushuitanOrderDifference.replacedHistory(item)) continue;
      if (Set.of("Cancelled", "Replaced", "Split", "Delete", "Merged", "SentCancelled").contains(item.path("item_status").asText())
          || !item.path("src_combine_sku_id").asText("").isBlank() || "combine".equals(item.path("sku_type").asText())) return false;
    }
    try {
      var planned = JushuitanOrderDifference.canonical(mapper, request, request, false);
      return planned.equals(JushuitanOrderDifference.canonical(mapper, row, planned, true));
    } catch (IllegalArgumentException invalid) { return false; }
  }

  /** Called by the ordinary sync path. Only an exact, uniquely bound observation moves the receivable. */
  static boolean reconcile(ObjectMapper mapper, ObjectNode record, JsonNode orders) {
    if (!(record.path("amendment") instanceof ObjectNode amendment) || !isCredit(amendment)
        || !Set.of("SUBMITTING", "UNKNOWN").contains(amendment.path("status").asText())) return false;
    if (orders.isArray() && orders.isEmpty()) return false;
    var actual = orders.path(0);
    if (!orders.isArray() || orders.size() != 1 || !matches(actual, amendment, mapper)
        || !record.path("soId").equals(amendment.path("oldSoId"))
        || record.path("oId").asLong() != amendment.path("oldOId").asLong()
        || !record.at("/request/so_id").equals(amendment.path("oldSoId"))
        || amendment.path("cancellationVerifiedAt").asText().isBlank()
        || record.hasNonNull("externalDifference")) {
      amendment.put("conflict", true).put("message", "新单身份、商品、仓库或账期挂账未核对一致，不能再次推送");
      return false;
    }
    var request = amendment.path("request");
    var effective = amendment.path("effectiveOrder");
    var change = mapper.createObjectNode().put("id", amendment.path("id").asText()).put("kind", "CONTENT")
        .put("source", "CRM_CREDIT_REPLACEMENT").put("coreChanged", true).put("status", "CONFIRMED")
        .put("confirmedBy", amendment.path("operator").asText()).put("confirmationReason", amendment.path("reason").asText());
    change.set("before", JushuitanOrderDifference.canonical(mapper, record.path("request"), record.path("request"), false));
    change.set("after", JushuitanOrderDifference.canonical(mapper, actual, request, true));
    change.set("beforeOrder", amendment.path("before").deepCopy());
    change.set("effectiveOrder", effective.deepCopy());
    change.set("difference", amendment.path("difference"));
    change.put("fingerprint", OrderEditorService.token(change));
    // Build the confirmation against the NEW binding. Keep the original contract and Feishu decision intact.
    var bound = record.deepCopy();
    bound.put("soId", amendment.path("newSoId").asText()).put("oId", actual.path("o_id").longValue());
    bound.set("request", request.deepCopy());
    bound.set("effectiveOrder", effective.deepCopy());
    bound.set("externalDifference", change);
    var marker = JushuitanConfirmation.marker(mapper, bound, amendment.path("originalApproval"), effective,
        amendment.path("operator").asText());
    marker.put("confirmedAs",amendment.path("confirmedAs").asText("ORDER_CREATOR"))
        .put("operatorRole",amendment.path("operatorRole").asText());
    change.put("confirmedAt", marker.path("appliedAt").asText()).put("closedAt", marker.path("appliedAt").asText());
    change.set("approval", marker.deepCopy());
    bound.set("executionApproval", marker);
    bound.withArray("externalChanges").add(change);
    require(ApprovedCreditExecution.trusted(bound, record.path("snapshot")), "换单回查缺少有效的确认记录");
    amendment.remove("conflict");
    amendment.set("oldRequest", record.path("request").deepCopy());
    amendment.put("newOId", actual.path("o_id").longValue()).put("status", "COMPLETE")
        .put("completedAt", marker.path("appliedAt").asText()).put("message", "旧发货单已取消，新单已核对生效，实收不变");
    for (String key : List.of("soId", "oId", "request", "effectiveOrder", "executionApproval", "externalChanges"))
      record.set(key, bound.path(key));
    if (record.path("externalApproval").isObject())
      record.withArray("externalApprovalHistory").add(record.remove("externalApproval"));
    if (record.path("change").isObject()) amendment.set("oldChange", record.remove("change"));
    record.withArray("amendments").add(amendment.deepCopy());
    record.put("status", JushuitanShipmentSummary.status(orders, mapper.createArrayNode(), request.path("items")))
        .put("nativeStatus", actual.path("status").asText()).put("busy", false);
    // A subsequent query failure must not attach the old order's cancellation observation to the new identity.
    record.remove("lastExternalObservation");
    record.put("externalReadVerified", false);
    return true;
  }

  /** Read under the same state and shipment locks as the amendment. */
  static void requireTask(CrmRepository db, JsonNode record) {
    task(db, record, record.path("soId").asText(), record.path("oId").asLong());
  }

  private static ObjectNode task(CrmRepository db, JsonNode record, String priorSo, long priorOid) {
    String id = record.path("orderId").asText();
    var rows = db.rows("SELECT payload FROM jst_credit_pushes WHERE order_id=? FOR UPDATE", id);
    require(rows.size() == 1 && db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?", id).isEmpty(),
        "原账期推单任务缺失或已有关联结算单");
    var task = (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
    require(!id.isBlank() && id.equals(task.path("orderId").asText()) && priorOid > 0 && !priorSo.isBlank()
        && priorSo.equals(task.path("soId").asText()) && task.path("oId").isIntegralNumber()
        && task.path("oId").canConvertToLong() && priorOid == task.path("oId").longValue()
        && task.path("environment").equals(record.path("environment"))
        && task.path("approvalUuid").equals(record.path("approvalUuid"))
        && !task.path("submissionId").asText().isBlank() && task.path("submissionId").equals(record.path("submissionId"))
        && MODE.equals(task.path("accountingMode").asText()) && task.at("/input/shopId").asLong() == record.at("/request/shop_id").asLong()
        && JushuitanCreditPushPolicy.sameApprovedContents(task.path("orderSnapshot"), record.path("snapshot"))
        && Set.of("ACCEPTED", "EXCEPTION", "CANCELLED").contains(task.path("status").asText())
        && task.path("attempted").booleanValue() && !task.path("busy").asBoolean() && !task.hasNonNull("preStage")
        && task.path("leaseUntil").asLong() <= System.currentTimeMillis(), "原账期推单任务状态或绑定不一致，请先核对");
    return task;
  }

  /** Exactly once, in the transaction persisting the first COMPLETE transition. Never create a receipt or another CRM order. */
  static void commitTask(CrmRepository db, ObjectNode state, ObjectNode record) {
    var amendment = record.path("amendment");
    String id = record.path("orderId").asText();
    var order = ExternalCreditChange.order(state, id);
    var task = task(db, record, amendment.path("oldSoId").asText(), amendment.path("oldOId").asLong());
    var approvals = db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=? FOR UPDATE", id);
    require(approvals.size() == 1, "缺少原销售审批");
    var original = db.parse(approvals.getFirst().get("payload").toString());
    require(isCredit(amendment) && "COMPLETE".equals(amendment.path("status").asText())
        && amendment.path("newSoId").equals(record.path("soId")) && amendment.path("newOId").asLong() == record.path("oId").asLong()
        && "已批准".equals(order.path("status").asText()) && "APPROVED".equals(original.path("status").asText())
        && id.equals(original.path("orderId").asText()) && original.path("uuid").equals(record.path("approvalUuid"))
        && original.path("instanceCode").equals(record.at("/executionApproval/originalInstanceCode"))
        && !original.hasNonNull("nativeModificationPending") && !original.hasNonNull("cancelRequestedBy")
        && FeishuChangeVerification.sameFields(order.path("paid"), amendment.at("/before/paid"))
        && ApprovedCreditExecution.trusted(record, order), "原审批、订单或实收已变化，请人工核对新单");

    // The original orderSnapshot is the immutable contract for save/restore protection.
    // The replacement task points to the verified execution, not a second submission intent.
    var prior = task.deepCopy();
    prior.remove("replacementHistory");
    task.withArray("replacementHistory").add(prior);
    task.remove("revisionId");
    task.put("soId", record.path("soId").asText()).put("oId", record.path("oId").asLong())
        .put("status", record.path("status").asText()).put("updatedAt", CrmRepository.now())
        .put("replacementId", amendment.path("id").asText()).put("message", amendment.path("message").asText());
    require(db.jdbc().update("UPDATE jst_credit_pushes SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
        db.encode(task), id) == 1, "账期推单任务已变化");
    order.put("updated", LocalDateTime.now(ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    state.put("revision", state.path("revision").asLong() + 1);
    db.state(state);
  }
}
