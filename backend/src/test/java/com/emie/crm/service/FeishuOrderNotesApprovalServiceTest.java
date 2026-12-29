package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.FeishuApprovalClient;
import com.emie.crm.security.ShopScope;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class FeishuOrderNotesApprovalServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final FeishuApprovalClient client = mock(FeishuApprovalClient.class);
  private final Actor sales = new Actor("sales", "销售", Set.of("business.read", "business.write"));
  private final Actor admin = new Actor("admin", "管理员", sales.permissions());
  private final Actor previous = new Actor("other", "主管", Set.of("business.read", "business.write", "order.approve"));
  private final Actor reader = new Actor("reader", "查阅", Set.of("business.read"));
  private final OrderScopeService scopes = mock(OrderScopeService.class);
  private final String asset = "c".repeat(64);
  private ObjectNode state;
  private ObjectNode original;
  private ObjectNode shipment;
  private ObjectNode current;
  private String savedRequest;
  private String salesDisplayName = "销售员";
  private OrderEditorService editor;
  private FeishuOrderNotesApprovalService service;
  private final CrmRepository db = new CrmRepository(new JdbcTemplate() {
    @Override public int update(String sql, Object... args) {
      try {
        if (sql.contains("INSERT INTO feishu_order_notes_approvals")) {
          savedRequest = args[3].toString();
          current = (ObjectNode) mapper.readTree(args[4].toString());
        } else if (sql.contains("UPDATE feishu_order_notes_approvals"))
          current = (ObjectNode) mapper.readTree(args[2].toString());
        else fail("unexpected write: " + sql);
        return 1;
      } catch (Exception e) { throw new AssertionError(e); }
    }
  }, mapper) {
    @Override public JsonNode state(boolean lock) { return state.deepCopy(); }
    @Override public void state(JsonNode value) { state = value.deepCopy(); }
    @Override public void audit(String user, String action, JsonNode details) {}
    @Override public List<Map<String, Object>> rows(String sql, Object... args) {
      if (sql.contains("p.name AS user_name")) return List.of(
          Map.of("user_name", "sales", "display_name", salesDisplayName, "open_id", "ou_sales"),
          Map.of("user_name", "admin", "display_name", "管理员甲", "open_id", "ou_admin"),
          Map.of("user_name", "other", "display_name", "原发起人", "open_id", "ou_other"));
      if (sql.contains("FROM users u")) return List.of(Map.of("role", "admin".equals(args[0]) ? "管理员" : "销售"));
      if (sql.contains("SELECT DISTINCT i.open_id")) return List.of(Map.of("open_id", "ou_" + args[1]));
      if (sql.contains(" AS applicant")) return List.of(Map.of("applicant", switch (args[1].toString()) {
        case "ou_admin" -> "管理员甲";
        case "ou_sales" -> salesDisplayName;
        default -> "原发起人";
      }));
      if (sql.contains("FROM feishu_order_notes_approvals")) {
        if (current != null && sql.contains("$.kind") && sql.contains("IS NULL") == current.has("kind")) return List.of();
        if (sql.contains("actor_name=?") && (!args[1].equals(savedRequest) || !args[0].equals(current.path("requestedBy").asText())))
          return List.of();
        return current == null ? List.of() : List.of(Map.of("payload", current.toString()));
      }
      if (sql.contains("FROM feishu_order_approvals") && original != null)
        return List.of(Map.of("payload", original.toString()));
      if (sql.contains("FROM jst_shipments") && shipment != null) return List.of(Map.of("payload", shipment.toString()));
      return List.of();
    }
  };

  @BeforeEach void setup() throws Exception {
    state = FeishuApprovalFixtures.state();
    var order = FeishuApprovalFixtures.order().put("status", "已批准").put("paid", 7);
    state.withArray("orders").add(order);
    original = mapper.createObjectNode().put("orderId", "o1").put("status", "APPROVED")
        .put("instanceCode", "initial").put("openId", "ou_other").put("uuid", "original-uuid");
    original.set("orderSnapshot", order.deepCopy().put("status", "审批中"));
    when(client.appId()).thenReturn("app");
    when(client.identityReady()).thenReturn(true);
    when(client.ready(anyString())).thenReturn(true);
    when(client.approvalCode(anyString())).thenReturn("tpl");
    when(client.definition("tpl")).thenReturn(FeishuApprovalFixtures.definition());
    when(client.create(eq("tpl"), anyString(), anyString(), any(ArrayNode.class))).thenReturn("amendment");
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
    var assets = mock(AssetService.class);
    when(assets.read(asset)).thenReturn(new AssetService.Asset("image/png", new byte[]{1,2,3}));
    var business = new BusinessService(db, assets);
    var auth = mock(AuthService.class);
    when(auth.permissions(anyString())).thenReturn(sales.permissions());
    when(scopes.resolve(anyString(), anyString(), anyString())).thenReturn(ShopScope.unrestricted());
    editor = new OrderEditorService(db, business, mock(FeishuSalesApprovalService.class), mock(JushuitanService.class), manager);
    service = new FeishuOrderNotesApprovalService(db, editor, business, auth, scopes, client,
        mapper, manager, mock(AsyncTaskExecutor.class));
  }

  private ObjectNode order() { return (ObjectNode) state.at("/orders/0"); }

  private ObjectNode request() {
    var input = mapper.createObjectNode().put("confirmed", true).put("reason", "客户要求补充说明").put("note", "新的备注")
        .put("requestId", "approval-request-0001").put("baseOrderEtag", editor.notesContext(order(), false).etag());
    input.putArray("attachments").addObject().put("name", "申请.png").put("url", "/api/assets/" + asset);
    return input;
  }

  private ObjectNode instance(String status) {
    return mapper.createObjectNode().put("instance_code", "amendment").put("uuid", current.path("uuid").asText())
        .put("approval_code", "tpl").put("open_id", current.path("openId").asText()).put("status", status)
        .put("form", current.path("form").toString());
  }

  @ParameterizedTest @ValueSource(booleans = {true, false})
  void onlyVerifiedApprovalUpdatesNotesExactlyOnceWithOrWithoutShipment(boolean shipped) {
    if (shipped) {
      shipment = mapper.createObjectNode().put("status", "SHIPPED").put("orderId", "o1");
      order().put("owner", "管理员甲");
    }
    var baseline = state.deepCopy();
    var approval = original.deepCopy();
    Actor submitter = shipped ? admin : sales;
    var request = request();
    var available = service.get("o1", submitter);
    assertTrue(available.path("canSubmit").asBoolean());
    assertEquals(order().path("owner"), available.path("signerName"));
    assertEquals("QUEUED", service.submit("o1", request, submitter).path("status").asText());
    assertEquals("QUEUED", service.submit("o1", request, submitter).path("status").asText());
    assertThrows(ApiException.class, () -> FeishuOrderNotesApprovalService.requireNoPending(db, "o1"));
    assertThrows(ApiException.class, () -> service.submit("o1", request().put("note", "换一份"), submitter));
    assertThrows(ApiException.class, () -> service.submit("o1", request().put("requestId", "approval-request-0002"), submitter));
    assertEquals(baseline, state);
    assertTrue(current.path("confirmed").booleanValue());
    assertEquals(order().path("owner"), current.path("signerName"));
    assertTrue(current.path("form").toString().contains("客户要求补充说明"));
    assertTrue(current.path("form").toString().contains("订单备注"));
    assertTrue(current.path("form").toString().contains("新的备注"));
    assertTrue(current.path("form").toString().contains("申请.png"));
    service.sendQueued("o1");
    service.sendQueued("o1");
    verify(client).create(eq("tpl"), eq("ou_" + submitter.name()), anyString(), any(ArrayNode.class));
    when(client.instance("amendment")).thenReturn(instance("PENDING"), instance("APPROVED"));
    var summary = service.sync("o1", sales);
    assertEquals("PENDING", summary.path("status").asText());
    assertEquals("原发起人", summary.path("originalApplicantName").asText());
    assertEquals(order().path("owner"), summary.path("requestedBy"));
    assertEquals(order().path("owner"), summary.path("signerName"));
    assertFalse(summary.path("canSubmit").asBoolean());
    assertFalse(summary.has("openId"));
    assertEquals(request.path("attachments"), summary.path("proposedAttachments"));
    assertEquals(baseline, state);
    assertEquals("APPLIED", service.sync("o1", sales).path("applicationStatus").asText());
    service.sync("o1", sales);
    service.submit("o1", request, submitter);
    assertEquals(2, state.path("revision").asInt());
    assertEquals("新的备注", order().path("note").asText());
    assertEquals(request.path("attachments"), order().path("attachments"));
    assertEquals(24, order().path("total").asInt());
    assertEquals(7, order().path("paid").asInt());
    assertEquals("已批准", order().path("status").asText());
    assertEquals(approval, original);
    FeishuOrderNotesApprovalService.requireNoPending(db, "o1");
  }

  @Test void ambiguousCreateRecoversByFrozenUuidWithoutSecondCreate() {
    when(client.create(anyString(), anyString(), anyString(), any(ArrayNode.class))).thenThrow(new RuntimeException("timeout"));
    var request = request();
    service.submit("o1", request, sales);
    service.sendQueued("o1");
    assertEquals("UNKNOWN", service.submit("o1", request, sales).path("status").asText());
    when(client.instance(current.path("uuid").asText())).thenReturn(instance("APPROVED"));
    service.sync("o1", sales);
    assertEquals("新的备注", order().path("note").asText());
    verify(client).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @ParameterizedTest @ValueSource(strings = {"销售订单", "海外提货单", "预收款订单"})
  void noteOnlyChangesDoNotCreateAttachmentsOrPayments(String type) throws Exception {
    var definition = FeishuApprovalFixtures.definition();
    ((ArrayNode) definition.at("/form/0/option")).addObject().put("text", "海外提货单").put("value", "overseas");
    when(client.definition("tpl")).thenReturn(definition);
    order().put("type", type);
    original.withObject("orderSnapshot").put("type", type);
    var input = request();
    input.putArray("attachments");
    service.submit("o1", input, sales);
    service.sendQueued("o1");
    when(client.instance("amendment")).thenReturn(instance("APPROVED"));
    assertEquals("APPLIED", service.sync("o1", sales).path("applicationStatus").asText());
    assertEquals("新的备注", order().path("note").asText());
    assertEquals(7, order().path("paid").asInt());
    assertFalse(order().has("attachments"));
  }

  @Test void attachmentOnlyChangeRequiresApprovalAndDoesNotInventANote() {
    order().remove("note");
    service.submit("o1", request().put("note", ""), sales);
    service.sendQueued("o1");
    assertFalse(order().has("attachments"));
    when(client.instance("amendment")).thenReturn(instance("APPROVED"));
    assertEquals("APPLIED", service.sync("o1", sales).path("applicationStatus").asText());
    assertFalse(order().has("note"));
    assertEquals("申请.png", order().at("/attachments/0/name").asText());
  }

  @Test void rejectionAndChangesSinceSubmissionNeverOverwriteTheOrder() {
    service.submit("o1", request(), sales);
    service.sendQueued("o1");
    when(client.instance("amendment")).thenReturn(instance("REJECTED"));
    assertEquals("NOT_APPLICABLE", service.sync("o1", sales).path("applicationStatus").asText());
    assertEquals("订单备注", order().path("note").asText());
    service.submit("o1", request().put("requestId", "approval-request-0002"), sales);
    service.sendQueued("o1");
    order().put("paid", 9);
    when(client.instance("amendment")).thenReturn(instance("APPROVED"));
    assertEquals("STALE", service.sync("o1", sales).path("applicationStatus").asText());
    assertEquals("订单备注", order().path("note").asText());
    assertEquals(9, order().path("paid").asInt());
  }

  @Test void unrelatedInstanceAndEditedFormCannotAuthorizeAnUpdate() {
    service.submit("o1", request(), sales);
    service.sendQueued("o1");
    when(client.instance("amendment")).thenReturn(instance("APPROVED").put("open_id", "ou_other"),
        instance("APPROVED").put("form", "[]"));
    assertThrows(ApiException.class, () -> service.sync("o1", sales));
    assertEquals("APPLY_BLOCKED", service.sync("o1", sales).path("applicationStatus").asText());
    assertEquals("订单备注", order().path("note").asText());
  }

  @Test void noScopeNoOriginalNoReasonOtherWritersAndStaleVersionsAreBlocked() {
    var hidden = new Actor("sales", "销售", sales.permissions(), false, new ShopScope("sandbox", Set.of()));
    assertEquals(404, assertThrows(ApiException.class, () -> service.get("o1", hidden)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.submit("o1", request(), hidden)).status());
    for (var actor : List.of(previous, admin, reader)) {
      assertFalse(service.get("o1", actor).path("canSubmit").asBoolean());
      assertEquals(403, assertThrows(ApiException.class, () -> service.submit("o1", request(), actor)).status());
    }
    assertThrows(ApiException.class, () -> service.submit("o1", request().put("reason", " "), sales));
    assertThrows(ApiException.class, () -> service.submit("o1", request().put("total", 42), sales));
    assertEquals(409, assertThrows(ApiException.class, () -> service.submit("o1", request().put("baseOrderEtag", "old"), sales)).status());
    var request = request();
    shipment = mapper.createObjectNode();
    shipment.putObject("externalDifference").put("id", "conflicting-change");
    assertFalse(service.get("o1", sales).path("canSubmit").asBoolean());
    assertThrows(ApiException.class, () -> service.submit("o1", request, sales));
    shipment = null;
    original = null;
    assertFalse(service.get("o1", sales).path("canSubmit").asBoolean());
    assertThrows(ApiException.class, () -> service.submit("o1", request, sales));
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
    assertNull(current);
  }

  @Test void authorizedShipmentActionBlocksNotesUntilExecuted() {
    shipment = mapper.createObjectNode().put("editVersion", "v1");
    shipment.putObject("externalApproval").put("status", "APPROVED").put("applicationStatus", "AUTHORIZED")
        .put("approvalMode", "SHIPMENT_ACTION").put("baselineEditVersion", "v1");
    assertFalse(service.get("o1", sales).path("canSubmit").asBoolean());
    shipment.put("editVersion", "v2");
    assertTrue(service.get("o1", sales).path("canSubmit").asBoolean());
  }

  @Test void explicitConfirmationIsRequiredForEverySubmissionAndReplay() {
    var missing = request();
    missing.remove("confirmed");
    for (var input : List.of(missing, request().put("confirmed", false), request().put("confirmed", "true"),
        request().put("confirmed", 1), request().putNull("confirmed"))) {
      assertTrue(assertThrows(ApiException.class, () -> service.submit("o1", input, sales)).getMessage().contains("确认"));
    }
    assertNull(current);
    verify(client, never()).definition(anyString());
    service.submit("o1", request(), sales);
    assertThrows(ApiException.class, () -> service.submit("o1", missing, sales));
    assertThrows(ApiException.class, () -> service.submit("o1", request().put("owner", "原发起人"), previous));
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void aQueuedApplicationWithoutConfirmationCannotBeDispatchedBySync() {
    service.submit("o1", request(), sales);
    current.remove("confirmed");
    assertEquals("STALE", service.sync("o1", admin).path("status").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void identityChangesBeforeDispatchBlockBothReplaysAndTheWorker() {
    var input = request();
    service.submit("o1", input, sales);
    salesDisplayName = "已改名";
    assertEquals(403, assertThrows(ApiException.class, () -> service.submit("o1", input, sales)).status());
    assertEquals("STALE", service.sync("o1", reader).path("status").asText());
    assertEquals("订单备注", order().path("note").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void signerIsCheckedAgainUnderTheOrderLock() throws Exception {
    when(client.definition("tpl")).thenAnswer(call -> {
      order().put("owner", "管理员甲");
      return FeishuApprovalFixtures.definition();
    });
    assertEquals(403, assertThrows(ApiException.class, () -> service.submit("o1", request(), sales)).status());
    assertNull(current);
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void anAmbiguousSignerNameCannotBeClaimedByEitherAccount() {
    salesDisplayName = "管理员甲";
    order().put("owner", "管理员甲");
    for (var actor : List.of(sales, admin)) {
      assertFalse(service.get("o1", actor).path("canSubmit").asBoolean());
      assertEquals(403, assertThrows(ApiException.class, () -> service.submit("o1", request(), actor)).status());
    }
    assertNull(current);
  }

  private void oldPendingSubmission() {
    service.submit("o1", request(), sales);
    current.remove(List.of("confirmed", "signerName"));
    current.put("status", "PENDING").put("requestedBy", previous.name()).put("requesterDisplayName", "原发起人")
        .put("openId", "ou_other").put("instanceCode", "historical");
  }

  @Test void oldApplicantAndAdminCannotResendAfterWithdrawalButSignerCanMakeANewApplication() {
    oldPendingSubmission();
    var oldId = current.path("id");
    when(client.instance("historical")).thenReturn(instance("CANCELED").put("instance_code", "historical"));
    assertEquals("CANCELED", service.sync("o1", admin).path("status").asText());
    for (var actor : List.of(previous, admin)) {
      assertFalse(service.get("o1", actor).path("canSubmit").asBoolean());
      assertEquals(403, assertThrows(ApiException.class, () -> service.submit("o1", request(), actor)).status());
      assertEquals(403, assertThrows(ApiException.class,
          () -> service.submit("o1", request().put("requestId", "approval-request-0002"), actor)).status());
    }
    assertTrue(service.get("o1", sales).path("canSubmit").asBoolean());
    assertEquals("QUEUED", service.submit("o1", request().put("requestId", "approval-request-0002"), sales).path("status").asText());
    assertNotEquals(oldId, current.path("id"));
    assertEquals("PENDING", service.sync("o1", reader).path("status").asText());
    verify(client).create(eq("tpl"), eq("ou_sales"), anyString(), any(ArrayNode.class));
  }

  @Test void oldAlreadySubmittedDecisionCanStillBeVerifiedAndAppliedByReaderSync() {
    oldPendingSubmission();
    when(client.instance("historical")).thenReturn(instance("APPROVED").put("instance_code", "historical"));
    assertEquals("APPLIED", service.sync("o1", reader).path("applicationStatus").asText());
    assertEquals("新的备注", order().path("note").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void lostAccessBeforeSendBlocksQueuedApproval() {
    service.submit("o1", request(), sales);
    when(scopes.resolve(anyString(), anyString(), anyString())).thenReturn(new ShopScope("sandbox", Set.of()));
    service.sendQueued("o1");
    assertEquals("STALE", current.path("status").asText());
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  private ObjectNode editRequest() {
    ((ObjectNode) state.at("/products/0")).put("jstEnvironment", "sandbox");
    var request = mapper.createObjectNode().put("requestId", "order-edit-fixture-001").put("confirmed", true)
        .put("baseOrderEtag", editor.notesContext(order(), false).etag()).put("reason", "客户追加商品").put("freight", "2.50");
    request.putArray("items").addObject().put("product", "p1").put("qty", "3").put("price", "10.50");
    return request;
  }

  @Test void verifiedEditIsAppliedOnceWithoutReplacingOriginalOrBookingCash() {
    var request = editRequest();
    var before = state.deepCopy();
    var baseline = original.deepCopy();
    assertTrue(service.getEdit("o1", sales).path("canSubmit").asBoolean());
    assertFalse(service.getEdit("o1", admin).path("canSubmit").asBoolean());
    assertThrows(ApiException.class, () -> service.submitEdit("o1", request, admin));
    assertThrows(ApiException.class, () -> service.submitEdit("o1", request.deepCopy().put("paid", 0), sales));
    assertThrows(ApiException.class, () -> service.submitEdit("o1", request.deepCopy().put("confirmed", false), sales));
    var queued = service.submitEdit("o1", request, sales);
    assertEquals("QUEUED", queued.path("status").asText());
    assertEquals(34, queued.at("/proposedOrder/total").asInt());
    assertEquals(queued.path("id"), service.submitEdit("o1", request, sales).path("id"));
    assertFalse(service.get("o1", sales).path("canSubmit").asBoolean());
    assertThrows(ApiException.class, () -> service.submit("o1", request(), sales));
    service.sendQueued("o1");
    assertEquals(before, state);
    assertEquals("PENDING", current.path("status").asText());
    when(client.instance("amendment")).thenReturn(instance("APPROVED"));
    var result = service.syncEdit("o1", reader);
    assertEquals("APPLIED", result.path("applicationStatus").asText(), result.toString());
    assertEquals(24, result.at("/beforeOrder/total").asInt());
    assertEquals(3, order().at("/items/0/qty").intValue());
    assertEquals(10.5, order().at("/items/0/price").asDouble());
    assertEquals(2.5, order().path("freight").asDouble());
    assertEquals(34, order().path("total").asInt());
    assertEquals(7, order().path("paid").intValue());
    assertEquals("已批准", order().path("status").asText());
    assertEquals(baseline, original);
    assertEquals(before.path("customers"), state.path("customers"));
    service.syncEdit("o1", reader);
    assertEquals("APPLIED", service.submitEdit("o1", request, sales).path("applicationStatus").asText());
    assertEquals(2, state.path("revision").asLong());
    verify(client,times(1)).create(anyString(),anyString(),anyString(),any(ArrayNode.class));
  }

  @ParameterizedTest @ValueSource(strings={"REJECTED","CANCELED","DELETED","PENDING"})
  void noEditWithoutApproval(String decision) {
    var request = editRequest();
    var before = state.deepCopy();
    service.submitEdit("o1", request, sales);
    service.sendQueued("o1");
    when(client.instance("amendment")).thenReturn(instance(decision));
    assertEquals(decision, service.syncEdit("o1", sales).path("status").asText());
    assertEquals(before, state);
  }

  @ParameterizedTest @ValueSource(strings={"shipment","paid","sku","form","account"})
  void changesAfterSubmissionCannotOverwriteOrder(String drift) {
    service.submitEdit("o1", editRequest(), sales);
    service.sendQueued("o1");
    var approved = instance("APPROVED");
    switch (drift) {
      case "shipment" -> shipment = mapper.createObjectNode().put("status", "ACCEPTED").put("orderId", "o1");
      case "paid" -> order().put("paid", 20);
      case "sku" -> ((ObjectNode) state.at("/products/0")).put("jstSku", "another");
      case "form" -> approved.put("form", "[]");
      case "account" -> salesDisplayName = "新签单人";
    }
    var before = state.deepCopy();
    when(client.instance("amendment")).thenReturn(approved);
    assertEquals("form".equals(drift) ? "APPLY_BLOCKED" : "STALE",
        service.syncEdit("o1", reader).path("applicationStatus").asText());
    assertEquals(before, state);
  }
}
