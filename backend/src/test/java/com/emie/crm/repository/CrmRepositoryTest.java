package com.emie.crm.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.List;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CrmRepositoryTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final ResultSet rows = mock(ResultSet.class);

  private CrmRepository reader() {
    when(jdbc.query(anyString(), ArgumentMatchers.<ResultSetExtractor<JsonNode>>any()))
        .thenAnswer(call -> call.<ResultSetExtractor<JsonNode>>getArgument(1).extractData(rows));
    return new CrmRepository(jdbc, new ObjectMapper());
  }

  private static ByteArrayInputStream utf8(String input) {
    return new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
  }

  @Test void readsUtf8StateAndProjectionsDirectlyFromJdbcAndKeepsLockChoice() throws Exception {
    var db = reader();
    String name = "商品🐉繁體".repeat(5000);
    var snapshot = db.object().put("revision", 13);
    snapshot.putArray("products").addObject().put("name", name);
    snapshot.putArray("customers").addObject().put("name", "亿觅国际贸易");
    when(rows.next()).thenReturn(true);
    when(rows.getBinaryStream(1)).thenReturn(utf8(snapshot.toString()), utf8(snapshot.toString()),
        utf8(snapshot.path("products").toString()), utf8(snapshot.path("customers").toString()));

    assertEquals(snapshot, db.state(false));
    assertEquals(snapshot, db.state(true));
    assertEquals(snapshot.path("products"), db.products());
    assertEquals(snapshot.path("customers"), db.customers());
    for (String sql : new String[] {"SELECT payload FROM state WHERE id=1",
        "SELECT payload FROM state WHERE id=1 FOR UPDATE",
        "SELECT JSON_EXTRACT(payload, '$.products') FROM state WHERE id=1",
        "SELECT JSON_EXTRACT(payload, '$.customers') FROM state WHERE id=1"}) {
      verify(jdbc).query(eq(sql), ArgumentMatchers.<ResultSetExtractor<JsonNode>>any());
    }
    verify(rows, times(4)).getBinaryStream(1);
    verify(rows, never()).getString(anyInt());
  }

  @Test void reportReadsReuseOnlyMatchingRevisionsAndIsolateCallerChanges() throws Exception {
    var db = reader();
    when(rows.next()).thenReturn(true);
    when(rows.getBinaryStream(1)).thenReturn(utf8("{\"revision\":1,\"orders\":[{}]}"),
        utf8("{\"revision\":2,\"orders\":[]}"));
    var revision = new HashMap<String, Object>();
    revision.put("revision", "1");
    when(jdbc.queryForList(eq("SELECT revision_value AS revision FROM state WHERE id=1"), any(Object[].class)))
        .thenReturn(List.of(revision));
    ((ArrayNode) db.reportState().path("orders")).removeAll();
    var second = db.reportState();
    assertEquals(1, second.path("orders").size());
    ((ArrayNode) second.path("orders")).removeAll();
    assertEquals(1, db.reportState().path("orders").size());
    revision.put("revision", "2");
    assertEquals(2, db.reportState().path("revision").asInt());
    verify(rows, times(2)).getBinaryStream(1);
  }

  @Test void distinguishesAbsentRowsFromSqlNullAndJsonNull() throws Exception {
    var db = reader();
    assertTrue(db.state(false).isNull());
    assertEquals(db.array(), db.products());
    assertEquals(db.array(), db.customers());
    verify(rows, never()).getBinaryStream(anyInt());

    when(rows.next()).thenReturn(true);
    assertTrue(db.state(true).isNull());
    assertTrue(db.products().isNull());
    assertTrue(db.customers().isNull());
    when(rows.getBinaryStream(1)).thenReturn(utf8("null"));
    assertTrue(db.state(false).isNull());
  }

  @Test void malformedSnapshotStillReportsDatabaseJsonErrorAndClosesStream() throws Exception {
    var db = reader();
    var broken = spy(utf8("{invalid"));
    when(rows.next()).thenReturn(true);
    when(rows.getBinaryStream(1)).thenReturn(broken);
    var error = assertThrows(IllegalStateException.class, () -> db.state(true));
    assertEquals("数据库JSON无效", error.getMessage());
    assertNotNull(error.getCause());
    verify(broken, atLeastOnce()).close();
  }

  @Test void stateSerializationLockDoesNotFetchOrParseTheBusinessSnapshot() {
    var mapper = mock(ObjectMapper.class);
    var db = new CrmRepository(jdbc, mapper);

    db.lockState();

    verify(jdbc).queryForList("SELECT id FROM state WHERE id=1 FOR UPDATE");
    verifyNoMoreInteractions(jdbc);
    verifyNoInteractions(mapper);
  }
}
