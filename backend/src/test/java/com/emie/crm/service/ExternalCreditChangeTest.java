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

  @Test void freightAndRecipientProduceAnIndependentContractWithoutFabricatingCash() {
    var original = state.deepCopy(); var execution = candidate();
    assertEquals(1020, execution.path("total").asInt()); assertEquals(20, execution.path("freight").asInt());
    assertEquals(0, execution.path("paid").asInt()); assertEquals(1, execution.path("items").size());
    assertEquals(100, execution.path("items").get(0).path("price").asInt());
    assertEquals("新收货人", execution.path("approvalDraft").path("recipientName").asText());
    assertEquals(original, state); assertEquals(1000, record.path("request").path("pay_amount").asInt());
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
