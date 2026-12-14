package com.emie.crm.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashSet;
import java.util.List;

/** A business number is presentation only; persisted links continue to use the internal order ID. */
public final class OrderNumbers {
  private OrderNumbers() {}

  public static String display(JsonNode order) {
    if (order == null) return "";
    String number = order.path("orderNumber").asText("").strip();
    return number.isEmpty() ? order.path("id").asText("") : number;
  }

  public static List<String> aliases(JsonNode order) {
    var values = new LinkedHashSet<String>();
    if (order != null && order.path("previousOrderNumbers").isArray()) {
      for (var alias : order.path("previousOrderNumbers")) {
        String value = alias.isTextual() ? alias.asText().strip() : "";
        if (!value.isEmpty() && !value.equals(display(order))) values.add(value);
      }
    }
    return List.copyOf(values);
  }

  /** Search both issued business numbers and stable internal links without changing display identity. */
  public static String searchText(JsonNode order) {
    if (order == null) return "";
    var values = new LinkedHashSet<String>();
    values.add(display(order));
    values.add(order.path("id").asText());
    values.addAll(aliases(order));
    return String.join(" ", values);
  }
}
