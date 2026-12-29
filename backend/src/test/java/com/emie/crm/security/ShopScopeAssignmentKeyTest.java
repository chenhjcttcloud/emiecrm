package com.emie.crm.security;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ShopScopeAssignmentKeyTest {
  private static final Map<String,String> SHOPS = Map.of("0", "线下", "11", "一店");

  private static String key(long revision, Map<String,String> assignments) {
    return new ShopScope("production", true, true, revision, SHOPS, Map.of(), assignments).assignmentKey();
  }

  @Test void onlyChangesToAccessibleAssignmentsAffectTheKey() {
    var before = key(18, Map.of("one", "11", "two", "0"));
    assertEquals(before, key(19, Map.of("two", "0", "one", "0", "unrelated", "22")));
    assertNotEquals(before, key(19, Map.of("one", "22", "two", "0")));
    assertNotEquals(before, key(19, Map.of("one", "11", "two", "0", "new", "11")));
    assertNotEquals(before, key(19, Map.of("one", "11", "replacement", "0")));
    assertNotEquals(key(18, Map.of("ab", "11", "c", "0")), key(18, Map.of("a", "11", "bc", "0")));
  }

  @Test void erpOverridesAndCompanyAccessIgnoreManualFallbacks() {
    var linked = new ShopScope("production", true, true, 19, SHOPS,
        Map.of("one", Set.of(new ShopScope.Shop("production", "22"))), Map.of("one", "11"));
    assertEquals(key(18, Map.of()), linked.assignmentKey());
    assertNotEquals(key(18, Map.of("one", "11")), linked.assignmentKey());
    var company = new ShopScope("production", true, false, 19, SHOPS, Map.of(), Map.of("one", "11"));
    assertEquals(ShopScope.unrestricted().assignmentKey(), company.assignmentKey());
  }
}
