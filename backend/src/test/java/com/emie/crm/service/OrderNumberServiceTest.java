package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrderNumberServiceTest {
  @Test void displayedRevisionUsesItsOriginalReservationAndRequiresTheSubmittedArchive() throws Exception {
    var mapper = new ObjectMapper();
    var db = mock(CrmRepository.class);
    var order = mapper.readTree("""
        {"id":"N2612210017","type":"销售订单","orderNumber":"N2612210017-R1","previousOrderNumbers":["N2612210017"]}
        """);
    var number = order.path("orderNumber").asText();
    assertThrows(ApiException.class, () -> OrderNumberService.revisionBase(db, order, number));
    var archive = """
        {"orderId":"N2612210017","status":"SUBMITTED","revisionNo":1,"newSoId":"N2612210017-R1",
         "newOrder":{"id":"N2612210017","type":"销售订单"}}
        """;
    when(db.rows(anyString(), eq("N2612210017"), eq(number))).thenReturn(List.of(Map.of("payload", archive)));
    when(db.parse(archive)).thenReturn(mapper.readTree(archive));
    assertEquals("N2612210017", OrderNumberService.revisionBase(db, order, number));
    assertEquals("N2612210017-R2", JushuitanOrderIdentity.createRevision(order, 2));
    assertTrue(JushuitanOrderIdentity.validRevision("N2612210017-R2", order, 2));
  }

  @Test void confirmedRevisionAdoptsItsDisplayNumberWithoutChangingTheInternalId() throws Exception {
    var mapper = new ObjectMapper();
    var db = mock(CrmRepository.class);
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    var state = mapper.readTree("""
        {"revision":3,"orders":[{"id":"N2612210017","type":"销售订单","status":"已批准","paid":0}]}
        """);
    var task = mapper.readTree("""
        {"orderId":"N2612210017","status":"ACCEPTED","soId":"N2612210017-R1","oId":574175,
         "environment":"production","revisionId":"revision-one"}
        """);
    var shipment = """
        {"orderId":"N2612210017","soId":"N2612210017-R1","oId":574175,"upstreamAttempted":true,"environment":"production"}
        """;
    var archive = """
        {"orderId":"N2612210017","status":"SUBMITTED","revisionNo":1,"newSoId":"N2612210017-R1",
         "newOrder":{"id":"N2612210017","type":"销售订单"}}
        """;
    when(db.rows(contains("FROM jst_shipments"), eq("N2612210017"))).thenReturn(List.of(Map.of("payload", shipment)));
    when(db.rows(contains("FROM order_revisions"), eq("N2612210017"), eq("N2612210017-R1"))).thenReturn(List.of(Map.of("payload", archive)));
    when(db.parse(shipment)).thenReturn(mapper.readTree(shipment));
    when(db.parse(archive)).thenReturn(mapper.readTree(archive));
    assertTrue(OrderNumberService.adoptRevisionNumber(db, state, task));
    assertEquals("N2612210017", state.at("/orders/0/id").asText());
    assertEquals("N2612210017-R1", state.at("/orders/0/orderNumber").asText());
    assertEquals("N2612210017", state.at("/orders/0/previousOrderNumbers/0").asText());
    assertEquals(4, state.path("revision").asInt());
    assertFalse(OrderNumberService.adoptRevisionNumber(db, state, task));
    verify(db, times(1)).state(state);
  }

  @Test void shortNumbersRequireARealDateAndAPositiveMinimumFourDigitSequence() {
    for(String value:new String[]{"N2611250001","N2611259999","N26112510000","N2402290001","N0012310001"})
      assertTrue(OrderNumberService.isShortNumber(value),value);
    for(String value:new String[]{"N2611250000","N261125001","N2602290001","N2613320001","N2611310001",
        "N261125-001","n2611250001","N2611250001 ","S261125151751967","2026-11-00014583"})
      assertFalse(OrderNumberService.isShortNumber(value),value);
    assertFalse(OrderNumberService.isShortNumber("N2611259223372036854775808"));
    assertFalse(OrderNumberService.isShortNumber("N261125"+"0".repeat(26)+"1"));
    assertFalse(OrderNumberService.isShortNumber(null));
  }

  @Test void unauthorizedOrMalformedRequestsNeverReachTheDatabase() {
    var db=mock(CrmRepository.class);var manager=mock(PlatformTransactionManager.class);var service=new OrderNumberService(db,manager);
    var writer=new Actor("sales","销售",Set.of("business.read","business.write"));
    for(String id:new String[]{"short"," "+"a".repeat(16),"a".repeat(129),"a".repeat(16)+"\n"})
      assertThrows(ApiException.class,()->service.reserve(id,writer));
    assertThrows(ApiException.class,()->service.reserve("number-request-000001",new Actor("reader","只读",Set.of("business.read"))));
    verifyNoInteractions(db,manager);
  }
}
