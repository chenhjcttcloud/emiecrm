package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Department scope applies to browser views. Accounting and approval workers keep the complete document. */
public final class TaxOrderAccess {
  private TaxOrderAccess() {}

  /** Operational access, including editors, approvals, transfers, audit history and backups. */
  public static boolean visible(JsonNode order, Actor actor) {
    return (actor.canDeclareOverseasTax() || !BusinessService.isTaxDeclaration(order)) && actor.scope().allowsOrder(order);
  }

  /** Company finance can inspect the current order without gaining access to its workflow. */
  static boolean readOnlyTaxOrder(JsonNode order, Actor actor) {
    return !actor.canDeclareOverseasTax() && actor.canViewOverseasTax()
        && BusinessService.isTaxDeclaration(order) && !order.hasNonNull("deletedAt")
        && actor.scope().allowsOrder(order);
  }

  public static void requireVisible(JsonNode order, Actor actor) {
    if (!visible(order, actor)) throw new ApiException(404, "订单不存在");
  }

  public static void requireDeclaration(Actor actor) {
    if (!actor.canDeclareOverseasTax()) throw new ApiException(403, "仅海外事业部账号可操作海外退税订单");
  }

  public static Set<String> visibleIds(JsonNode state, Actor actor) {
    var ids = new HashSet<String>();
    for (var order : state.path("orders")) if (visible(order, actor)) ids.add(order.path("id").asText());
    return ids;
  }

  static boolean visibleBatch(JsonNode batch, Set<String> visibleIds) {
    var lines = batch.path("allocations");
    if (!lines.isArray() || lines.isEmpty()) return false;
    for (var allocation : lines)
      if (!visibleIds.contains(allocation.path("orderId").asText())) return false;
    return true;
  }

  public static Set<String> hiddenIds(JsonNode state, Actor actor) {
    if (actor.canDeclareOverseasTax() && !actor.shopRestricted()) return Set.of();
    var ids = new HashSet<String>();
    for (var order : state.path("orders"))
      if (!visible(order, actor)) ids.add(order.path("id").asText());
    return ids;
  }

  public static JsonNode visibleState(JsonNode state, Actor actor) {
    if ((actor.canDeclareOverseasTax() && !actor.shopRestricted()) || !(state instanceof ObjectNode root) || !state.path("orders").isArray())
      return state;
    var view = root.objectNode();
    view.setAll(root);
    var orders = view.putArray("orders");
    for (var order : root.path("orders"))
      if (visible(order, actor) || readOnlyTaxOrder(order, actor)) orders.add(order);
    return view;
  }

  public static ObjectNode visibleResult(ObjectNode result, Actor actor) {
    if ((actor.canDeclareOverseasTax() && !actor.shopRestricted()) || !result.has("state")) return result;
    var view = result.objectNode();
    view.setAll(result);
    view.set("state", visibleState(result.get("state"), actor));
    return view;
  }

  /** A client replaces its visible orders only. Reinsert hidden rows from the locked snapshot before validation. */
  static void retainHiddenOrders(JsonNode old, ObjectNode next, Actor actor, String submittingOrderId) {
    if (actor.canDeclareOverseasTax() && !actor.shopRestricted()) return;
    var hidden = hiddenIds(old, actor);
    var submitted = next.path("orders");
    for (var order : submitted) {
      if (hidden.contains(order.path("id").asText())) throw new ApiException(404, "订单不存在");
      if (BusinessService.isTaxDeclaration(order)) requireDeclaration(actor);
      if (!actor.scope().allowsOrder(order)) throw new ApiException(403, "订单不在授权范围内，请选择已授权的归属店铺");
    }
    if (hidden.isEmpty()) return;
    if (hidden.contains(submittingOrderId)) throw new ApiException(404, "订单不存在");

    // New orders are prepended by the editor. Preserve hidden rows' positions among existing orders.
    var merged = next.putArray("orders");
    int inserted = Math.max(0, submitted.size() + hidden.size() - old.path("orders").size());
    int index = 0;
    while (index < inserted) merged.add(submitted.get(index++));
    for (var order : old.path("orders")) {
      if (hidden.contains(order.path("id").asText())) merged.add(order.deepCopy());
      else if (index < submitted.size()) merged.add(submitted.get(index++));
    }
  }

  static void requireCompleteAccess(JsonNode state, Actor actor) {
    if (actor.shopRestricted()) throw new ApiException(403, "备份和恢复需要全公司订单权限");
    if (!hiddenIds(state, actor).isEmpty()) throw restrictedBackup();
  }

  // A rejected tax order can be edited back to an ordinary draft. Its original approval stays private.
  static void requireApprovalAccess(Iterable<JsonNode> approvals, Actor actor) {
    if (actor.canDeclareOverseasTax() && !actor.shopRestricted()) return;
    for (var approval : approvals)
      if (approval.findValues("taxDeclaration").stream().anyMatch(JsonNode::asBoolean)) throw restrictedBackup();
  }

  private static ApiException restrictedBackup() {
    return new ApiException(403, "当前账号无权备份或恢复全部订单，请联系具备备份权限的海外事业部账号");
  }

  public static List<JsonNode> visibleAudits(List<JsonNode> entries, JsonNode state, Actor actor) {
    if (actor.canDeclareOverseasTax() && !actor.shopRestricted()) return entries;
    var hidden = new HashSet<String>();
    for (var order : state.path("orders")) {
      if (visible(order, actor)) continue;
      hidden.add(order.path("id").asText());
      hidden.add(OrderNumbers.display(order));
      hidden.addAll(OrderNumbers.aliases(order));
    }
    var allowed = actor.shopRestricted() ? visibleIds(state, actor) : Set.<String>of();
    return entries.stream().filter(entry -> {
      var details = entry.path("details");
      if (actor.shopRestricted() && !allowed.contains(details.path("orderId").asText())) return false;
      if (hidden.contains(details.path("orderId").asText())
          || (details.hasNonNull("before") && !visible(details.path("before"), actor))
          || (details.hasNonNull("after") && !visible(details.path("after"), actor))) return false;
      // Older approval/sync events contain the order number only in the action text.
      String action = entry.path("action").asText();
      return (actor.canDeclareOverseasTax() || !action.contains("海外退税订单")) && !hidden.contains(action.substring(action.lastIndexOf('：') + 1));
    }).toList();
  }
}
