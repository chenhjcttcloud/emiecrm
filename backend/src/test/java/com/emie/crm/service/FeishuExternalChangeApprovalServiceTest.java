package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.ShopScope;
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
import org.junit.jupiter.params.provider.CsvSource;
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
  private final AuthService auth = mock(AuthService.class);
  private final OrderScopeService scopes = mock(OrderScopeService.class);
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
    creator("sales");
    when(db.rows(startsWith("SELECT p.name AS user_name"), eq("app")))
        .thenReturn(List.of(Map.of("user_name", "sales", "display_name", "销售员", "open_id", "ou_sales"),
            Map.of("user_name", "other", "display_name", "原申请人", "open_id", "ou_other")));
    when(db.rows(startsWith("SELECT u.role,d.id AS department"), eq("sales")))
        .thenReturn(List.of(Map.of("role", "销售")));
    when(auth.permissions("销售")).thenReturn(sales.permissions());
    when(scopes.resolve("sales", "销售", "")).thenReturn(ShopScope.unrestricted());
    original = mapper.createObjectNode().put("orderId", "o1").put("status", "APPROVED").put("openId", "ou_sales")
        .put("instanceCode", "original-instance").put("uuid", "original-uuid");
    when(db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", "o1"))
        .thenAnswer(call -> List.of(Map.of("payload", original.toString())));
    when(db.rows(startsWith("SELECT payload FROM feishu_receipt_approvals"))).thenReturn(List.of());
    state = FeishuApprovalFixtures.state();
    var fixture = new JushuitanCreditPushPolicyTest();
    var order = fixture.order().put("owner","销售员").put("total", 1020).put("freight", 20)
        .put("updated", "2026-12-11 12:00:00");
    ((ObjectNode) order.path("items").get(0)).put("price", 1000);
    order.withObject("approvalDraft").put("recipientProvince", "广东省").put("recipientCity", "深圳市")
        .put("recipientDistrict", "南山区").put("recipientAddress", "仅隔离验证不实际发货");
    state.set("products", fixture.products());
    state.withArray("orders").add(order);
    when(db.state(anyBoolean())).thenAnswer(call -> state.deepCopy());
    var before = (ObjectNode) mapper.readTree("""
        {"so_id":"N2612110001","shop_id":15,"pay_amount":1020,"freight":20,"free_amount":0,"wms_co_id":42,
         "receiver_name":"测试收货人","receiver_mobile":"00000000000","receiver_phone":"",
         "receiver_state":"广东省","receiver_city":"深圳市","receiver_district":"南山区",
         "receiver_address":"仅隔离验证不实际发货","remark":"",
         "items":[{"sku_id":"SKU-1","qty":1,"price":1000,"amount":1000}]}
        """);
    stored = mapper.createObjectNode().put("orderId", "o1").put("environment", "sandbox")
        .put("editVersion", "version-1").put("creditFulfillment", true).put("externalReadVerified", true)
        .put("status", "ACCEPTED").put("soId", "N2612110001").put("oId", 10001);
    stored.set("snapshot", order.deepCopy()); stored.set("request", before.deepCopy());
    stored.putArray("shipments"); stored.putObject("lastExternalObservation").putArray("outbounds");
    observe(before.put("receiver_name", "新收货人"));
    when(jst.externalApprovalRecord(eq("o1"), anyBoolean())).thenAnswer(call -> stored.deepCopy());
    doAnswer(call -> { stored = call.getArgument(0, ObjectNode.class).deepCopy(); return null; }).when(jst).storeExternalApproval(any());
    when(jst.shipmentResponse(any(),any())).thenAnswer(call -> call.getArgument(0));
    when(jst.externalApprovalPublic(any())).thenAnswer(call -> call.getArgument(0, ObjectNode.class).deepCopy());
    when(jst.sync("o1")).thenAnswer(call -> stored.deepCopy());
    when(jst.applyApprovedExternalChange(eq("o1"), any())).thenAnswer(call -> {
      var applied = call.getArgument(1, ObjectNode.class);
      applied.put("applicationStatus", "APPLIED").put("appliedAt", "2026-12-11T06:00:00.000Z");
      stored.set("externalApproval", applied.deepCopy());
      return stored.deepCopy();
    });
    service = new FeishuExternalChangeApprovalService(db, jst, client, mapper, manager, executor, "sandbox", auth, scopes);
  }

  private void observe(ObjectNode actual) {
    var orders = stored.withObject("lastExternalObservation").putArray("orders")
        .add(actual.put("o_id", 10001).put("status", "WaitConfirm"));
    var diff = JushuitanOrderDifference.detect(mapper, stored, orders, state.path("products"), "sandbox");
    assertNotNull(diff);
    diff.put("id", "EXT-1").put("fingerprint", "fp-1")
        .put("status", diff.path("blockedReasons").isEmpty() ? "PENDING" : "BLOCKED");
    stored.set("externalDifference", diff);
  }

  private void creator(String user) {
    when(db.rows(startsWith("SELECT r.order_id,r.actor_name"), eq("o1")))
        .thenReturn(user == null ? List.of() : List.of(Map.of("order_id","o1","actor_name",user)));
  }

  private ObjectNode input() {
    return mapper.createObjectNode().put("confirmed", true).put("id", "EXT-1").put("fingerprint", "fp-1")
        .put("version", "version-1").put("reason", "客户要求更换收货人");
  }

  private ObjectNode current() { return (ObjectNode) stored.path("externalApproval"); }

  private ObjectNode instance(String status) {
    var result = mapper.createObjectNode().put("instance_code", "change-instance").put("approval_code", "template")
        .put("uuid", current().path("uuid").asText()).put("open_id", "ou_sales").put("status", status);
    result.put("form", current().path("form").toString());
    return result;
  }

  private void pending() { service.submit("o1", input(), sales); service.sendQueued("o1"); }

  @Test void recipientChangeIsQueuedWithOriginalFreightWithoutCashOrOriginalApprovalWrites() {
    var originalBefore = original.deepCopy(); var stateBefore = state.deepCopy();
    assertFalse(stored.at("/externalDifference/coreChanged").asBoolean());
    service.submit("o1", input(), sales);
    assertEquals("QUEUED", current().path("status").asText());
    assertEquals("新收货人", current().at("/effectiveOrder/approvalDraft/recipientName").asText());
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

  @ParameterizedTest @ValueSource(strings = {"sku", "freight"})
  void newErpProductAndFreightChangesCannotQueueAnotherFeishuApproval(String field) {
    var actual = stored.path("request").<ObjectNode>deepCopy();
    if ("sku".equals(field)) {
      state.withArray("products").add(state.at("/products/0").<ObjectNode>deepCopy()
          .put("id", "p2").put("jstSku", "SKU-2").put("name", "替换商品"));
      ((ObjectNode) actual.at("/items/0")).put("sku_id", "SKU-2");
    } else actual.put("freight", 30).put("pay_amount", 1030);
    observe(actual);
    assertTrue(stored.at("/externalDifference/coreChanged").asBoolean());
    var error = assertThrows(ApiException.class, () -> service.submit("o1", input(), sales));
    assertTrue(error.getMessage().contains("无需提交飞书审批"), error.getMessage());
    assertFalse(stored.has("externalApproval"));
    verify(jst, never()).storeExternalApproval(any());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
    verifyNoInteractions(executor);
  }

  @Test void pendingFreightApprovalFromBeforeDirectConfirmationIsReused() {
    observe(stored.path("request").<ObjectNode>deepCopy().put("freight", 30).put("pay_amount", 1030));
    var prior = stored.putObject("externalApproval").put("id", "legacy").put("uuid", "legacy-uuid")
        .put("orderId", "o1").put("changeId", "EXT-1").put("fingerprint", "fp-1")
        .put("status", "PENDING").put("applicationStatus", "PENDING").put("instanceCode", "existing-instance")
        .put("requestedBy", "sales").put("openId", "ou_sales").put("reason", "客户承担运费");
    var result = service.submit("o1", input().put("reason", "客户承担运费"), sales);
    assertEquals(prior, result.path("externalApproval"));
    assertEquals(prior, current());
    verify(jst, never()).storeExternalApproval(any());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
    verifyNoInteractions(executor);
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
    var other = new Actor("other", "销售", sales.permissions());
    assertEquals(403, assertThrows(ApiException.class, () -> service.submit("o1", input(), other)).status());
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

  @Test void originalFeishuApplicantAndApprovalPermissionsAloneDoNotGrantCreatorRights() {
    original.put("openId", "ou_other");
    for (String role : List.of("财务", "销售")) {
      var other = new Actor("other", role, Set.of("business.read", "business.write", "order.approve"));
      assertEquals(403, assertThrows(ApiException.class,
          () -> service.submit("o1", input().put("owner","原申请人"), other)).status());
      assertEquals(403, assertThrows(ApiException.class, () -> service.submitShipment("o1", input().put("kind","CANCEL"), other)).status());
    }
    verify(jst, never()).sync("o1");
    assertThrows(ApiException.class, () -> service.submit("o1", input().put("reason", "  "), sales));
    assertFalse(stored.has("externalApproval"));
    service.submit("o1", input(), sales);
    assertEquals("ou_sales", current().path("openId").asText());
    assertEquals("ou_other", current().at("/originalApprovalSnapshot/openId").asText());
    assertTrue(current().path("confirmed").asBoolean());
    service.sendQueued("o1");
    verify(client).create(eq("template"), eq("ou_sales"), anyString(), any());
  }

  @ParameterizedTest @ValueSource(booleans = {true, false})
  void creatorAndSignerHaveDifferentResponsibilitiesAndIdentityIsRechecked(boolean changed) {
    creator("other");
    var creator = new Actor("other", "销售", sales.permissions());
    when(db.rows(startsWith("SELECT u.role,d.id AS department"), eq("other")))
        .thenReturn(List.of(Map.of("role","销售")));
    when(scopes.resolve("other", "销售", "")).thenReturn(ShopScope.unrestricted());
    when(client.create(eq("template"),eq("ou_other"),anyString(),any(ArrayNode.class))).thenReturn("change-instance");
    assertEquals(403, assertThrows(ApiException.class, () ->
        service.submit("o1", input().put("submitterName","sales").put("requestedBy","sales"), sales)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.submitShipment("o1",input(),sales)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.submitOrderEdit("o1",input(),sales)).status());
    verify(jst,never()).sync(anyString());
    service.submit("o1", input(), creator);
    assertEquals("ORDER_CREATOR",current().path("confirmedAs").asText());
    assertEquals("other",current().path("requestedBy").asText());
    assertEquals("销售员",current().path("signerName").asText());
    assertEquals("ou_sales",current().at("/originalApprovalSnapshot/openId").asText());
    service.sendQueued("o1");
    verify(client).create(eq("template"),eq("ou_other"),anyString(),any());
    when(client.instance("change-instance")).thenReturn(instance("APPROVED").put("open_id","ou_other"));
    if (changed) creator("sales");
    service.sync("o1", reader);
    if (changed) {
      verify(jst, never()).applyApprovedExternalChange(anyString(), any());
      assertNotEquals("APPLIED", current().path("applicationStatus").asText());
    } else {
      verify(jst).applyApprovedExternalChange(eq("o1"), any());
      assertEquals("APPLIED", current().path("applicationStatus").asText());
    }
  }

  @Test void missingCreatorNeverDefaultsToSignerEvenForLegacyQueue() {
    creator(null);
    assertEquals(403,assertThrows(ApiException.class,()->service.submit("o1",input(),sales)).status());
    creator("sales");
    service.submit("o1", input(), sales);
    current().remove("confirmedAs");
    creator("other");
    service.sendQueued("o1");
    verify(client,never()).create(eq("template"),eq("ou_sales"),anyString(),any());
  }

  @Test void missingFalseOrStringConfirmationCannotQueueEitherKindOfRequest() {
    var missing = input(); missing.remove("confirmed");
    for (var body : List.of(missing, input().put("confirmed",false), input().put("confirmed","true"))) {
      assertThrows(ApiException.class, () -> service.submit("o1", body, sales));
      assertThrows(ApiException.class, () -> service.submitShipment("o1", body, sales));
    }
    verify(jst, never()).sync("o1");
    verifyNoInteractions(executor);
  }

  @Test void formerAdminCancellationNeedsFreshSignerRequestAndKeepsHistory() {
    original.put("openId", "ou_other");
    stored.putObject("externalApproval").put("id","old").put("changeId","EXT-1").put("fingerprint","fp-1")
        .put("uuid","old-uuid").put("requestedBy","other").put("openId","ou_other")
        .put("status","CANCELED").put("applicationStatus","NOT_APPLICABLE");
    assertThrows(ApiException.class, () -> service.submit("o1",input(),sales));
    var confirmed = input().put("originalVersion","old");
    service.submit("o1",confirmed,sales);
    service.submit("o1",confirmed,sales);
    assertNotEquals("old-uuid",current().path("uuid").asText());
    assertEquals("ou_other",stored.at("/externalApprovalHistory/0/openId").asText());
    assertEquals("ou_sales",current().path("openId").asText());
    verify(executor,times(1)).execute(any(Runnable.class));
  }

  @ParameterizedTest @ValueSource(strings={"missing","binding","permissions","scope","ambiguous"})
  void queuedChangeCannotBeSentWithoutValidCreatorAndConfirmation(String changed) {
    service.submit("o1", input(), sales);
    switch (changed) {
      case "missing" -> current().remove("confirmed");
      case "binding" -> when(db.rows(startsWith("SELECT p.name AS user_name"), eq("app")))
          .thenReturn(List.of(Map.of("user_name","sales","display_name","销售员","open_id","ou_new")));
      case "permissions" -> when(auth.permissions("销售")).thenReturn(Set.of("business.read"));
      case "scope" -> when(scopes.resolve("sales","销售","")).thenReturn(new ShopScope("sandbox",Set.of()));
      case "ambiguous" -> when(db.rows(startsWith("SELECT p.name AS user_name"), eq("app")))
          .thenReturn(List.of(Map.of("user_name","sales","display_name","销售员","open_id","ou_sales"),
              Map.of("user_name","sales","display_name","另一绑定","open_id","ou_duplicate")));
    }
    service.sync("o1", reader);
    assertEquals("STALE", current().path("status").asText());
    verify(client,never()).create(anyString(),anyString(),anyString(),any());
  }

  @Test void canceledShipmentRequestCannotBeReplayedWithoutNewVersion() throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    stored = fixture.shipment; state = fixture.state;
    var request = mapper.createObjectNode().put("confirmed",true).put("version", "version-1").put("kind","REMARK")
        .put("reason","新增包装要求").put("remark","防潮包装");
    stored.putObject("externalApproval").put("id","old-action").put("status","CANCELED");
    assertThrows(ApiException.class, () -> service.submitShipment("o1",request,sales));
    service.submitShipment("o1",request.put("originalVersion","old-action"),sales);
    assertEquals("ou_sales",current().path("openId").asText());
    assertEquals("QUEUED",current().path("status").asText());
  }

  @Test void frozenWarehouseActionRequiresApprovalBeforeExplicitExecutionAndNeverTrustsBrowserAction() throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    stored = fixture.shipment; state = fixture.state;
    var input = mapper.createObjectNode().put("confirmed",true).put("version", "version-1").put("kind","REMARK")
        .put("reason","新增包装要求").put("remark","防潮包装");
    service.submitShipment("o1", input, sales);
    String id = current().path("id").asText();
    service.submitShipment("o1", input, sales);
    assertEquals(id, current().path("id").asText());
    assertEquals("SHIPMENT_ACTION", current().path("approvalMode").asText());
    var operator = new Actor("operator", "运营", Set.of("business.read","business.write","order.approve"));
    var command = mapper.createObjectNode().put("approvalId", id).put("remark","不要包装");
    assertThrows(ApiException.class, () -> service.executeShipment("o1", command, operator));
    stored = (ObjectNode)mapper.readTree(stored.toString());
    service.sendQueued("o1");
    when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    service.sync("o1", reader);
    assertEquals("AUTHORIZED", current().path("applicationStatus").asText());
    verify(jst,never()).change(anyString(),any(),any());
    assertThrows(ApiException.class, () -> service.executeShipment("o1", command, sales));
    service.executeShipment("o1", command, operator);
    verify(jst).change(eq("o1"),argThat(action -> "防潮包装".equals(action.path("remark").asText())),eq(operator));
    verify(client, times(1)).create(anyString(),anyString(),anyString(),any());
    verify(db, never()).receipt(any());
  }

  private ObjectNode creditEdit() throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    stored = fixture.shipment.put("approvalUuid", original.path("uuid").asText());
    state = fixture.state;
    var input = mapper.createObjectNode().put("version", "version-1").put("confirmed", true)
        .put("reason", "调整订购数量").put("freight", 20);
    input.putArray("items").addObject().put("product", "p1").put("qty", 12).put("price", "90.5");
    return input;
  }

  @Test void creditEditUsesCreatorWhenSignerAndOriginalApplicantDifferFromCreator() throws Exception {
    var input = creditEdit();
    creator("other");
    var submitter = new Actor("other", "销售", sales.permissions());
    assertEquals(403, assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input, sales)).status());
    service.submitOrderEdit("o1", input, submitter);
    assertEquals("ORDER_CREATOR",current().path("confirmedAs").asText());
    assertEquals("other",current().path("requestedBy").asText());
    assertEquals("ou_other",current().path("openId").asText());
    assertEquals("销售员",current().path("signerName").asText());
  }

  private Actor administrator() {
    when(db.rows(startsWith("SELECT u.role,d.id AS department"),eq("other")))
        .thenReturn(List.of(Map.of("role","管理员")));
    when(auth.permissions("管理员")).thenReturn(sales.permissions());
    when(scopes.resolve("other","管理员","")).thenReturn(ShopScope.unrestricted());
    when(scopes.resolve("other","销售","")).thenReturn(ShopScope.unrestricted());
    when(client.create(eq("template"),eq("ou_other"),anyString(),any(ArrayNode.class))).thenReturn("change-instance");
    return new Actor("other","管理员",sales.permissions());
  }

  @Test void administratorCanSubmitIncomingChangesWithoutReplacingTheCreatorOrOriginalApplicant() {
    var admin = administrator();
    service.submit("o1", input(), admin);
    assertEquals("ADMIN",current().path("confirmedAs").asText());
    assertEquals(admin.name(),current().path("requestedBy").asText());
    assertEquals("sales",current().at("/auditContext/submitterAccount").asText());
    assertEquals("ou_sales",current().at("/originalApprovalSnapshot/openId").asText());
    service.sendQueued("o1");
    verify(client).create(eq("template"),eq("ou_other"),anyString(),any(ArrayNode.class));
    when(client.instance("change-instance")).thenReturn(instance("APPROVED").put("open_id","ou_other"));
    service.sync("o1",reader);
    verify(jst).applyApprovedExternalChange(eq("o1"),any());
  }

  @Test void withoutCreatorAdminMayInitiateCreditEditButCannotCancelOrAcceptIncomingChanges() throws Exception {
    var input = creditEdit();
    var admin = administrator();
    creator(null);
    assertEquals(403,assertThrows(ApiException.class,()->service.submit("o1",input(),admin)).status());
    assertEquals(403,assertThrows(ApiException.class,()->service.submitShipment("o1",input().put("kind","CANCEL"),admin)).status());
    service.submitOrderEdit("o1",input,admin);
    assertEquals("ADMIN",current().path("confirmedAs").asText());
    assertEquals("other",current().path("requestedBy").asText());
    assertEquals("ou_sales",current().at("/originalApprovalSnapshot/openId").asText());
    service.sendQueued("o1");
    verify(client).create(eq("template"),eq("ou_other"),anyString(),any(ArrayNode.class));
    when(client.instance("change-instance")).thenReturn(instance("APPROVED").put("open_id","ou_other"));
    service.sync("o1",reader);
    verify(jst).applyApprovedExternalChange(eq("o1"),any());
  }

  @ParameterizedTest @CsvSource({"REMARK,true","REMARK,false","CANCEL,true","CANCEL,false"})
  void shipmentEditAndCancellationRecheckAdminRoleAfterApproval(String kind, boolean demoted) throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    stored=fixture.shipment;state=fixture.state;
    var admin=administrator();
    var input=mapper.createObjectNode().put("confirmed",true).put("version","version-1").put("kind",kind);
    if ("REMARK".equals(kind)) input.put("reason","新增包装要求").put("remark","请防潮");
    else input.put("reason","客户要求取消发货");
    service.submitShipment("o1",input,admin);
    assertEquals("ADMIN",current().path("confirmedAs").asText());
    service.sendQueued("o1");
    verify(client).create(eq("template"),eq("ou_other"),anyString(),any(ArrayNode.class));
    if (demoted) when(db.rows(startsWith("SELECT u.role,d.id AS department"),eq("other")))
        .thenReturn(List.of(Map.of("role","销售")));
    when(client.instance("change-instance")).thenReturn(instance("APPROVED").put("open_id","ou_other"));
    service.sync("o1",reader);
    assertEquals(!demoted,"AUTHORIZED".equals(current().path("applicationStatus").asText()));
    service.sync("o1",reader);
    for (String stage : List.of("REQUESTED","DECISION","APPLICATION"))
      verify(db,times(1)).audit(anyString(),anyString(),argThat(a -> stage.equals(a.path("stage").asText())
          && "other".equals(a.path("requestedBy").asText()) && "ADMIN".equals(a.path("confirmedAs").asText())
          && "sales".equals(a.path("submitterAccount").asText()) && kind.equals(a.path("actionKind").asText())
          && ("CANCEL".equals(kind) || "remark".equals(a.at("/changes/0/field").asText()))));
    verify(jst,never()).change(anyString(),any(),any());
  }

  @Test void creditEditRequiresSubmitterOriginalVersionAndNoShipmentOrPendingCollection() throws Exception {
    var input = creditEdit();
    var approver = new Actor("other", "财务", Set.of("business.read", "business.write", "order.approve","system.manage"));
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input, approver));
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input.deepCopy().put("confirmed", false), sales));
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input.deepCopy().put("paid", 100), sales));
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input.deepCopy().put("version", "stale"), sales));
    stored.put("creditFulfillment", false);
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input, sales));
    stored.put("creditFulfillment", true).withObject("lastExternalObservation").withArray("outbounds")
        .addObject().put("status", "Archive");
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input, sales));
    stored.withObject("lastExternalObservation").putArray("outbounds");
    when(db.rows(startsWith("SELECT payload FROM feishu_receipt_approvals")))
        .thenReturn(List.of(Map.of("payload", "{\"allocations\":[{\"orderId\":\"o1\"}]}")));
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input, sales));
    assertFalse(stored.has("externalApproval"));
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
  }

  @Test void rejectedCreditEditPreservesHistoryAndRechecksProductsBeforeSendingNewApplication() throws Exception {
    var input = creditEdit();
    var before = state.deepCopy();
    service.submitOrderEdit("o1", input, sales);
    assertEquals("ORDER_EDIT", current().path("approvalMode").asText());
    assertTrue(current().path("form").toString().contains("修改后应付 1106"));
    var id = current().path("id").asText();
    service.sendQueued("o1");
    when(client.instance("change-instance")).thenReturn(instance("REJECTED"));
    service.sync("o1", reader);
    assertEquals("REJECTED", current().path("status").asText());
    assertEquals(before, state);
    assertThrows(ApiException.class, () -> service.submitOrderEdit("o1", input, sales));
    service.submitOrderEdit("o1", input.put("originalVersion", id), sales);
    assertEquals(id, stored.at("/externalApprovalHistory/0/id").asText());
    ((ObjectNode) state.at("/products/0")).put("jstSku", "new-sku");
    service.sendQueued("o1");
    assertEquals("STALE", current().path("status").asText());
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any());
    verify(jst, never()).applyApprovedExternalChange(anyString(), any());
    verify(jst, never()).change(anyString(), any(), any());
  }

  @Test void signerLosingWritePermissionAfterDispatchCannotApplyCreditEdit() throws Exception {
    var input = creditEdit();
    service.submitOrderEdit("o1", input, sales);
    service.sendQueued("o1");
    when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    when(auth.permissions("销售")).thenReturn(Set.of("business.read"));
    service.sync("o1", reader);
    assertEquals("APPLY_BLOCKED", current().path("applicationStatus").asText());
    verify(jst, never()).applyApprovedExternalChange(anyString(), any());
  }

  @Test void shipmentActionNeverExecutesAfterAnOutboundOrAnotherErpEdit() throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    stored = fixture.shipment; state = fixture.state;
    var input = mapper.createObjectNode().put("confirmed",true).put("version", "version-1").put("kind","REMARK")
        .put("reason","新增包装要求").put("remark","防潮包装");
    service.submitShipment("o1", input, sales); service.sendQueued("o1");
    stored.put("editVersion","new-version").put("status","PARTIAL");
    when(client.instance("change-instance")).thenReturn(instance("APPROVED"));
    service.sync("o1", reader);
    assertEquals("STALE", current().path("applicationStatus").asText());
    verify(jst,never()).change(anyString(),any(),any());
  }
}
