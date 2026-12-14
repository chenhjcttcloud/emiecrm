package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class FeishuExternalChangeApprovalServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final JushuitanService jst = mock(JushuitanService.class);
  private final FeishuApprovalClient client = mock(FeishuApprovalClient.class);
  private final AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final Actor sales = new Actor("sales", "销售", Set.of("business.read", "business.write"));
  private final Actor reader = new Actor("reader", "只读", Set.of("business.read"));
  private FeishuExternalChangeApprovalService service;
  private ObjectNode stored;
  private ObjectNode state;
  private ObjectNode original;

  @BeforeEach void prepare() throws Exception {
    when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    when(client.identityReady()).thenReturn(true);
    when(client.ready("销售订单")).thenReturn(true);
    when(client.appId()).thenReturn("app");
    when(client.approvalCode("销售订单")).thenReturn("template");
    when(client.definition("template")).thenReturn(FeishuApprovalFixtures.definition());
    when(client.create(eq("template"), eq("ou_sales"), anyString(), any(ArrayNode.class))).thenReturn("change-instance");
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree(call.getArgument(0, String.class)));
    when(db.rows(startsWith("SELECT DISTINCT i.open_id"), eq("app"), eq("sales")))
        .thenReturn(List.of(Map.of("open_id", "ou_sales")));
    original = mapper.createObjectNode().put("status", "APPROVED").put("openId", "ou_sales")
        .put("instanceCode", "original-instance").put("uuid", "original-uuid");
    when(db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", "o1"))
        .thenAnswer(call -> List.of(Map.of("payload", original.toString())));
    when(db.rows(startsWith("SELECT payload FROM feishu_receipt_approvals"))).thenReturn(List.of());
    state = FeishuApprovalFixtures.state();
    var fixture = new JushuitanCreditPushPolicyTest();
    var order = fixture.order().put("total", 1000).put("updated", "2026-12-11 12:00:00");
    ((ObjectNode) order.path("items").get(0)).put("price", 1000);
    order.withObject("approvalDraft").put("recipientProvince", "广东省").put("recipientCity", "深圳市")
        .put("recipientDistrict", "南山区").put("recipientAddress", "仅隔离验证不实际发货");
    state.set("products", fixture.products());
    state.withArray("orders").add(order);
    when(db.state(anyBoolean())).thenAnswer(call -> state.deepCopy());
    var before = (ObjectNode) mapper.readTree("""
        {"pay_amount":"1000","freight":"0","free_amount":"0","wms_co_id":42,
         "receiver_name":"测试收货人","receiver_mobile":"00000000000","receiver_phone":"",
         "receiver_state":"广东省","receiver_city":"深圳市","receiver_district":"南山区",
         "receiver_address":"仅隔离验证不实际发货","remark":"",
         "items":[{"sku_id":"SKU-1","qty":"1","price":"1000","amount":"1000"}]}
        """);
    var after = before.deepCopy().put("pay_amount", "1020").put("freight", "20").put("receiver_name", "新收货人");
    stored = mapper.createObjectNode().put("orderId", "o1").put("environment", "sandbox")
        .put("editVersion", "version-1").put("creditFulfillment", true).put("externalReadVerified", true)
        .put("status", "ACCEPTED").put("soId", "N2612110001").put("oId", 10001);
    stored.set("snapshot", order.deepCopy()); stored.set("request", before.deepCopy());
    stored.putArray("shipments"); stored.putObject("lastExternalObservation").putArray("outbounds");
    var diff = stored.putObject("externalDifference").put("id", "EXT-1").put("fingerprint", "fp-1")
        .put("kind", "CONTENT").put("status", "BLOCKED").put("coreChanged", true).put("difference", "20");
    diff.set("before", before); diff.set("after", after); diff.set("beforeOrder", order.deepCopy());
    diff.putArray("blockedReasons").add("含运费或订单级优惠，当前CRM明细模型不能直接采纳，请人工核对")
        .add("账期订单商品或金额变更须重新核对审批及应收，不能按全款差额流程直接采纳");
    when(jst.externalApprovalRecord(eq("o1"), anyBoolean())).thenAnswer(call -> stored.deepCopy());
    doAnswer(call -> { stored = call.getArgument(0, ObjectNode.class).deepCopy(); return null; }).when(jst).storeExternalApproval(any());
    when(jst.externalApprovalPublic(any())).thenAnswer(call -> call.getArgument(0, ObjectNode.class).deepCopy());
    when(jst.sync("o1")).thenAnswer(call -> stored.deepCopy());
    when(jst.applyApprovedExternalChange(eq("o1"), any())).thenAnswer(call -> {
      var applied = call.getArgument(1, ObjectNode.class);
      applied.put("applicationStatus", "APPLIED").put("appliedAt", "2026-12-11T06:00:00.000Z");
      stored.set("externalApproval", applied.deepCopy());
      return stored.deepCopy();
    });
    service = new FeishuExternalChangeApprovalService(db, jst, client, mapper, manager, executor, "sandbox");
  }

  private ObjectNode input() {
    return mapper.createObjectNode().put("id", "EXT-1").put("fingerprint", "fp-1")
        .put("version", "version-1").put("reason", "客户承担20元运费，实收保持0");
  }

  private ObjectNode current() { return (ObjectNode) stored.path("externalApproval"); }

  private ObjectNode instance(String status) {
    var result = mapper.createObjectNode().put("instance_code", "change-instance").put("approval_code", "template")
        .put("uuid", current().path("uuid").asText()).put("open_id", "ou_sales").put("status", status);
    result.put("form", current().path("form").toString());
    return result;
  }

  private void pending() { service.submit("o1", input(), sales); service.sendQueued("o1"); }

  @Test void submissionPersistsIndependentQueueAndFreightWithoutCashOrOriginalApprovalWrites() {
    var originalBefore = original.deepCopy(); var stateBefore = state.deepCopy();
    service.submit("o1", input(), sales);
    assertEquals("QUEUED", current().path("status").asText());
    assertEquals(1020, current().path("effectiveOrder").path("total").asInt());
    assertEquals(20, current().path("effectiveOrder").path("freight").asInt());
    assertEquals(0, current().path("effectiveOrder").path("paid").asInt());
    assertEquals(state.path("orders").get(0), current().path("originalOrderSnapshot"));
    assertFalse(current().path("uuid").asText().isBlank());
    assertTrue(current().path("form").isArray());
    assertEquals(originalBefore, original); assertEquals(stateBefore, state);
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
    verify(db, never()).receipt(any()); verify(db, never()).state(any(JsonNode.class));
    verify(executor).execute(any(Runnable.class));
  }

  @Test void duplicateSubmissionAndDoubleDispatchNeverCreateASecondApproval() {
    service.submit("o1", input(), sales); String uuid = current().path("uuid").asText();
    service.submit("o1", input(), sales); service.sendQueued("o1"); service.sendQueued("o1");
    assertEquals(uuid, current().path("uuid").asText()); assertEquals("PENDING", current().path("status").asText());
    verify(client, times(1)).create(eq("template"), eq("ou_sales"), eq(uuid), any());
    verify(executor, times(1)).execute(any(Runnable.class));
  }

  @Test void readOnlyOtherInitiatorAndUnapprovedOriginalCannotSubmit() {
    assertThrows(ApiException.class, () -> service.submit("o1", input(), reader));
    original.put("openId", "ou_other");
    assertThrows(ApiException.class, () -> service.submit("o1", input(), sales));
    original.put("openId", "ou_sales").put("status", "PENDING");
    assertThrows(ApiException.class, () -> service.submit("o1", input(), sales));
    assertFalse(stored.has("externalApproval")); verify(client, never()).create(anyString(), anyString(), anyString(), any());
  }

  @Test void staleBrowserVersionAndReceiptInFlightCannotQueueAnApproval() {
    var stale = input().put("version", "older");
    assertThrows(ApiException.class, () -> service.submit("o1", stale, sales));
    when(db.rows(startsWith("SELECT payload FROM feishu_receipt_approvals")))
        .thenReturn(List.of(Map.of("payload", "{\"allocations\":[{\"orderId\":\"o1\"}]}")));
    assertThrows(ApiException.class, () -> service.submit("o1", input(), sales));
    assertFalse(stored.has("externalApproval"));
  }

  @Test void changedErpOrReceiptBeforeDispatchMarksQueueStaleWithoutAnExternalCreate() {
    service.submit("o1", input(), sales);
    stored.withObject("externalDifference").put("fingerprint", "fp-newer");
    service.sendQueued("o1");
    assertEquals("STALE", current().path("status").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
  }

  @Test void receiptStartingAfterQueueBlocksDispatch() {
    service.submit("o1", input(), sales);
    when(db.rows(startsWith("SELECT payload FROM feishu_receipt_approvals")))
        .thenReturn(List.of(Map.of("payload", "{\"allocations\":[{\"orderId\":\"o1\"}]}")));
    service.sendQueued("o1");
    assertEquals("STALE", current().path("status").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
  }

  @Test void transientErpReadFailureKeepsDurableQueueAndRetriesWithoutChangingUuid() {
    service.submit("o1", input(), sales); String uuid = current().path("uuid").asText();
    stored.put("syncError", "暂时不可用").put("externalReadVerified", false);
    service.sendQueued("o1");
    assertEquals("QUEUED", current().path("status").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
    stored.remove("syncError"); stored.put("externalReadVerified", true);
    service.sendQueued("o1");
    assertEquals("PENDING", current().path("status").asText()); assertEquals(uuid, current().path("uuid").asText());
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
  }

  @Test void displayTimestampChangesDoNotInvalidateTheFrozenContractBeforeDispatch() {
    service.submit("o1", input(), sales);
    ((ObjectNode) state.path("orders").get(0)).put("updated", "2026-12-11 12:05:00");
    service.sendQueued("o1");
    assertEquals("PENDING", current().path("status").asText());
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
  }

  @Test void unknownCreateIsRecoveredByFrozenUuidAndNeverCreatesAgain() {
    when(client.create(anyString(), anyString(), anyString(), any())).thenThrow(mock(FeishuApprovalClient.Uncertain.class));
    service.submit("o1", input(), sales); service.sendQueued("o1");
    assertEquals("UNKNOWN", current().path("status").asText());
    String uuid = current().path("uuid").asText();
    when(client.instance(uuid)).thenReturn(instance("PENDING"));
    service.sync("o1", reader);
    assertEquals("PENDING", current().path("status").asText()); assertEquals(uuid, current().path("uuid").asText());
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
    verify(client).instance(uuid);
  }

  @Test void aMissingUnknownLookupDoesNotResendEvenOnExplicitOriginalRetry() {
    when(client.create(anyString(), anyString(), anyString(), any())).thenThrow(mock(FeishuApprovalClient.Uncertain.class));
    service.submit("o1", input(), sales); service.sendQueued("o1");
    String uuid = current().path("uuid").asText();
    when(client.instance(uuid)).thenThrow(mock(FeishuApprovalClient.NotFound.class));
    service.submit("o1", input().put("retryOriginal", true).put("originalVersion", current().path("id").asText()), sales);
    assertEquals("UNKNOWN", current().path("status").asText());
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
  }

  @Test void expiredSubmittingLeaseUsesUuidInsteadOfRepeatingCreate() {
    service.submit("o1", input(), sales);
    current().put("status", "SUBMITTING").put("leaseUntil", 0).put("attempt", "crashed-attempt");
    String uuid = current().path("uuid").asText();
    when(client.instance(uuid)).thenReturn(instance("PENDING"));
    service.sync("o1", reader);
    assertEquals("PENDING", current().path("status").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
  }

  @ParameterizedTest @ValueSource(strings = {"instance_code", "approval_code", "uuid", "open_id"})
  void mismatchedInstanceIdentityCannotApply(String field) {
    pending(); var remote = instance("APPROVED").put(field, "other");
    when(client.instance("change-instance")).thenReturn(remote);
    assertThrows(ApiException.class, () -> service.sync("o1", reader));
    assertEquals("PENDING", current().path("status").asText());
    verify(jst, never()).applyApprovedExternalChange(anyString(), any());
  }

  @ParameterizedTest @ValueSource(strings = {"REJECTED", "CANCELED", "DELETED"})
  void rejectionAndWithdrawalDoNotApplyOrWriteCash(String result) {
    pending(); when(client.instance("change-instance")).thenReturn(instance(result));
    service.sync("o1", reader);
    assertEquals(result, current().path("status").asText());
    assertEquals("NOT_APPLICABLE", current().path("applicationStatus").asText());
    verify(jst, never()).applyApprovedExternalChange(anyString(), any()); verify(db, never()).receipt(any());
  }

  @Test void approvedSameFormAppliesOnceOnlyAfterFreshErpRead() {
    pending(); when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    clearInvocations(jst);
    service.sync("o1", reader); service.sync("o1", reader);
    assertEquals("APPLIED", current().path("applicationStatus").asText());
    var sequence = inOrder(jst);
    sequence.verify(jst).sync("o1");
    sequence.verify(jst).applyApprovedExternalChange(eq("o1"), any());
    verify(jst, times(1)).applyApprovedExternalChange(eq("o1"), any());
    verify(db, never()).receipt(any()); assertEquals(0, state.path("orders").get(0).path("paid").asInt());
  }

  @Test void approvalAcceptsPresentationNamesRadioOptionKeysAndEquivalentNumbers() {
    pending();
    var remote = instance("APPROVED"); var form = (ArrayNode) current().path("form").deepCopy();
    for (var widget : form) {
      ((ObjectNode) widget).put("name", "飞书展示名称").putObject("ext").put("presentationOnly", true);
      if ("radioV2".equals(widget.path("type").asText())) {
        String key = widget.path("value").asText();
        ((ObjectNode) widget).put("value", "销售订单").putObject("option").put("key", key).put("text", "销售订单");
      }
      if ("amount".equals(widget.path("type").asText())) {
        ((ObjectNode) widget).put("value", "1020.00").remove("currency");
        ((ObjectNode) widget.path("ext")).put("currency", "CNY");
      }
    }
    remote.put("form", form.toString()); when(client.instance("change-instance")).thenReturn(remote);
    service.sync("o1", reader);
    assertEquals("APPLIED", current().path("applicationStatus").asText());
  }

  @Test void modifiedRemoteAmountBlocksApplicationAndCanBeRecheckedWithoutAnotherInstance() {
    pending(); var remote = instance("APPROVED"); var form = (ArrayNode) current().path("form").deepCopy();
    for (var widget : form) if ("amount".equals(widget.path("type").asText())) ((ObjectNode) widget).put("value", 1030);
    remote.put("form", form.toString()); when(client.instance("change-instance")).thenReturn(remote);
    service.sync("o1", reader);
    assertEquals("APPROVED", current().path("status").asText());
    assertEquals("APPLY_BLOCKED", current().path("applicationStatus").asText());
    verify(jst, never()).applyApprovedExternalChange(anyString(), any());
    when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    service.sync("o1", reader);
    assertEquals("APPLIED", current().path("applicationStatus").asText());
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
  }

  @ParameterizedTest @ValueSource(strings = {"missing", "items", "note", "currency", "radio-label", "extra"})
  void changedOrIncompleteApprovalFormNeverAuthorizesFrozenContents(String changed) {
    pending(); var remote = instance("APPROVED"); var form = (ArrayNode) current().path("form").deepCopy();
    if ("missing".equals(changed)) remote.remove("form");
    else {
      for (var widget : form) {
        var field = (ObjectNode) widget;
        if ("items".equals(changed) && "fieldList".equals(field.path("type").asText()))
          ((ObjectNode) field.path("value").get(0).get(0)).put("value", "另一商品");
        if ("note".equals(changed) && "note".equals(field.path("id").asText())) field.put("value", "删除了运费与变更说明");
        if ("currency".equals(changed) && "amount".equals(field.path("type").asText())) {
          field.remove("currency"); field.putObject("ext").put("currency", "USD");
        }
        if ("radio-label".equals(changed) && "radioV2".equals(field.path("type").asText())) {
          String key = field.path("value").asText();
          field.put("value", "已改成其他订单类型").putObject("option").put("key", key);
        }
      }
      if ("extra".equals(changed)) form.addObject().put("id", "unexpected-control").put("type", "input").put("value", "新增业务说明");
      remote.put("form", form.toString());
    }
    when(client.instance("change-instance")).thenReturn(remote); service.sync("o1", reader);
    assertEquals("APPROVED", current().path("status").asText());
    assertEquals("APPLY_BLOCKED", current().path("applicationStatus").asText());
    verify(jst, never()).applyApprovedExternalChange(anyString(), any()); verify(db, never()).receipt(any());
  }

  @Test void approvedButBlockedApplicationCanRetryWithoutNewUuidOrApproval() {
    pending(); when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    when(jst.applyApprovedExternalChange(eq("o1"), any())).thenThrow(new ApiException("订单正在收款审批，未更新"));
    service.sync("o1", reader);
    assertEquals("APPLY_BLOCKED", current().path("applicationStatus").asText());
    String uuid = current().path("uuid").asText();
    when(jst.applyApprovedExternalChange(eq("o1"), any())).thenAnswer(call -> {
      current().put("applicationStatus", "APPLIED"); return stored.deepCopy();
    });
    service.sync("o1", reader);
    assertEquals("APPLIED", current().path("applicationStatus").asText());
    assertEquals(uuid, current().path("uuid").asText()); verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
  }

  @Test void aNewerErpFingerprintMakesApprovedRequestStale() {
    pending(); when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    when(jst.sync("o1")).thenAnswer(call -> {
      stored.withObject("externalDifference").put("fingerprint", "fp-newer"); return stored.deepCopy();
    });
    when(jst.applyApprovedExternalChange(eq("o1"), any())).thenThrow(new ApiException("聚水潭变更内容已变化"));
    service.sync("o1", reader);
    assertEquals("STALE", current().path("applicationStatus").asText());
    assertEquals("APPROVED", current().path("status").asText()); verify(db, never()).receipt(any());
  }

  @Test void changedOriginalOrderMakesApprovedRequestStaleAndAllowsExplicitReapproval() {
    pending(); when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    ((ObjectNode) state.path("orders").get(0)).put("note", "审批期间另行维护的备注");
    when(jst.applyApprovedExternalChange(eq("o1"), any())).thenThrow(new ApiException("原订单快照已变化"));
    service.sync("o1", reader);
    assertEquals("STALE", current().path("applicationStatus").asText());
    String originalId = current().path("id").asText();
    service.submit("o1", input().put("originalVersion", originalId), sales);
    assertEquals("QUEUED", current().path("status").asText());
    assertNotEquals(originalId, current().path("id").asText());
    assertEquals(originalId, stored.path("externalApprovalHistory").get(0).path("id").asText());
  }

  @Test void onlyExplicitVersionedNewSubmissionReplacesRejectedRequestAndArchivesIt() {
    pending(); when(client.instance("change-instance")).thenReturn(instance("REJECTED")); service.sync("o1", reader);
    String previousId = current().path("id").asText(); String previousUuid = current().path("uuid").asText();
    assertThrows(ApiException.class, () -> service.submit("o1", input(), sales));
    service.submit("o1", input().put("originalVersion", previousId), sales);
    assertNotEquals(previousId, current().path("id").asText()); assertNotEquals(previousUuid, current().path("uuid").asText());
    assertEquals(previousUuid, stored.path("externalApprovalHistory").get(0).path("uuid").asText());
  }

  @Test void flowUsesSeparateInstanceAndResolvesCurrentApprovers() {
    pending(); var remote = instance("PENDING");
    remote.putArray("task_list").addObject().put("id", "task").put("node_id", "node")
        .put("node_name", "变更审批").put("open_id", "ou_manager").put("status", "PENDING");
    when(client.instance("change-instance")).thenReturn(remote);
    when(client.userNames(anySet())).thenReturn(Map.of("ou_manager", "财务经理"));
    var flow = service.flow("o1", reader);
    assertEquals("财务经理", flow.path("nodes").get(0).path("tasks").get(0).path("name").asText());
    verify(client, never()).instance("original-instance"); verify(jst, never()).applyApprovedExternalChange(anyString(), any());
  }
}
