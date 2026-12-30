package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OrderSubmitterTest {
  private final OrderSubmitter creator = new OrderSubmitter("author", "张三");

  @Test void creatorKeepsTheirIdentityEvenIfTheyAreAnAdmin() {
    assertEquals("ORDER_CREATOR", creator.authority(new Actor("author","管理员",Set.of())));
    assertEquals("ADMIN", creator.authority(new Actor("manager","管理员",Set.of())));
    var namesake = new Actor("张三","主管",Set.of("order.approve","business.write"));
    assertFalse(creator.canAct(namesake));
    assertEquals(403, assertThrows(ApiException.class, () -> creator.authority(namesake)).status());
  }

  @Test void oldConfirmationsStayBoundToTheOriginalAccount() {
    var legacy = JsonNodeFactory.instance.objectNode().put("operator","author");
    assertTrue(creator.matchesConfirmation(legacy,legacy.deepCopy()));
    assertFalse(creator.matchesConfirmation(legacy,legacy.deepCopy().put("operator","other")));
    var admin = legacy.deepCopy().put("operator","manager").put("operatorRole","管理员");
    assertFalse(creator.matchesConfirmation(admin,admin.deepCopy()));
  }

  @Test void resumingRequiresMatchingAuthorityInTheShipmentAndLedger() {
    var entry = JsonNodeFactory.instance.objectNode().put("operator","manager").put("operatorRole","管理员")
        .put("submitterAccount","author").put("confirmedAs","ADMIN");
    assertTrue(creator.matchesConfirmation(entry,entry.deepCopy()));
    for (String field : Set.of("operator","operatorRole","submitterAccount","confirmedAs")) {
      var tampered = entry.deepCopy().put(field,"different");
      assertFalse(creator.matchesConfirmation(tampered,entry));
      assertFalse(creator.matchesConfirmation(entry,tampered));
    }
    assertFalse(new OrderSubmitter("different","张三").matchesConfirmation(entry,entry.deepCopy()));
    var draft = entry.deepCopy().put("confirmedAs","ADMIN_DRAFT");
    assertFalse(creator.matchesConfirmation(draft,draft.deepCopy()));
  }
}
