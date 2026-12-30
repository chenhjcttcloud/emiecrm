package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OrderChangeAuditTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final Actor requester = new Actor("admin", "管理员", Set.of("business.read", "business.write"));
  private final ShipmentChangeProposalTest fixture = new ShipmentChangeProposalTest();

  @BeforeEach void setup() throws Exception {
    fixture.setup();
    when(db.rows(startsWith("SELECT r.order_id,r.actor_name"), eq("o1")))
        .thenReturn(List.of(Map.of("order_id","o1","actor_name","creator","display_name","建单甲")));
  }

  private ObjectNode approval(ObjectNode input) {
    input.put("version","version-1").put("reason","客户要求调整");
    var proposal = ShipmentChangeProposal.build(mapper, fixture.state, fixture.shipment, input, "sandbox");
    var approval = mapper.createObjectNode().put("id","approval-1").put("orderId","o1")
        .put("approvalMode","SHIPMENT_ACTION").put("confirmedAs","ADMIN").put("requestedBy",requester.name())
        .put("status","APPROVED").put("applicationStatus","APPLIED").put("reason","客户要求调整")
        .put("openId","ou_private");
    approval.putArray("form").addObject().put("value","private-form");
    approval.set("action",proposal.action());
    approval.set("beforeOrder",proposal.beforeOrder());
    approval.set("effectiveOrder",proposal.effective());
    OrderChangeAudit.capture(db, requester, fixture.order, approval, proposal.change(), fixture.state.path("products"));
    fixture.shipment.set("externalApproval", approval);
    return approval;
  }

  private ObjectNode operation(ObjectNode shipment, String key, String status) {
    var operation = shipment.putObject(key).put("id",key+"-1").put("operator","warehouse").put("status",status);
    operation.putObject("approval").put("id","approval-1");
    return operation;
  }

  private void assertIdentity(JsonNode detail) {
    assertEquals("admin", detail.path("requestedBy").asText());
    assertEquals("ADMIN", detail.path("confirmedAs").asText());
    assertEquals("管理员", detail.path("requestRole").asText());
    assertEquals("creator", detail.path("submitterAccount").asText());
    assertEquals("客户要求调整", detail.path("reason").asText());
    assertEquals("o1", detail.path("orderId").asText());
    assertNull(detail.findValue("openId"));
    assertNull(detail.findValue("form"));
    assertFalse(detail.toString().contains("private-form"));
    assertFalse(detail.toString().contains("ou_private"));
  }

  @Test void recipientAuditMasksOnlyChangedFieldsOnRequestAndExecution() {
    var input = mapper.createObjectNode().put("kind","ADDRESS");
    input.putObject("recipient").put("name","新收件人").put("phone","13900001111")
        .put("province","北京市").put("city","北京市").put("district","海淀区").put("address","新地址88号");
    var approved = approval(input);
    var executed = fixture.shipment.deepCopy();
    operation(executed,"change","CONFIRMED").put("kind","ADDRESS").set("target", input.path("recipient"));
    OrderChangeAudit.shipmentTransitions(db, fixture.shipment, executed);
    var audit = ArgumentCaptor.forClass(JsonNode.class);
    verify(db).audit(eq("warehouse"), anyString(), audit.capture());
    for (var detail : List.of(OrderChangeAudit.details(approved,"REQUESTED"), audit.getValue())) {
      assertIdentity(detail);
      assertEquals("ADDRESS",detail.path("actionKind").asText());
      var changes = detail.path("changes");
      assertEquals(4, changes.size());
      assertEquals(Set.of("receiver_name","receiver_mobile","receiver_district","receiver_address"),
          Set.copyOf(changes.findValuesAsText("field")));
      for (var change : changes) {
        assertEquals("***", change.path("before").asText());
        assertEquals("***", change.path("after").asText());
      }
      for (String value : List.of("新收件人","原收货人","13900001111","13800000000","朝阳区","海淀区","新地址88号","测试路1号"))
        assertFalse(detail.toString().contains(value));
      assertEquals("1",detail.at("/before/approvalDraft/shopId").asText());
    }
  }

  @Test void warehouseRemarkKeepsBusinessDiffAndRecordsActualExecutorOncePerTransition() {
    approval(mapper.createObjectNode().put("kind","REMARK").put("remark","加固包装"));
    var pending = fixture.shipment.deepCopy();
    operation(pending,"change","PENDING").put("kind","REMARK");
    OrderChangeAudit.shipmentTransitions(db,fixture.shipment,pending);
    var poll = pending.deepCopy();
    poll.withObject("change").put("message","等待回查");
    OrderChangeAudit.shipmentTransitions(db,pending,poll);
    var confirmed = poll.deepCopy();
    confirmed.withObject("change").put("status","CONFIRMED");
    OrderChangeAudit.shipmentTransitions(db,poll,confirmed);
    OrderChangeAudit.shipmentTransitions(db,confirmed,confirmed.deepCopy().put("lastSyncedAt","later"));
    var audit = ArgumentCaptor.forClass(JsonNode.class);
    verify(db,times(2)).audit(eq("warehouse"),anyString(),audit.capture());
    assertEquals("EXECUTING",audit.getAllValues().getFirst().path("stage").asText());
    var done = audit.getValue();
    assertIdentity(done);
    assertEquals("warehouse",done.path("operator").asText());
    assertEquals("JST_SHIPMENT_CHANGE",done.path("type").asText());
    assertEquals("CONFIRMED",done.path("stage").asText());
    assertEquals("REMARK",done.path("actionKind").asText());
    assertEquals(1,done.path("changes").size());
    assertEquals("remark",done.at("/changes/0/field").asText());
    assertEquals("原备注",done.at("/changes/0/before").asText());
    assertTrue(done.at("/changes/0/after").asText().endsWith("加固包装"));
  }

  @Test void cancellingOldShipmentNeverAppliesTheReplacementTerms() {
    fixture.order.remove("approvalDraft");
    fixture.order.put("paid",1000);
    fixture.shipment.remove("creditFulfillment");
    fixture.shipment.set("snapshot",fixture.order.deepCopy());
    var input = mapper.createObjectNode().put("kind","AMEND").put("warehouseId",8);
    input.putArray("items").addObject().put("product","p1").put("qty",12).put("price",100);
    input.putArray("mappings").addObject().put("skuId","SKU-1");
    var approved = approval(input);
    var requested = OrderChangeAudit.details(approved,"REQUESTED");
    assertFalse(requested.has("after"));
    assertEquals(1200,requested.at("/proposed/total").asInt());
    var before = fixture.shipment.deepCopy();
    operation(before,"amendment","DRAFT").put("oldSoId","o1").put("newSoId","o1-R1");
    operation(before,"change","PENDING").put("kind","CANCEL");
    var cancelled = before.deepCopy();
    cancelled.withObject("change").put("status","CONFIRMED");
    cancelled.withObject("amendment").put("status","AWAITING_FUNDS");
    OrderChangeAudit.shipmentTransitions(db,before,cancelled);
    var cancellation = ArgumentCaptor.forClass(JsonNode.class);
    verify(db).audit(eq("warehouse"),anyString(),cancellation.capture());
    var old = cancellation.getValue();
    assertIdentity(old);
    assertEquals("CANCEL",old.path("actionKind").asText());
    assertEquals("CONFIRMED",old.path("stage").asText());
    assertEquals("change-1",old.path("operationId").asText());
    for (var field : List.of("changes","proposed","after","productNames")) assertFalse(old.has(field));
    var ready = cancelled.deepCopy().put("soId","o1-R1");
    ready.remove("change");
    ready.withObject("amendment").put("status","COMPLETE").put("executedBy","finance");
    OrderChangeAudit.shipmentTransitions(db,cancelled,ready);
    var archived = ready.deepCopy();
    archived.putArray("amendments").add(ready.path("amendment"));
    OrderChangeAudit.shipmentTransitions(db,ready,archived);
    var completion = ArgumentCaptor.forClass(JsonNode.class);
    verify(db).audit(eq("finance"),anyString(),completion.capture());
    verify(db,times(2)).audit(anyString(),anyString(),any());
    var done = completion.getValue();
    assertIdentity(done);
    assertEquals("finance",done.path("operator").asText());
    assertEquals("AMEND",done.path("actionKind").asText());
    assertEquals("CONFIRMED",done.path("stage").asText());
    assertEquals("amendment-1",done.path("operationId").asText());
    assertEquals("o1",done.path("oldSoId").asText());
    assertEquals("o1-R1",done.path("newSoId").asText());
    assertEquals(1000,done.at("/before/total").asInt());
    assertEquals(1200,done.at("/after/total").asInt());
    assertEquals(requested.path("changes"),done.path("changes"));
    assertTrue(done.path("changes").findValuesAsText("field").containsAll(List.of("wms_co_id","items","total")));
    assertFalse(done.has("proposed"));
  }

  @Test void unrelatedApprovalAndInitialLoadCannotFabricateAnExecution() {
    approval(mapper.createObjectNode().put("kind","REMARK").put("remark","加固包装"));
    var changed = fixture.shipment.deepCopy();
    var operation = operation(changed,"change","CONFIRMED");
    OrderChangeAudit.shipmentTransitions(db,null,changed);
    operation.withObject("approval").put("id","old-approval");
    OrderChangeAudit.shipmentTransitions(db,fixture.shipment,changed);
    verify(db,never()).audit(anyString(),anyString(),any());
  }
}
