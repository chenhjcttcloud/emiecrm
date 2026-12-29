package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NativeFreightExecutionTest {
  private final ObjectMapper mapper = new ObjectMapper();

  static ObjectNode approvedShipment(ObjectMapper mapper, JsonNode order, int total, int freight) {
    var shipment = mapper.createObjectNode().put("orderId", order.path("id").asText())
        .put("creditFulfillment", true).put("approvalUuid", "original-uuid").put("status", "CANCELLED");
    shipment.set("snapshot", order.deepCopy());
    ObjectNode effective = order.deepCopy();
    effective.put("total", total).put("freight", freight).put("freeAmount", 0);
    shipment.set("effectiveOrder", effective);
    var approval = shipment.putObject("executionApproval").put("source", "FEISHU_NATIVE_FREIGHT")
        .put("orderId", order.path("id").asText()).put("id", "freight-review").put("changeId", "EXT-1")
        .put("status", "APPROVED").put("applicationStatus", "APPLIED")
        .put("serialNumber", "123").put("instanceCode", "edit").put("originalInstanceCode", "original")
        .put("originalApprovalUuid", "original-uuid").put("approvedAt", "2026-12-11T09:00:00Z")
        .put("appliedAt", "2026-12-15T01:00:00Z").put("confirmedBy", "财务").put("fingerprint", "difference-1")
        .put("executionHash", ApprovedCreditExecution.executionHash(effective));
    var change = shipment.putArray("externalChanges").addObject().put("id", "EXT-1").put("status", "CONFIRMED")
        .put("scope", "FREIGHT_ONLY").put("confirmedBy", "财务").put("fingerprint", "difference-1");
    change.set("approval", approval.deepCopy());
    var before = change.putObject("before").put("wms_co_id", 100).put("pay_amount", order.path("total").asText())
        .put("freight", "0").put("free_amount", "0");
    before.putArray("items").addObject().put("sku_id", "sku").put("qty", "1").put("price", order.path("total").asText());
    change.set("after", before.deepCopy().put("pay_amount", Integer.toString(total)).put("freight", Integer.toString(freight)));
    return shipment;
  }

  private ObjectNode order() {
    var order = mapper.createObjectNode().put("id", "o1").put("type", "销售订单").put("customerId", "c1")
        .put("owner", "sales").put("total", 1000).put("paid", 0);
    order.putArray("items").addObject().put("product", "p1").put("qty", 1).put("price", 1000);
    order.putObject("approvalDraft").put("creditFulfillment", true).put("recipientName", "原收件人");
    return order;
  }

  private static void refreshHashAndArchive(ObjectNode shipment) {
    var marker = shipment.withObject("executionApproval");
    marker.put("executionHash", ApprovedCreditExecution.executionHash(shipment.path("effectiveOrder")));
    ((ObjectNode) shipment.at("/externalChanges/0")).set("approval", marker.deepCopy());
  }

  @Test void approvedFreightStaysCollectibleAfterActualPaymentAndLaterLogisticsChanges() throws Exception {
    var order = order();
    var shipment = approvedShipment(mapper, order, 1020, 20);
    assertTrue(ApprovedCreditExecution.trusted(shipment, order));
    assertEquals(1020, ApprovedCreditExecution.effective(shipment, order).path("total").asInt());
    assertEquals(1000, order.path("total").asInt());
    order.put("paid", 1020).put("updated", "later").put("method", "银行转账");
    shipment.put("status", "SHIPPED").put("updatedAt", "later").put("syncError", "unavailable");
    shipment.putObject("externalDifference").put("id", "EXT-2");
    shipment.withObject("effectiveOrder").put("total", new BigDecimal("1020.00"));
    assertTrue(ApprovedCreditExecution.trusted(mapper.readTree(shipment.toString()), order));
  }

  @Test void liveDisplayChangesDoNotInvalidateTheFrozenContractButAChangedSnapshotDoes() {
    var order = order().put("note", "提交内容").put("customer", "客户");
    var shipment = approvedShipment(mapper, order, 1020, 20);
    order.put("note", "跟进备注").put("customer", "客户现名");
    assertTrue(ApprovedCreditExecution.trusted(shipment, order));
    assertFalse(ApprovedCreditExecution.trusted(shipment, order.deepCopy().put("owner", "another")));
    shipment.withObject("snapshot").put("note", "changed");
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @ParameterizedTest
  @ValueSource(strings = {"source", "status", "applicationStatus", "orderId", "id", "changeId", "appliedAt",
      "serialNumber", "instanceCode", "originalInstanceCode", "originalApprovalUuid", "approvedAt", "confirmedBy", "fingerprint"})
  void missingEvidenceCannotRaiseTheReceiptLimitEvenWhenCopiedIntoHistory(String key) {
    var order = order();
    var shipment = approvedShipment(mapper, order, 1020, 20);
    shipment.withObject("executionApproval").put(key, " ");
    refreshHashAndArchive(shipment);
    assertSame(order, ApprovedCreditExecution.effective(shipment, order));
  }

  @Test void markerMustMatchTheOriginalApprovalAndTheEntireArchivedDecision() {
    var order = order();
    var shipment = approvedShipment(mapper, order, 1020, 20);
    assertFalse(ApprovedCreditExecution.trusted(shipment.deepCopy().put("approvalUuid", "other"), order));
    assertFalse(ApprovedCreditExecution.trusted(shipment.deepCopy().put("orderId", "other"), order));
    for (String key : List.of("source", "serialNumber", "approvedAt", "confirmedBy", "fingerprint")) {
      var changed = shipment.deepCopy();
      changed.withObject("executionApproval").put(key, key.equals("source") ? "FEISHU_EXTERNAL_CHANGE" : "different");
      assertFalse(ApprovedCreditExecution.trusted(changed, order), key);
    }
    shipment.withObject("executionApproval").put("originalInstanceCode", "edit");
    refreshHashAndArchive(shipment);
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @ParameterizedTest
  @ValueSource(strings = {"id", "status", "scope", "confirmedBy", "fingerprint", "supersededBy"})
  void onlyTheExactConfirmedFreightChangeQualifies(String key) {
    var order = order();
    var shipment = approvedShipment(mapper, order, 1020, 20);
    ((ObjectNode) shipment.at("/externalChanges/0")).put(key, "SUPERSEDED");
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @Test void duplicateOrAbsentHistoryCannotAuthorizeTheExecution() {
    var order = order();
    var shipment = approvedShipment(mapper, order, 1020, 20);
    shipment.withArray("externalChanges").add(shipment.at("/externalChanges/0").deepCopy());
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
    shipment.remove("externalChanges");
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @Test void changedContractCannotBeConcealedByRegeneratingItsExecutionHash() {
    var order = order();
    for (String key : List.of("items", "customerId", "type", "owner", "approvalDraft", "note", "freeAmount")) {
      var shipment = approvedShipment(mapper, order, 1020, 20);
      shipment.withObject("effectiveOrder").put(key, "1");
      refreshHashAndArchive(shipment);
      assertFalse(ApprovedCreditExecution.trusted(shipment, order), key);
    }
    assertFalse(ApprovedCreditExecution.trusted(approvedShipment(mapper, order, 1021, 20), order));
    assertFalse(ApprovedCreditExecution.trusted(approvedShipment(mapper, order, 1000, 0), order));
    assertFalse(ApprovedCreditExecution.trusted(approvedShipment(mapper, order, 980, -20), order));
    var shipment = approvedShipment(mapper, order, 1020, 20);
    assertFalse(ApprovedCreditExecution.trusted(shipment, order.deepCopy().put("freight", 1)));
    assertFalse(ApprovedCreditExecution.trusted(shipment, order.deepCopy().put("freeAmount", 1)));
    shipment.withObject("effectiveOrder").put("total", 1030).put("freight", 30);
    assertFalse(ApprovedCreditExecution.trusted(shipment, order));
  }

  @Test void archivedWarehouseItemsAndEveryAmountMustMatch() {
    var order = order();
    for (String side : List.of("before", "after")) {
      for (String key : List.of("items", "wms_co_id", "pay_amount", "freight", "free_amount")) {
        var shipment = approvedShipment(mapper, order, 1020, 20);
        var archive = (ObjectNode) shipment.at("/externalChanges/0/" + side);
        archive.put(key, 1234);
        assertFalse(ApprovedCreditExecution.trusted(shipment, order), side + "." + key);
        archive.remove(key);
        assertFalse(ApprovedCreditExecution.trusted(shipment, order), side + "." + key);
      }
    }
  }
}
