package com.emie.crm.security;

import com.emie.crm.common.exception.ApiException;
import java.util.Set;

public record Actor(String name, String role, Set<String> permissions, boolean canDeclareOverseasTax, ShopScope scope,
                    String departmentId) {
  public Actor(String name, String role, Set<String> permissions, boolean canDeclareOverseasTax, ShopScope scope) {
    this(name, role, permissions, canDeclareOverseasTax, scope, "");
  }

  public Actor(String name, String role, Set<String> permissions, boolean canDeclareOverseasTax) {
    this(name, role, permissions, canDeclareOverseasTax, ShopScope.unrestricted());
  }

  public Actor(String name, String role, Set<String> permissions) {
    this(name, role, permissions, false);
  }

  public boolean shopRestricted() { return scope.restricted(); }

  public boolean canReadOrders() {
    return permissions.contains("order.read") || permissions.contains("business.read");
  }

  public void requireOrderRead() {
    if (!canReadOrders()) throw new ApiException(403, "无查看订单权限");
  }

  // With scope disabled even a user without a grant is unrestricted. Finance needs an
  // explicit company grant, and inquiry must never confer declaration rights.
  public boolean canViewOverseasTax() {
    return canDeclareOverseasTax || ("财务".equals(role) && canReadOrders()
        && scope.enabled() && !shopRestricted());
  }

  public void require(String permission) {
    if (!permissions.contains(permission)) throw new ApiException(403, "无操作权限：" + permission);
  }
}
