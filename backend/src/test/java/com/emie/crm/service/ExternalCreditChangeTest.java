package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ExternalCreditChangeTest {
  final ObjectMapper mapper = new ObjectMapper();
  ObjectNode state, order, record, actual;

  @BeforeEach void setup() throws Exception {
    state = (ObjectNode) mapper.readTree("""
      {"revision":7,"customers":[{"id":"c1","name":"测试客户","balance":0}],
       "products":[{"id":"p1","name":"测试音箱","model":"红色","jstSku":"SKU-1","source":"jushuitan","jstEnvironment":"sandbox","enabled":true}],
       "orders":[{"id":"o1","owner":"销售员","customerId":"c1","customer":"测试客户","type":"销售订单","status":"已批准", "total":1000,"paid":0,
         "items":[{"product":"p1","qty":10,"price":100}],"note":"原备注","updated":"2026-12-11 12:08:39",
         "approvalDraft":{"creditFulfillment":true,"shopId":"1","shopName":"测试店","warehouseId":"5","warehouseName":"测试仓",
          "recipientName":"原收货人","recipientPhone":"13800000000","recipientProvince":"北京市","recipientCity":"北京市","recipientDistrict":"朝阳区","recipientAddress":"测试路1号"}}]}
      """);
    order = (ObjectNode) state.path("orders").get(0);
    record = mapper.createObjectNode().put("orderId", "o1").put("environment", "sandbox").put("soId", "o1").put("oId", 123)
        .put("status", "ACCEPTED").put("creditFulfillment", true).put("externalReadVerified", true).put("editVersion", "version-1");
    record.set("snapshot", order.deepCopy()); record.putArray("shipments");
    var request = (ObjectNode) mapper.readTree("""
      {"so_id":"o1","shop_id":1,"wms_co_id":5,"pay_amount":1000,"freight":0,"free_amount":0,"remark":"原备注",
       "receiver_name":"原收货人","receiver_mobile":"13800000000","receiver_state":"北京市","receiver_city":"北京市","receiver_district":"朝阳区","receiver_address":"测试路1号",
       "items":[{"sku_id":"SKU-1","qty":10,"price":100,"amount":1000}]}
      """);
    record.set("request", request);
    actual = request.deepCopy().put("o_id", 123).put("status", "WaitFConfirm").put("pay_amount", 1020).put("freight", 20)
        .put("receiver_name", "新收货人");
    var change = JushuitanOrderDifference.detect(mapper, record, mapper.createArrayNode().add(actual), state.path("products"), "sandbox");
    change.put("id", "EXT-fixture").put("fingerprint", "fixture-fingerprint").put("reason", "客户承担运费").put("status", "BLOCKED");
    change.withArray("blockedReasons").add("账期订单商品或金额变更须重新核对审批及应收，不能按全款差额流程直接采纳");
    record.set("externalDifference", change);
  }

  ObjectNode candidate() { return ExternalCreditChange.candidate(mapper, record, state, "sandbox"); }

  private ExternalCreditChange.Proposal proposal() {
    return ExternalCreditChange.proposal(mapper, record, state, "sandbox");
  }

  private ObjectNode shippedOrder() {
    return ((ObjectNode) record.path("request")).deepCopy().put("o_id", 123).put("status", "Sent");
  }

  private void observe(ObjectNode observed) {
    boolean shipped = "Sent".equals(observed.path("status").asText());
    record.put("status", shipped ? "SHIPPED" : "ACCEPTED");
    var readings = record.putObject("lastExternalObservation").putArray("orders").add(observed);
    var change = JushuitanOrderDifference.detect(mapper, record, readings, state.path("products"), "sandbox");
    change.put("id", "EXT-shipped").put("fingerprint", "shipped-version").put("reason", "核对已出库订单");
    if (shipped && change.path("coreChanged").asBoolean())
      change.withArray("blockedReasons").add("已生成出库记录或已经发货，商品和金额差异需人工处理仓库/售后，不能直接采纳");
    record.set("externalDifference", change);
  }

  private JsonNode proposalForm(ExternalCreditChange.Proposal proposal) throws Exception {
    ObjectNode change = record.path("externalDifference").deepCopy();
    change.put("approvalMode", proposal.mode());
    return FeishuSalesApprovalForm.buildExternalChange(mapper, FeishuApprovalFixtures.definition(), order,
        proposal.effective(), state.path("products"), change, "");
  }

  private JsonNode formField(JsonNode form, String id) {
    for (var field : form) if (id.equals(field.path("id").asText())) return field.path("value");
    throw new AssertionError("Missing field " + id);
  }

  @Test void unshippedApprovalStillUsesTheCollectibleExecutionCandidate() {
    assertEquals("EXECUTION", proposal().mode());
    assertEquals(candidate(), proposal().effective());
    order.put("paid", 1021);
    assertThrows(ApiException.class, this::proposal);
  }

  private void fullPayment() {
    order.remove("approvalDraft");
    order.put("paid", 1000);
    record.remove("creditFulfillment");
    record.set("snapshot", order.deepCopy());
  }

  @Test void fullPaymentBeforeShipmentRequestsSeparateSettlementAndNeverBooksIt() throws Exception {
    fullPayment();
    var observed = shippedOrder().put("status", "WaitConfirm").put("pay_amount", 900);
    ((ObjectNode) observed.at("/items/0")).put("qty", 9).put("amount", 900);
    observe(observed);
    var original = state.deepCopy();
    var proposal = proposal();
    assertEquals("FULL_PAYMENT", proposal.mode());
    assertEquals(1000, proposal.effective().path("paid").asInt());
    assertEquals(900, proposal.effective().path("total").asInt());
    assertFalse(proposal.effective().at("/approvalDraft/creditFulfillment").asBoolean());
    String note = formField(proposalForm(proposal), "note").asText();
    assertTrue(note.contains("全款订单变更审批"));
    assertTrue(note.contains("仍须在 CRM 确认采纳变更"));
    assertTrue(note.contains("实际补收或退款并登记流水"));
    assertTrue(note.contains("实际已收 1000 元"));
    assertThrows(ApiException.class, this::candidate);
    assertEquals(original, state);
  }

  @Test void shippedCashOrdersCanOnlyUpdateRemarkOrRequestReviewWithTheActualPaidAmount() throws Exception {
    fullPayment();
    observe(shippedOrder().put("remark", "发货分箱"));
    var remark = proposal();
    assertEquals("REMARK_ONLY", remark.mode());
    assertEquals(order.deepCopy().put("note", "发货分箱"), remark.effective());
    String note = formField(proposalForm(remark), "note").asText();
    assertTrue(note.contains("全款订单变更审批"));
    assertTrue(note.contains("仅采纳发货备注"));
    assertTrue(note.contains("现收货人：原收货人"));
    assertFalse(remark.effective().has("approvalDraft"));
    assertThrows(ApiException.class, this::candidate);

    var observed = shippedOrder().put("pay_amount", 800);
    ((ObjectNode) observed.at("/items/0")).put("qty", 8).put("amount", 800);
    observe(observed);
    var review = proposal();
    assertEquals("REVIEW_ONLY", review.mode());
    assertEquals(1000, review.effective().path("paid").asInt());
    assertTrue(formField(proposalForm(review), "note").asText().contains("仅记录核对结果"));
    assertThrows(ApiException.class, this::candidate);
    order.put("paid", 900);
    assertThrows(ApiException.class, this::proposal);
    order.put("paid", 1000).putObject("legacySource").put("system", LegacyHistoryPolicy.SYSTEM);
    assertThrows(ApiException.class, this::proposal);
  }

  @Test void previousFullPaymentSettlementIsRetainedWhenTheOriginalContractHasAnotherTotal() throws Exception {
    fullPayment();
    var settled = order.deepCopy().put("total", 1200).put("paid", 1200);
    ((ObjectNode) settled.at("/items/0")).put("qty", 12);
    record.set("effectiveOrder", settled);
    record.withObject("request").put("pay_amount", 1200);
    ((ObjectNode) record.at("/request/items/0")).put("qty", 12).put("amount", 1200);
    observe(shippedOrder().put("receiver_name", "新收货人"));
    var review = proposal();
    assertEquals("REVIEW_ONLY", review.mode());
    assertEquals(1200, review.effective().path("paid").asInt());
    assertTrue(formField(proposalForm(review), "note").asText().contains("实际已收 1200 元"));
    assertEquals(1000, order.path("paid").asInt());
    assertThrows(ApiException.class, this::candidate);
  }

  @Test void shippedRemarkPreservesEveryOriginalFieldAndDoesNotMergeOrRemapCrmLines() throws Exception {
    order.put("paid", 700);
    var lines = order.putArray("items");
    lines.addObject().put("product", "p1").put("qty", 3).put("price", 100).put("note", "第一行");
    lines.addObject().put("product", "p1").put("qty", 7).put("price", 100).put("note", "第二行");
    record.set("snapshot", order.deepCopy());
    record.withObject("request").put("receiver_name", "发货实际收件人");
    observe(shippedOrder().put("remark", "分箱标记"));
    var originalState = state.deepCopy();
    var originalShipment = record.deepCopy();
    assertThrows(ApiException.class, this::candidate);
    var proposal = proposal();
    assertEquals("REMARK_ONLY", proposal.mode());
    assertEquals(order.deepCopy().put("note", "分箱标记"), proposal.effective());
    var form = proposalForm(proposal);
    assertEquals(2, formField(form, "items").size());
    assertEquals(1000, formField(form, "total").asInt());
    String note = formField(form, "note").asText();
    assertTrue(note.contains("仅采纳发货备注"));
    assertTrue(note.contains("现收货人：发货实际收件人"));
    assertTrue(note.contains("原发货备注 原备注"));
    assertTrue(note.contains("现发货备注 分箱标记"));
    assertFalse(note.contains("只更新CRM当前执行内容与应收"));
    assertEquals(originalState, state);
    assertEquals(originalShipment, record);
  }

  @Test void partialShipmentPriceDecreaseBelowReceiptsOnlyRequestsReview() throws Exception {
    order.put("paid", 950);
    var observed = shippedOrder().put("pay_amount", 800).put("remark", "核对实际数量");
    ((ObjectNode) observed.at("/items/0")).put("qty", 8).put("amount", 800);
    observe(observed);
    record.put("status", "PARTIAL");
    var before = state.deepCopy();
    var proposal = proposal();
    assertEquals("REVIEW_ONLY", proposal.mode());
    assertEquals(800, proposal.effective().path("total").asInt());
    assertEquals(950, proposal.effective().path("paid").asInt());
    String note = formField(proposalForm(proposal), "note").asText();
    assertTrue(note.contains("仅记录核对结果"));
    assertTrue(note.contains("不自动修改执行内容、应收或实收"));
    assertTrue(note.contains("SKU-1 × 10，单价 100 元，金额 1000 元"));
    assertTrue(note.contains("SKU-1 × 8，单价 100 元，金额 800 元"));
    assertTrue(note.contains("实际已收 950 元"));
    assertTrue(note.contains("变更前应付：1000 元；变更后应付：800 元"));
    assertFalse(note.contains("只更新CRM当前执行内容与应收"));
    assertThrows(ApiException.class, this::candidate);
    assertEquals(before, state);
  }

  @Test void sameTotalOrUnchangedPrimaryPhoneDoesNotMakeAnotherChangeRemarkOnly() {
    var observed = shippedOrder().put("remark", "数量也变了");
    ((ObjectNode) observed.at("/items/0")).put("qty", 5).put("price", 200);
    observe(observed);
    assertEquals("REVIEW_ONLY", proposal().mode());
    observe(shippedOrder().put("remark", "电话也变了").put("receiver_phone", "01012345678"));
    assertEquals("REVIEW_ONLY", proposal().mode());
    observe(shippedOrder().put("receiver_name", "新收货人"));
    assertEquals("REVIEW_ONLY", proposal().mode());
    assertEquals("新收货人", proposal().effective().at("/approvalDraft/recipientName").asText());
  }

  @Test void outboundEvidenceAlonePreventsExecutionAndApprovalCannotBypassOtherBlockers() {
    record.putObject("lastExternalObservation").putArray("outbounds").addObject().put("io_id", 7);
    assertEquals("REVIEW_ONLY", proposal().mode());
    assertThrows(ApiException.class, this::candidate);
    record.put("status", "CANCELLED");
    assertThrows(ApiException.class, this::proposal);
    for (String status : java.util.List.of("Cancelled", "Split", "Merged")) {
      observe(shippedOrder().put("status", status).put("remark", "核对"));
      assertThrows(ApiException.class, this::proposal);
    }
    observe(shippedOrder().put("pay_amount", 999));
    assertThrows(ApiException.class, this::proposal);
    observe(shippedOrder().put("wms_co_id", 99));
    assertThrows(ApiException.class, this::proposal);
    observe(shippedOrder().put("remark", "可核对"));
    ((ObjectNode) record.at("/lastExternalObservation/orders/0")).put("shop_id", 99);
    assertThrows(ApiException.class, this::proposal);
    ((ObjectNode) record.at("/lastExternalObservation/orders/0")).remove("shop_id");
    assertThrows(ApiException.class, this::proposal);
    observe(shippedOrder().put("remark", "可核对"));
    ((ObjectNode) record.at("/lastExternalObservation/orders/0")).remove("wms_co_id");
    assertThrows(ApiException.class, this::proposal);
    observe(shippedOrder().put("remark", "可核对"));
    record.withObject("externalDifference").withArray("blockedReasons").add("未知阻断原因");
    assertThrows(ApiException.class, this::proposal);
  }

  @Test void freightAndRecipientProduceAnIndependentContractWithoutFabricatingCash() {
    var original = state.deepCopy(); var execution = candidate();
    assertEquals(1020, execution.path("total").asInt()); assertEquals(20, execution.path("freight").asInt());
    assertEquals(0, execution.path("paid").asInt()); assertEquals(1, execution.path("items").size());
    assertEquals(100, execution.path("items").get(0).path("price").asInt());
    assertEquals("新收货人", execution.path("approvalDraft").path("recipientName").asText());
    assertEquals(original, state); assertEquals(1000, record.path("request").path("pay_amount").asInt());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PRODUCT", "ALLOCATED"})
  void recipientChangesPreserveTheCrmFreightContract(String mode) {
    state.withArray("products").addObject().put("id", "freight-product").put("name", "运费链接-")
        .put("source", "jushuitan").put("enabled", true).put("jstSku", FreightMode.SKU).put("jstEnvironment", "sandbox");
    order.put("freightMode", mode).put("freight", 30).put("total", 1030);
    record.set("snapshot", order.deepCopy());
    var input = JushuitanCreditPushPolicy.input(order, state.path("products"));
    var request = JushuitanOrderMapper.buildCredit(mapper, order, state.path("products"), input, "o1", true);
    record.set("request", request);
    var observed = request.deepCopy().put("o_id", 123).put("status", "WaitFConfirm").put("receiver_name", "新收货人");
    observe(observed);
    var execution = proposal().effective();
    assertEquals(mode, execution.path("freightMode").asText());
    assertEquals(30, execution.path("freight").asInt());
    assertEquals(1030, execution.path("total").asInt());
    assertEquals(order.path("items"), execution.path("items"));
    if ("PRODUCT".equals(mode)) {
      observed.put("pay_amount", 1040);
      ((ObjectNode) observed.at("/items/1")).put("price", 40).put("amount", 40);
      observe(observed);
      var changed = proposal().effective();
      assertEquals("PRODUCT", changed.path("freightMode").asText());
      assertEquals(40, changed.path("freight").asInt());
      assertEquals(1040, changed.path("total").asInt());
      assertEquals(1, changed.path("items").size());
    }
  }

  @Test void theNativeFormShowsFreightAndNewPayableWithoutInventingAProduct() throws Exception {
    var execution = candidate(); var definition = FeishuApprovalFixtures.definition();
    var form = FeishuSalesApprovalForm.buildExternalChange(mapper, definition, order, execution, state.path("products"), record.path("externalDifference"), "");
    JsonNode total = null, products = null, note = null;
    for (var field : form) {
      if ("total".equals(field.path("id").asText())) total = field;
      if ("items".equals(field.path("id").asText())) products = field;
      if ("note".equals(field.path("id").asText())) note = field;
    }
    assertEquals(1020, total.path("value").asInt()); assertEquals(1, products.path("value").size());
    assertTrue(note.path("value").asText().contains("运费：20 元"));
    assertTrue(note.path("value").asText().contains("变更前应付：1000 元；变更后应付：1020 元"));
    assertTrue(note.path("value").asText().contains("现收货人：新收货人"));
    assertTrue(note.path("value").asText().contains("实收不变"));
    assertFalse(note.path("value").asText().contains("正式提交即推送"));
    assertThrows(ApiException.class, () -> FeishuSalesApprovalForm.build(mapper, definition, execution, state.path("products"), mapper.createObjectNode()));
  }

  @Test void unknownBlockersAndWarehouseChangesCannotBeBypassedByRequestingApproval() {
    ((ObjectNode) record.path("externalDifference")).withArray("blockedReasons").add("未知风险，需人工核对");
    assertThrows(ApiException.class, this::candidate);
    ((ObjectNode) record.path("externalDifference")).withArray("blockedReasons").removeAll();
    ((ObjectNode) record.path("externalDifference").path("after")).put("wms_co_id", 9);
    assertThrows(ApiException.class, this::candidate);
  }

  @Test void changedMoneyMustRemainCollectibleAndKnownProductsMustBeUnique() {
    order.put("paid", 1021); assertThrows(ApiException.class, this::candidate); order.put("paid", 0);
    state.withArray("products").add(state.path("products").get(0).deepCopy());
    assertThrows(ApiException.class, this::candidate);
  }

  @Test void shippedUnapprovedAndUnverifiedOrdersRemainBlocked() {
    record.put("externalReadVerified", false); assertThrows(ApiException.class, this::candidate);
    record.put("externalReadVerified", true).put("status", "SHIPPED"); assertThrows(ApiException.class, this::candidate);
    record.put("status", "ACCEPTED"); order.put("status", "审批中"); assertThrows(ApiException.class, this::candidate);
  }

  @Test void aNativeTemplateWithoutTheChangeExplanationCannotBeUsed() throws Exception {
    var definition = FeishuApprovalFixtures.definition(); var form = definition.withArray("form");
    for (int index = form.size() - 1; index >= 0; index--) if ("note".equals(form.get(index).path("id").asText())) form.remove(index);
    assertThrows(ApiException.class, () -> FeishuSalesApprovalForm.buildExternalChange(mapper, definition, order, candidate(),
        state.path("products"), record.path("externalDifference"), ""));
  }
}
