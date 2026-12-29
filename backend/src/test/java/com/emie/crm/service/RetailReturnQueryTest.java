package com.emie.crm.service;

import static com.emie.crm.service.JushuitanDocumentService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;

class RetailReturnQueryTest {
  private final ObjectMapper json = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final JushuitanClient client = mock(JushuitanClient.class);
  private final JushuitanDocumentService documents = new JushuitanDocumentService(
      db, client, mock(PlatformTransactionManager.class), "production");
  private final Actor reader = new Actor("sales", "销售", Set.of("business.read"));

  private List<String> configure(int count) throws Exception {
    when(db.state(false)).thenReturn(json.readTree("""
        {"orders":[{"id":"crm-1","type":"销售订单"}]}
        """));
    var ids = IntStream.range(1, count + 1).mapToObj(Integer::toString).toList();
    when(db.rows(SALES_BY_ORDER, "production", "crm-1")).thenReturn(ids.stream()
        .map(id -> Map.<String, Object>of("shop_id", "7", "o_id", id, "so_id", "online-" + id)).toList());
    when(client.query(eq(OUTBOUND), anyMap())).thenReturn(response("[]", 0, false));
    return ids;
  }

  private JsonNode response(String rows, int count, boolean more) throws Exception {
    return json.readTree("""
        {"code":0,"data":{"datas":%s,"data_count":%d,"has_next":%b}}
        """.formatted(rows, count, more));
  }

  @ParameterizedTest
  @ValueSource(ints = {24, 41})
  void limitsReturnsToTwentyIdsWithoutChangingTheOutboundBatchOrResponsePageSize(int count) throws Exception {
    var ids = configure(count);
    var sent = new ArrayList<String>();
    var sizes = new ArrayList<Integer>();
    when(client.query(eq(RETURNS), anyMap())).thenAnswer(invocation -> {
      Map<String, Object> params = invocation.getArgument(1);
      assertEquals("7", params.get("shop_id"));
      assertEquals(1, params.get("page_index"));
      assertEquals(50, params.get("page_size"));
      var batch = (List<?>) params.get("o_ids");
      sizes.add(batch.size());
      var reply = json.createObjectNode().put("code", 0);
      var rows = reply.putObject("data").put("has_next", false).putArray("datas");
      for (var id : batch) {
        String sale = assertInstanceOf(String.class, id);
        sent.add(sale);
        rows.addObject().put("shop_id", 7).put("o_id", sale).put("io_id", sale);
      }
      // Matching sale number in another shop and an unrelated sale must not leak through.
      rows.addObject().put("shop_id", 8).put("o_id", sent.getLast()).put("io_id", 501);
      rows.addObject().put("shop_id", 7).put("o_id", 500).put("io_id", 502);
      return reply;
    });
    var result = documents.get("crm-1", reader);
    assertNull(result.returns().error());
    assertEquals(count == 24 ? List.of(20, 4) : List.of(20, 20, 1), sizes);
    assertEquals(ids, sent);
    assertEquals(ids, result.returns().rows().stream().map(Document::saleId).toList());
    for (boolean archive : List.of(false, true)) {
      verify(client).query(OUTBOUND, Map.of("shop_id", 7L, "o_ids", ids.stream().map(Long::valueOf).toList(),
          "page_index", 1, "page_size", 50, "archive", archive));
    }
  }

  @Test void explicitNullEmptyFirstPageEndsOnlyItsOwnReturnsBatch() throws Exception {
    configure(24);
    var empty = response("null", 0, false);
    when(client.query(eq(OUTBOUND), anyMap())).thenReturn(empty);
    when(client.query(eq(RETURNS), anyMap())).thenReturn(empty,
        response("[{\"shop_id\":7,\"o_id\":24,\"io_id\":33}]", 1, false));
    var result = documents.get("crm-1", reader);
    assertNull(result.returns().error());
    assertEquals(List.of("24"), result.returns().rows().stream().map(Document::saleId).toList());
    assertNotNull(result.outbound().error());
  }

  @Test void malformedOrContradictoryEmptyPagesMustNotMasqueradeAsZeroReturns() throws Exception {
    configure(1);
    for (var body : List.of(
        "{\"data_count\":0,\"has_next\":false}",
        "{\"datas\":null,\"has_next\":false}",
        "{\"datas\":null,\"data_count\":0}",
        "{\"datas\":null,\"data_count\":1,\"has_next\":false}",
        "{\"datas\":null,\"data_count\":0,\"has_next\":true}",
        "{\"datas\":null,\"data_count\":\"0\",\"has_next\":false}",
        "{\"datas\":null,\"data_count\":0,\"has_next\":\"false\"}")) {
      when(client.query(eq(RETURNS), anyMap())).thenReturn(json.readTree("{\"code\":0,\"data\":" + body + "}"));
      var result = documents.get("crm-1", reader);
      assertNull(result.outbound().error());
      assertNotNull(result.returns().error(), body);
    }
  }

  @Test void nullSecondPageAndUpstreamErrorsAreReportedWithoutRawVendorData() throws Exception {
    configure(1);
    when(client.query(eq(RETURNS), anyMap())).thenReturn(
        response("[{\"shop_id\":7,\"o_id\":1,\"io_id\":10}]", 2, true),
        response("null", 0, false),
        json.readTree("{\"code\":170,\"msg\":\"private\"}"));
    var first = documents.get("crm-1", reader);
    assertNotNull(first.returns().error());
    assertTrue(first.returns().rows().isEmpty());
    var second = documents.get("crm-1", reader);
    assertNotNull(second.returns().error());
    assertFalse(second.returns().error().contains("private"));
    verify(client, times(3)).query(eq(RETURNS), anyMap());
  }
}
