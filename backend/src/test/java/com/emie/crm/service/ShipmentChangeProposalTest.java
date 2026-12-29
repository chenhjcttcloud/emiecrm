package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShipmentChangeProposalTest {
  final ObjectMapper mapper = new ObjectMapper();
  ObjectNode state, order, shipment, observed;

  @BeforeEach void setup() throws Exception {
    var fixture = new ExternalCreditChangeTest();
    fixture.setup();
    state = fixture.state;
    order = fixture.order;
    shipment = fixture.record;
    shipment.remove("externalDifference");
    observed = shipment.path("request").<ObjectNode>deepCopy().put("o_id", 123).put("status", "WaitConfirm");
    var observation = shipment.putObject("lastExternalObservation");
    observation.putArray("orders").add(observed);
    observation.putArray("outbounds");
  }

  private void fullPayment() {
    order.remove("approvalDraft");
    order.put("paid", 1000);
    shipment.remove("creditFulfillment");
    shipment.set("snapshot", order.deepCopy());
  }

  private ObjectNode input(String kind) {
    return mapper.createObjectNode().put("kind", kind).put("reason", "客户申请变更").put("version", "version-1");
  }

  private ObjectNode amend() {
    var input = input("AMEND").put("warehouseId", 8);
    input.putArray("items").addObject().put("product", "p1").put("qty", 3).put("price", "100.555")
        .put("ignored", "ignore");
    input.putArray("mappings").addObject().put("skuId", "SKU-1").put("extra", false);
    return input;
  }

  private ShipmentChangeProposal build(JsonNode input) {
    return ShipmentChangeProposal.build(mapper, state, shipment, input, "sandbox");
  }

  private JsonNode form(ShipmentChangeProposal proposal) throws Exception {
    var definition = FeishuApprovalFixtures.definition();
    definition.withArray("form").addObject().put("name", "收货人").put("id", "name").put("type", "input");
    return FeishuSalesApprovalForm.buildExternalChange(mapper, definition, proposal.beforeOrder(), proposal.effective(),
        state.path("products"), proposal.change(), "");
  }

  private String field(JsonNode form, String id) {
    for (var widget : form) if (id.equals(widget.path("id").asText())) return widget.path("value").asText();
    throw new AssertionError(id);
  }

  @Test void addressFormUsesActualProposedRecipientForBothKindsOfOrder() throws Exception {
    var input = input("ADDRESS").put("ignored", 42);
    input.putObject("recipient").put("name", " 新收件人 ").put("phone", "13800000001").put("province", "北京市")
        .put("city", "北京市").put("district", "朝阳区").put("address", "测试路2号").put("discard", "irrelevant");
    for (boolean credit : new boolean[]{true, false}) {
      if (credit) order.put("paid", 150); else fullPayment();
      var original = shipment.deepCopy();
      var proposal = build(input);
      assertEquals("SHIPMENT_ACTION", proposal.change().path("approvalMode").asText());
      assertEquals(4, proposal.action().size());
      assertEquals(6, proposal.action().path("recipient").size());
      assertEquals("新收件人", proposal.action().at("/recipient/name").asText());
      var form = form(proposal);
      assertEquals("新收件人", field(form, "name"));
      String note = field(form, "note");
      assertTrue(note.contains("变更收件信息"));
      assertTrue(note.contains("原收货人") && note.contains("测试路1号") && note.contains("测试路2号"));
      assertTrue(note.contains("实际已收 " + (credit ? 150 : 1000) + " 元"));
      assertTrue(note.contains("此申请由 CRM 发起，审批通过后仍需在发货详情执行，不自动修改实际收款"));
      assertEquals(original, shipment);
      assertEquals(proposal, build(mapper.readTree(proposal.action().toString())));
    }
    input.withObject("recipient").put("phone", "错误号码");
    assertThrows(ApiException.class, () -> build(input));
  }

  @Test void remarkIsReplayableWithoutRepeatingSandboxPrefixAndBindsOnlyRelevantContent() throws Exception {
    var input = input("REMARK").put("remark", " 轻放 ").put("paid", 999).put("recipient", "ignored");
    var proposal = build(input);
    assertEquals("轻放", proposal.action().path("remark").asText());
    assertEquals(4, proposal.action().size());
    assertEquals("【CRM沙箱测试，禁止实际发货】轻放", proposal.change().at("/after/remark").asText());
    observed.put("modified", "2026-12-16 10:00:00");
    assertEquals(proposal, build(mapper.readTree(proposal.action().toString())));
    assertEquals(proposal, build(input.put("ignored", true)));
    assertNotEquals(proposal.change().path("id"), build(input.put("remark", "易碎")).change().path("id"));
    input.put("remark", "轻放");
    order.put("paid", 1);
    assertNotEquals(proposal.change().path("fingerprint"), build(input).change().path("fingerprint"));
    order.put("paid", 0);
    shipment.put("editVersion", "version-2");
    assertThrows(ApiException.class, () -> build(input));
    assertNotEquals(proposal.change().path("id"), build(input.put("version", "version-2")).change().path("id"));
    assertThrows(ApiException.class, () -> build(input.put("remark", "长".repeat(401))));
  }

  @Test void cancellationIsSeparateFromAddressAndRemarkInWarehouseProcessing() throws Exception {
    observed.put("status", "Delivering");
    var proposal = build(input("CANCEL").put("remark", "ignored"));
    assertEquals(3, proposal.action().size());
    assertEquals(proposal.change().path("before"), proposal.change().path("after"));
    assertTrue(field(form(proposal), "note").contains("取消聚水潭发货订单，不自动退款"));
    assertThrows(ApiException.class, () -> build(input("REMARK").put("remark", "轻放")));
    assertThrows(ApiException.class, () -> build(input("CANCEL").put("reason", " ")));
    observed.put("status", "Sent");
    assertThrows(ApiException.class, () -> build(input("CANCEL")));
  }

  @Test void replacementRebuildsActualSkuPricesAndWarehouseWithoutFabricatingARefund() throws Exception {
    assertThrows(ApiException.class, () -> build(amend()));
    fullPayment();
    var original = state.deepCopy();
    var proposal = build(amend());
    assertEquals("301.67", proposal.change().at("/after/pay_amount").asText());
    assertEquals("301.67", proposal.change().at("/after/items/0/amount").asText());
    assertEquals(3, proposal.action().at("/items/0").size());
    assertEquals(1, proposal.action().at("/mappings/0").size());
    assertFalse(proposal.action().path("manualCancellation").asBoolean(true));
    assertEquals(1000, proposal.beforeOrder().path("paid").asInt());
    assertEquals(1000, proposal.effective().path("paid").asInt());
    String note = field(form(proposal), "note");
    assertTrue(note.contains("变更前仓库 5，变更后仓库 8"));
    assertTrue(note.contains("实际已收 1000 元"));
    assertTrue(note.contains("SKU-1 × 10") && note.contains("SKU-1 × 3"));
    assertEquals(proposal, build(mapper.readTree(proposal.action().toString())));
    var same = amend();
    ((ObjectNode) same.at("/items/0")).put("price", 100.555);
    assertEquals(proposal, build(same));
    assertNotEquals(proposal.change().path("id"), build(amend().put("warehouseId", 9)).change().path("id"));
    assertEquals(original, state);
  }

  @Test void replacingMerchandiseRetainsCustomerShippingWithoutChangingTheCashDelta() throws Exception {
    fullPayment();
    order.put("total", 1020).put("paid", 1020).put("freight", 20);
    shipment.set("snapshot", order.deepCopy());
    for (var document : java.util.List.of(observed, shipment.withObject("request")))
      document.put("freight", 20).put("pay_amount", 1020);
    var proposal = build(amend());
    assertEquals("301.67", proposal.change().at("/after/items/0/amount").asText());
    assertEquals("20", proposal.change().at("/after/freight").asText());
    assertEquals("321.67", proposal.change().at("/after/pay_amount").asText());
    assertEquals("-698.33", proposal.change().path("difference").asText());
    assertTrue(field(form(proposal), "note").contains("运费"));
  }

  @Test void replacementChecksEachSkuAndRejectsMalformedAndUnverifiedPayment() {
    fullPayment();
    var input = amend();
    ((ObjectNode) input.at("/mappings/0")).put("skuId", "other");
    assertThrows(ApiException.class, () -> build(input));
    var fractional = amend();
    ((ObjectNode) fractional.at("/items/0")).put("qty", 1.1);
    assertThrows(ApiException.class, () -> build(fractional));
    assertThrows(ApiException.class, () -> build(amend().put("warehouseId", 1.1)));
    assertThrows(ApiException.class, () -> build(amend().put("reason", "长".repeat(161))));
    assertThrows(ApiException.class, () -> build(amend().put("manualCancellation", "true")));
    order.put("paid", 900);
    assertThrows(ApiException.class, () -> build(amend()));
  }

  @Test void manualReplacementRequiresVerifiedPriorCancellationAndNoOutbound() throws Exception {
    fullPayment();
    var input = amend().put("manualCancellation", true);
    assertThrows(ApiException.class, () -> build(input));
    shipment.put("status", "CANCELLED");
    observed.put("status", "Cancelled");
    ((ObjectNode) observed.at("/items/0")).put("item_status", "Cancelled");
    assertTrue(field(form(build(input)), "note").contains("核对已手工取消的旧单"));
    assertThrows(ApiException.class, () -> build(amend()));
    assertThrows(ApiException.class, () -> build(input("CANCEL")));
    shipment.withObject("lastExternalObservation").withArray("outbounds").addObject().put("status", "Draft");
    assertThrows(ApiException.class, () -> build(input));
  }

  @Test void verifiedReplacementHistoryDoesNotBlockLaterCrmChanges() {
    var input = input("REMARK").put("remark", "轻放");
    var proposal = build(input);
    var old = observed.withArray("items").addObject().put("sku_id", "OLD")
        .put("item_status", "Replaced").put("qty", "0").put("price", 100).put("amount", "0.00");
    var original = observed.deepCopy();
    assertEquals(proposal, build(input));
    ShipmentChangeProposal.verifyShipment(mapper, state, shipment, "sandbox", "ORDER_EDIT", false);
    assertEquals(original, observed);
    old.put("amount", "0.01");
    assertThrows(ApiException.class, () -> build(input));
    old.put("amount", 0).put("item_status", "Cancelled");
    assertThrows(ApiException.class, () -> build(input));
    old.put("item_status", "Replaced").put("sku_type", "combine");
    assertThrows(ApiException.class, () -> build(input));
    old.put("sku_type", "normal");
    ((ObjectNode) observed.at("/items/0")).put("item_status", "Replaced");
    assertThrows(ApiException.class, () -> build(input), "An active replaced line must still block changes");
  }

  @Test void unverifiedConfirmationCannotOverrideTheOriginalFullPaymentCheck() {
    fullPayment();
    order.put("paid", 1100);
    var current = order.deepCopy().put("total", 1100);
    shipment.set("effectiveOrder", current);
    assertThrows(ApiException.class, () -> ShipmentChangeProposal.currentOrder(state, shipment));
    shipment.putObject("executionApproval").put("source", "JUSHUITAN_CONFIRMED");
    assertThrows(ApiException.class, () -> ShipmentChangeProposal.currentOrder(state, shipment));
  }

  @Test void rejectsUnverifiedSplitOrStaleShipment() {
    var input = input("CANCEL");
    shipment.put("externalReadVerified", false);
    assertThrows(ApiException.class, () -> build(input));
    shipment.put("externalReadVerified", true).putObject("externalDifference");
    assertThrows(ApiException.class, () -> build(input));
    shipment.remove("externalDifference");
    observed.put("shop_id", 2);
    assertThrows(ApiException.class, () -> build(input));
    observed.put("shop_id", 1).put("wms_co_id", 2);
    assertThrows(ApiException.class, () -> build(input));
    observed.put("wms_co_id", 5).put("o_id", 456);
    assertThrows(ApiException.class, () -> build(input));
    observed.put("o_id", 123).put("remark", "临时变动");
    assertThrows(ApiException.class, () -> build(input));
    observed.put("remark", "原备注");
    ((ObjectNode) observed.at("/items/0")).put("item_status", "Split");
    assertThrows(ApiException.class, () -> build(input));
    shipment.remove("lastExternalObservation");
    assertThrows(ApiException.class, () -> build(input));
  }
}
