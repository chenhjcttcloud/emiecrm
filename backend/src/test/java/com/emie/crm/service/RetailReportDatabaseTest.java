package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.ShopScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

@EnabledIfEnvironmentVariable(named = "CRM_ORDER_APPROVAL_DB_TEST", matches = "1")
class RetailReportDatabaseTest {
  private static final String DB = "emiecrm_order_approval_test";
  private final Actor manager = new Actor("op","运营",Set.of("retail.read","retail.manage"));
  private final Actor viewer = new Actor("viewer","查看",Set.of("retail.read"),false,new ShopScope("sandbox",Set.of("7")));
  private final ObjectMapper json = new ObjectMapper();
  private final JushuitanClient client = mock(JushuitanClient.class);
  private RetailShopService shops;
  private RetailOrderMapper mapping;
  private RetailReportService reports;
  private JdbcTemplate sql;
  private CrmRepository db;

  @BeforeEach void setup() throws Exception {
    var source = new DriverManagerDataSource("jdbc:mysql://emiecrm-order-approval-fixture:3306/"+DB
        +"?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&tinyInt1isBit=false","root","fixture-only");
    sql = new JdbcTemplate(source);
    assertEquals(DB,sql.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : List.of("retail_orders","retail_shops","jst_shipments","jst_document_sales","receipts"))
      sql.update("DELETE FROM "+table);
    db = new CrmRepository(sql,json);
    db.state(json.readTree("""
        {"orders":[],"customers":[],"products":[{"jstSku":"A","source":"jushuitan","jstEnvironment":"sandbox","enabled":true}]}
        """));
    var manager = new DataSourceTransactionManager(source);
    mapping = new RetailOrderMapper(new RetailBuyerKey(db));
    var sync = new RetailSyncService(db,client,mapping,manager,"sandbox");
    shops = new RetailShopService(db,client,sync,manager,"sandbox");
    reports = new RetailReportService(db,"sandbox");
    sql.update("""
      INSERT INTO retail_shops(environment,shop_id,name,site,enabled) VALUES
      ('sandbox','7','样例甲','小红书',1),('sandbox','8','样例乙','小红书',0),('production','7','其他环境','小红书',1)
      """);
    when(client.configured()).thenReturn(true);
  }

  private ObjectNode order(int shop,int oid) {
    var source = db.object().put("shop_id",shop).put("o_id",oid).put("so_id","S"+oid)
        .put("modified","2026-12-15 08:00:00").put("order_date","2026-12-13 20:00:00")
        .put("send_date","2026-12-14 12:00:00").put("status","Sent").put("type","普通订单").put("order_from","XIAOHS")
        .put("buyer_id",88776655).put("pay_amount",new BigDecimal("12.00")).put("buyer_paid_amount",new BigDecimal("9.90"))
        .put("receiver_name","private-address").put("shop_buyer_id","sample-account");
    source.putArray("items").addObject().put("sku_id","A").put("name","样品").put("qty",2).put("item_status","Sent");
    return source;
  }

  private void save(ObjectNode source) {
    var shop = source.path("shop_id").asText();
    var site = sql.queryForObject("SELECT site FROM retail_shops WHERE environment='sandbox' AND shop_id=?",String.class,shop);
    var order = mapping.map(source,"sandbox",shop,site);
    sql.update("""
        INSERT INTO retail_orders(environment,shop_id,o_id,so_id,order_date,modified_at,modified_ts,payload)
        VALUES('sandbox',?,?,?,?,'2026-12-15 08:00:00',1,?)
        """,shop,order.path("oId").asText(),order.path("soId").asText(),order.path("orderDate").asText().substring(0,10),db.encode(order));
  }

  private ObjectNode read(Actor actor,String view,String... extra) {
    var params = new HashMap<>(Map.of("view",view,"start","2026-12-13","end","2026-12-13"));
    for (int i=0;i<extra.length;i+=2) params.put(extra[i],extra[i+1]);
    return reports.report(actor,params);
  }

  @Test void salesAndBuyerTotalsAreSeparateFromCancellationsReturnsAndBusinessOrders() {
    var previous=db.state(false);
    save(order(7,1)); save(order(7,2)); save(order(8,3)); save(order(7,4).putNull("buyer_id"));
    for (var status:List.of("success","waiting")) {
      var refunded = order(7,status.equals("waiting")?5:6);
      ((ObjectNode)refunded.at("/items/0")).put("refund_status",status);
      save(refunded);
    }
    save(order(7,7).put("type","补发订单").put("so_id","S1"));
    save(order(7,8).put("status","Cancelled").putNull("send_date"));
    save(order(7,9).put("order_from","manual"));
    save(order(7,10).put("status","WaitPay").putNull("send_date"));
    save(order(7,11).put("labels","亿觅CRM推送"));
    var overview = read(manager,"overview");
    var sum = overview.path("summary");
    assertEquals(10,sum.path("total").asInt());
    assertEquals(4,sum.path("sales").asInt());
    assertEquals(2,sum.path("refunds").asInt());
    for (String k:List.of("pendingRefunds","review","afterSales","other","cancelled","anonymous","repeatBuyers"))
      assertEquals(1,sum.path(k).asInt(), k);
    assertEquals(2,sum.path("buyers").asInt());
    assertEquals(2,sum.at("/buyersByMarket/DOMESTIC").asInt());
    assertEquals(0,new BigDecimal("39.60").compareTo(sum.at("/amounts/0/buyerPaid").decimalValue()));
    assertEquals(4,overview.at("/trend/0/sales").asInt());
    assertEquals(2,overview.path("byShop").size());
    assertEquals(0,read(viewer,"overview","basis","ship").at("/summary/total").asInt());
    assertEquals(7,read(viewer,"overview","basis","ship","start","2026-12-14","end","2026-12-14").at("/summary/total").asInt());
    var buyers=read(manager,"buyers");
    assertEquals(2,buyers.path("total").asInt());
    String code=buyers.at("/rows/0/buyerCode").asText();
    assertTrue(code.startsWith("C-"));
    assertNotEquals(code,buyers.at("/rows/1/buyerCode").asText());
    var sales=read(manager,"orders","q",code,"filter","SALE","pageSize","1","page","2");
    assertEquals(2,sales.path("total").asInt());
    assertEquals(1,sales.path("rows").size());
    assertEquals("sample-account",sales.at("/rows/0/buyerAccount").asText());
    for (String secret:List.of("private-","buyerKey","88776655","buyer_id")) assertFalse(sales.toString().contains(secret));
    assertEquals(previous,db.state(false));
    assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
    verifyNoInteractions(client);
  }

  @Test void aPartialRefundAndTwoPendingLinesStillCountAsOnePendingOrder() {
    var order=order(7,1);
    ((ObjectNode)order.at("/items/0")).put("refund_status","success");
    for (int i=0;i<2;i++) order.withArray("items").addObject().put("sku_id","B").put("qty",1).put("refund_status","waiting");
    save(order);
    var report=read(viewer,"overview");
    assertEquals(1,report.at("/summary/refunds").asInt());
    assertEquals(1,report.at("/summary/pendingRefunds").asInt());
    assertEquals(0,report.at("/summary/sales").asInt());
  }

  @Test void productsCountEachOrderOnceExcludeReplacedAndAllowPreciseDrillDown() {
    var item=order(7,1);
    item.withArray("items").addObject().put("sku_id","A").put("qty",3);
    item.withArray("items").addObject().put("sku_id","OLD").put("qty",1).put("item_status","Replaced");
    var other=order(7,2);
    ((ObjectNode)other.at("/items/0")).put("sku_id","AB");
    save(item);save(other);
    var report=read(manager,"products");
    assertEquals(2,report.path("total").asInt());
    assertEquals(5,report.at("/rows/0/qty").asInt());
    assertEquals(1,report.at("/rows/0/orders").asInt());
    assertTrue(report.at("/rows/0/matched").asBoolean());
    assertFalse(report.at("/rows/1/matched").asBoolean());
    assertEquals(1,read(viewer,"orders","sku","A").path("total").asInt());
    assertEquals(0,read(viewer,"orders","sku","OLD").path("total").asInt());
    assertEquals(2,read(manager,"orders","filter","UNMATCHED").path("total").asInt());
  }

  @Test void newBusinessLinksAndAmendmentsImmediatelySuppressImportedOrders() {
    for (int i=1;i<=6;i++) save(order(7,i));
    assertEquals(6,read(manager,"orders").path("total").asInt());
    sql.update("""
      INSERT INTO jst_document_sales(environment,order_id,shop_id,o_id,so_id) VALUES
      ('sandbox','settle','7','1','alt'),('sandbox','manual','7','999','S2'),('production','other','7','6','S6')
      """);
    sql.update("""
      INSERT INTO jst_shipments(order_id,payload) VALUES('sent',
      '{"environment":"sandbox","request":{"shop_id":7},"soId":"S3","amendment":{"oldOId":4},"amendments":[{"oldSoId":"S5"}]}')
      """);
    var rest=read(manager,"orders");
    assertEquals(1,rest.path("total").asInt());
    assertEquals("S6",rest.at("/rows/0/soId").asText());
  }

  @Test void ambiguousOriginalOrdersAndCurrenciesAreNeverAddedTogether() {
    save(order(7,1));save(order(7,2).put("so_id","S1"));save(order(8,3));
    save(order(8,4).put("currency","USD"));
    assertEquals(2,read(manager,"orders","filter","REVIEW").path("total").asInt());
    assertEquals(2,read(manager,"overview").at("/summary/amounts").size());
    assertEquals(0,read(viewer,"orders","filter","SALE").path("total").asInt());
  }

  @Test void marketFiltersAuthorizedShopsIncludingEmptyAndUnverifiedPlatforms() {
    var expected=Map.of("小红书","DOMESTIC","头条放心购","DOMESTIC","TikTok","OVERSEAS","TikTok全托管","OVERSEAS",
        "亚马逊国际站","OVERSEAS","沃尔玛","OVERSEAS","Temu","OVERSEAS","Temu半托管","OVERSEAS","其他平台","UNKNOWN");
    int id=9;
    for (String site:expected.keySet()) if (!site.equals("小红书"))
      sql.update("INSERT INTO retail_shops(environment,shop_id,name,site) VALUES ('sandbox',?,?,?)",String.valueOf(id++),site,site);
    var configured=shops.shops(manager).path("shops");
    assertEquals(10,configured.size());
    for (var shop:configured) assertEquals(expected.get(shop.path("site").asText()),shop.path("market").asText());
    var all=read(manager,"overview");
    assertEquals(all,read(manager,"overview","market","ALL"));
    assertEquals(10,all.path("byShop").size());
    var overseas=read(manager,"overview","market","OVERSEAS").path("byShop");
    assertEquals(6,overseas.size());
    for (var shop:overseas) assertEquals("OVERSEAS",shop.path("market").asText());
    var unknown=read(manager,"overview","market","UNKNOWN").path("byShop");
    assertEquals(1,unknown.size());
    assertEquals("其他平台",unknown.at("/0/shopName").asText());
    assertEquals("UNKNOWN",unknown.at("/0/market").asText());
    assertThrows(ApiException.class,()->read(manager,"overview","market","INVALID"));
  }

  @Test void shopMarketAppliesBeforeTotalsPaginationAndHistoryEvenWhenCurrencyDiffers() {
    sql.update("UPDATE retail_shops SET site='Temu半托管' WHERE environment='sandbox' AND shop_id='8'");
    save(order(7,1).put("currency","USD"));
    save(order(8,2).put("order_from","TEMUSM").put("currency","CNY"));
    save(order(8,3).put("order_from","TEMUSM").put("currency","CNY").put("order_date","2026-07-01 10:00:00"));
    var markets=read(manager,"customers").at("/summary/buyersByMarket");
    assertEquals(1,markets.path("DOMESTIC").asInt());
    assertEquals(1,markets.path("OVERSEAS").asInt());
    var domestic=read(manager,"overview","market","DOMESTIC");
    assertEquals(1,domestic.at("/summary/sales").asInt());
    assertEquals("USD",domestic.at("/summary/amounts/0/currency").asText());
    assertEquals("7",domestic.at("/byShop/0/shopId").asText());
    var overseas=read(manager,"overview","market","OVERSEAS");
    assertEquals(1,overseas.at("/summary/buyers").asInt());
    assertEquals(1,overseas.at("/trend/0/sales").asInt());
    assertEquals("CNY",overseas.at("/summary/amounts/0/currency").asText());
    assertEquals(2,read(manager,"products","market","OVERSEAS").at("/rows/0/qty").asInt());
    for (String view:List.of("buyers","customers","orders")) {
      var result=read(manager,view,"market","OVERSEAS","pageSize","1");
      assertEquals(1,result.path("total").asInt(),view);
      assertEquals("8",result.at("/rows/0/shopId").asText(),view);
      assertEquals("OVERSEAS",result.at("/rows/0/market").asText(),view);
    }
    var profile=read(manager,"customers","market","OVERSEAS").at("/rows/0");
    assertEquals(2,profile.path("orders").asInt());
    String code=profile.path("buyerCode").asText();
    var detail=read(manager,"orders","market","OVERSEAS","shopId","8","customer",code);
    assertEquals(2,detail.path("total").asInt());
    assertEquals(404,assertThrows(ApiException.class,()->read(manager,"orders","market","DOMESTIC","shopId","8","customer",code)).status());
    assertEquals(404,assertThrows(ApiException.class,()->read(viewer,"orders","market","OVERSEAS","shopId","8")).status());
    assertEquals(0,read(viewer,"customers","market","OVERSEAS").path("total").asInt());
    assertTrue(read(viewer,"overview","market","OVERSEAS").path("byShop").isEmpty());
    verifyNoInteractions(client);
  }

  @Test void shopMarketOverrideReclassifiesHistoryWithoutRewritingOrders() {
    save(order(7,1));
    var settings=db.object().put("id","7").put("revision",1).put("enabled",false).put("marketMode","OVERSEAS");
    assertThrows(ApiException.class,()->shops.save(viewer,settings));
    for (String invalid:List.of("", "UNKNOWN", "ALL", "other"))
      assertThrows(ApiException.class,()->shops.save(manager,settings.deepCopy().put("marketMode",invalid)));
    var original=read(viewer,"customers","market","DOMESTIC");
    shops.save(manager,settings);
    assertEquals("OVERSEAS",shops.shops(viewer).at("/shops/0/market").asText());
    assertEquals("DOMESTIC",shops.shops(viewer).at("/shops/0/defaultMarket").asText());
    assertEquals(0,read(viewer,"customers","market","DOMESTIC").path("total").asInt());
    var moved=read(viewer,"customers","market","OVERSEAS");
    assertEquals("OVERSEAS",moved.at("/rows/0/market").asText());
    assertEquals(original.at("/rows/0/buyerCode"),moved.at("/rows/0/buyerCode"));
    settings.remove("marketMode");
    shops.save(manager,settings.put("revision",2));
    assertEquals(moved,read(viewer,"customers","market","OVERSEAS"));
    shops.save(manager,settings.put("revision",3).put("marketMode","AUTO"));
    assertEquals(original,read(viewer,"customers","market","DOMESTIC"));
    verifyNoInteractions(client);
  }

  @Test void shopSaleStatusesAndHistoricalCustomerProfilesUseTheSameEligibleOrders() {
    save(order(7,1).put("order_date","2026-07-01 10:00:00").put("shop_buyer_id","previous-account"));
    save(order(7,2).put("status","Delivering").putNull("send_date").put("shop_buyer_id","latest-account"));
    save(order(8,3).put("status","Delivering").putNull("send_date"));
    save(order(7,4).put("status","WaitConfirm").putNull("send_date").putNull("buyer_paid_amount"));
    save(order(7,5).put("status","Cancelled").putNull("send_date"));
    assertEquals("Sent",shops.shops(viewer).at("/shops/0/saleStatuses/0").asText());
    assertEquals(1,read(viewer,"customers").at("/rows/0/orders").asInt());
    sql.update("UPDATE retail_shops SET sale_statuses=JSON_ARRAY('Sent','Delivering','WaitConfirm') WHERE environment='sandbox' AND shop_id='7'");
    var profile=read(viewer,"customers").at("/rows/0");
    assertEquals(2,profile.path("orders").asInt());
    assertEquals("latest-account",profile.path("buyerAccount").asText());
    assertEquals("2026-07-01 10:00:00",profile.path("firstOrderDate").asText());
    assertEquals("2026-12-13 20:00:00",profile.path("lastOrderDate").asText());
    assertEquals(0,new BigDecimal("19.80").compareTo(profile.at("/amounts/0/buyerPaid").decimalValue()));
    assertEquals(1,read(manager,"customers").path("total").asInt());
    assertEquals(1,read(viewer,"overview").at("/summary/sales").asInt());
    assertEquals(1,read(viewer,"overview").at("/summary/missingPaid").asInt());
    String code=profile.path("buyerCode").asText();
    assertEquals(1,read(viewer,"customers","q",code).path("total").asInt());
    assertEquals(1,read(viewer,"customers","q","latest-account").path("total").asInt());
    assertEquals(1,read(viewer,"orders","q","latest-account").path("total").asInt());
    assertEquals(0,read(viewer,"customers","q","unknown").path("total").asInt());
    assertEquals(2,read(viewer,"orders","shopId","7","customer",code).path("total").asInt());
    assertThrows(ApiException.class,()->read(viewer,"orders","shopId","8","customer",code));
    assertThrows(ApiException.class,()->read(viewer,"orders","customer",code));
    sql.update("UPDATE retail_orders SET payload=JSON_SET(payload,'$.refund','SUCCESS') WHERE environment='sandbox' AND shop_id='7' AND o_id='2'");
    assertEquals(1,read(viewer,"customers").at("/rows/0/orders").asInt());
    assertEquals(1,read(viewer,"orders","shopId","7","customer",code).path("total").asInt());
  }

  @Test void shopConfigurationHonorsPermissionsAuthenticCatalogAndRevision() throws Exception {
    var actor = new Actor("ops","运营",manager.permissions(),false,new ShopScope("sandbox",Set.of("7","9")));
    var denied = new Actor("admin","role",Set.of("business.read","retail.manage"));
    var create=db.object().put("id","9").put("revision",0).put("enabled",true).put("name","伪造店名").put("owner","小王");
    assertThrows(ApiException.class,()->shops.save(viewer,create));
    assertThrows(ApiException.class,()->shops.shops(denied));
    assertThrows(ApiException.class,()->read(denied,"orders"));
    assertThrows(ApiException.class,()->shops.request(actor,db.object().put("id","8")));
    assertThrows(ApiException.class,()->read(viewer,"orders","shopId","8"));
    assertThrows(ApiException.class,()->read(viewer,"orders","pageSize","10000"));
    assertThrows(ApiException.class,()->read(viewer,"orders","start","2025-01-01"));
    assertEquals(1,shops.shops(viewer).path("shops").size());
    verifyNoInteractions(client);
    when(client.query(eq("/open/shops/query"),anyMap())).thenReturn(json.readTree("""
      {"code":0,"data":{"datas":[{"shop_id":9,"shop_site":"小红书","shop_name":"真实目录"},
      {"shop_id":8,"shop_site":"小红书","shop_name":"未授权"},{"shop_id":7,"shop_site":"线下店铺","shop_name":"线下"}],"has_next":false}}
      """));
    assertEquals(1,shops.catalog(actor).size());
    var invalid = create.deepCopy();
    invalid.putArray("saleStatuses").add("Cancelled");
    assertThrows(ApiException.class,()->shops.save(actor,invalid));
    create.put("marketMode","OVERSEAS").putArray("saleStatuses").add("Sent").add("Delivering");
    shops.save(actor,create);
    assertEquals("OVERSEAS",read(actor,"overview","shopId","9").at("/byShop/0/market").asText());
    assertEquals(409,assertThrows(ApiException.class,()->shops.save(actor,create)).status());
    assertEquals("真实目录",sql.queryForObject("SELECT name FROM retail_shops WHERE shop_id='9'",String.class));
    shops.request(actor,create);
    create.remove("saleStatuses");
    shops.save(actor,create.put("revision",1).put("enabled",false));
    assertEquals(2,db.parse(sql.queryForObject("SELECT sale_statuses FROM retail_shops WHERE shop_id='9'",String.class)).size());
    assertThrows(ApiException.class,()->shops.request(actor,create));
    assertEquals(409,assertThrows(ApiException.class,()->shops.save(actor,create)).status());
  }
}
