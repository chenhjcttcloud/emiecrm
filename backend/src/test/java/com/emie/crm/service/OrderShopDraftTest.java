package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.ShopScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrderShopDraftTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final ShopScope scope = new ShopScope("sandbox", Set.of("0", "11", "12"));
  private final Actor overseas = new Actor("user", "销售", Set.of("business.read","business.write"), true, scope);
  private final Actor domestic = new Actor("other", "销售", overseas.permissions(), false, scope);
  private final CrmRepository db = mock(CrmRepository.class);
  private final BusinessService service = new BusinessService(db, mock(AssetService.class));
  private ObjectNode state;

  @BeforeEach void setup() throws Exception {
    state = (ObjectNode) mapper.readTree("""
        {"revision":1,"customers":[{"id":"c","name":"测试客户","balance":0}],
         "products":[{"id":"p","name":"测试商品","source":"jushuitan","enabled":true}],
         "orders":[{"id":"test","customerId":"c","customer":"测试客户","type":"销售订单",
          "status":"草稿","total":100,"paid":0,"items":[{"product":"p","qty":1,"price":100}],
          "approvalDraft":{"shopId":"11","creditFulfillment":true}}]}
        """);
    when(db.jdbc()).thenReturn(mock(JdbcTemplate.class));
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.state(anyBoolean())).thenAnswer(call -> state.deepCopy());
  }

  private ObjectNode order() { return (ObjectNode) state.at("/orders/0"); }

  private ObjectNode save(ObjectNode draft, Actor actor) {
    var data = state.deepCopy();
    data.putArray("orders").add(draft);
    var body = mapper.createObjectNode().put("revision", 1);
    body.set("data", data);
    return (ObjectNode) service.save(body, actor).at("/orders/0");
  }

  @ParameterizedTest @ValueSource(strings = {"0","12"})
  void draftAssignmentDoesNotAuthorizeUpload(String id) {
    var draft = order().deepCopy().put("accessShopId", id);
    draft.withObject("approvalDraft").put("shopId","").put("shopName","");
    var saved = save(draft, domestic);
    assertEquals(id, saved.path("accessShopId").asText());
    assertEquals("sandbox", saved.path("accessShopEnvironment").asText());
    assertTrue(scope.allowsOrder(saved));
    assertFalse(new ShopScope("sandbox", Set.of("11")).allowsOrder(saved));
    assertThrows(ApiException.class, () -> JushuitanCreditPushPolicy.validateSubmission(saved));
    assertThrows(ApiException.class, () -> save(draft.deepCopy().put("accessShopId","99"), domestic));
    assertThrows(ApiException.class, () -> save(draft.deepCopy().put("status","审批中"), domestic));
  }

  @ParameterizedTest @ValueSource(booleans = {true,false})
  void rejectedTaxDraftKeepsItsOriginalShopEvenForOlderEditors(boolean olderEditor) {
    order().put("taxDeclaration",true).put("accessShopId","11").put("accessShopEnvironment","sandbox")
        .put("approvalRequestId","previous").remove("approvalDraft");
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id","test","status","REJECTED")));
    var converted = order().deepCopy().put("taxDeclaration",false);
    if (olderEditor) converted.putNull("accessShopId");
    converted.putObject("approvalDraft").put("shopId","11").put("creditFulfillment",true);
    var saved = save(converted, overseas);
    assertFalse(BusinessService.isTaxDeclaration(saved));
    assertEquals("11", saved.path("accessShopId").asText());
    assertEquals("sandbox", saved.path("accessShopEnvironment").asText());
    assertEquals("previous", saved.path("approvalRequestId").asText());
    assertEquals(404, assertThrows(ApiException.class, () -> save(converted, domestic)).status());
    // Both shops are granted, but even a multi-shop salesperson cannot move a submitted order.
    var moved = converted.deepCopy();
    moved.withObject("approvalDraft").put("shopId","12");
    assertThrows(ApiException.class, () -> save(moved, overseas));
    assertThrows(ApiException.class, () -> save(moved.put("accessShopId","12"), overseas));
  }

  @Test void onlyEligibleLiveShopsQualifyForUpload() throws Exception {
    var client = mock(JushuitanClient.class);
    var directory = new JushuitanService(db,client,mapper,mock(PlatformTransactionManager.class),"sandbox");
    when(client.configured()).thenReturn(true);
    when(client.uploadsEnabled()).thenReturn(true);
    when(client.query(eq("/open/shops/query"),any())).thenReturn(mapper.readTree("""
        {"code":0,"data":{"datas":[{"shop_id":11,"shop_site":"线下店铺"},{"shop_id":12,"shop_site":"头条放心购"}]}}
        """));
    directory.checkPlannedUploadShop("11");
    assertThrows(ApiException.class, () -> directory.checkPlannedUploadShop("12"));
    assertThrows(ApiException.class, () -> directory.checkPlannedUploadShop("99"));
  }
}
