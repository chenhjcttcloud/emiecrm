package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class OrderNumberUnificationServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor admin = new Actor("number-migration", "管理员", Set.of("system.manage", "business.read", "business.write"));
  private CrmRepository db;
  private JdbcTemplate jdbc;
  private OrderNumberUnificationService service;
  private ObjectNode state;
  private final Map<String, ObjectNode> policies = new TreeMap<>();
  private final List<Map<String, Object>> reservations = new ArrayList<>();
  private final Map<String, ObjectNode> audits = new HashMap<>();
  private final Set<String> transfers = new HashSet<>();

  @BeforeEach void setup() throws Exception {
    state = (ObjectNode)mapper.readTree("""
      {"revision":7,"customers":[{"id":"c1","name":"客户","balance":"123.40"}],
       "products":[{"id":"p1","name":"商品"}],"orders":[],"extra":{"preserved":true}}
      """);
    policies.clear(); reservations.clear(); audits.clear(); transfers.clear();
    db = mock(CrmRepository.class); jdbc = mock(JdbcTemplate.class);
    when(db.jdbc()).thenReturn(jdbc);
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.array()).thenAnswer(call -> mapper.createArrayNode());
    when(db.tree(any())).thenAnswer(call -> mapper.valueToTree(call.getArgument(0)));
    when(db.encode(any())).thenAnswer(call -> mapper.writeValueAsString(call.getArgument(0)));
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree((String)call.getArgument(0)));
    when(db.state(anyBoolean())).thenAnswer(call -> state.deepCopy());
    doAnswer(call -> { state = ((JsonNode)call.getArgument(0)).deepCopy(); return null; }).when(db).state(any(JsonNode.class));
    when(db.rows(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.startsWith("SELECT actor_name,scope,request_id,number_day"))
        return reservations.stream().sorted(Comparator.comparing(row -> row.get("order_number").toString())).toList();
      if (sql.startsWith(LegacyHistoryPolicy.POLICY_SELECT)) return policies.entrySet().stream()
          .map(entry -> Map.<String,Object>of("order_id", entry.getKey(), "payload", encode(entry.getValue()))).toList();
      if (sql.equals("SELECT order_id FROM overseas_tax_transfers"))
        return transfers.stream().map(id -> Map.<String,Object>of("order_id", id)).toList();
      if (sql.equals("SELECT id,payload FROM audit WHERE id=?")) {
        String id = call.getArgument(1);
        return audits.containsKey(id) ? List.of(Map.of("id", id, "payload", encode(audits.get(id)))) : List.of();
      }
      throw new AssertionError("Unexpected read: " + sql);
    });
    when(jdbc.batchUpdate(anyString(), anyList())).thenAnswer(call -> {
      String sql = call.getArgument(0); List<Object[]> rows = call.getArgument(1);
      for (Object[] values : rows) {
        if (sql.startsWith("INSERT INTO order_number_reservations")) reservations.add(reservation(values));
        else if (sql.startsWith("UPDATE legacy_history_order_policy")) policies.put(values[1].toString(), (ObjectNode)mapper.readTree(values[0].toString()));
        else throw new AssertionError("Unexpected batch write: " + sql);
      }
      int[] result = new int[rows.size()]; Arrays.fill(result, 1); return result;
    });
    when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (!sql.equals("INSERT INTO audit(id,payload) VALUES(?,?)")) throw new AssertionError("Unexpected write: " + sql);
      audits.put(call.getArgument(1), (ObjectNode)mapper.readTree((String)call.getArgument(2))); return 1;
    });
    service = new OrderNumberUnificationService(db);
  }

  private String encode(Object value) { try { return mapper.writeValueAsString(value); } catch (Exception invalid) { throw new RuntimeException(invalid); } }
  private JsonNode jsonRoundTrip(JsonNode value) throws Exception { return mapper.readTree(encode(value)); }
  private static Map<String, Object> reservation(Object[] values) {
    var result = new LinkedHashMap<String, Object>();
    String[] fields = {"actor_name","scope","request_id","number_day","sequence_no","order_number","order_id","consumed"};
    for (int i = 0; i < fields.length; i++) result.put(fields[i], values[i]);
    return result;
  }
  private void reserve(String number, String id, long sequence, boolean consumed) {
    reservations.add(reservation(new Object[]{"existing","ORDINARY","original-request",java.sql.Date.valueOf("2026-01-02"),sequence,number,id,consumed}));
  }
  private ObjectNode order(String id, String number, String created) {
    ObjectNode order = mapper.createObjectNode().put("id",id).put("type","销售订单").put("status","草稿")
        .put("customerId","c1").put("customer","客户").put("owner","签单人").put("total","100.00").put("paid","25.00")
        .put("created",created).put("updated","2026-12-01 12:34:56").put("note","原备注");
    if (number != null) order.put("orderNumber",number);
    order.putArray("items").addObject().put("product","p1").put("qty","2").put("price","50.00");
    ((ArrayNode)state.path("orders")).add(order); return order;
  }
  private ObjectNode historical(String id, String number, String created) {
    ObjectNode order = order(id,number,created);
    order.putObject("legacySource").put("system",LegacyHistoryPolicy.SYSTEM).put("paidBaseline","25.00").put("workflowCompleted",false);
    ObjectNode policy = mapper.createObjectNode().put("orderId",id).put("baselinePaid","25.00").put("approvalReady",true)
        .put("shipmentVerified",false).put("independentOrderConfirmed",true);
    policy.set("baseline",order.deepCopy()); policy.set("originalBaseline",order.deepCopy()); policies.put(id,policy); return order;
  }
  private void noWrites() {
    verify(db,never()).state(any(JsonNode.class)); verify(db,never()).receipt(any());
    verify(jdbc,never()).update(anyString(),any(Object[].class)); verify(jdbc,never()).batchUpdate(anyString(),anyList());
  }

  @Test void previewAvoidsConsumedAndUnusedReservationsAndKeepsNewNumbersUntouched() {
    ObjectNode first = order("old-a","OLD-A","2026-01-02 09:00:00");
    order("old-b","OLD-B","2026-01-02 09:00:00");
    order("N2601020003",null,"2026-01-02 08:00:00");
    reserve("N2601020005","used",5,true); reserve("N2601020009","uncreated",9,false);
    first.putArray("previousOrderNumbers").add("EARLIER-A");
    ObjectNode before = state.deepCopy(); var plan = service.preview(admin);
    assertEquals(2,plan.path("orders").asInt()); assertEquals(1,plan.path("preservedShortNumbers").asInt());
    assertEquals("N2601020010",plan.at("/mapping/0/orderNumber").asText());
    assertEquals("N2601020011",plan.at("/mapping/1/orderNumber").asText());
    assertEquals(mapper.createArrayNode().add("EARLIER-A").add("OLD-A"),plan.at("/mapping/0/previousOrderNumbers"));
    assertEquals(before,state); noWrites();
  }

  @Test void datesUseShanghaiAndTiesAreDeterministicAcrossInputOrdering() {
    order("late","OLD-Z","2026-01-01T17:00:00Z");
    order("early-b","OLD-B","2026-01-02 00:00:00");
    order("early-a","OLD-A","2026-01-02");
    var plan = service.preview(admin);
    assertEquals("early-a",plan.at("/mapping/0/id").asText());
    assertEquals("early-b",plan.at("/mapping/1/id").asText());
    assertEquals("N2601020003",plan.at("/mapping/2/orderNumber").asText());
    assertEquals("2026-01-02",plan.at("/mapping/2/day").asText());
    assertEquals(plan,service.preview(admin)); noWrites();
  }

  @Test void jsonFileRoundTripCommitsThenRetriesWithoutAllocatingOrAuditingAgain() throws Exception {
    historical("history-a","2025-12-00000123","2026-01-02 10:00:00");
    order("ordinary","OLD-2","2026-01-02 11:00:00");
    ObjectNode before = state.deepCopy(), originalPolicy = policies.get("history-a").deepCopy();
    JsonNode plan = jsonRoundTrip(service.preview(admin));
    assertTrue(plan.path("revision").isInt(),"JSON parsing intentionally changes small longs into IntNode");
    var result = service.commit(plan,admin);
    assertEquals("COMMITTED",result.path("status").asText()); assertEquals(8,state.path("revision").asInt());
    assertEquals("N2601020001",state.at("/orders/0/orderNumber").asText());
    assertEquals(originalPolicy.path("originalBaseline"),policies.get("history-a").path("originalBaseline"));
    assertEquals(originalPolicy.path("baselinePaid"),policies.get("history-a").path("baselinePaid"));
    assertTrue(LegacyHistoryPolicy.contractMatches(state.at("/orders/0"),policies.get("history-a").path("baseline")));
    assertEquals(state.at("/orders/0/previousOrderNumbers"),policies.get("history-a").at("/baseline/previousOrderNumbers"));
    assertEquals(before.at("/orders/0/created"),state.at("/orders/0/created"));
    assertEquals(before.at("/orders/0/updated"),state.at("/orders/0/updated"));
    assertEquals(before.path("customers"),state.path("customers")); assertEquals(before.path("products"),state.path("products"));
    assertEquals(before.at("/orders/0/items"),state.at("/orders/0/items")); assertEquals(before.at("/orders/0/paid"),state.at("/orders/0/paid"));
    assertEquals(2,reservations.size()); assertEquals(1,audits.size());
    ObjectNode after = state.deepCopy(); clearInvocations(db,jdbc);
    assertEquals("ALREADY_APPLIED",service.commit(jsonRoundTrip(plan),admin).path("status").asText());
    assertEquals(after,state); assertEquals(2,reservations.size()); assertEquals(1,audits.size()); noWrites();
    assertEquals(0,service.preview(admin).path("orders").asInt());
  }

  @Test void staleStateOrReservationPreviewRejectsBeforeAnyWrite() {
    order("old","OLD","2026-01-02"); var plan = service.preview(admin);
    reserve("N2601020001","new-reservation-without-state-change",1,false);
    assertEquals(409,assertThrows(ApiException.class,()->service.commit(plan,admin)).status()); noWrites();
    reservations.clear(); state.put("revision",8);
    assertThrows(ApiException.class,()->service.commit(plan,admin)); noWrites();
  }

  @Test void policyChangeWithoutRevisionInvalidatesThePlan() {
    historical("history","OLD","2026-01-02"); var plan = service.preview(admin);
    policies.get("history").put("shipmentVerified",true);
    assertThrows(ApiException.class,()->service.commit(plan,admin)); noWrites();
  }

  @Test void badDatesDuplicateNumbersAndMalformedNIdentifiersAreBlocked() {
    for (String created : List.of("","2026-02-30","2026-01","not-a-date","1999-12-31")) {
      ((ArrayNode)state.path("orders")).removeAll(); order("old","OLD",created);
      assertThrows(ApiException.class,()->service.preview(admin),created);
    }
    ((ArrayNode)state.path("orders")).removeAll(); order("a","SAME","2026-01-02"); order("b","SAME","2026-01-02");
    assertThrows(ApiException.class,()->service.preview(admin));
    ((ArrayNode)state.path("orders")).removeAll(); order("N2613320001",null,"2026-01-02");
    assertThrows(ApiException.class,()->service.preview(admin)); noWrites();
  }

  @Test void taxOrdersAndTransferredOldOrdersAreBlockedWithoutTouchingEnvelopes() {
    ObjectNode order = order("old","OLD","2026-01-02"); order.put("taxDeclaration",true);
    assertThrows(ApiException.class,()->service.preview(admin)); order.remove("taxDeclaration");
    transfers.add("old"); assertThrows(ApiException.class,()->service.preview(admin)); noWrites();
  }

  @Test void changedReservationOwnershipCannotBeHiddenBehindAValidMigrationAudit() throws Exception {
    order("old","OLD","2026-01-02"); JsonNode plan = jsonRoundTrip(service.preview(admin)); service.commit(plan,admin);
    reservations.getFirst().put("order_id","somebody-else"); clearInvocations(db,jdbc);
    assertThrows(ApiException.class,()->service.commit(plan,admin)); noWrites();
  }

  @Test void reservationsUseLongSequencesAndRejectOverflow() {
    order("old","OLD","2026-01-02"); reserve("N2601029223372036854775807","max-number",Long.MAX_VALUE,true);
    assertThrows(ApiException.class,()->service.preview(admin)); noWrites();
  }

  @Test void zeroTargetsRemainReadOnlyAndOrdinaryUsersCannotInvokeTheTool() {
    order("N2601020001",null,"2026-01-02"); var plan = service.preview(admin);
    assertEquals("NO_CHANGES",service.commit(plan,admin).path("status").asText()); noWrites();
    Actor sales = new Actor("sales","销售",Set.of("business.read","business.write"));
    assertThrows(ApiException.class,()->service.preview(sales));
  }

  @Test void foreignSnapshotsAndArchivesAreNotWrittenOrUsedToAllocateNumbers() {
    order("old","OLD","2026-01-02"); service.commit(service.preview(admin),admin);
    verify(db,never()).receipt(any());
    verify(jdbc).batchUpdate(startsWith("INSERT INTO order_number_reservations"),anyList());
    verify(jdbc,never()).batchUpdate(contains("feishu"),anyList());
    verify(jdbc,never()).batchUpdate(contains("jst_"),anyList());
    verify(jdbc,never()).update(contains("legacy_history_records"),any(Object[].class));
    verify(db,never()).rows(contains("legacy_history_records"),any(Object[].class));
  }

  @Test void aliasLimitIsValidatedBeforeWritingAndExistingAliasIsNotDuplicated() {
    ObjectNode order = order("old","OLD","2026-01-02"); var aliases = order.putArray("previousOrderNumbers");
    for (int i = 0; i < 32; i++) aliases.add("EARLIER-"+i);
    assertThrows(ApiException.class,()->service.preview(admin)); noWrites();
    aliases.remove(31); aliases.add("OLD");
    assertEquals(32,service.preview(admin).at("/mapping/0/previousOrderNumbers").size());
  }

  @Test void archivedAuditIsExpandedBeforeCheckingAnUncertainResultRetry() throws Exception {
    order("old","OLD","2026-01-02"); JsonNode plan = jsonRoundTrip(service.preview(admin)); service.commit(plan,admin);
    String id = plan.path("auditId").asText(); ObjectNode original = audits.get(id).deepCopy();
    audits.get(id).remove("details"); audits.get(id).putObject("_archive").put("id","archive-1").put("index",0);
    when(db.expandAudits(anyList())).thenReturn(List.of(original)); clearInvocations(db,jdbc);
    assertEquals("ALREADY_APPLIED",service.commit(plan,admin).path("status").asText());
    verify(db).expandAudits(anyList()); noWrites();
  }

  @Test void aliasesCannotContainTheResultingOrAlreadyCurrentNNumber() {
    order("old","OLD","2026-01-02").putArray("previousOrderNumbers").add("N2601020001");
    assertThrows(ApiException.class,()->service.preview(admin));
    ((ArrayNode)state.path("orders")).removeAll();
    order("N2601020001",null,"2026-01-02").putArray("previousOrderNumbers").add("N2601020001");
    assertThrows(ApiException.class,()->service.preview(admin)); noWrites();
  }
}
