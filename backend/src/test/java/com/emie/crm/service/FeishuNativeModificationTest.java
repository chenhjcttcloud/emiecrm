package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FeishuNativeModificationTest {
  private final FeishuApprovalClient client = mock(FeishuApprovalClient.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final long start = System.currentTimeMillis() - 100_000;
  private final ObjectNode record = mapper.createObjectNode().put("uuid", "request").put("approvalCode", "sales")
      .put("openId", "ou_user").put("instanceCode", "original");
  private final ObjectNode original = mapper.createObjectNode().put("uuid", "REQUEST").put("approval_code", "sales")
      .put("open_id", "ou_user").put("instance_code", "original").put("status", "APPROVED")
      .put("serial_number", "123").put("start_time", start).put("end_time", start + 1_000);
  private final ObjectNode edit = original.deepCopy().put("uuid", "").put("modified_instance_code", "original")
      .put("instance_code", "edit").put("start_time", start + 20_000).put("end_time", start + 21_000);
  private final ObjectNode candidate = mapper.createObjectNode().put("serial_id", "123").put("status", "approved")
      .put("code", "edit");

  @BeforeEach void prepare() {
    var form = edit.putArray("form");
    for (String label : List.of("订单总金额", "应付金额"))
      form.addObject().put("name", label).put("type", "amount").put("value", "1020.50").putObject("ext").put("currency", "CNY");
    when(client.instance("edit")).thenReturn(edit);
    when(client.searchInstances(eq("sales"), eq("ou_user"), eq(start), anyLong())).thenReturn(List.of(candidate));
  }

  private ObjectNode find() { return FeishuNativeModification.find(client, mapper, record, original); }

  @Test void followsSuccessiveEditsBackToTheVerifiedRequestWithoutUsingTheSerialAlone() {
    var first = edit.deepCopy().put("instance_code", "first").put("start_time", start + 5_000)
        .put("end_time", start + 6_000).put("status", "MODIFIED");
    when(client.instance("first")).thenReturn(first);
    edit.put("modified_instance_code", "first");
    var result = find();
    assertEquals("edit", result.path("instanceCode").asText());
    assertEquals(1020.50, result.path("total").asDouble());
    assertFalse(result.has("open_id"));
    assertFalse(result.has("form"));
    verify(client).instance("first");
    first.put("modified_instance_code", "edit");
    assertThrows(ApiException.class, this::find);
  }

  @ParameterizedTest @ValueSource(strings={"serial_number","instance_code","approval_code","open_id","status","modified_instance_code","end_time"})
  void wrongIdentityOrNonterminalDecisionCannotBeAccepted(String field) {
    edit.put(field, "PENDING");
    when(client.instance("PENDING")).thenReturn(original);
    assertThrows(ApiException.class, this::find);
  }

  @Test void revertedOrAmbiguousApprovalsAreNotImported() {
    edit.put("reverted", true);
    assertThrows(ApiException.class, this::find);
    edit.put("reverted", false);
    when(client.searchInstances(anyString(), anyString(), anyLong(), anyLong()))
        .thenReturn(List.of(candidate, candidate.deepCopy().put("code", "another")));
    assertThrows(ApiException.class, this::find);
    original.put("uuid", "wrong-request");
    assertThrows(ApiException.class, this::find);
  }

  @Test void unrelatedOrRejectedSummariesDoNotCauseDetailReads() {
    when(client.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
        candidate.deepCopy().put("code", "original"), candidate.deepCopy().put("serial_id", "other"),
        candidate.deepCopy().put("status", "rejected"), candidate.deepCopy().put("status", "pending").put("serial_id", "unrelated")));
    assertNull(find());
    verify(client, never()).instance(anyString());
  }

  @Test void pendingEditIsVerifiedAgainstTheOriginalChainAndTakesPriorityOverAnApprovedPredecessor() {
    var pending = edit.deepCopy().put("instance_code", "next").put("status", "PENDING")
        .put("modified_instance_code", "edit").put("start_time", start + 25_000);
    pending.remove(List.of("end_time", "form"));
    when(client.instance("next")).thenReturn(pending);
    record.set("nativeModification", find().put("applicationStatus", "APPLIED"));
    when(client.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
        candidate, candidate.deepCopy().put("code", "next").put("status", "pending")));
    var before = record.deepCopy();
    var notice = find();
    assertEquals("PENDING", notice.path("status").asText());
    assertEquals("next", notice.path("instanceCode").asText());
    assertEquals("123", notice.path("serialNumber").asText());
    assertEquals(Instant.ofEpochMilli(start + 25_000).toString(), notice.path("submittedAt").asText());
    assertFalse(notice.has("approvedAt") || notice.has("total") || notice.has("form") || notice.has("open_id"));
    assertEquals(before, record);
    pending.put("modified_instance_code", "original");
    assertThrows(ApiException.class, this::find);
  }

  @ParameterizedTest @ValueSource(strings = {"serial_number", "instance_code", "approval_code", "open_id",
      "modified_instance_code", "start_time", "reverted", "end_time", "unknown", "multiple"})
  void pendingSearchResultAloneNeverEstablishesAValidModification(String problem) {
    candidate.put("status", "pending");
    edit.put("status", "PENDING").put("end_time", "0");
    assertEquals("PENDING", find().path("status").asText());
    switch (problem) {
      case "reverted" -> edit.put("reverted", true);
      case "end_time" -> edit.put("end_time", start + 30_000);
      case "start_time" -> edit.put("start_time", start + 100);
      case "unknown" -> edit.put("status", "UNKNOWN");
      case "multiple" -> when(client.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(
          List.of(candidate, candidate.deepCopy().put("code", "another")));
      default -> edit.put(problem, "different");
    }
    assertThrows(ApiException.class, this::find);
  }

  @Test void aKnownPendingEditDoesNotDisappearWhenTheSearchWindowMovesOn() {
    candidate.put("status", "pending");
    edit.put("status", "PENDING").put("end_time", 0);
    var pending = find();
    record.set("nativeModificationPending", pending);
    when(client.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of());
    assertEquals(pending, find());
    edit.put("status", "UNKNOWN");
    assertThrows(ApiException.class, this::find);
    edit.put("status", "APPROVED").put("end_time", start + 35_000);
    assertEquals("APPROVED", find().path("status").asText());
    assertEquals("edit", find().path("instanceCode").asText());
    edit.put("start_time", start + 21_000);
    assertThrows(ApiException.class, this::find);
  }

  @Test void missingInconsistentOrNonCnyAmountsAreNotShownAsValid() {
    var due = (ObjectNode) edit.at("/form/1");
    due.put("value", "1020.51");
    assertTrue(find().path("total").isNull());
    due.put("value", "1020.50").withObject("ext").put("currency", "USD");
    assertTrue(find().path("total").isNull());
    due.withObject("ext").put("currency", "CNY");
    edit.withArray("form").add(due.deepCopy());
    assertTrue(find().path("total").isNull());
  }

  @Test void aMatchingAmountAloneDoesNotProveExecution() {
    var summary = find();
    var order = mapper.createObjectNode().put("id", "o1").put("customerId", "customer").put("type", "销售订单")
        .put("total", 1000).put("paid", 0);
    var shipment = mapper.createObjectNode().put("creditFulfillment", true).put("externalReadVerified", true);
    var execution = order.deepCopy().put("total", 1020.50);
    shipment.set("effectiveOrder", execution);
    FeishuNativeModification.reconcile(summary, shipment, order);
    assertEquals("REVIEW", summary.path("applicationStatus").asText());
    var marker = shipment.putObject("executionApproval").put("id", "application").put("orderId", "o1")
        .put("source", "FEISHU_EXTERNAL_CHANGE").put("status", "APPROVED").put("instanceCode", "other-approval")
        .put("appliedAt", "2026-12-10T00:00:00Z").put("changeId", "change")
        .put("executionHash", ApprovedCreditExecution.executionHash(execution));
    shipment.putArray("externalChanges").addObject().put("id", "change").put("status", "CONFIRMED").set("approval", marker);
    FeishuNativeModification.reconcile(summary, shipment, order);
    assertEquals("MATCHED", summary.path("applicationStatus").asText());
    shipment.put("status", "CANCELLED");
    FeishuNativeModification.reconcile(summary, shipment, order);
    assertEquals("REVIEW", summary.path("applicationStatus").asText());
    assertEquals(0, order.path("paid").asInt());
    assertEquals(1000, order.path("total").asInt());
  }

  private ObjectNode salesOrder() {
    var order = mapper.createObjectNode().put("id", "o1").put("type", "销售订单").put("customerId", "c1")
        .put("total", 1000).put("paid", 0).put("owner", "sales").put("status", "已批准");
    order.putObject("approvalDraft").put("creditFulfillment", true);
    order.putArray("items").addObject().put("product", "p1").put("qty", 10).put("price", 100);
    return order;
  }

  private ObjectNode freightSummary() {
    return mapper.createObjectNode().put("instanceCode", "edit").put("serialNumber", "123")
        .put("approvedAt", "2026-12-11T09:00:00Z").put("status", "APPROVED").put("total", 1020);
  }

  @Test void confirmedFreightRemainsMatchedWhenTheCancelledShipmentIsCheckedAgain() {
    var order = salesOrder();
    var shipment = NativeFreightExecutionTest.approvedShipment(mapper, order, 1020, 20)
        .put("externalReadVerified", true).put("status", "CANCELLED");
    shipment.putObject("lastExternalObservation").putArray("outbounds").addObject().put("status", "Delete");
    var priorOrder = order.deepCopy();
    var priorShipment = shipment.deepCopy();
    var summary = freightSummary().put("subtotalMismatch", true);
    FeishuNativeModification.reconcile(summary, shipment, order);
    assertEquals("MATCHED", summary.path("applicationStatus").asText());
    assertTrue(summary.path("message").asText().contains("按确认的运费更新应收"));
    assertTrue(summary.path("message").asText().contains("实收不变"));
    assertFalse(summary.path("message").asText().contains("待核对"));
    assertTrue(summary.path("subtotalMismatch").asBoolean());
    var saved = summary.deepCopy();
    FeishuNativeModification.reconcile(summary, shipment, order);
    assertEquals(saved, summary);
    assertEquals(priorOrder, order);
    assertEquals(priorShipment, shipment);
  }

  @ParameterizedTest @ValueSource(strings={"instanceCode", "serialNumber", "approvedAt", "status", "total",
      "externalDifference", "syncError", "unverified", "untrusted"})
  void anotherEditOrNewDiscrepancyCannotReuseTheFreightDecision(String mismatch) {
    var order = salesOrder();
    var shipment = NativeFreightExecutionTest.approvedShipment(mapper, order, 1020, 20)
        .put("externalReadVerified", true).put("status", "ACCEPTED");
    var summary = freightSummary();
    assertTrue(ApprovedCreditExecution.trusted(shipment, order));
    switch (mismatch) {
      case "externalDifference" -> shipment.putObject("externalDifference").put("id", "new");
      case "syncError" -> shipment.put("syncError", "查询失败");
      case "unverified" -> shipment.put("externalReadVerified", false);
      case "untrusted" -> shipment.remove("externalChanges");
      case "total" -> summary.put("total", 1040);
      case "status" -> summary.put("status", "PENDING");
      default -> summary.put(mismatch, "different");
    }
    FeishuNativeModification.reconcile(summary, shipment, order);
    assertEquals("REVIEW", summary.path("applicationStatus").asText());
  }
}
