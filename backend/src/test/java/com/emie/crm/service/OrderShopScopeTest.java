package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.Actor;
import com.emie.crm.security.ShopScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OrderShopScopeTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final ShopScope scope = new ShopScope("production", true, true, 7,
      Map.of("0", "线下", "11", "一店", "22", "二店"),
      Map.of("dual", Set.of(new ShopScope.Shop("production", "11"), new ShopScope.Shop("production", "33")),
          "foreign", Set.of(new ShopScope.Shop("sandbox", "11")),
          "linked", Set.of(new ShopScope.Shop("production", "22"))),
      Map.of("manual", "11", "foreign", "11", "dual", "11"));
  private final Actor overseas = new Actor("overseas", "销售", Set.of("business.read"), true, scope);

  private ObjectNode order(String id, String shopId) {
    var order = mapper.createObjectNode().put("id", id);
    if (shopId != null) order.putObject("approvalDraft").put("shopId", shopId);
    return order;
  }

  @Test void shopIdIsNotASalesNameAndZeroIsNotMissing() {
    assertFalse(scope.allowsOrder(null));
    assertFalse(scope.allowsOrder(order("unassigned", null).put("owner", "一店")));
    assertFalse(scope.allowsOrder(order("unassigned", "")));
    assertTrue(scope.allowsOrder(order("prepaid", null).put("accessShopId", "0")));
    assertFalse(scope.allowsOrder(order("prepaid", null).put("accessShopId", "0").put("accessShopEnvironment", "sandbox")));
    assertTrue(scope.allowsOrder(order("manual", null)));
    assertFalse(scope.allowsOrder(order("manual", "33")));
    assertTrue(scope.allowsOrder(order("linked", null)));
    assertFalse(scope.allowsOrder(order("linked", "33")));
    assertFalse(scope.allowsOrder(order("foreign", "11")));
    assertFalse(scope.allowsOrder(order("dual", "11")));
  }

  @Test void mixedSettlementAndReceiptRequireEveryShop() {
    var order = order("settlement", null).put("source", "jushuitan-settlement");
    var ids = order.putObject("settlement").put("environment", "production").putArray("shopIds").add("11").add("22");
    assertTrue(scope.allowsOrder(order));
    ids.add("33");
    assertFalse(scope.allowsOrder(order));
    var receipt = mapper.createObjectNode();
    var allocations = receipt.putArray("allocations");
    assertFalse(TaxOrderAccess.visibleBatch(receipt, Set.of("linked")));
    allocations.addObject().put("orderId", "linked");
    assertTrue(TaxOrderAccess.visibleBatch(receipt, Set.of("linked")));
    allocations.addObject().put("orderId", "dual");
    assertFalse(TaxOrderAccess.visibleBatch(receipt, Set.of("linked")));
  }

  @Test void taxEligibilityDoesNotBypassStoreChecksAndHiddenRowsSurviveWholeDocumentSave() {
    var local = new Actor("local", "销售", Set.of(), false, scope);
    var state = mapper.createObjectNode();
    var tax = order("tax", "11").put("taxDeclaration", true);
    var other = order("no-access", "33").put("taxDeclaration", true);
    state.putArray("orders").add(tax).add(other).add(order("manual", null));
    assertEquals(Set.of("manual"), TaxOrderAccess.visibleIds(state, local));
    assertEquals(Set.of("manual", "tax"), TaxOrderAccess.visibleIds(state, overseas));
    var next = (ObjectNode)TaxOrderAccess.visibleState(state, overseas).deepCopy();
    TaxOrderAccess.retainHiddenOrders(state, next, overseas, "");
    assertEquals(state, next);
    var forged = (ObjectNode)TaxOrderAccess.visibleState(state, overseas).deepCopy();
    forged.withArray("orders").add(order("no-access", "11"));
    assertEquals(404, assertThrows(ApiException.class,
        () -> TaxOrderAccess.retainHiddenOrders(state, forged, overseas, "")).status());
    assertThrows(ApiException.class, () -> TaxOrderAccess.requireCompleteAccess(next, overseas));
  }
}
