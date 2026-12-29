package com.emie.crm.service;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class JushuitanOrderDifferenceTest {
 final ObjectMapper m=new ObjectMapper();ObjectNode record,actual;ArrayNode products;
 @BeforeEach void setup()throws Exception{
  record=(ObjectNode)m.readTree("""
  {"soId":"CRM-test","oId":123,"request":{"so_id":"CRM-test","shop_id":1,"pay_amount":20,"freight":0,"receiver_address":"原址","receiver_mobile":"12345678900","remark":"原备注","wms_co_id":5,"items":[{"sku_id":"A","qty":2,"price":10,"amount":20}]},"snapshot":{"id":"o1","customerId":"c1","total":20,"paid":20,"items":[{"product":"p1","qty":2,"price":10}]}}
  """);
  actual=((ObjectNode)record.path("request")).deepCopy();actual.put("o_id",123).put("status","WaitConfirm");
  products=(ArrayNode)m.readTree("[{\"id\":\"p1\",\"source\":\"jushuitan\",\"jstSku\":\"A\",\"jstEnvironment\":\"sandbox\"}]");
 }
 ObjectNode diff(){return JushuitanOrderDifference.detect(m,record,m.createArrayNode().add(actual),products,"sandbox");}
 @Test void identityValidationAndNonFinancialEditsDoNotLoadTheCatalog(){
  var orders=m.createArrayNode().add(actual);
  java.util.function.Supplier<JsonNode> unused=()->fail("No line mapping is needed");
  assertNull(JushuitanOrderDifference.detectWithCatalog(m,record,orders,unused,"sandbox"));
  actual.put("receiver_address","新址").put("remark","新备注");
  assertEquals(diff(),JushuitanOrderDifference.detectWithCatalog(m,record,orders,unused,"sandbox"));
  actual.put("pay_amount","invalid");
  assertEquals("INVALID",JushuitanOrderDifference.detectWithCatalog(m,record,orders,unused,"sandbox").path("kind").asText());
  actual.put("o_id",999);
  assertEquals("IDENTITY",JushuitanOrderDifference.detectWithCatalog(m,record,orders,unused,"sandbox").path("kind").asText());
 }
 @Test void numericRepresentationAndIrrelevantTimestampDoNotCreateChanges(){
  actual.put("pay_amount","20.00").put("modified","later");assertNull(diff());
 }
 @Test void highPrecisionPriceAndRoundedAmountRoundTripWithoutFalseDifference(){
  var request=(ObjectNode)record.path("request");request.put("pay_amount","1285.00");
  ((ObjectNode)request.path("items").get(0)).put("qty",30).put("price","42.8333").put("amount","1285.00");
  actual=request.deepCopy().put("o_id",123).put("status","WaitConfirm");
  ((ObjectNode)actual.path("items").get(0)).put("price","42.833300");
  assertNull(diff());
  ((ObjectNode)actual.path("items").get(0)).put("price","42.8333001");
  assertEquals("INVALID",diff().path("kind").asText());
 }
 @Test void arbitraryBalancingAmountsCannotMasqueradeAsRoundingAllocation(){
  var request=(ObjectNode)record.path("request");var items=request.putArray("items");
  items.addObject().put("sku_id","A").put("qty",1).put("price",10).put("amount",10);
  items.addObject().put("sku_id","A").put("qty",1).put("price",10).put("amount",10);
  actual=request.deepCopy().put("o_id",123).put("status","WaitConfirm");
  ((ObjectNode)actual.path("items").get(0)).put("amount","9.99");
  ((ObjectNode)actual.path("items").get(1)).put("amount","10.01");
  assertEquals("INVALID",diff().path("kind").asText());
 }
 @Test void duplicateLinesAndReorderingDoNotCreateChanges(){
  var items=actual.putArray("items");for(int i=0;i<2;i++)items.addObject().put("sku_id","A").put("qty",1).put("price",10).put("amount",10);
  assertNull(diff());
 }
 @Test void quantityAndMoneyChangeMapsSkuAndCalculatesDifference(){
  actual.put("pay_amount",30);((ObjectNode)actual.path("items").get(0)).put("qty",3).put("amount",30);
  var d=diff();assertTrue(d.path("coreChanged").asBoolean());assertEquals("10",d.path("difference").asText());
  assertEquals("p1",d.path("effectiveOrder").path("items").get(0).path("product").asText());
  assertEquals(20,d.path("beforeOrder").path("paid").asInt());assertTrue(d.path("blockedReasons").isEmpty());
 }
 @Test void zeroTotalDeltaStillDetectsChangedProductsAndPrices(){
  ((ObjectNode)actual.path("items").get(0)).put("qty",4).put("price",5);assertTrue(diff().path("coreChanged").asBoolean());
 }
 private ObjectNode replaceProduct() {
  var old = (ObjectNode) actual.at("/items/0");
  old.put("item_status","Replaced").put("qty","0.00").put("amount",0);
  actual.withArray("items").addObject().put("sku_id","B").put("qty",2).put("price",10).put("amount",20);
  products.addObject().put("id","p2").put("source","jushuitan").put("jstSku","B").put("jstEnvironment","sandbox");
  return old;
 }
 @Test void replacementComparesOnlyActiveProductsAndPreservesTheOriginalResponse() {
  replaceProduct();
  var raw = actual.deepCopy();
  var change = diff();
  assertEquals("CONTENT",change.path("kind").asText());
  assertTrue(change.path("coreChanged").asBoolean());
  assertTrue(change.path("blockedReasons").isEmpty());
  assertEquals("0",change.path("difference").asText());
  assertEquals("A",change.at("/before/items/0/sku_id").asText());
  assertEquals(1,change.at("/after/items").size());
  assertEquals("B",change.at("/after/items/0/sku_id").asText());
  assertEquals("p2",change.at("/effectiveOrder/items/0/product").asText());
  assertEquals(raw,actual);
  ((ObjectNode)actual.at("/items/1")).put("sku_id","A");
  assertNull(diff(),"ERP can retain its zero row after correcting a mistake");
 }
 @Test void replacementStillRequiresAnActiveLineAndCorrectAmountsAndMatchingCatalog() {
  replaceProduct();
  var current = (ObjectNode)actual.at("/items/1");
  current.put("price",12).put("amount",24);
  assertEquals("INVALID",diff().path("kind").asText());
  actual.put("pay_amount",24);
  assertEquals("4",diff().path("difference").asText());
  products.remove(1);
  assertFalse(diff().path("blockedReasons").isEmpty());
  actual.withArray("items").remove(1);
  actual.put("freight",24);
  assertEquals("INVALID",diff().path("kind").asText());
 }
 @Test void replacementExemptionIsLimitedToExplicitZeroRowsInRemoteObservations() {
  var old = replaceProduct();
  assertTrue(JushuitanOrderDifference.replacedHistory(old));
  for (String field : java.util.List.of("qty","amount","item_status","price","sku_id")) {
   var original = old.remove(field);
   assertFalse(JushuitanOrderDifference.replacedHistory(old),field);
   assertEquals("INVALID",diff().path("kind").asText(),field);
   old.set(field,original);
  }
  for (String status : java.util.List.of("Cancelled","Split","Delete","Merged","SentCancelled","Normal","")) {
   old.put("item_status",status);
   assertEquals("INVALID",diff().path("kind").asText(),status);
  }
  old.put("item_status","Replaced").put("amount","0.01");
  assertEquals("INVALID",diff().path("kind").asText());
  old.put("amount",0).put("src_combine_sku_id","set");
  assertEquals("INVALID",diff().path("kind").asText());
  old.remove("src_combine_sku_id"); old.put("sku_type","combine");
  assertEquals("INVALID",diff().path("kind").asText());
  old.put("sku_type","normal");
  assertThrows(IllegalArgumentException.class,()->JushuitanOrderDifference.canonical(m,actual,actual,false));
  old.put("qty",1).put("amount",10); actual.put("pay_amount",30);
  assertFalse(diff().path("blockedReasons").isEmpty(),"A nonzero replaced line must not be adopted");
 }
 @Test void malformedHistoryIsNeverExemptDuringSubsequentShipmentChecks() {
  var old = replaceProduct();
  for (String field : java.util.List.of("qty","amount","price")) {
   assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put(field,"invalid")),field);
   assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().putNull(field)),field);
  }
  assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put("sku_id"," ")));
  assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put("sku_id",false)));
  assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put("sku_type","unknown")));
  assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put("sku_id","X".repeat(41))));
  assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put("price",-1)));
  assertFalse(JushuitanOrderDifference.replacedHistory(old.deepCopy().put("price","1.0000001")));
 }
 @Test void addressAndRemarkAreIndependentOfProductMapping(){
  products.removeAll();actual.put("receiver_address","新址").put("remark","");
  var d=diff();assertFalse(d.path("coreChanged").asBoolean());assertTrue(d.path("blockedReasons").isEmpty());assertEquals("",d.path("after").path("remark").asText());
 }
 @Test void missingOrMaskedRecipientsNeverOverwriteKnownData(){
  actual.remove("receiver_address");actual.put("receiver_mobile","123****8900");assertNull(diff());
 }
 @Test void unknownOrAmbiguousSkuOrWrongEnvironmentIsBlocked(){
  actual.put("pay_amount",30);((ObjectNode)actual.path("items").get(0)).put("qty",3).put("amount",30);
  products.removeAll();assertFalse(diff().path("blockedReasons").isEmpty());
 }
 @Test void invalidIdentityAndSplitOrdersAreBlocked(){
  actual.put("o_id",999);assertEquals("IDENTITY",diff().path("kind").asText());actual.put("o_id",123).put("so_id","another");assertEquals("IDENTITY",diff().path("kind").asText());
  assertEquals("IDENTITY",JushuitanOrderDifference.detect(m,record,m.createArrayNode().add(actual).add(actual),products,"sandbox").path("kind").asText());
 }
 @Test void missingMalformedOrInconsistentAmountsCannotBeConfirmed(){
  ((ObjectNode)actual.path("items").get(0)).remove("amount");assertEquals("INVALID",diff().path("kind").asText());
 }
 @Test void unchangedShippingDoesNotBlockAnAddressUpdateButRemovingItRequiresReview(){
  record.withObject("snapshot").put("total",25).put("paid",25).put("freight",5);
  record.withObject("request").put("freight",5).put("pay_amount",25);
  actual.put("freight","5.00").put("pay_amount",25);assertNull(diff());
  actual.put("receiver_address","新址");
  assertTrue(diff().path("blockedReasons").isEmpty());assertEquals(5,diff().at("/effectiveOrder/freight").asInt());
  actual.put("freight",0).put("pay_amount",20);
  assertFalse(diff().path("blockedReasons").isEmpty());
 }
 @Test void freightAndDiscountAreDisplayedButBlocked(){
  actual.put("freight",5).put("pay_amount",25);assertFalse(diff().path("blockedReasons").isEmpty());assertEquals("5",diff().path("difference").asText());
 }
 @Test void cancelledAndCompositeChangesRequireManualReview(){
  actual.put("remark","变化").put("status","Cancelled");assertFalse(diff().path("blockedReasons").isEmpty());
  actual.put("status","WaitConfirm");((ObjectNode)actual.path("items").get(0)).put("src_combine_sku_id","COMBO");assertFalse(diff().path("blockedReasons").isEmpty());
 }
 @Test void starsInOrdinaryRemarksAreNotMistakenForPrivacyMasking(){
  actual.put("remark","加急*重要");assertEquals("加急*重要",diff().path("after").path("remark").asText());
 }

}
