package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

/** Uses only the disposable approval fixture and a mock read-only gateway. */
@EnabledIfEnvironmentVariable(named = "CRM_ORDER_APPROVAL_DB_TEST", matches = "1")
@Timeout(45)
class RetailSyncDatabaseTest {
  private static final String DATABASE = "emiecrm_order_approval_test";
  private static final String URL = "jdbc:mysql://emiecrm-order-approval-fixture:3306/" + DATABASE
      + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000";
  private final ObjectMapper json = new ObjectMapper();
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T03:00:00Z"), ZoneOffset.UTC);
  private CrmRepository db;
  private JdbcTemplate sql;
  private JushuitanClient client;
  private DataSourceTransactionManager tx;
  private RetailSyncService sync;

  @BeforeEach void setup() {
    var source = new DriverManagerDataSource(URL, "root", "fixture-only");
    sql = new JdbcTemplate(source);
    assertEquals(DATABASE, sql.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    sql.update("DELETE FROM retail_orders");
    sql.update("DELETE FROM retail_shops");
    sql.update("""
        INSERT INTO retail_shops(environment,shop_id,name,site,enabled,sync_payload) VALUES
         ('sandbox','7','样例','小红书',1,JSON_OBJECT('watermark','2026-12-15 10:45:00')),
         ('sandbox','8','停用店铺','小红书',0,NULL),
         ('production','7','另一环境','小红书',1,NULL)
        """);
    db = new CrmRepository(sql, json);
    client = mock(JushuitanClient.class);
    when(client.configured()).thenReturn(true);
    tx = new DataSourceTransactionManager(source);
    sync = worker(clock);
  }

  private RetailSyncService worker(Clock now) {
    var instance = new RetailSyncService(db, client, new RetailOrderMapper(new RetailBuyerKey(db)), tx, "sandbox");
    ReflectionTestUtils.setField(instance, "clock", now);
    return instance;
  }

  private ObjectNode order(long id, long version, String status) {
    return json.createObjectNode().put("shop_id", 7).put("o_id", id).put("so_id", "S-" + id)
        .put("order_from","XIAOHS").put("order_date","2026-12-14 23:00:00").put("status", status)
        .put("modified","2026-12-15 10:50:00").put("ts",version).put("buyer_id",123)
        .put("receiver_name","PRIVATE-SHOULD-NEVER-BE-STORED");
  }

  private ObjectNode page(int index, int count, boolean more, JsonNode... rows) {
    var result = json.createObjectNode().put("code",0);
    var orders = result.putObject("data").put("page_index",index).put("data_count",count)
        .put("has_next",more).putArray("orders");
    for (var row : rows) orders.add(row);
    return result;
  }

  private JsonNode job() {
    return db.parse(sql.queryForObject("SELECT sync_payload FROM retail_shops WHERE environment='sandbox' AND shop_id='7'", String.class));
  }

  private int count() {
    return sql.queryForObject("SELECT COUNT(*) FROM retail_orders", Integer.class);
  }

  @Test void newerCancellationSurvivesArchiveReplayAndNoOtherEnvironmentIsTouched() {
    var sent = order(100,1,"Sent").put("send_date","2026-12-15 10:50:00");
    var cancelled = order(100,2,"Cancelled");
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap()))
        .thenReturn(page(1,2,true,sent), page(2,2,false,order(101,1,"Sent")),
            page(1,1,false,sent), page(1,1,false,cancelled), page(1,1,false,sent));
    sync.request("7");
    sync.tick();
    assertEquals(1, count());
    assertEquals(2,job().path("page").asInt());
    assertNull(sql.queryForObject("SELECT sync_payload FROM retail_shops WHERE environment='production'", String.class));
    assertEquals("2026-12-15", sql.queryForObject("SELECT ship_date FROM retail_orders", String.class));
    worker(clock).tick();
    assertTrue(job().path("archive").asBoolean());
    sync.tick();
    assertEquals("COMPLETE", job().path("status").asText());
    sync.tick();
    verify(client,times(3)).query(anyString(),anyMap());
    sync.request("7");
    sync.tick();
    sync.tick();
    assertEquals(2, count());
    String payload = sql.queryForObject("SELECT payload FROM retail_orders WHERE o_id='100'",String.class);
    assertFalse(payload.contains("PRIVATE"));
    assertEquals("Cancelled",db.parse(payload).path("status").asText());
    assertNull(sql.queryForObject("SELECT ship_date FROM retail_orders WHERE o_id='100'", String.class));
    assertEquals("2026-12-15 11:00:00",job().path("watermark").asText());
    assertThrows(ApiException.class, () -> sync.request("8"));
    assertThrows(ApiException.class, () -> sync.request("9"));
    verify(client,never()).upload(any());
    verify(client,never()).mutate(any(),any(),any());
  }

  @ParameterizedTest @ValueSource(booleans = {false,true})
  void driftOnLastPageRestartsOnlyTheUnstableWindowWithoutAdvancingTheWatermark(boolean nullInsteadOfEmptyList) {
    var one = order(1,1,"Sent");
    var two = order(2,1,"Sent");
    var three = order(3,1,"Sent");
    var lastPage = page(3,2,false);
    if (nullInsteadOfEmptyList) ((ObjectNode) lastPage.get("data")).putNull("orders");
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap())).thenReturn(
        page(1,3,true,one),page(2,3,true,two),lastPage,page(1,3,false,one,two,three),page(1,0,false));
    sync.tick();
    sync.tick();
    sync.tick();
    assertEquals("FAILED",job().path("status").asText());
    assertEquals("2026-12-15 10:45:00",job().path("watermark").asText());
    assertEquals(1, job().path("page").asInt());
    assertEquals(0, job().path("processed").asInt());
    assertEquals(2,count());
    var retry = worker(Clock.offset(clock, Duration.ofMinutes(16)));
    retry.tick();
    retry.tick();
    assertEquals("COMPLETE",job().path("status").asText());
    assertEquals(3,job().path("processed").asInt());
    assertEquals(3,count());
    verify(client,times(2)).query(eq(JushuitanDocumentService.SALES),
        argThat(o -> o instanceof Map<?,?> m && Boolean.FALSE.equals(m.get("archive")) && Integer.valueOf(1).equals(m.get("page_index"))));
  }

  @ParameterizedTest @ValueSource(booleans = {false,true})
  void sameCountDuplicateOnAdjacentPagesOrOnePageRewindsWithoutCommittingTheBadPage(boolean adjacent) {
    var a = order(1,1,"Sent");
    var b = order(2,1,"Sent");
    var c = order(3,1,"Sent");
    var d = order(4,1,"Sent");
    var repeated = order(2,2,"Cancelled").put("o_id", adjacent ? "2" : "4");
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap())).thenReturn(
        page(1,4,true,a,b), page(2,4,false,repeated,d),
        page(1,4,true,a,b), page(2,4,true,c), page(3,4,false,d),
        page(1,2,false,c,d), page(1,1,false,c), page(1,0,false));
    sync.tick();
    assertEquals(2,job().path("previousIds").size());
    assertFalse(sync.status(job()).has("previousIds"));
    worker(clock).tick(); // The overlap check must survive a process restart.
    assertEquals("FAILED",job().path("status").asText());
    assertEquals("2026-12-15 10:45:00",job().path("watermark").asText());
    assertEquals(1,job().path("page").asInt());
    assertEquals(0,job().path("processed").asInt());
    assertFalse(job().has("previousIds"));
    assertEquals(2,count());
    assertEquals("Sent",sql.queryForObject("SELECT payload->>'$.status' FROM retail_orders WHERE o_id='2'",String.class));
    sync.request("7");
    sync.tick();
    sync.tick();
    assertEquals(1,job().path("previousIds").size());
    assertEquals("3",job().at("/previousIds/0").asText());
    sync.tick();
    assertTrue(job().path("archive").asBoolean());
    assertFalse(job().has("previousIds"));
    sync.tick();
    assertEquals("COMPLETE",job().path("status").asText());
    sync.request("7");
    sync.tick();
    sync.tick();
    assertEquals("COMPLETE",job().path("status").asText());
    assertEquals(4,count());
  }

  @Test void firstBackfillCommitsOnlyAfterBothSourcesAndAutoUpdatesAFifteenMinuteOldWindow() {
    sql.update("UPDATE retail_shops SET sync_payload=NULL WHERE environment='sandbox' AND shop_id='7'");
    var first = order(300, 3, "Sent").put("modified","2026-11-16 00:00:00").put("order_date","2026-11-15 23:58:00");
    var latest = order(300, 1, "Cancelled").put("modified","2026-12-15 11:05:00").put("order_date","2026-11-15 23:58:00");
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap())).thenAnswer(call -> {
      Map<String,Object> args = call.getArgument(1);
      if (Boolean.TRUE.equals(args.get("archive")) && "2026-11-16 00:00:00".equals(args.get("modified_begin")))
        return page(1,1,false,first);
      if (Boolean.FALSE.equals(args.get("archive")) && "2026-12-15 10:45:00".equals(args.get("modified_begin")))
        return page(1,1,false,latest);
      return page(1,0,false);
    });
    for (int i = 0; i < 9; i++) sync.tick();
    assertEquals(1,count());
    assertFalse(job().has("watermark"));
    sync.tick();
    assertEquals("2026-12-15 11:00:00",job().path("watermark").asText());
    worker(Clock.offset(clock,Duration.ofMinutes(14))).tick();
    verify(client,times(10)).query(anyString(),anyMap());
    var next = worker(Clock.offset(clock,Duration.ofMinutes(15)));
    next.tick();
    next.tick();
    assertEquals("2026-12-15 11:15:00",job().path("watermark").asText());
    assertEquals(1,count());
    assertEquals("Cancelled",sql.queryForObject("SELECT payload->>'$.status' FROM retail_orders",String.class));
  }

  @Test void newlyConfirmedShopReplaysUnverifiedOrdersOnceAndRechecksOriginalSplitFlags() {
    sql.update("UPDATE retail_shops SET site='沃尔玛' WHERE environment='sandbox' AND shop_id='7'");
    var original = order(100,2,"Sent").put("order_from","WALMART").put("currency","USD")
        .put("type","普通订单").put("buyer_paid_amount",10).put("pay_amount",12)
        .put("modified","2026-12-14 23:12:00");
    original.putArray("items").addObject().put("sku_id","A").put("qty",1).put("item_status","Sent");
    var split = original.deepCopy().put("o_id",101).put("so_id","S-101").put("is_split",1);
    var newer = original.deepCopy().put("o_id",102).put("so_id","S-102").put("ts",3);
    var mapper = new RetailOrderMapper(new RetailBuyerKey(db));
    for (var row : List.of(original, split, newer)) {
      var prior = mapper.map(row,"sandbox","7","未核实的平台");
      sql.update("""
          INSERT INTO retail_orders(environment,shop_id,o_id,so_id,order_date,modified_at,modified_ts,payload)
          VALUES('sandbox','7',?,?,'2026-12-14','2026-12-14 23:12:00',?,?)
          """, prior.path("oId").asText(), prior.path("soId").asText(), prior.path("ts").asLong(), db.encode(prior));
    }
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap()))
        .thenReturn(page(1,3,false,original,split,newer.deepCopy().put("ts",2)),
            page(1,1,false,original.deepCopy().put("status","Cancelled")));
    sync.request("7");
    assertEquals("2026-12-14 23:12:00",job().path("from").asText());
    assertEquals("2026-12-15 10:45:00",job().path("watermark").asText());
    sync.tick();
    sync.tick();
    assertEquals("COMPLETE",job().path("status").asText());
    assertEquals(3,count());
    assertEquals(List.of("RETAIL","REVIEW","REVIEW"),sql.queryForList(
        "SELECT payload->>'$.classification' FROM retail_orders ORDER BY o_id",String.class));
    assertEquals("Sent",sql.queryForObject("SELECT payload->>'$.status' FROM retail_orders WHERE o_id='100'",String.class));
    assertEquals("拆单、合单或原单号不一致",sql.queryForObject(
        "SELECT payload->>'$.reason' FROM retail_orders WHERE o_id='101'",String.class));
    assertEquals(3,sql.queryForObject("SELECT modified_ts FROM retail_orders WHERE o_id='102'",Integer.class));
    sync.request("7");
    assertEquals("2026-12-15 10:45:00",job().path("from").asText());
  }

  @ParameterizedTest @ValueSource(longs = {1,2})
  void existingOrdersAreBackfilledWithoutReplacingSaleState(long storedVersion) {
    var original=order(100,storedVersion,"Sent").put("modified","2026-12-14 23:12:00");
    var stored=new RetailOrderMapper(new RetailBuyerKey(db)).map(original,"sandbox","7","小红书");
    stored.remove("buyerAccount");
    sql.update("""
        INSERT INTO retail_orders(environment,shop_id,o_id,so_id,order_date,modified_at,modified_ts,payload)
        VALUES('sandbox','7','100','S-100','2026-12-14','2026-12-14 23:12:00',?,?)
        """,storedVersion,db.encode(stored));
    sql.update("UPDATE retail_shops SET sync_payload=JSON_SET(sync_payload,'$.status','COMPLETE'),next_sync=? WHERE environment='sandbox' AND shop_id='7'",clock.millis()+900000);
    var account=original.deepCopy().put("shop_buyer_id","masked***account").put("status","Cancelled").put("ts",1);
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap())).thenReturn(page(1,1,false,account),page(1,0,false));
    sync.tick();
    assertEquals("2026-12-14 23:12:00",job().path("from").asText());
    assertEquals("masked***account",sql.queryForObject("SELECT payload->>'$.buyerAccount' FROM retail_orders WHERE o_id='100'",String.class));
    assertEquals("Sent",sql.queryForObject("SELECT payload->>'$.status' FROM retail_orders WHERE o_id='100'",String.class));
    assertEquals(storedVersion,sql.queryForObject("SELECT modified_ts FROM retail_orders WHERE o_id='100'",Long.class));
    sync.tick();
    assertEquals(2,job().path("buyerAccountBackfilled").asInt());
    sync.request("7");
    assertEquals("2026-12-15 10:45:00",job().path("from").asText());
  }

  @Test void expiredLeaseAndManualRetryCannotReplaceAReclaimedPage() {
    var other = worker(Clock.offset(clock,Duration.ofMinutes(3)));
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap()))
        .thenAnswer(call -> {
          sync.request("7");
          sync.tick();
          assertEquals(0,count());
          other.tick();
          return page(1,1,false,order(91,1,"Sent"));
        })
        .thenReturn(page(1,1,false,order(92,1,"Sent")));
    sync.tick();
    assertEquals("92",sql.queryForObject("SELECT o_id FROM retail_orders", String.class));
    assertTrue(job().path("archive").asBoolean());
    verify(client,times(2)).query(anyString(),anyMap());
  }

  @Test void disablingAndReenablingWhileReadingInvalidatesTheOriginalLease() {
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap())).thenAnswer(call -> {
      sql.update("UPDATE retail_shops SET revision=revision+1,enabled=0,next_sync=0 WHERE shop_id='7' AND environment='sandbox'");
      sql.update("UPDATE retail_shops SET revision=revision+1,enabled=1,next_sync=0 WHERE shop_id='7' AND environment='sandbox'");
      return page(1,1,false,order(91,1,"Sent"));
    }).thenReturn(page(1,1,false,order(95,1,"Sent")));
    sync.tick();
    assertEquals(0,count());
    sync.tick();
    assertEquals("95",sql.queryForObject("SELECT o_id FROM retail_orders",String.class));
  }

  @Test void wrongShopOrInvalidRecordCannotCommitEvenAnEarlierGoodRow() {
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap()))
        .thenReturn(page(1,2,false,order(1,1,"Sent"),order(2,1,"Sent").put("shop_id",8)))
        .thenThrow(new RuntimeException("PRIVATE-GATEWAY-BODY"))
        .thenReturn(page(1,1,false,order(1,1,"Sent")));
    sync.tick();
    assertEquals(0,count());
    assertEquals("FAILED",job().path("status").asText());
    sync.request("7");
    sync.tick();
    assertFalse(job().toString().contains("PRIVATE"));
    assertEquals("2026-12-15 10:45:00",job().path("watermark").asText());
    sync.request("7");
    sync.tick();
    assertEquals(1,count());
  }

  @Test void transactionFailureAfterWritingOrdersRollsBackThePageAndRetainsItsCursor() {
    var failedWrite = new JdbcTemplate(sql.getDataSource()) {
      @Override public int[] batchUpdate(String statement, List<Object[]> args) {
        super.batchUpdate(statement, args);
        throw new IllegalStateException("simulate failure before cursor update");
      }
    };
    var broken = new RetailSyncService(new CrmRepository(failedWrite,json), client,
        new RetailOrderMapper(new RetailBuyerKey(db)), tx, "sandbox");
    ReflectionTestUtils.setField(broken, "clock", clock);
    when(client.query(eq(JushuitanDocumentService.SALES), anyMap())).thenReturn(page(1,1,false,order(10,1,"Sent")));
    broken.tick();
    assertEquals(0,count());
    assertEquals("FAILED",job().path("status").asText());
    assertFalse(job().path("archive").asBoolean());
    sync.request("7");
    sync.tick();
    assertEquals(1,count());
  }
}
