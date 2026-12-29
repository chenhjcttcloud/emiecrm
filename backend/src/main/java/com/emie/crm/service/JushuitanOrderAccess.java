package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;

/** Browser requests must own both the CRM order and the associated ERP record. */
final class JushuitanOrderAccess {
  private JushuitanOrderAccess() {}

  static void requireOrder(JsonNode state, String orderId, Actor actor) {
    if (!actor.shopRestricted()) return;
    for (var order : state.path("orders")) {
      if (orderId.equals(order.path("id").asText())) {
        TaxOrderAccess.requireVisible(order, actor);
        return;
      }
    }
    throw new ApiException(404, "订单不存在");
  }

  static boolean shipmentAllowed(JsonNode record, Actor actor) {
    if (!actor.shopRestricted()) return true;
    String environment = record.path("environment").asText("");
    var request = record.at("/request/shop_id");
    var replacement = record.at("/amendment/request/shop_id");
    return actor.scope().allows(environment, JushuitanDocumentService.shopIdentifier(request))
        && (replacement.isMissingNode()
            || actor.scope().allows(environment, JushuitanDocumentService.shopIdentifier(replacement)));
  }

  static void requireShipment(JsonNode record, Actor actor) {
    if (record != null && !shipmentAllowed(record, actor)) throw new ApiException(404, "订单不存在");
  }

  static boolean taskAllowed(JsonNode task, Actor actor) {
    if (!actor.shopRestricted()) return true;
    String shop = JushuitanCreditPushPolicy.identifier(task.at("/input/shopId"));
    return actor.scope().allows(task.path("environment").asText(""), shop);
  }

  static void requireTask(JsonNode task, Actor actor) {
    if (task != null && task.isObject() && !taskAllowed(task, actor))
      throw new ApiException(404, "订单不存在");
  }
}
