package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** First save consumes the creator's own reservation. Never trust an order payload or an approval applicant for this. */
record OrderSubmitter(String account, String label) {
  static Map<String, OrderSubmitter> load(CrmRepository db, Collection<String> ids) {
    if (ids.isEmpty()) return Map.of();
    String sql = """
        SELECT r.order_id,r.actor_name,p.display_name FROM order_number_reservations r
        LEFT JOIN user_profiles p ON BINARY p.name=BINARY r.actor_name
        WHERE r.consumed=TRUE AND r.scope IN ('ORDINARY','SETTLEMENT') AND r.order_id IN (
        """ + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
    var result = new HashMap<String, OrderSubmitter>();
    for (var row : db.rows(sql, ids.toArray())) {
      String account = Objects.toString(row.get("actor_name"), "");
      String display = Objects.toString(row.get("display_name"), "").strip();
      if (!account.isBlank()) result.put(row.get("order_id").toString(),
          new OrderSubmitter(account, display.isEmpty() ? account : display));
    }
    return result;
  }

  static void annotate(ObjectNode view, OrderSubmitter creator) {
    if (creator != null) view.put("submitterName", creator.label());
    else view.remove("submitterName");
  }

  static String requireOpenId(CrmRepository db, String appId, String orderId, String user) {
    var creator = load(db, List.of(orderId)).get(orderId);
    if (creator == null) throw new ApiException(403, "未找到可核实的建单记录，请联系管理员核对提交人");
    if (!creator.account().equals(user)) throw new ApiException(403, "仅原提交人（建单人）可确认聚水潭变更、取消或作废订单");
    return requireBinding(db, appId, user);
  }

  static String requireBinding(CrmRepository db, String appId, String user) {
    var identity = FeishuChangeVerification.identities(db, appId).byAccount().get(user);
    if (identity == null || !identity.matches(user))
      throw new ApiException(403, "请核对当前账号的启用状态和飞书账号绑定");
    return identity.openId();
  }
}
