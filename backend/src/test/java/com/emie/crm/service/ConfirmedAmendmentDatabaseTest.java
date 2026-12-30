package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Uses a disposable MySQL fixture and an in-memory ERP. No credentials, network or real orders. */
@EnabledIfEnvironmentVariable(named="CRM_EXTERNAL_APPROVAL_DB_TEST",matches="1")
class ConfirmedAmendmentDatabaseTest {
  private final ExternalCreditChangeApplicationDatabaseTest f=new ExternalCreditChangeApplicationDatabaseTest();
  private final Actor creator=new Actor("creator","销售",Set.of("business.read","business.write"));
  private final Actor admin=new Actor("admin","管理员",creator.permissions());
  private final AtomicReference<ObjectNode> uploaded=new AtomicReference<>();
  private OrderEditConfirmationService edits;
  private ObjectNode input;
  private ObjectNode previous;

  @BeforeEach void setup() throws Exception {
    f.setup();
    var fixture=new ShipmentChangeProposalTest(); fixture.setup();
    fixture.order.remove("approvalDraft");
    fixture.order.put("paid",1000).put("orderNumber","N2612220001");
    var record=fixture.shipment;
    record.put("creditFulfillment",false).put("status","CANCELLED").put("nativeStatus","Cancelled")
        .put("updatedAt","now").put("soId","N2612220001");
    record.set("snapshot", fixture.order.deepCopy());
    var request=(ObjectNode)record.path("request");
    request.put("shop_buyer_id","测试客户").put("so_id","N2612220001");
    previous=request.deepCopy().put("o_id",123).put("status","Cancelled");
    record.withObject("lastExternalObservation").putArray("orders").add(previous);
    f.jdbc.update("UPDATE state SET payload=? WHERE id=1",f.db.encode(fixture.state));
    f.jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'",f.db.encode(record));
    f.jdbc.update("""
        INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed)
        VALUES('creator','ORDINARY','test-replacement','2026-12-22',1,'N2612220001','o1',TRUE)
        """);
    var editor=new OrderEditorService(f.db,mock(BusinessService.class),mock(FeishuSalesApprovalService.class),f.service,f.manager);
    edits=new OrderEditConfirmationService(f.db,editor,mock(FeishuOrderNotesApprovalService.class),f.service,f.mapper,f.manager,"sandbox");
    when(f.client.configured()).thenReturn(true);
    when(f.client.uploadsEnabled()).thenReturn(true);
    when(f.client.query(anyString(),any())).thenAnswer(call -> {
      var result=f.db.object().put("code",0);
      var data=result.putObject("data").put("has_next",false);
      String path=call.getArgument(0);
      JsonNode query=f.mapper.valueToTree(call.getArgument(1));
      switch(path){
        case "/open/orders/single/query" -> {
          var rows=data.putArray("orders");
          String so=query.at("/so_ids/0").asText();
          if (so.equals("N2612220001")) rows.add(previous);
          else if (uploaded.get()!=null && so.equals("N2612220001-R1")) rows.add(uploaded.get());
        }
        case "/open/orders/out/simple/query" -> data.putArray("datas");
        case "/open/wms/partner/query" -> data.putArray("datas").addObject().put("wms_co_id",5);
        case "/open/sku/query" -> data.putArray("datas").addObject().put("sku_id","SKU-1").put("enabled",1).put("i_id","i-1").put("name","测试音箱");
        case "/open/inventory/query" -> data.putArray("inventorys").addObject().put("sku_id","SKU-1").put("wms_co_id",5).put("qty",99);
        case "/open/shops/query" -> data.putArray("datas").addObject().put("shop_id",1).put("shop_site","线下店铺");
        default -> fail(path);
      }
      return result;
    });
    when(f.client.upload(any())).thenAnswer(call -> {
      JsonNode orders=call.getArgument(0);
      var target=orders.path(0).<ObjectNode>deepCopy().put("o_id",456).put("status","WaitConfirm");
      assertTrue(uploaded.compareAndSet(null,target));
      var result=f.db.object().put("code",0);
      result.putObject("data").putArray("datas").addObject().put("issuccess",true).put("o_id",456).put("so_id",target.path("so_id").asText());
      return result;
    });
    var view=edits.get("o1",creator);
    assertTrue(view.path("canConfirm").asBoolean(),view::toString);
    assertEquals("AMEND",view.path("mode").asText());
    input=OrderEditorService.project(view,List.of("baseOrderEtag","version")).put("reason","客户改数量")
        .put("requestId","full-confirmation-001").put("intent","CONFIRM").put("confirmed",true).put("freight",0);
    input.putArray("items").addObject().put("product","p1").put("qty",5).put("price",200);
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void sameAmountIsSentOnceWithoutApproverOrReceipt(boolean byAdmin) {
    var operator=byAdmin?admin:creator;
    assertTrue(edits.get("o1",operator).path("canConfirm").asBoolean());
    var response=edits.submit("o1",input,operator);
    assertEquals("CONFIRMED",response.path("status").asText(),response::toString);
    assertEquals(response,edits.submit("o1",input,operator));
    assertEquals("N2612220001-R1",uploaded.get().path("so_id").asText());
    assertEquals("COMPLETE",f.shipment().at("/amendment/status").asText());
    assertEquals(5,f.shipment().at("/effectiveOrder/items/0/qty").asInt());
    assertEquals(1000,f.db.state(false).at("/orders/0/paid").asInt());
    verify(f.client,times(1)).upload(any());
    verify(f.client,never()).mutate(any(),any(),any());
    assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
    assertTrue(f.db.documents("audit",true,100).stream().anyMatch(row ->
        operator.name().equals(row.path("user").asText()) && "creator".equals(row.at("/details/submitterAccount").asText())
        && (byAdmin?"ADMIN":"ORDER_CREATOR").equals(row.at("/details/confirmedAs").asText()) &&
        "CONFIRMED".equals(row.at("/details/stage").asText()) && "N2612220001-R1".equals(row.at("/details/newSoId").asText())));
  }

  @Test void oldAdminDraftNeverTriggersErpAndRequiresANewConfirmation() {
    var draft=input.deepCopy().put("intent","DRAFT").put("requestId","draft-contract-001");
    assertEquals("DRAFT",edits.submit("o1",draft,admin).path("status").asText());
    assertFalse(f.shipment().has("amendment"));
    assertEquals(409,assertThrows(ApiException.class,()->edits.submit("o1",input,admin)).status());
    verify(f.client,never()).query(any(),any());
    verify(f.client,never()).upload(any());
    verify(f.client,never()).mutate(any(),any(),any());
    var next=edits.get("o1",admin);
    assertEquals(5,next.at("/proposedOrder/items/0/qty").asInt());
    input.setAll(OrderEditorService.project(next,List.of("version","proposalId")));
    assertEquals("CONFIRMED",edits.submit("o1",input,admin).path("status").asText());
    verify(f.client,times(1)).upload(any());
  }

  @ParameterizedTest @ValueSource(ints={180,220})
  void zeroCashImpliedByEditingEvenWhenSettlementIsDue(int price) {
    ((ObjectNode)input.at("/items/0")).put("price",price);
    var response=edits.submit("o1",input,creator);
    assertEquals("AWAITING_FUNDS",response.path("status").asText(),response::toString);
    assertEquals(5*price-1000,f.shipment().at("/amendment/difference").asInt());
    var body=f.db.object().put("amendmentId",f.shipment().at("/amendment/id").asText());
    assertThrows(ApiException.class,()->f.service.continueAmendment("o1",body,creator));
    assertThrows(ApiException.class,()->f.service.continueAmendment("o1",body,admin));
    verify(f.client,never()).upload(any());
    assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
  }

  @Test void changedRecipientAfterPreviewIsBlockedBeforeAnyIntentOrUpload() {
    previous.put("receiver_name","已改收件人");
    assertThrows(ApiException.class,()->edits.submit("o1",input,creator));
    assertFalse(f.shipment().has("amendment"));
    verify(f.client,never()).upload(any());
  }
}
