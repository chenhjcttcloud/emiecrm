package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Currency;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/** The only projection of an upstream order that may be stored in the retail tables. */
@Component
public class RetailOrderMapper {
  static final String UNVERIFIED_SOURCE = "未确认的店铺或订单来源";
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
  private static final Set<String> STATUSES = Set.of("WaitPay", "WaitConfirm", "WaitFConfirm",
      "WaitOuterSent", "Question", "Delivering", "Sent", "Cancelled");
  private final RetailBuyerKey buyerKey;

  public RetailOrderMapper(RetailBuyerKey buyerKey) {
    this.buyerKey = buyerKey;
  }

  public static String acceptedSource(String site) {
    return switch (site == null ? "" : site.strip()) {
      case "小红书" -> "XIAOHS";
      case "头条放心购" -> "TOUTIAOFXG";
      case "TikTok" -> "TIKTOK";
      case "沃尔玛" -> "WALMART";
      case "亚马逊国际站" -> "AMAZONNEW";
      case "Temu半托管" -> "TEMUSM";
      default -> "";
    };
  }

  public ObjectNode map(JsonNode row, String environment, String shopId, String site) {
    if (row == null || !row.isObject() || shopId == null || shopId.isBlank()
        || !shopId.equals(JushuitanDocumentService.shopIdentifier(row.path("shop_id"))))
      throw new ApiException(502, "聚水潭返回的零售订单店铺不匹配");
    String id = JushuitanDocumentService.identifier(row.path("o_id"));
    String modified = date(row.path("modified"));
    if (id.isEmpty() || modified == null)
      throw new ApiException(502, "聚水潭零售订单缺少有效的内部单号或修改时间");

    String so = text(row.path("so_id"), 191);
    String raw = text(row.path("raw_so_id"), 191);
    String merged = text(row.path("merge_so_id"), 191);
    String ordered = date(row.path("order_date"));
    String shipped = date(row.path("send_date"));
    String source = text(row.path("order_from"), 64);
    String type = text(row.path("type"), 64);
    String status = text(row.path("status"), 64);
    String expected = acceptedSource(site);
    String currency = currency(row.path("currency"), expected.equals(source) ? expected : "");
    BigDecimal paid = number(row.path("buyer_paid_amount"), 2);
    BigDecimal amount = number(row.path("pay_amount"), 2);
    String version = JushuitanDocumentService.identifier(row.path("ts"));
    var order = JsonNodeFactory.instance.objectNode()
        .put("oId", id).put("soId", so).put("modified", modified)
        .put("ts", version.isEmpty() ? 0 : Long.parseLong(version))
        .put("orderDate", ordered == null ? modified : ordered).put("shipDate", shipped)
        .put("type", type).put("status", status).put("source", source)
        .put("currency", currency).put("payAmount", amount).put("buyerPaid", paid);

    boolean business = crmNumber(so) || crmNumber(raw) || crmNumber(merged) || crmLabel(row.path("labels"));
    boolean split = flag(row.path("is_split")) || flag(row.path("is_merge"))
        || (!raw.isEmpty() && !raw.equals(so)) || (!merged.isEmpty() && !merged.equals(so))
        || Set.of("Split", "Merged").contains(status);
    // Some platforms put opaque per-line tokens here, even for ordinary single-order shipments.
    // Only compare within this list when it actually identifies the current platform order.
    boolean includesCurrent = false, includesOther = false;
    if (row.path("__raw_so_ids__").isArray()) for (var platformId : row.path("__raw_so_ids__")) {
      String original = text(platformId, 191);
      business |= crmNumber(original);
      includesCurrent |= original.equals(so);
      includesOther |= !original.isEmpty() && !original.equals(so);
    }
    split |= includesCurrent && includesOther;
    boolean invalidItems = !row.path("items").isArray() || row.path("items").isEmpty();
    boolean active = false;
    var items = order.putArray("items");
    Refund refund = Refund.NONE;
    if (row.path("items").isArray()) for (var item : row.path("items")) {
      String itemStatus = text(item.path("item_status"), 64);
      String original = text(item.path("raw_so_id"), 191);
      business |= crmNumber(original);
      split |= (!original.isEmpty() && !original.equals(so)) || Set.of("Split", "Merged").contains(itemStatus);
      String sku = text(item.path("sku_id"), 191);
      BigDecimal qty = number(item.path("qty"), 6);
      Refund lineRefund = refund(item, itemStatus);
      if (lineRefund.compareTo(refund) > 0) refund = lineRefund;
      if (!Set.of("Replaced", "Cancelled", "Delete").contains(itemStatus)) {
        active = true;
        invalidItems |= sku.isEmpty() || qty == null || qty.signum() <= 0;
      }
      items.addObject().put("sku", sku).put("name", text(item.path("name"), 250))
          .put("qty", qty).put("status", itemStatus).put("refund", lineRefund.name());
    }
    order.put("refund", refund.name());

    // Keep upstream sale and refund states separate. A refund marker gives no reliable refund amount.
    String reason = "";
    if (expected.isEmpty() || !expected.equals(source)) reason = UNVERIFIED_SOURCE;
    else if (split) reason = "拆单、合单或原单号不一致";
    else if (!"普通订单".equals(type) || !STATUSES.contains(status)) reason = "订单类型或状态待核对";
    else if (so.isEmpty() || ordered == null) reason = "平台单号或下单时间异常";
    else if ("UNKNOWN".equals(currency)) reason = "币种待核对";
    else if (invalidItems || (!active && !"Cancelled".equals(status))) reason = "商品明细不完整";
    else if (refund == Refund.UNKNOWN) reason = "退款状态待核对";
    else if (amount == null || (paid == null && ("Sent".equals(status) || row.hasNonNull("buyer_paid_amount"))))
      reason = "订单应付或买家实付待核对";

    if (business)
      order.put("classification", "BUSINESS").put("reason", "CRM 来源订单");
    else if (Set.of("补发订单", "换货订单").contains(type))
      order.put("classification", "AFTERSALE").put("reason", type);
    else
      order.put("classification", reason.isEmpty() ? "RETAIL" : "REVIEW").put("reason", reason);

    // Retain the platform's account for display. The stable ID still identifies the same buyer
    // when the account is masked, changed or shared by multiple upstream records.
    order.put("buyerAccount", business ? "" : text(row.path("shop_buyer_id"), 512));
    String buyer = JushuitanDocumentService.identifier(row.path("buyer_id"));
    if (buyer.isEmpty() || business) order.putNull("buyerKey");
    else order.put("buyerKey", buyerKey.digest(environment, shopId, buyer));
    return order;
  }

  private static boolean crmNumber(String value) {
    return value.startsWith("CRM-") || JushuitanOrderIdentity.isBusinessNumber(value) || JushuitanOrderIdentity.isRevision(value);
  }

  private static boolean crmLabel(JsonNode labels) {
    if (labels.isContainerNode()) {
      for (var label : labels) if (crmLabel(label)) return true;
    }
    return labels.asText("").contains(JushuitanOrderMapper.CRM_SOURCE_LABEL);
  }

  private static boolean flag(JsonNode value) {
    return !value.isNull() && !value.isMissingNode()
        && (value.isContainerNode() || !Set.of("", "0", "false").contains(value.asText().strip().toLowerCase(Locale.ROOT)));
  }

  // The order carries the highest-priority marker. Each line retains its own status.
  private enum Refund { NONE, WAITING, SUCCESS, UNKNOWN }

  private static Refund refund(JsonNode item, String status) {
    JsonNode raw = item.path("refund_status");
    if (raw.isContainerNode()) return Refund.UNKNOWN;
    return switch (raw.asText("").strip().toLowerCase(Locale.ROOT)) {
      case "success" -> Refund.SUCCESS;
      case "waiting" -> Refund.WAITING;
      case "", "none", "closed" -> "SentCancelled".equals(status) ? Refund.UNKNOWN : Refund.NONE;
      default -> Refund.UNKNOWN;
    };
  }

  private static String currency(JsonNode raw, String source) {
    if (raw.isNull() || raw.isMissingNode() || raw.isTextual() && raw.asText().isBlank())
      return Set.of("XIAOHS", "TOUTIAOFXG").contains(source) ? "CNY" : "UNKNOWN";
    String code = text(raw, 3).toUpperCase(Locale.ROOT);
    if ("RMB".equals(code)) return "CNY";
    try {
      return Currency.getInstance(code).getDefaultFractionDigits() < 0 ? "UNKNOWN" : code;
    } catch (IllegalArgumentException e) {
      return "UNKNOWN";
    }
  }

  private static String text(JsonNode value, int limit) {
    if (!value.isTextual() && !value.isIntegralNumber()) return "";
    String result = value.asText().strip();
    return result.length() <= limit && result.chars().noneMatch(Character::isISOControl) ? result : "";
  }

  private static String date(JsonNode value) {
    String date = text(value, 19);
    try {
      return date.length() == 19 && LocalDateTime.parse(date, TIME).getYear() >= 1000 ? date : null;
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static BigDecimal number(JsonNode value, int scale) {
    if (!value.isNumber() && !value.isTextual()) return null;
    String raw = value.asText().strip();
    if (raw.length() > 40 || !raw.matches("[0-9]+(\\.[0-9]+)?")) return null;
    BigDecimal amount = new BigDecimal(raw);
    if (amount.precision() - amount.scale() > 12 || amount.stripTrailingZeros().scale() > scale) return null;
    return amount.setScale(Math.max(0, amount.stripTrailingZeros().scale()));
  }
}
