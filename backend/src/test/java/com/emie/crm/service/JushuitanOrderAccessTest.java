package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.emie.crm.security.ShopScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class JushuitanOrderAccessTest {
  final ObjectMapper mapper = new ObjectMapper();
  final CrmRepository db = mock(CrmRepository.class);
  final JushuitanClient client = mock(JushuitanClient.class);
  final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  final JushuitanService service = new JushuitanService(db, client, mapper, manager, "production");
  final JushuitanDocumentService documents = new JushuitanDocumentService(db, client, manager, "production");
  final Actor actor = new Actor("sales", "销售", Set.of("business.read", "business.write", "order.approve"),
      false, new ShopScope("production", Set.of("1", "0")));

  @BeforeEach void setup() throws Exception {
    when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    when(db.state(anyBoolean())).thenReturn(mapper.readTree("""
        {"orders":[{"id":"allowed","type":"销售订单","approvalDraft":{"shopId":"1"}},
                   {"id":"hidden","type":"销售订单","approvalDraft":{"shopId":"2"}}]}
        """));
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree(call.getArgument(0, String.class)));
  }

  private void denied(int status, Executable action) {
    assertEquals(status, assertThrows(ApiException.class, action).status());
  }

  @Test void shopChoicesRespectTheEnvironmentAndTheOfflineShopIsExplicit() throws Exception {
    when(client.query(eq("/open/shops/query"), any())).thenReturn(mapper.readTree("""
        {"code":0,"data":{"datas":[{"shop_id":0,"shop_site":"线下店铺"},
          {"shop_id":1,"shop_site":"B2B"},{"shop_id":2,"shop_site":"B2B"}]}}
        """));
    assertEquals(2, service.shops(false, actor).size());
    assertEquals(1, service.shops(true, actor).size());
    assertEquals("1", service.shops(true, actor).get(0).path("id").asText());
    assertTrue(service.shops(false, new Actor("s", "销售", actor.permissions(), false,
        new ShopScope("sandbox", Set.of("1")))).isEmpty());
    assertEquals(3, service.shops(false, new Actor("s", "销售", actor.permissions())).size());
  }

  @Test void shipmentListValidatesOrderAndLinkedShopAndOmitsOrphans() {
    when(db.rows("SELECT payload FROM jst_shipments ORDER BY updated_at DESC")).thenReturn(List.of(
        row("hidden", "production", 1), row("unknown", "production", 1), row("allowed", "sandbox", 1),
        row("allowed", "production", 2), row("allowed", "production", 1)));
    var result = service.list(actor);
    assertEquals(1, result.size());
    assertEquals("allowed", result.getFirst().path("orderId").asText());
    assertEquals(5, service.list().size());
  }

  @Test void directActionsCannotReadOrModifyAnUnassignedOrder() {
    when(client.configured()).thenReturn(true);
    when(client.changesEnabled()).thenReturn(true);
    when(client.uploadsEnabled()).thenReturn(true);
    var body = mapper.createObjectNode().put("kind", "CANCEL").put("reason", "测试").put("shopId", 1);
    denied(404, () -> service.submit("hidden", body, actor));
    denied(404, () -> service.change("hidden", body, actor));
    denied(404, () -> service.amend("hidden", body, actor));
    denied(404, () -> service.continueAmendment("hidden", body, actor));
    denied(404, () -> service.sync("hidden", actor));
    denied(404, () -> service.externalHistory("hidden", actor));
    denied(404, () -> service.confirmExternal("hidden", body, actor));
    denied(403, () -> service.submit("allowed", body.put("shopId", 2), actor));
    when(db.rows("SELECT payload FROM jst_shipments WHERE order_id=?", "allowed"))
        .thenReturn(List.of(row("allowed", "production", 2)));
    denied(404, () -> service.externalHistory("allowed", actor));
    var feishu = mock(FeishuApprovalClient.class);
    var external = new FeishuExternalChangeApprovalService(db, service, feishu, mapper, manager,
        mock(AsyncTaskExecutor.class), "production", mock(com.emie.crm.security.AuthService.class), mock(OrderScopeService.class));
    denied(404, () -> external.flow("hidden", actor));
    denied(404, () -> external.sync("hidden", actor));
    denied(404, () -> external.submit("hidden", body, actor));
    verifyNoInteractions(feishu);
    verify(client, never()).query(anyString(), any());
    verify(client, never()).upload(any());
    verify(db, never()).jdbc();
  }

  @Test void settlementChecksEveryShopBeforeCustomerOrErpQueries() throws Exception {
    var approvals = mock(FeishuSalesApprovalService.class);
    var settlements = new JushuitanSettlementService(db, documents, manager, approvals);
    var body = mapper.readTree("""
        {"shopId":2,"oId":23,"sales":[{"shopId":1,"oId":1},{"shopId":2,"oId":2}],
         "approvalRequestId":"scope-test-settlement"}
        """);
    denied(403, () -> documents.linkSale("allowed", body, actor));
    denied(403, () -> settlements.candidates(body, actor));
    denied(403, () -> settlements.preview(body, actor));
    denied(403, () -> settlements.create(body, actor));
    verifyNoInteractions(client);
    verify(approvals, never()).prepareSettlement(any());
    verify(db, never()).customers();
    var settlement = mapper.createObjectNode().put("source", "jushuitan-settlement");
    var details = settlement.putObject("settlement");
    var sale = new JushuitanDocumentService.Sale("1", "1", "a", "manual");
    documents.bindSettlementShops(details, List.of(sale, sale));
    assertEquals(1, details.path("shopIds").size());
    assertTrue(TaxOrderAccess.visible(settlement, actor));
    documents.bindSettlementShops(details, List.of(sale, new JushuitanDocumentService.Sale("2", "2", "b", "manual")));
    assertFalse(TaxOrderAccess.visible(settlement, actor));
  }

  @Test void acceptedCreditPushCannotBeRetrievedByRetryingOrByPreparingAnotherShop() {
    @SuppressWarnings("unchecked")
    ObjectProvider<JushuitanCreditPushService.Transport> transports = mock(ObjectProvider.class);
    var queue = new JushuitanCreditPushService(db, manager, transports, "production");
    when(db.rows("SELECT payload FROM jst_credit_pushes ORDER BY updated_at DESC,order_id")).thenReturn(List.of(
        row("hidden", "production", 1), row("allowed", "production", 2), row("allowed", "production", 1)));
    assertEquals(1, queue.list(actor).size());
    when(db.rows("SELECT payload FROM jst_credit_pushes WHERE order_id=? FOR UPDATE", "allowed"))
        .thenReturn(List.of(row("allowed", "production", 2)));
    denied(404, () -> queue.retry("hidden", actor));
    denied(404, () -> queue.retry("allowed", actor));
    var details = mapper.createObjectNode().put("creditFulfillment", true).put("accountingMode", "ON_ACCOUNT_TENDER")
        .put("shopId", "2");
    denied(403, () -> queue.prepare("allowed", details, actor));
    verifyNoInteractions(transports);
    verify(db, never()).jdbc();
  }

  private Map<String, Object> row(String order, String environment, long shop) {
    var record = mapper.createObjectNode().put("orderId", order).put("environment", environment).put("status", "ACCEPTED");
    record.putObject("input").put("shopId", shop);
    record.putObject("request").put("shop_id", shop);
    return Map.of("payload", record.toString());
  }
}
