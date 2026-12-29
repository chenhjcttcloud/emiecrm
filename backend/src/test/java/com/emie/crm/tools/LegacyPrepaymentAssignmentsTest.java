package com.emie.crm.tools;

import static com.emie.crm.tools.LegacyPrepaymentAssignments.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.service.OrderScopeService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class LegacyPrepaymentAssignmentsTest {
  private final ObjectMapper json = new ObjectMapper();
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final CrmRepository db = new CrmRepository(jdbc, json);
  private final OrderScopeService service = mock(OrderScopeService.class);
  private final String[] preview = {"preview", "manifest.json", "crm_test", "sandbox", "54"};
  private final ObjectNode input = db.object().put("environment", "sandbox").put("revision", 54);
  private final ObjectNode scope = input.deepCopy();
  private final List<ObjectNode> archive = new ArrayList<>();

  @BeforeEach void setup() {
    var shops = scope.putArray("departments").addObject().putArray("shops");
    shops.addObject().put("id", "0");
    shops.addObject().put("id", "7");
    when(jdbc.queryForObject("SELECT DATABASE()", String.class)).thenReturn("crm_test");
    when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM legacy_history_records"), eq(Long.class)))
        .thenAnswer(call -> (long)archive.size());
    when(jdbc.update(startsWith("INSERT INTO audit"), anyString(), anyString())).thenReturn(1);
    when(service.settings(any())).thenReturn(scope);
    when(service.prepaymentAssignments(any())).thenReturn(archive);
    when(service.assign(any(), any())).thenAnswer(call ->
        db.object().put("revision", call.<JsonNode>getArgument(1).path("revision").asLong() + 1));
    add("0", "");
    add("", "");
    add("7", "7");
  }

  private void add(String shopId, String current) {
    int i = archive.size();
    var row = input.withArray("rows").addObject().put("id", "legacy-prepayment-" + i)
        .put("orderNumber", "old-" + i).put("shopId", shopId);
    archive.add(row.deepCopy().put("archiveOnly", true).put("shopId", current).put("etag", "etag-" + i)
        .put("owner", "private owner").put("customer", "private customer"));
  }

  private Request request(boolean commit) throws Exception {
    byte[] bytes = json.writeValueAsBytes(input);
    var parsed = parse(preview, bytes, "crm_test", "sandbox");
    return commit ? parse(new String[]{"commit", "manifest.json", "crm_test", "sandbox", "54", parsed.inputSha256()},
        bytes, "crm_test", "sandbox") : parsed;
  }

  @Test void requiresExplicitEnvironmentDatabaseRevisionAndExactPreviewHash() throws Exception {
    byte[] bytes = json.writeValueAsBytes(input);
    assertThrows(InvalidPlan.class, () -> parse(preview, bytes, "wrong", "sandbox"));
    assertThrows(InvalidPlan.class, () -> parse(preview, bytes, "crm_test", "production"));
    var args = new String[]{"commit", "manifest.json", "crm_test", "sandbox", "54", request(false).inputSha256()};
    assertThrows(InvalidPlan.class, () -> parse(Arrays.copyOf(args, 5), bytes, "crm_test", "sandbox"));
    ((ObjectNode)input.at("/rows/0")).put("shopId", "7");
    assertThrows(InvalidPlan.class, () -> parse(args, json.writeValueAsBytes(input), "crm_test", "sandbox"));
    input.put("revision", 55);
    assertThrows(InvalidPlan.class, () -> request(false));
    input.put("revision", 54).put("environment", "production");
    assertThrows(InvalidPlan.class, () -> request(false));
    assertThrows(JsonProcessingException.class, () -> parse(preview, "{\"revision\":1,\"revision\":54}".getBytes(), "crm_test", "sandbox"));
    assertThrows(JsonProcessingException.class, () -> parse(preview, "{} {}".getBytes(), "crm_test", "sandbox"));
  }

  @Test void previewOnlyReportsCountsAndHashAndNeverWritesOrLocks() throws Exception {
    var summary = apply(request(false), db, service);
    assertEquals(1, summary.path("toAssign").asInt());
    assertEquals(1, summary.path("existing").asInt());
    assertEquals(1, summary.path("pending").asInt());
    assertEquals(64, summary.path("inputSha256").asText().length());
    assertFalse(summary.toString().contains("private"));
    assertFalse(summary.toString().contains("old-"));
    verify(jdbc, never()).queryForList(contains("FOR UPDATE"));
    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(service, never()).assign(any(), any());
  }

  @Test void commitBatchesByShopUsesFreshRevisionsKeepsPendingAndIdenticalAssignments() throws Exception {
    for (int i = 0; i < 100; i++) add("0", "");
    add("7", "");
    var result = apply(request(true), db, service);
    assertEquals(57, result.path("finalRevision").asLong());
    verify(jdbc).queryForList("SELECT id FROM state WHERE id=1 FOR UPDATE");
    var captured = ArgumentCaptor.forClass(JsonNode.class);
    verify(service, times(3)).assign(any(), captured.capture());
    var bodies = captured.getAllValues();
    assertEquals(List.of(100, 1, 1), bodies.stream().map(row -> row.path("orders").size()).toList());
    assertEquals(List.of("0", "0", "7"), bodies.stream().map(row -> row.path("shopId").asText()).toList());
    assertEquals(List.of(54, 55, 56), bodies.stream().map(row -> row.path("revision").asInt()).toList());
    var ids = new HashSet<String>();
    for (var body : bodies) for (var selected : body.path("orders")) {
      assertTrue(ids.add(selected.path("id").asText()));
      assertEquals(selected.path("id").asText().replace("legacy-prepayment-", "etag-"), selected.path("etag").asText());
      assertEquals(2, selected.size());
    }
    assertFalse(ids.contains("legacy-prepayment-1"));
    assertFalse(ids.contains("legacy-prepayment-2"));
    verify(jdbc).update(startsWith("INSERT INTO audit"), eq("legacy-prepayment-assignments-v1-sandbox"),
        contains(result.path("inputSha256").asText()));
  }

  @Test void validatesEveryRowBeforeTheFirstAssignment() {
    var rows = input.withArray("rows");
    var last = (ObjectNode)rows.remove(2);
    assertThrows(InvalidPlan.class, () -> apply(request(true), db, service));
    rows.add(rows.get(0).deepCopy());
    assertThrows(InvalidPlan.class, () -> apply(request(true), db, service));
    rows.set(2, last.put("orderNumber", "different"));
    assertThrows(InvalidPlan.class, () -> apply(request(true), db, service));
    last.put("orderNumber", "old-2").put("shopId", "0");
    assertThrows(InvalidPlan.class, () -> apply(request(true), db, service));
    last.put("shopId", "");
    assertThrows(InvalidPlan.class, () -> apply(request(true), db, service));
    last.put("shopId", "7");
    for (var invalid : List.<JsonNode>of(json.nullNode(), json.valueToTree(7), json.valueToTree("9"))) {
      ((ObjectNode)rows.get(1)).set("shopId", invalid);
      assertThrows(InvalidPlan.class, () -> apply(request(true), db, service));
    }
    verify(service, never()).assign(any(), any());
  }

  @Test void rejectsWrongLiveTargetStaleScopeHiddenArchiveRowsAndRepeatedRuns() throws Exception {
    var plan = request(true);
    when(jdbc.queryForObject("SELECT DATABASE()", String.class)).thenReturn("other", "crm_test");
    assertThrows(InvalidPlan.class, () -> apply(plan, db, service));
    scope.put("revision", 55);
    assertThrows(InvalidPlan.class, () -> apply(plan, db, service));
    scope.put("revision", 54).put("environment", "production");
    assertThrows(InvalidPlan.class, () -> apply(plan, db, service));
    scope.put("environment", "sandbox");
    when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM legacy_history_records"), eq(Long.class))).thenReturn(4L, 3L);
    assertThrows(InvalidPlan.class, () -> apply(plan, db, service));
    when(jdbc.queryForList(startsWith("SELECT id FROM audit"), any(Object[].class)))
        .thenReturn(List.of(new HashMap<>(Map.of("id", "marker"))));
    assertThrows(InvalidPlan.class, () -> apply(plan, db, service));
    verify(service, never()).assign(any(), any());
  }
}
