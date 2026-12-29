package com.emie.crm.security;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** A per-request decision. Never infer ownership from a salesperson, shop name or customer. */
public record ShopScope(String environment, boolean enabled, boolean restricted, long revision,
                        Map<String, String> shops, Map<String, Set<Shop>> links, Map<String, String> assignments) {
  public record Shop(String environment, String id) {}
  private static final ShopScope ALL = new ShopScope("", false, false, 0, Map.of(), Map.of(), Map.of());

  public static ShopScope unrestricted() { return ALL; }

  public ShopScope(String environment, Set<String> ids) {
    this(environment, true, true, 1, ids.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
        id -> id, id -> id)), Map.of(), Map.of());
  }

  public boolean allows(String id) {
    return !restricted || (id != null && shops.containsKey(id));
  }

  public boolean allows(String env, String id) {
    return !restricted || (environment.equals(env) && allows(id));
  }

  public void requireShop(String id) {
    if (!allows(id)) throw new ApiException(403, "请选择已授权的店铺");
  }

  public static boolean hasShop(JsonNode order) {
    return !order.at("/approvalDraft/shopId").asText("").isBlank()
        || !order.path("accessShopId").asText("").isBlank()
        || (isSettlement(order) && !order.at("/settlement/shopIds").isEmpty());
  }

  private static boolean isSettlement(JsonNode order) {
    return "jushuitan-settlement".equals(order.path("source").asText());
  }

  /** Require every linked shop for mixed settlements. An absent shop is never shop 0. */
  public boolean allowsOrder(JsonNode order) {
    if (!restricted) return true;
    if (order == null || !order.isObject() || shops.isEmpty()) return false;
    var references = links.getOrDefault(order.path("id").asText(), Set.of());
    for (var shop : references) if (!allows(shop.environment(), shop.id())) return false;
    boolean known = !references.isEmpty();
    String planned = order.at("/approvalDraft/shopId").asText("").strip();
    String assigned = order.path("accessShopId").asText("");
    if (!planned.isBlank() && !allows(planned)) return false;
    if (!assigned.isBlank() && !allows(assigned)) return false;
    if (order.hasNonNull("accessShopEnvironment") && !environment.equals(order.path("accessShopEnvironment").asText())) return false;
    var settlement = order.path("settlement");
    if (isSettlement(order)) for (var shop : settlement.path("shopIds")) {
      if (!allows(settlement.path("environment").asText(), shop.asText())) return false;
      known = true;
    }
    if (known || !planned.isBlank() || !assigned.isBlank()) return true;
    // An explicit operator decision is only a fallback for orders lacking any ERP association.
    return allows(assignments.get(order.path("id").asText()));
  }

  public List<Map<String,String>> choices() {
    return shops.entrySet().stream().map(e -> Map.of("id", e.getKey(), "name", e.getValue())).toList();
  }

  /** Manual assignments can change access without changing the shop list or business revision.
   * Hash order IDs only: moving an order between two allowed shops preserves the same access. */
  public String assignmentKey() {
    if (!restricted) return "";
    var ids = new TreeSet<String>();
    assignments.forEach((order, shop) -> {
      if (allows(shop) && !links.containsKey(order)) ids.add(order);
    });
    var value = new StringBuilder(environment);
    for (String id : ids) value.append(':').append(id.length()).append(':').append(id);
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
