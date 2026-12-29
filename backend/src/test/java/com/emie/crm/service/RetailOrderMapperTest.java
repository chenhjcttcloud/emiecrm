package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RetailOrderMapperTest {
  private final ObjectMapper json = new ObjectMapper();
  private final RetailBuyerKey keys = mock(RetailBuyerKey.class);
  private final RetailOrderMapper mapper = new RetailOrderMapper(keys);

  private ObjectNode row() {
    var sale = json.createObjectNode().put("shop_id", 10).put("o_id", 9007199254740993L)
        .put("so_id", "007101").put("raw_so_id", "007101").put("order_from", "TOUTIAOFXG")
        .put("type", "普通订单").put("status", "Sent").put("ts", 9007199254740994L)
        .put("order_date", "2026-12-14 09:23:13").put("send_date", "2026-12-14 15:00:00")
        .put("modified", "2026-12-15 10:01:59").put("pay_amount", 139)
        .put("buyer_paid_amount", new BigDecimal("111.20")).put("paid_amount", 139)
        .put("seller_income_amount", 130).putNull("currency").putNull("is_merge").put("is_split", 0);
    sale.putArray("items").addObject().put("sku_id", "SKU-B").put("name", "商品乙")
        .put("item_status", "Sent").put("qty", "2.00").putNull("refund_status");
    return sale;
  }

  private ObjectNode map(JsonNode r) {
    return mapper.map(r, "production", "10", "头条放心购");
  }

  private ObjectNode line(ObjectNode r) { return (ObjectNode) r.at("/items/0"); }

  private Set<String> fields(JsonNode n) {
    var names = new HashSet<String>();
    n.fieldNames().forEachRemaining(names::add);
    return names;
  }

  @Test void outputIsAnExplicitProjectionSeparatingPayableBuyerPaymentAndShipment() {
    var r = row().put("buyer_id", 9007199254740995L).put("receiver_name", "隐私")
        .put("shop_buyer_id", "sample-account").put("buyer_message", "隐私").put("remark", "隐私")
        .put("receiver_address", "隐私").put("open_id", "隐私").put("l_id", "隐私");
    r.putArray("pays").addObject().put("buyer_account", "隐私");
    line(r).put("remark", "隐私");
    when(keys.digest("production", "10", "9007199254740995")).thenReturn("opaque-key");
    var before = r.deepCopy();
    var out = map(r);
    assertEquals(before, r);
    assertEquals(Set.of("oId", "soId", "orderDate", "shipDate", "modified", "ts", "type", "status",
        "source", "currency", "classification", "reason", "refund", "buyerKey", "buyerAccount", "buyerPaid",
        "payAmount", "items"), fields(out));
    assertEquals(Set.of("sku", "name", "qty", "status", "refund"), fields(line(out)));
    assertFalse(out.toString().contains("隐私"));
    assertFalse(out.toString().contains("9007199254740995"));
    assertEquals("opaque-key", out.path("buyerKey").asText());
    assertEquals("sample-account", out.path("buyerAccount").asText());
    assertEquals("9007199254740993", out.path("oId").textValue());
    assertEquals("007101", out.path("soId").textValue());
    assertEquals(9007199254740994L, out.path("ts").longValue());
    assertEquals("2026-12-14 09:23:13", out.path("orderDate").asText());
    assertEquals("2026-12-14 15:00:00", out.path("shipDate").asText());
    assertEquals("2026-12-15 10:01:59", out.path("modified").asText());
    assertEquals(new BigDecimal("111.2"), out.path("buyerPaid").decimalValue());
    assertEquals(139, out.path("payAmount").intValue());
    assertEquals("CNY", out.path("currency").asText());
    assertEquals("RETAIL", out.path("classification").asText());
    assertEquals("NONE", out.path("refund").asText());
    assertEquals(2, line(out).path("qty").intValue());
    verify(keys).digest("production", "10", "9007199254740995");
  }

  @Test void maskedAndMissingAccountsDoNotCauseInferredIdentities() {
    for (var r : List.of(row(), row().putNull("buyer_id"), row().put("buyer_id", "12***"),
        row().put("buyer_id", 0), row().put("buyer_id", -1), row().put("buyer_id", 2.5))) {
      var out = map(r.put("shop_buyer_id", "101010").put("receiver_mobile", "101010"));
      assertEquals("RETAIL", out.path("classification").asText());
      assertTrue(out.path("buyerKey").isNull());
    }
    verifyNoInteractions(keys);
  }

  @Test void actualDigestIsStableAndScopedToTheInstallationEnvironmentAndShop() {
    var jdbc = mock(JdbcTemplate.class);
    var secret = new byte[32];
    secret[0] = 55;
    when(jdbc.queryForObject("SELECT secret FROM retail_identity_secret WHERE id=1", byte[].class))
        .thenReturn(new byte[32], secret);
    var db = new CrmRepository(jdbc, json);
    var first = new RetailOrderMapper(new RetailBuyerKey(db));
    var r = row().put("buyer_id", 12345);
    String key = first.map(r, "production", "10", "头条放心购").path("buyerKey").asText();
    assertTrue(key.matches("[0-9a-f]{64}"));
    assertEquals(key, first.map(row().put("buyer_id", "12345"), "production", "10", "头条放心购")
        .path("buyerKey").asText());
    assertNotEquals(key, first.map(r, "sandbox", "10", "头条放心购").path("buyerKey").asText());
    assertNotEquals(key, first.map(r.deepCopy().put("shop_id", 11), "production", "11", "头条放心购")
        .path("buyerKey").asText());
    assertNotEquals(key, new RetailBuyerKey(db).digest("production", "10", "12345"));
  }

  @Test void businessSourceWinsEvenOverPlatformSourceAndAfterSaleType() {
    var labels = row();
    labels.putArray("labels").add("标签").add("亿觅CRM推送");
    var original = row();
    line(original).put("raw_so_id", "N2612140001");
    var merged = row();
    merged.putArray("__raw_so_ids__").add("007101").add("CRM-original");
    for (var r : List.of(labels, original, merged, row().put("labels", "标签,亿觅CRM推送,其他"),
        row().put("so_id", "N2612140001"), row().put("so_id", "N2612140001-R2"), row().put("so_id", "CRM-legacy"),
        row().put("raw_so_id", "CRM-older").put("type", "换货订单"))) {
      var out = map(r.put("buyer_id", 1001).put("shop_buyer_id", "B端账号"));
      assertEquals("BUSINESS", out.path("classification").asText());
      assertTrue(out.path("buyerKey").isNull());
      assertEquals("",out.path("buyerAccount").asText());
    }
    verifyNoInteractions(keys);
  }

  @Test void unknownAndMixedSourcesNeverEnterSalesOrBorrowAnotherPlatformsCurrency() {
    assertEquals("", RetailOrderMapper.acceptedSource(null));
    assertEquals("", RetailOrderMapper.acceptedSource("线下店铺"));
    assertEquals("TOUTIAOFXG", RetailOrderMapper.acceptedSource("头条放心购"));
    for (String source : List.of("", "XIAOHS", "manual", "AS,online", "未知"))
      assertEquals("REVIEW", map(row().put("order_from", source)).path("classification").asText());
    var domestic = mapper.map(row().put("order_from", "XIAOHS"), "sandbox", "10", "小红书");
    assertEquals("CNY", domestic.path("currency").asText());
    assertEquals("RETAIL", domestic.path("classification").asText());
    var overseas = row().put("order_from", "TIKTOK");
    assertEquals("UNKNOWN", mapper.map(overseas, "sandbox", "10", "TikTok").path("currency").asText());
    assertEquals("REVIEW", mapper.map(overseas, "sandbox", "10", "TikTok").path("classification").asText());
    var usd = mapper.map(overseas.put("currency", "usd"), "sandbox", "10", "TikTok");
    assertEquals("USD", usd.path("currency").asText());
    assertEquals("RETAIL", usd.path("classification").asText());
    assertEquals("REVIEW", mapper.map(row(), "sandbox", "10", "线下店铺").path("classification").asText());
    assertEquals("REVIEW", map(row().put("currency", "???")).path("classification").asText());
  }

  @Test void overseasSourcesRequireTheMatchingPlatformAndAnExplicitCurrency() {
    Map.of("沃尔玛","WALMART","亚马逊国际站","AMAZONNEW","Temu半托管","TEMUSM").forEach((site,source) -> {
      var sale = row().put("order_from", source);
      var unknown = mapper.map(sale, "sandbox", "10", site);
      assertEquals("UNKNOWN", unknown.path("currency").asText());
      assertEquals("REVIEW", unknown.path("classification").asText());
      sale.put("currency", "Temu半托管".equals(site) ? "CNY" : "USD");
      assertEquals("RETAIL", mapper.map(sale, "sandbox", "10", site).path("classification").asText());
      assertEquals("REVIEW", mapper.map(sale, "sandbox", "10", "TikTok").path("classification").asText());
      assertEquals("REVIEW", mapper.map(sale, "sandbox", "10", "Temu").path("classification").asText());
      var missing = mapper.map(sale.putNull("buyer_paid_amount"), "sandbox", "10", site);
      assertEquals("REVIEW", missing.path("classification").asText());
      assertTrue(missing.path("buyerPaid").isNull());
    });
    var stock = row().put("order_from", "备货单").put("type", "送仓订单").put("currency", "USD");
    assertEquals("REVIEW", mapper.map(stock, "sandbox", "10", "TikTok全托管").path("classification").asText());
  }

  @Test void supplementaryAndExchangeOrdersAreNotOrdinarySales() {
    for (String type : List.of("补发订单", "换货订单")) {
      var out = map(row().put("type", type).put("order_from", "AS,online").putNull("buyer_paid_amount"));
      assertEquals("AFTERSALE", out.path("classification").asText());
      assertTrue(out.path("buyerPaid").isNull());
    }
  }

  @Test void refundsAreLineMarkersAndNeverInferredFromPaymentOrCancellation() {
    var r = row().put("status", "Cancelled").putNull("send_date");
    line(r).put("item_status", "Cancelled").put("refund_status", "closed");
    var cancelled = map(r);
    assertEquals("Cancelled", cancelled.path("status").asText());
    assertEquals("NONE", cancelled.path("refund").asText());
    assertTrue(cancelled.path("shipDate").isNull());
    r = row();
    line(r).put("refund_status", "waiting");
    assertEquals("WAITING", map(r).path("refund").asText());
    r.withArray("items").addObject().put("sku_id", "SKU-C").put("qty", 1)
        .put("item_status", "SentCancelled").put("refund_status", "success");
    var out = map(r);
    assertEquals("RETAIL", out.path("classification").asText());
    assertEquals("WAITING", line(out).path("refund").asText());
    assertEquals("SUCCESS", out.at("/items/1/refund").asText());
    assertEquals("SUCCESS", out.path("refund").asText());
    assertEquals(139, out.path("payAmount").asInt());
    line(r).put("refund_status", "unknown-code");
    assertEquals("UNKNOWN", map(r).path("refund").asText());
    assertEquals("REVIEW", map(r).path("classification").asText());
  }

  @Test void replacedLinesRemainIdentifiableAndDoNotStandInForAnActiveItem() {
    var r = row();
    line(r).put("item_status", "Replaced");
    assertEquals("REVIEW", map(r).path("classification").asText());
    r.withArray("items").addObject().put("sku_id", "SKU-C").put("qty", 1).put("refund_status", "none");
    var out = map(r);
    assertEquals("RETAIL", out.path("classification").asText());
    assertEquals("Replaced", line(out).path("status").asText());
    assertEquals(2, out.path("items").size());
  }

  @Test void invalidIdentityAndCheckpointStopThePageRatherThanSkippingIt() {
    for (var r : List.of(row().put("shop_id", 11), row().putNull("shop_id"), row().put("o_id", 0),
        row().put("o_id", 1.5), row().put("modified", "2026-02-31 09:00:00"), row().putNull("modified")))
      assertEquals(502, assertThrows(ApiException.class, () -> map(r)).status());
    var recovered = map(row().put("order_date", "2026-02-31 09:00:00").putNull("ts"));
    assertEquals(recovered.path("modified"), recovered.path("orderDate"));
    assertEquals(0, recovered.path("ts").asLong(-1));
    assertEquals("REVIEW", recovered.path("classification").asText());
  }

  @Test void lineTokensFromThePlatformAreNotOrderNumbers() {
    var r = row();
    r.putArray("__raw_so_ids__").add("opaque-per-line-1").add("opaque-per-line-2");
    line(r).put("raw_so_id","007101");
    assertEquals("RETAIL",map(r).path("classification").asText());
    assertEquals("REVIEW",map(r.put("is_merge",true)).path("classification").asText());
  }

  @Test void malformedAndAmbiguousOrdersRemainAvailableForReviewWithoutSilentRounding() {
    var invalid = row();
    line(invalid).put("qty", "-3");
    var split = row();
    line(split).put("raw_so_id", "another");
    var merged = row();
    merged.putArray("__raw_so_ids__").add("007101").add("another");
    for (var r : List.of(invalid, split, merged, row().put("merge_so_id", "another"),
        row().put("raw_so_id", "another"), row().put("is_split", true),
        row().put("is_merge", "1"), row().putNull("items"), row().putNull("so_id"),
        row().put("status", "Merged"), row().put("type", "其他"), row().put("buyer_paid_amount", "100.001"),
        row().put("pay_amount", "-20"), row().put("pay_amount", "1E+99"), row().putNull("buyer_paid_amount"))) {
      var out = map(r);
      assertEquals("REVIEW", out.path("classification").asText());
      assertFalse(out.path("reason").asText().isBlank());
    }
    var out = map(row().put("buyer_paid_amount", "100.001"));
    assertTrue(out.path("buyerPaid").isNull());
    assertEquals(139, out.path("payAmount").asInt());
  }
}
