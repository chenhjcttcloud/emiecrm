package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicit opt-in against a disposable MySQL container, never the CRM application database. */
@EnabledIfEnvironmentVariable(named="CRM_EXTERNAL_DIFF_DB_TEST",matches="1")
class JushuitanExternalChangeDatabaseTest {
 final ObjectMapper m=new ObjectMapper(); JdbcTemplate jdbc; CrmRepository db; JushuitanClient client;
 DataSourceTransactionManager manager;JushuitanService service;ObjectNode original,actual;
 final Actor finance=new Actor("finance","财务测试",Set.of("business.write","order.approve","payment.write"));
 boolean failAudit;
 @BeforeEach void setup()throws Exception{
  var source=new DriverManagerDataSource("jdbc:mysql://emiecrm-external-fixture:3306/emiecrm_external_diff_test?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8","root","fixture-only");
  jdbc=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
  assertEquals("emiecrm_external_diff_test",jdbc.queryForObject("SELECT DATABASE()",String.class));
  jdbc.execute("DROP TABLE IF EXISTS order_number_reservations");
  jdbc.execute("CREATE TABLE order_number_reservations(order_id VARCHAR(191) PRIMARY KEY,actor_name VARCHAR(191),consumed BOOLEAN,scope VARCHAR(16))");
  for(String table:List.of("user_profiles","feishu_identities","state","receipts","audit","audit_archives","jst_shipments","jst_credit_pushes","payment_methods","feishu_order_approvals","feishu_order_notes_approvals","feishu_receipt_approvals","legacy_history_order_policy","overseas_tax_transfers","order_revisions"))jdbc.execute("DROP TABLE IF EXISTS "+table);
  jdbc.execute("CREATE TABLE user_profiles(name VARCHAR(191) PRIMARY KEY,display_name VARCHAR(100),status VARCHAR(16))");
  jdbc.execute("CREATE TABLE feishu_identities(app_id VARCHAR(128),open_id VARCHAR(128),user_name VARCHAR(191))");
  jdbc.execute("CREATE TABLE state(id INT PRIMARY KEY,payload LONGTEXT)");
  jdbc.execute("CREATE TABLE receipts(seq BIGINT AUTO_INCREMENT PRIMARY KEY,id VARCHAR(191) UNIQUE,payload LONGTEXT)");
  jdbc.execute("CREATE TABLE audit(seq BIGINT AUTO_INCREMENT PRIMARY KEY,id VARCHAR(191) UNIQUE,payload LONGTEXT)");
  jdbc.execute("CREATE TABLE jst_shipments(order_id VARCHAR(191) PRIMARY KEY,payload LONGTEXT,updated_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3))");
  jdbc.execute("CREATE TABLE jst_credit_pushes(order_id VARCHAR(191) PRIMARY KEY,payload LONGTEXT,updated_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3))");
  jdbc.execute("CREATE TABLE payment_methods(id VARCHAR(191) PRIMARY KEY,name VARCHAR(191),status VARCHAR(20))");
  // Check original approval identity and pending note/receipt approvals under the same lock as settlement.
  jdbc.execute("CREATE TABLE feishu_order_notes_approvals(seq BIGINT AUTO_INCREMENT PRIMARY KEY,order_id VARCHAR(191),payload LONGTEXT)");
  jdbc.execute("CREATE TABLE feishu_order_approvals(order_id VARCHAR(191) PRIMARY KEY,status VARCHAR(16) NOT NULL,payload LONGTEXT NOT NULL)");
  jdbc.execute("CREATE TABLE feishu_receipt_approvals(id VARCHAR(64) PRIMARY KEY,status VARCHAR(16) NOT NULL,payload LONGTEXT NOT NULL)");
  jdbc.execute("CREATE TABLE order_revisions(id VARCHAR(64) PRIMARY KEY,order_id VARCHAR(191) NOT NULL,status VARCHAR(16) NOT NULL,payload LONGTEXT NOT NULL)");
  jdbc.execute("CREATE TABLE audit_archives(id VARCHAR(64) PRIMARY KEY,quarter VARCHAR(7),record_count INT,raw_bytes INT,compressed_bytes INT,sha256 CHAR(64),content LONGBLOB,created_at VARCHAR(32))");
  jdbc.execute("CREATE TABLE legacy_history_order_policy(order_id VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,payload LONGTEXT NOT NULL,updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3))");
  jdbc.execute("CREATE TABLE overseas_tax_transfers(order_id VARCHAR(191) PRIMARY KEY,status VARCHAR(32) NOT NULL,payload LONGTEXT NOT NULL,updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),KEY overseas_tax_transfer_poll(status,updated_at))");
  db=new CrmRepository(jdbc,m){@Override public void audit(String user,String action){if(failAudit&&action.startsWith("确认聚水潭外部变更"))throw new IllegalStateException("simulated audit persistence failure");super.audit(user,action);}};
  original=(ObjectNode)m.readTree("""
   {"customers":[{"id":"c1","name":"隔离测试"}],"products":[{"id":"p1","source":"jushuitan","jstEnvironment":"sandbox","jstSku":"A","enabled":true}],"orders":[{"id":"o1","customerId":"c1","customer":"隔离测试","status":"已批准","type":"销售订单","total":20,"paid":20,"items":[{"product":"p1","qty":2,"price":10}]}]}
   """);
  jdbc.update("INSERT INTO state(id,payload) VALUES(1,?)",db.encode(original));jdbc.update("INSERT INTO payment_methods VALUES('bank','银行转账','启用')");
  var request=(ObjectNode)m.readTree("""
   {"shop_id":1,"so_id":"CRM-fixture","wms_co_id":5,"pay_amount":20,"freight":0,"remark":"原备注","items":[{"sku_id":"A","qty":2,"price":10,"amount":20}]}
   """);
  var record=m.createObjectNode().put("orderId","o1").put("environment","sandbox").put("soId","CRM-fixture").put("oId",123)
   .put("status","ACCEPTED").put("updatedAt",CrmRepository.now()).put("editVersion","fixture-version");
  record.set("request",request);record.set("snapshot",original.path("orders").get(0));jdbc.update("INSERT INTO jst_shipments(order_id,payload) VALUES('o1',?)",db.encode(record));
  actual=request.deepCopy();actual.put("o_id",123).put("status","WaitConfirm").put("pay_amount",30);((ObjectNode)actual.path("items").get(0)).put("qty",3).put("amount",30);
  client=mock(JushuitanClient.class);
  when(client.query(eq("/open/orders/single/query"),any())).thenAnswer(i->m.createObjectNode().put("code",0).set("data",m.createObjectNode().set("orders",m.createArrayNode().add(actual.deepCopy()))));
  when(client.query(eq("/open/orders/out/simple/query"),any())).thenAnswer(i->m.createObjectNode().put("code",0).set("data",m.createObjectNode().set("datas",m.createArrayNode())));
  service=new JushuitanService(db,client,m,manager,"sandbox");
 }
 ObjectNode approvedInput(){
  var record=service.sync("o1");var diff=record.path("externalDifference");
  var saved=(ObjectNode)record();
  var approval=JushuitanServiceTest.approvedExecution(original.at("/orders/0"),saved,null);
  jdbc.update("INSERT INTO feishu_order_approvals(order_id,status,payload) VALUES('o1','APPROVED',?)",db.encode(approval.path("originalApprovalSnapshot")));
  jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'",db.encode(saved));
  return m.createObjectNode().put("id",diff.path("id").asText()).put("fingerprint",diff.path("fingerprint").asText())
   .put("version",record.path("editVersion").asText()).put("reason","隔离数据库核对").put("amount",10).put("method","银行转账").put("reference","FIXTURE-BANK");
 }
 JsonNode record(){return db.parse(jdbc.queryForObject("SELECT payload FROM jst_shipments WHERE order_id='o1'",String.class));}
 @Test void recheckSupersedesOldInvalidDifferenceAndResolvesAfterWarehouseCorrection(){
  var prior=(ObjectNode)record();
  prior.putObject("externalDifference").put("id","previous").put("kind","INVALID").put("status","BLOCKED").put("fingerprint","old");
  jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'",db.encode(prior));
  original.withArray("products").addObject().put("id","p2").put("source","jushuitan").put("jstEnvironment","sandbox").put("jstSku","B").put("enabled",true);
  db.state(original);
  actual.put("pay_amount",20);
  ((ObjectNode)actual.at("/items/0")).put("item_status","Replaced").put("qty",0).put("amount",0);
  var active=actual.withArray("items").addObject().put("sku_id","B").put("qty",2).put("price",10).put("amount",20);
  var sales=new Actor("sales","销售",Set.of("business.read","business.write"));
  var checked=service.sync("o1",sales);
  assertEquals("SUPERSEDED",checked.at("/externalChanges/0/status").asText());
  assertEquals("previous",checked.at("/externalChanges/0/id").asText());
  assertEquals("CONTENT",checked.at("/externalDifference/kind").asText());
  assertEquals("B",checked.at("/externalDifference/after/items/0/sku_id").asText());
  active.put("sku_id","A");
  var corrected=service.sync("o1",sales);
  assertFalse(corrected.has("externalDifference"));
  assertEquals("RESOLVED",corrected.at("/externalChanges/1/status").asText());
  assertEquals(prior.path("request"),record().path("request"));
  assertEquals(original,db.state(false));
  assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
  verify(client,never()).upload(any());verify(client,never()).mutate(anyString(),anyString(),any());
 }
 @Test void receiptAndConfirmationRollbackTogetherAndRetryRecordsOnce(){
  var input=approvedInput();failAudit=true;
  assertThrows(IllegalStateException.class,()->service.confirmExternal("o1",input,finance));
  assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
  assertTrue(record().has("externalDifference"));assertFalse(record().has("effectiveOrder"));
  assertEquals("AUTHORIZED",record().at("/externalApproval/applicationStatus").asText());
  assertEquals("ATTEMPT_FAILED",record().path("externalTimeline").get(1).path("type").asText());
  assertEquals(2,record().path("externalTimeline").size());
  failAudit=false;service.confirmExternal("o1",input,finance);service.confirmExternal("o1",input,finance);
  assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));assertEquals(30,record().path("effectiveOrder").path("total").asInt());
  assertEquals(5,record().path("externalTimeline").size());
  assertEquals("APPLIED",record().at("/externalApproval/applicationStatus").asText());
  assertEquals(original,db.state(false));assertEquals(20,record().path("snapshot").path("total").asInt());
  verify(client,never()).upload(any());verify(client,never()).mutate(anyString(),anyString(),any());
 }
 @Test void independentInstancesCannotDuplicateSettlementOrOverwriteAcceptedBaseline()throws Exception{
  var input=approvedInput();var second=new JushuitanService(db,client,m,manager,"sandbox");var gate=new CountDownLatch(1);
  try(var workers=Executors.newFixedThreadPool(2)){
   var jobs=List.of(service,second).stream().map(s->workers.submit(()->{gate.await();return s.confirmExternal("o1",input,finance);})).toList();gate.countDown();
   for(var job:jobs)assertFalse(job.get(15,TimeUnit.SECONDS).has("externalDifference"));
  }
  assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
  assertEquals(4,record().path("externalTimeline").size());
  assertEquals(1,record().path("externalChanges").size());assertEquals(30,record().path("request").path("pay_amount").asInt());
  var synced=service.sync("o1");assertFalse(synced.has("externalDifference"));assertEquals("ACCEPTED",synced.path("status").asText());assertEquals(original,db.state(false));
 }
 @Test void draftEditAndDetailedJournalCommitOrRollbackTogether(){
  // Only drafts can use the direct editor. The shipped order must stay unchanged.
  var draft = (ObjectNode) original.at("/orders/0").deepCopy();
  original.withArray("orders").add(draft.put("id","draft-1").put("status","草稿").put("paid",0));
  original.put("revision",0);jdbc.update("UPDATE state SET payload=? WHERE id=1",db.encode(original));
  var actor=new Actor("editor","销售",Set.of("business.read","business.write"));
  var failing=new CrmRepository(jdbc,m){@Override public void audit(String user,String action,JsonNode details){throw new IllegalStateException("simulated detailed journal failure");}};
  var business=new BusinessService(failing,mock(AssetService.class));
  var next=original.deepCopy();((ObjectNode)next.path("orders").get(1)).put("note","新备注");
  var body=m.createObjectNode().put("revision",0);body.set("data",next);
  var tx=new org.springframework.transaction.support.TransactionTemplate(manager);
  var failure=assertThrows(IllegalStateException.class,()->tx.execute(status->business.save(body,actor)));
  assertEquals("simulated detailed journal failure",failure.getMessage());
  assertEquals(original,db.state(false));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM audit",Integer.class));
  var valid=new BusinessService(db,mock(AssetService.class));
  tx.execute(status->valid.save(body,actor));
  var entries=(List<?>)valid.orderHistory("draft-1",actor).get("entries");assertEquals(1,entries.size());
  var entry=(JsonNode)entries.get(0);assertEquals("editor",entry.path("user").asText());
  assertEquals("新备注",entry.path("details").path("after").path("note").asText());
  assertFalse(entry.path("details").path("before").has("note"));
 }

 void auditFixture(String id,String time,String orderId){
  var entry=m.createObjectNode().put("id",id).put("time",time).put("user","editor").put("action","修改订单");
  entry.putObject("details").put("orderId",orderId).put("before","旧备注".repeat(100)).put("after","新备注".repeat(100));
  jdbc.update("INSERT INTO audit(id,payload) VALUES(?,?)",id,db.encode(entry));
 }
 @Test void completedQuartersCompressAndOrderHistoryStillIncludesEveryRevision(){
  auditFixture("old-q2","2026-04-01T00:00:00Z","o1");
  auditFixture("last-q3","2026-09-30T15:59:59.999Z","o1");
  auditFixture("current","2026-09-30T16:00:00.000Z","o1");
  auditFixture("other","2026-08-01T00:00:00Z","other");
  var before=db.documents("audit",false,0);var archive=new AuditArchiveService(db,manager);
  assertEquals(3,archive.archiveBatch(java.time.Instant.parse("2026-10-23T00:00:00Z")));
  assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM audit_archives",Integer.class));
  assertEquals(before,db.documents("audit",false,0));
  var business=new BusinessService(db,mock(AssetService.class));
  var entries=(List<?>)business.orderHistory("o1",new Actor("reader","销售",Set.of("business.read"))).get("entries");
  assertEquals(3,entries.size());assertEquals(before.get(0),entries.get(0));
  assertFalse(db.parse(jdbc.queryForObject("SELECT payload FROM audit WHERE id='current'",String.class)).has("_archive"));
  assertEquals(0,archive.archiveBatch(java.time.Instant.parse("2026-10-23T00:00:00Z")));
  assertEquals(before.reversed(),db.documents("audit",true,500));
 }
 @Test void quarterlyArchiveFailureRollsBackBothContentAndPointers(){
  auditFixture("old","2026-08-01T00:00:00Z","o1");var before=db.documents("audit",false,0);
  jdbc.execute("CREATE TRIGGER fail_audit_archive BEFORE UPDATE ON audit FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture pointer failure'");
  var archive=new AuditArchiveService(db,manager);var now=java.time.Instant.parse("2026-10-23T00:00:00Z");
  assertThrows(RuntimeException.class,()->archive.archiveBatch(now));
  assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM audit_archives",Integer.class));
  assertEquals(before,db.documents("audit",false,0));
  jdbc.execute("DROP TRIGGER fail_audit_archive");assertEquals(1,archive.archiveBatch(now));assertEquals(before,db.documents("audit",false,0));
  jdbc.update("UPDATE audit_archives SET sha256=?","0".repeat(64));
  assertThrows(IllegalStateException.class,()->db.documents("audit",false,0));
 }
 @Test void aQuarterCanSpanBatchesWithoutDroppingOrRepeatingRecords(){
  for(int i=0;i<130;i++)auditFixture("entry-"+i,"2026-08-01T00:00:00Z","o1");
  var before=db.documents("audit",false,0);var archive=new AuditArchiveService(db,manager);var now=java.time.Instant.parse("2026-10-23T00:00:00Z");
  assertEquals(64,archive.archiveBatch(now));assertEquals(64,archive.archiveBatch(now));assertEquals(2,archive.archiveBatch(now));assertEquals(0,archive.archiveBatch(now));
  assertEquals(130,jdbc.queryForObject("SELECT SUM(record_count) FROM audit_archives",Integer.class));
  assertEquals(before,db.documents("audit",false,0));
 }

 @Test void concurrentArchiversDoNotDuplicateOrLoseQuarterRecords()throws Exception{
  for(int i=0;i<70;i++)auditFixture("concurrent-"+i,"2026-08-01T00:00:00Z","o1");
  var before=db.documents("audit",false,0);var first=new AuditArchiveService(db,manager);var second=new AuditArchiveService(db,manager);
  var now=java.time.Instant.parse("2026-10-23T00:00:00Z");var start=new CountDownLatch(1);
  try(var workers=Executors.newFixedThreadPool(2)){
   var jobs=List.of(first,second).stream().map(svc->workers.submit(()->{start.await();return svc.archiveBatch(now);})).toList();start.countDown();
   for(var job:jobs)job.get(15,TimeUnit.SECONDS);
  }
  while(first.archiveBatch(now)>0){}
  assertEquals(70,jdbc.queryForObject("SELECT SUM(record_count) FROM audit_archives",Integer.class));
  assertEquals(before,db.documents("audit",false,0));
 }

}
