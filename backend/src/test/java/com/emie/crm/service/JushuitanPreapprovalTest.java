package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JushuitanPreapprovalTest {
  final JushuitanCreditPushServiceTest f=new JushuitanCreditPushServiceTest();
  final JushuitanClient client=mock(JushuitanClient.class);
  final JushuitanService erp=mock(JushuitanService.class);
  final JushuitanPreapproval worker=new JushuitanPreapproval(f.db,f.manager,f.mapper,client,erp,"sandbox",true,"ON_ACCOUNT_TENDER");
  ObjectNode actual,order;

  @BeforeEach void setup() throws Exception {
    f.setup(); f.parallelTask(); f.task=null;
    order=(ObjectNode)f.state.at("/orders/0");
    f.approval.put("creditPushPolicyVersion",2);
    JushuitanCreditPushService.registerSubmission(f.db,f.approval,order,f.state.path("products"),"sandbox",true);
    f.approval.put("status","PENDING").put("instanceCode","instance");
    when(client.preapprovalEnabled()).thenReturn(true);
    when(client.preapprovalEnabledForShop(15L)).thenReturn(true);
    var reply=f.mapper.createObjectNode().put("code",0);
    reply.putArray("datas").addObject().put("so_id",f.task.path("soId").asText()).put("o_id",42).put("issuccess",true);
    when(client.stagedUpload(eq("hold"),any(),eq(0L))).thenReturn(reply);
    actual=f.mapper.createObjectNode().put("shop_id",15).put("o_id",42).put("so_id",f.task.path("soId").asText())
        .put("status","WaitPay").put("shop_status","WAIT_BUYER_PAY").put("paid_amount",0).put("pay_amount",10);
    actual.putArray("items").addObject().put("sku_id","SKU-1").put("qty",1).put("price",10).put("amount",10);
    when(erp.pages(anyString(),any(),eq("orders"))).thenReturn(f.mapper.createArrayNode().add(actual));
    when(erp.pages(anyString(),any(),eq("datas"))).thenReturn(f.mapper.createArrayNode());
  }

  void tick(){f.task.put("nextAttemptAt",0);worker.process("o1");}
  void approved(){f.approval.put("status","APPROVED");order.put("status","已批准");}

  @Test void holdThenReleaseOnlyOnceAndRequireReadback(){
    tick();tick();
    verify(client).stagedUpload(eq("hold"),argThat(r->!r.has("pay") && r.path("shop_status").asText().equals("WAIT_BUYER_PAY")),eq(0L));
    verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
    approved();tick();tick();
    verify(client).stagedUpload(eq("release"),argThat(r->r.at("/pay/amount").asInt()==10 && r.path("so_id").equals(actual.path("so_id"))),eq(42L));
    assertEquals("PRE_APPROVAL",f.task.path("status").asText());
    actual.put("status","WaitConfirm").put("paid_amount",10).put("shop_status","WAIT_SELLER_SEND_GOODS");
    tick();tick();
    assertEquals("ACCEPTED",f.task.path("status").asText());
    assertEquals(0,order.path("paid").asInt());
    verify(f.jdbc).update(startsWith("INSERT INTO jst_shipments"),eq("o1"),anyString());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"CANCELED","REJECTED","DELETED"})
  void stop(String decision){
    tick(); f.approval.put("status",decision);order.put("status","草稿");tick();tick();
    verify(client).mutate(anyString(),endsWith("/cancel"),argThat(b->b.at("/o_ids/0").asLong()==42));
    actual.put("status","Cancelled");tick();
    verify(erp).verifyCancelledCreditRevision(any());
    assertEquals("CANCELLED",f.task.path("status").asText());
  }

  @Test void changedIdentityOrOutboundCannotRelease(){
    tick();approved();actual.put("o_id",43);tick();actual.put("o_id",42);
    when(erp.pages(anyString(),any(),eq("datas"))).thenReturn(f.mapper.createArrayNode().add(1));
    tick();verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
  }

  @Test void requiresBooleanEnablementAndExplicitPositiveIntegerShopScope() throws Exception {
    var settings=f.mapper.createObjectNode().put("preapproval_enabled",true);
    assertFalse(JushuitanClient.preapprovalShopAllowed(settings,15));
    for(String raw:new String[]{"null","15","{}","[]","[14,16]","[15.0]","[true]","[\"15\"]","[15,0]",
        "[15,-1]","[15,null]","[15,9223372036854775808]"}) {
      settings.set("preapproval_shop_ids",f.mapper.readTree(raw));
      assertFalse(JushuitanClient.preapprovalShopAllowed(settings,15),raw);
    }
    settings.putArray("preapproval_shop_ids").add(8).add(15).add(9000000000L);
    assertTrue(JushuitanClient.preapprovalShopAllowed(settings,15));
    assertTrue(JushuitanClient.preapprovalShopAllowed(settings,9000000000L));
    assertFalse(JushuitanClient.preapprovalShopAllowed(settings,0));
    settings.put("preapproval_enabled",false);
    assertFalse(JushuitanClient.preapprovalShopAllowed(settings,15));
    settings.put("preapproval_enabled","true");
    assertFalse(JushuitanClient.preapprovalShopAllowed(settings,15));
    settings.remove("preapproval_enabled");
    assertFalse(JushuitanClient.preapprovalShopAllowed(settings,15));
  }

  @Test void excludedShopFallsBackWithoutAnyErpWrite(){
    when(client.preapprovalEnabledForShop(15L)).thenReturn(false);tick();
    verify(client).preapprovalEnabledForShop(15L);
    assertEquals("WAITING_APPROVAL",f.task.path("status").asText());
    assertFalse(f.task.has("preStage"));
    assertFalse(f.task.path("attempted").asBoolean());
    verifyNoInteractions(erp);
    verify(client,never()).stagedUpload(anyString(),any(),anyLong());
  }

  @Test void existingHoldOutsideNewShopScopeStillRequiresOriginalReleaseChecks(){
    tick();
    when(client.preapprovalEnabledForShop(15L)).thenReturn(false);
    when(client.preapprovalEnabled()).thenReturn(false);
    approved();tick();
    assertEquals("HOLD_SENT",f.task.path("preStage").asText());
    verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
    when(client.preapprovalEnabled()).thenReturn(true);
    tick();
    verify(client).preapprovalEnabledForShop(15L);
    verify(client).stagedUpload(eq("release"),any(),eq(42L));
    assertEquals("RELEASE_SENT",f.task.path("preStage").asText());
  }

  @Test void fastApprovalUsesExistingQueue(){
    approved();tick();assertEquals("WAITING_APPROVAL",f.task.path("status").asText());
    verifyNoInteractions(client);
  }

  @Test void lostResponseOnlyLooksUpGatewayReceipt(){
    var receipt=client.stagedUpload("hold",f.task,0L);
    clearInvocations(client);
    when(client.stagedUpload(eq("hold"),any(),eq(0L))).thenThrow(new IllegalStateException());
    when(client.stagedUpload(eq("lookup"),any(),eq(0L))).thenReturn(receipt);
    tick();tick();tick();
    verify(client).stagedUpload(eq("hold"),any(),eq(0L));
    verify(client).stagedUpload(eq("lookup"),any(),eq(0L));
    assertEquals(42,f.task.path("oId").asInt());
  }

  @Test void approvalChangesDuringPreflightCannotRelease(){
    tick();approved();
    doAnswer(call->{ f.approval.put("status","REJECTED"); return null; }).when(erp).validateCreditRequest(any());
    tick();
    verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
    tick();
    verify(client).mutate(anyString(),endsWith("/cancel"),any());
  }

  @Test void disabledWorkerCannotReleaseAnExistingHold(){
    tick();approved();
    new JushuitanPreapproval(f.db,f.manager,f.mapper,client,erp,"sandbox",false,"ON_ACCOUNT_TENDER").process("o1");
    verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
    assertEquals("PRE_APPROVAL",f.task.path("status").asText());
  }

  @Test void sameTotalWithReplacedSkuCannotRelease(){
    tick();approved();
    ((ObjectNode)actual.at("/items/0")).put("sku_id","SKU-2");
    tick();
    verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
  }

  @Test void changedInstanceBlocksRelease(){
    tick();approved();f.approval.put("instanceCode","other");tick();
    verify(client,never()).stagedUpload(eq("release"),any(),anyLong());
  }
}
