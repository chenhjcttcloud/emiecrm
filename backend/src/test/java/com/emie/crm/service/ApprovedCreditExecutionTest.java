package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class ApprovedCreditExecutionTest {
  private final ObjectMapper mapper = new ObjectMapper();

  static ObjectNode approvedShipment(ObjectMapper mapper, JsonNode order, int total, int freight) {
    String soId = "CRM-0123456789abcdef0123456789abcdef";
    var shipment = mapper.createObjectNode().put("orderId", order.path("id").asText()).put("soId", soId)
        .put("creditFulfillment", true).put("environment", "sandbox").put("status", "ACCEPTED");
    shipment.set("snapshot", order.deepCopy());
    shipment.putObject("request").put("so_id", soId);
    ObjectNode effective = order.deepCopy(); effective.put("total", total).put("freight", freight).put("freeAmount", 0);
    effective.withObject("approvalDraft").put("recipientName", "新奇特-刘宇");
    shipment.set("effectiveOrder", effective);
    var approval = shipment.putObject("executionApproval").put("id", "change-approval-1").put("changeId", "EXT-1")
        .put("instanceCode", "native-change-instance-1").put("orderId", order.path("id").asText())
        .put("status", "APPROVED").put("source", "FEISHU_EXTERNAL_CHANGE").put("appliedAt", "2026-12-11T09:00:00Z")
        .put("executionHash", ApprovedCreditExecution.executionHash(effective));
    shipment.putArray("externalChanges").addObject().put("id", "EXT-1").put("status", "CONFIRMED")
        .set("approval", approval.deepCopy());
    return shipment;
  }

  private ObjectNode order() {
    var order = mapper.createObjectNode().put("id", "o1").put("type", "销售订单").put("customerId", "c1")
        .put("total", 1000).put("paid", 0);
    order.putArray("items").addObject().put("product", "p1").put("qty", 10).put("price", 100);
    return order;
  }

  @Test void contractHashIgnoresActualCashAndJsonFormattingButBindsFreightAndRecipient() {
    var shipment = approvedShipment(mapper, order(), 1020, 20); var execution = shipment.withObject("effectiveOrder");
    String hash = ApprovedCreditExecution.executionHash(execution);
    execution.put("paid", 1020).put("updated", "later").put("method", "银行转账").put("total", new BigDecimal("1020.00"));
    assertEquals(hash, ApprovedCreditExecution.executionHash(execution));
    execution.withObject("approvalDraft").put("recipientName", "另一收货人");
    assertNotEquals(hash, ApprovedCreditExecution.executionHash(execution));
  }

  @Test void nativeApprovalAndMatchingArchivedChangeAreRequiredToRaiseAReceiptLimit() {
    var order = order(); var shipment = approvedShipment(mapper, order, 1020, 20);
    assertTrue(ApprovedCreditExecution.trusted(shipment, order));
    shipment.remove("externalChanges"); assertFalse(ApprovedCreditExecution.trusted(shipment, order));
    shipment = approvedShipment(mapper, order, 1020, 20);
    shipment.withObject("executionApproval").put("instanceCode", "unrelated-instance");
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @Test void changedContractsAndUnrelatedOrNonCreditOrdersCannotReuseTheMarker() {
    var order = order(); var shipment = approvedShipment(mapper, order, 1020, 20);
    shipment.withObject("effectiveOrder").put("total", 2000);
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
    shipment = approvedShipment(mapper, order, 1020, 20); shipment.put("creditFulfillment", false);
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
    shipment = approvedShipment(mapper, order, 1020, 20); order.put("customerId", "another-customer");
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @Test void aVerifiedDiscountMayExceedTheRemainingReceivable() {
    var order = order(); var shipment = approvedShipment(mapper, order, 400, 0);
    shipment.withObject("effectiveOrder").put("freeAmount", 600);
    shipment.withObject("executionApproval").put("executionHash", ApprovedCreditExecution.executionHash(shipment.path("effectiveOrder")));
    ((ObjectNode) shipment.at("/externalChanges/0")).set("approval", shipment.path("executionApproval").deepCopy());
    assertTrue(ApprovedCreditExecution.trusted(shipment, order));
    shipment.withObject("effectiveOrder").put("freeAmount", "1000000000000.00");
    shipment.withObject("executionApproval").put("executionHash", ApprovedCreditExecution.executionHash(shipment.path("effectiveOrder")));
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }
}
