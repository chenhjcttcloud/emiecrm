package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import static com.emie.crm.service.FeishuChangeVerification.sameFields;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The CRM proposal precedes the ERP edit. Approval never instructs the warehouse to cancel or re-upload. */
final class CreditOrderEdit {
  private static final String MODE = "ORDER_EDIT";
  private static final Set<String> FIELDS = Set.of("items", "freight", "reason", "confirmed", "version", "originalVersion");
  private static final String WAITING = "飞书已通过，当前应收保持不变。请在聚水潭按获批内容核对商品、数量、单价和运费，再同步变更审批。";

  private CreditOrderEdit() {}

  static boolean requested(JsonNode approval) {
    return MODE.equals(approval.path("approvalMode").asText());
  }

  static void validateInput(JsonNode input) {
    require(input.isObject() && input.path("reason").isTextual(), "请填写变更原因");
    input.fieldNames().forEachRemaining(field -> require(FIELDS.contains(field), "仅可申请修改商品、数量、单价和运费"));
  }

  static ShipmentChangeProposal build(ObjectMapper mapper, JsonNode state, ObjectNode shipment, JsonNode input,
      String environment, JsonNode original) {
    String version = shipment.path("editVersion").asText(shipment.path("updatedAt").asText());
    require(!version.isBlank() && version.equals(input.path("version").textValue()), "订单进度已变化，请重新打开后核对");
    var order = ExternalCreditChange.order(state, shipment.path("orderId").asText());
    require(shipment.path("creditFulfillment").asBoolean() && JushuitanCreditPushPolicy.optedIn(order)
        && shipment.path("approvalUuid").equals(original.path("uuid"))
        && JushuitanCreditPushPolicy.sameApprovedContents(shipment.path("snapshot"), order),
        "原销售审批与账期订单不一致，请先核对原单");
    ShipmentChangeProposal.verifyShipment(mapper, state, shipment, environment, MODE, false);
    var before = ShipmentChangeProposal.currentOrder(state, shipment);
    var candidate = ApprovedOrderEdit.propose(mapper, before, state.path("products"), input, environment);
    require(!termsMatch(candidate, before), "合并相同商品和单价的明细后，聚水潭执行内容没有变化");
    var action = OrderEditorService.project(candidate, List.of("items", "freight"));
    action.put("reason", input.path("reason").asText().strip()).put("version", version)
        .put("baseline", baseline(shipment)).put("contract", ApprovedCreditExecution.executionHash(before))
        .put("paid", amount(before, "paid")).put("products", productToken(candidate, state));
    String fingerprint = OrderEditorService.token(action);
    var change = mapper.createObjectNode().put("approvalMode", MODE).put("reason", action.path("reason").asText())
        .put("actionLabel", "修改账期订单商品与金额").put("fingerprint", fingerprint)
        .put("id", "CRM-" + fingerprint.substring(4, 28));
    return new ShipmentChangeProposal(change, candidate, before, action);
  }

  private static String productToken(JsonNode order, JsonNode state) {
    return OrderEditorService.token(JushuitanCreditPushPolicy.products(order, state.path("products")));
  }

  // The ERP difference gets its own, later editVersion and fingerprint. Pin the original binding independently.
  private static String baseline(JsonNode shipment) {
    return OrderEditorService.token(OrderEditorService.project(shipment, List.of("orderId", "environment", "soId",
        "oId", "approvalUuid", "creditFulfillment", "request", "effectiveOrder", "executionApproval")));
  }

  static boolean stale(JsonNode shipment, JsonNode approval) {
    return NativeModificationSync.closed(shipment) || !baseline(shipment).equals(approval.at("/action/baseline").asText());
  }

  /** Only a verified, unshipped ERP observation of exactly the approved commercial change can be applied. */
  static ObjectNode match(ObjectMapper mapper, ObjectNode shipment, JsonNode state, JsonNode approval, String environment) {
    require(!stale(shipment, approval), "订单已出库、取消或执行版本已变化，须重新核对");
    var action = approval.path("action");
    var before = ShipmentChangeProposal.currentOrder(state, shipment);
    var candidate = ApprovedOrderEdit.propose(mapper, before, state.path("products"), action, environment);
    require(OrderEditorService.token(action).equals(approval.path("fingerprint").asText())
        && ApprovedCreditExecution.executionHash(before).equals(action.path("contract").asText())
        && productToken(candidate, state).equals(action.path("products").asText())
        && ApprovedCreditExecution.executionHash(candidate).equals(ApprovedCreditExecution.executionHash(approval.path("effectiveOrder"))),
        "商品资料或订单版本已变化，未应用原审批");
    var difference = shipment.path("externalDifference");
    require(shipment.path("externalReadVerified").asBoolean() && !shipment.has("syncError")
        && shipment.at("/lastExternalObservation/orders").size() == 1, "聚水潭订单尚未成功核对，请重新同步");
    require(difference.isObject() && difference.path("coreChanged").asBoolean(), WAITING);
    var observed = ExternalCreditChange.proposal(mapper, shipment, state, environment);
    require("EXECUTION".equals(observed.mode()) && termsMatch(candidate, observed.effective()), WAITING);
    for (String field : JushuitanOrderDifference.TEXT)
      require(sameFields(difference.path("before").path(field), difference.path("after").path(field)),
          "聚水潭收件信息或发货备注也有变化，超出本次审批范围，暂未更新应收");
    return candidate;
  }

  private static BigDecimal amount(JsonNode value, String key) {
    return new BigDecimal(value.path(key).asText("0")).stripTrailingZeros();
  }

  private static boolean termsMatch(JsonNode expected, JsonNode actual) {
    for (String key : List.of("total", "freight", "freeAmount"))
      if (amount(expected, key).compareTo(amount(actual, key)) != 0) return false;
    return quantities(expected).equals(quantities(actual));
  }

  private record Line(String product, BigDecimal price) {}

  // ERP can reorder or merge equal-price lines. Different unit prices must never be netted together.
  private static Map<Line, BigDecimal> quantities(JsonNode order) {
    var result = new HashMap<Line, BigDecimal>();
    for (var item : order.path("items")) {
      var key = new Line(item.path("product").asText(), amount(item, "price"));
      result.merge(key, amount(item, "qty"), (a, b) -> a.add(b).stripTrailingZeros());
    }
    return result;
  }
}
