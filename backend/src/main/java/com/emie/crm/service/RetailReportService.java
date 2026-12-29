package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** One consistent local snapshot. No ERP requests and no mutation of B2B orders or receipts. */
@Service
public class RetailReportService {
  // The verified Toutiao flagship store. Retail customer display names are not shop identities.
  static final String FLAGSHIP_SHOP_ID = "18797425";
  static final String FLAGSHIP_SALES_OWNER = "熊海霞";

  private final CrmRepository db;
  private final String environment;

  public RetailReportService(CrmRepository db, @Value("${CRM_JST_ENV:sandbox}") String environment) {
    this.db = db;
    this.environment = environment;
  }

  enum Category { SALE, CANCELLED, REFUND, REVIEW, AFTERSALE, OTHER, ALL, UNMATCHED }
  enum View { overview, orders, products, buyers, customers }

  record Query(LocalDate start, LocalDate end, String shop, RetailMarket market, boolean shipped, View view,
               int page, int size, Category filter, String search, String sku, String customer) {
    static Query parse(Map<String,String> input) {
      try {
        var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var view = View.valueOf(input.getOrDefault("view","overview"));
        String shop = input.getOrDefault("shopId", "");
        String market = input.getOrDefault("market", "ALL");
        String customer = input.getOrDefault("customer", "").toUpperCase(Locale.ROOT);
        require(customer.isEmpty() || view == View.orders && !shop.isEmpty() && customer.matches("C-[0-9A-F]{16}"), "请选择有效的消费者档案");
        boolean history = view == View.customers || !customer.isEmpty();
        var end = history ? today : LocalDate.parse(input.getOrDefault("end", today.toString()));
        var start = history ? today : LocalDate.parse(input.getOrDefault("start", end.minusDays(29).toString()));
        require(start.getYear() >= 1000 && end.getYear() < 10000 && !end.isBefore(start)
            && end.isBefore(start.plusDays(93)), "请选择不超过 93 天的有效日期范围");
        String basis = input.getOrDefault("basis","order");
        require(Set.of("order","ship").contains(basis), "请选择下单或发货日期");
        int page = Integer.parseInt(input.getOrDefault("page","1"));
        int size = Integer.parseInt(input.getOrDefault("pageSize","20"));
        require(page > 0 && page <= 1000000 && size > 0 && size <= 100, "无效的零售订单分页");
        String search = input.getOrDefault("q","").strip();
        String sku = input.getOrDefault("sku","").strip();
        require(sku.length() <= 191, "SKU 过长");
        require(search.length() <= 512, "关键词过长");
        return new Query(start,end,shop,"ALL".equals(market) ? null : RetailMarket.valueOf(market),
            !history && "ship".equals(basis),view,page,size,
            customer.isEmpty() ? Category.valueOf(input.getOrDefault("filter","ALL")) : Category.SALE,
            search.toLowerCase(Locale.ROOT),sku,customer);
      } catch (DateTimeParseException | IllegalArgumentException e) {
        throw new ApiException("零售筛选条件无效");
      }
    }
    int offset() { return (page-1)*size; }
    boolean history() { return view == View.customers || !customer.isEmpty(); }
  }

  record Shop(String id, String name, String owner, RetailMarket market, Set<String> saleStatuses) {}

  @Transactional(readOnly = true)
  public ObjectNode report(Actor actor, Map<String,String> params) {
    actor.require("retail.read");
    var query = Query.parse(params);
    Map<String,Shop> shops = new LinkedHashMap<>();
    for (var row : db.rows("""
        SELECT shop_id,name,owner,site,market_mode,sale_statuses FROM retail_shops
        WHERE environment=? ORDER BY name,shop_id
        """, environment)) {
      String id = row.get("shop_id").toString();
      if (!actor.scope().allows(environment, id) || !query.shop.isEmpty() && !query.shop.equals(id)) continue;
      var market = RetailMarket.resolve(row.get("site").toString(), row.get("market_mode").toString());
      if (query.market != null && market != query.market) continue;
      shops.put(id, new Shop(id, row.get("name").toString(), row.get("owner").toString(), market,
          RetailShopService.saleStatuses(db.parse(Objects.toString(row.get("sale_statuses"), null)))));
    }
    if (!query.shop.isEmpty() && shops.isEmpty()) throw new ApiException(404, "店铺不可用");
    var report = new Report(query, shops);
    if (!shops.isEmpty()) {
      var skus = new HashSet<String>();
      for (var p : db.products()) {
        if ("jushuitan".equals(p.path("source").asText()) && environment.equals(p.path("jstEnvironment").asText())
            && p.path("enabled").asBoolean() && !p.path("historicalOnly").asBoolean())
          skus.add(p.path("jstSku").asText());
      }
      skus.remove("");
      forEachOrder(query, shops.keySet(), (shop, order, duplicate) ->
          report.accept(shops.get(shop), order, duplicate, skus));
    }
    return report.result();
  }

  BigDecimal flagshipSales(YearMonth month) {
    var rows = db.rows("SELECT sale_statuses FROM retail_shops WHERE environment=? AND shop_id=?", environment, FLAGSHIP_SHOP_ID);
    if (rows.isEmpty()) return BigDecimal.ZERO;
    var statuses = RetailShopService.saleStatuses(db.parse(Objects.toString(rows.getFirst().get("sale_statuses"), null)));
    var query = Query.parse(Map.of("start", month.atDay(1).toString(), "end", month.atEndOfMonth().toString()));
    var totals = new Totals();
    forEachOrder(query, Set.of(FLAGSHIP_SHOP_ID), (shop, order, duplicate) -> {
      if ("CNY".equals(order.path("currency").asText())
          && category(order, duplicate, statuses.contains(order.path("status").asText())) == Category.SALE)
        totals.addMoney(order);
    });
    var cny = totals.amounts.get("CNY");
    return cny == null ? BigDecimal.ZERO : cny.paid.setScale(2, RoundingMode.HALF_UP);
  }

  @FunctionalInterface
  private interface RetailOrderConsumer {
    void accept(String shop, ObjectNode order, boolean duplicate);
  }

  private void forEachOrder(Query query, Set<String> shopIds, RetailOrderConsumer consumer) {
    var linked = new BusinessLinks();
    // Re-evaluate later manual associations, settlement backfills and repeated online numbers on every read.
    // A replacement can legitimately carry the original online number and does not suppress the original sale.
    String date = query.shipped ? "ship_date" : "order_date";
    String sql = """
        SELECT r.shop_id, r.o_id, r.so_id, r.payload,
          EXISTS(SELECT 1 FROM retail_orders d WHERE d.environment=r.environment
            AND d.shop_id=r.shop_id AND d.so_id=r.so_id AND d.o_id<>r.o_id
            AND d.payload->>'$.classification'<>'AFTERSALE') AS duplicate_sale
        FROM retail_orders r
        WHERE r.environment=? AND r.shop_id IN (%s)
          AND r.payload->>'$.classification'<>'BUSINESS'
          AND NOT EXISTS (SELECT 1 FROM jst_document_sales b WHERE b.environment=r.environment AND b.o_id=r.o_id)
          AND NOT EXISTS (SELECT 1 FROM jst_document_sales b WHERE b.environment=r.environment
            AND b.shop_id=r.shop_id AND b.so_id=r.so_id AND r.so_id<>'')
        """.formatted(String.join(",", Collections.nCopies(shopIds.size(),"?")));
    if (!query.history()) sql += " AND r." + date + " BETWEEN ? AND ?";
    if (!query.customer.isEmpty()) sql += " AND LEFT(r.payload->>'$.buyerKey',16)=?";
    if (query.view == View.orders) sql += " ORDER BY r." + date + " DESC, r.payload->>'$."
        + (query.shipped ? "shipDate" : "orderDate") + "' DESC, r.shop_id, r.o_id DESC";
    final String statement = sql;
    // Connector/J streams the result so an entire quarter of order JSON never occupies the JVM heap.
    db.jdbc().query(connection -> {
      var ps = connection.prepareStatement(statement);
      ps.setFetchSize(Integer.MIN_VALUE);
      ps.setString(1, environment);
      int i = 2;
      for (String id : shopIds) ps.setString(i++, id);
      if (!query.history()) {
        ps.setString(i++, query.start.toString());
        ps.setString(i++, query.end.toString());
      }
      if (!query.customer.isEmpty()) ps.setString(i, query.customer.substring(2).toLowerCase(Locale.ROOT));
      return ps;
    }, (RowCallbackHandler) rs -> {
      String shop = rs.getString("shop_id");
      if (linked.contains(shop,rs.getString("o_id"),rs.getString("so_id"))) return;
      consumer.accept(shop, (ObjectNode) db.parse(rs.getString("payload")), rs.getBoolean("duplicate_sale"));
    });
  }

  private final class BusinessLinks {
    private final Set<String> internal = new HashSet<>(), online = new HashSet<>();
    BusinessLinks() {
      for (var row : db.rows("""
          SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.request.shop_id')) AS shop,
            JSON_UNQUOTE(JSON_EXTRACT(payload,'$.oId')) AS oid, JSON_UNQUOTE(JSON_EXTRACT(payload,'$.soId')) AS so,
            JSON_EXTRACT(payload,'$.amendment.oldOId','$.amendments[*].oldOId') AS old_ids,
            JSON_EXTRACT(payload,'$.amendment.oldSoId','$.amendments[*].oldSoId') AS old_numbers
          FROM jst_shipments WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.environment'))=?
          """,environment)) {
        String shop = Objects.toString(row.get("shop"),"");
        add(internal, "", Objects.toString(row.get("oid"),""));
        add(online, shop + ":", Objects.toString(row.get("so"),""));
        for (var value : db.parse(Objects.toString(row.get("old_ids"),null))) add(internal,"",value.asText(""));
        for (var value : db.parse(Objects.toString(row.get("old_numbers"),null))) add(online,shop+":",value.asText(""));
      }
    }
    private void add(Set<String> set, String prefix, String value) {
      if (!value.isBlank() && !"null".equals(value)) set.add(prefix+value);
    }
    boolean contains(String shop, String oid, String so) {
      return internal.contains(oid) || online.contains(shop+":"+so);
    }
  }

  private static Category category(ObjectNode order, boolean duplicate, boolean saleStatus) {
    String kind = order.path("classification").asText();
    if ("AFTERSALE".equals(kind)) return Category.AFTERSALE;
    if (!"RETAIL".equals(kind)) return Category.REVIEW;
    if ("Cancelled".equals(order.path("status").asText())) return Category.CANCELLED;
    if (duplicate) {
      order.put("reason","店内平台单号重复，请核对拆合单");
      return Category.REVIEW;
    }
    if ("UNKNOWN".equals(order.path("refund").asText())) return Category.REVIEW;
    if (!"NONE".equals(order.path("refund").asText())) return Category.REFUND;
    if (saleStatus && !order.path("buyerPaid").isNumber()) {
      order.put("reason", "买家实付待核对");
      return Category.REVIEW;
    }
    return saleStatus ? Category.SALE : Category.OTHER;
  }

  private static final class Amount {
    BigDecimal paid = BigDecimal.ZERO;
    BigDecimal due = BigDecimal.ZERO;
    void accept(JsonNode order) {
      if (paid != null) paid = order.path("buyerPaid").isNumber() ? paid.add(order.path("buyerPaid").decimalValue()) : null;
      if (due != null) due = order.path("payAmount").isNumber() ? due.add(order.path("payAmount").decimalValue()) : null;
    }
  }

  private static class Totals {
    final Map<String,Amount> amounts = new TreeMap<>();
    void addMoney(JsonNode order) {
      amounts.computeIfAbsent(order.path("currency").asText(), k -> new Amount()).accept(order);
    }
    ObjectNode money(ObjectNode target) {
      var rows = target.putArray("amounts");
      amounts.forEach((currency,amount) -> rows.addObject().put("currency",currency)
          .put("buyerPaid",amount.paid).put("payAmount",amount.due));
      return target;
    }
  }

  private static final class Stats extends Totals {
    final EnumMap<Category,Integer> counts = new EnumMap<>(Category.class);
    final EnumMap<RetailMarket,Integer> buyersByMarket = new EnumMap<>(RetailMarket.class);
    final Set<String> buyers = new HashSet<>(), repeat = new HashSet<>(), unmatched = new HashSet<>();
    int pending, anonymous, missingPaid, total;
    void accept(ObjectNode order, Category category, String key, boolean saleStatus, RetailMarket market) {
      total++;
      counts.merge(category,1,Integer::sum);
      if (category == Category.REFUND) {
        for (var item : order.path("items")) {
          if ("WAITING".equals(item.path("refund").asText())) {
            pending++;
            break;
          }
        }
      }
      if (!order.path("buyerPaid").isNumber() && saleStatus
          && category!=Category.AFTERSALE) missingPaid++;
      for (var item : order.path("items")) if (!item.path("matched").asBoolean() && !item.path("sku").asText().isBlank())
        unmatched.add(item.path("sku").asText());
      if (category != Category.SALE) return;
      addMoney(order);
      if (key.isEmpty()) anonymous++;
      else if (buyers.add(key)) buyersByMarket.merge(market,1,Integer::sum);
      else repeat.add(key);
    }
    ObjectNode render(ObjectNode target) {
      return money(target).put("total",total).put("sales",counts.getOrDefault(Category.SALE,0))
          .put("cancelled",counts.getOrDefault(Category.CANCELLED,0)).put("review",counts.getOrDefault(Category.REVIEW,0))
          .put("refunds",counts.getOrDefault(Category.REFUND,0)).put("pendingRefunds",pending)
          .put("afterSales",counts.getOrDefault(Category.AFTERSALE,0)).put("other",counts.getOrDefault(Category.OTHER,0))
          .put("buyers",buyers.size()).put("repeatBuyers",repeat.size()).put("anonymous",anonymous)
          .put("unmatchedSkus",unmatched.size()).put("missingPaid",missingPaid);
    }
  }

  private static final class Consumer extends Totals {
    final Shop shop;
    final String code;
    String first = "", latest = "";
    String buyerAccount = "", accountOrderDate = "";
    int orders;
    Consumer(Shop shop, String code) { this.shop = shop; this.code = code; }
    void accept(ObjectNode order) {
      orders++;
      addMoney(order);
      String date = order.path("orderDate").asText();
      String account = order.path("buyerAccount").asText("");
      if (!account.isBlank() && (date.compareTo(accountOrderDate)>0 || date.equals(accountOrderDate) && account.compareTo(buyerAccount)>0)) {
        buyerAccount=account;
        accountOrderDate=date;
      }
      if (first.isEmpty() || date.compareTo(first)<0) first=date;
      if (date.compareTo(latest)>0) latest=date;
    }
  }

  private static final class Product {
    final String sku;
    final boolean matched;
    String name = "";
    BigDecimal qty = BigDecimal.ZERO;
    int orders;
    Product(String sku, boolean matched) { this.sku = sku; this.matched = matched; }
  }

  private class Report {
    final Query query;
    final Map<String,Shop> shops;
    final Stats summary = new Stats();
    final Map<String,Stats> byShop = new LinkedHashMap<>();
    final Map<String,Integer> trend = new TreeMap<>();
    final Map<String,Consumer> consumers = new HashMap<>();
    final Map<String,Product> products = new HashMap<>();
    final ObjectNode result = db.object();
    final com.fasterxml.jackson.databind.node.ArrayNode rows = result.putArray("rows");
    int matched;

    Report(Query query, Map<String,Shop> shops) {
      this.query = query;
      this.shops = shops;
      if (query.view == View.overview) {
        shops.keySet().forEach(id -> byShop.put(id, new Stats()));
        query.start.datesUntil(query.end.plusDays(1)).forEach(day -> trend.put(day.toString(), 0));
      }
    }

    void accept(Shop shop, ObjectNode order, boolean duplicate, Set<String> skus) {
      boolean saleStatus = shop.saleStatuses.contains(order.path("status").asText());
      var category = category(order, duplicate, saleStatus);
      String key = order.path("buyerKey").asText("");
      String code = key.isEmpty() ? "" : "C-" + key.substring(0,Math.min(16,key.length())).toUpperCase(Locale.ROOT);
      if (!query.customer.isEmpty() && !query.customer.equals(code)) return;
      String customerKey = key.isEmpty() ? "" : shop.id + ":" + key;
      order.remove("buyerKey");
      for (var item : order.path("items")) ((ObjectNode)item).put("matched", skus.contains(item.path("sku").asText()));
      summary.accept(order,category,customerKey,saleStatus,shop.market);
      switch (query.view) {
        case overview -> {
          byShop.get(shop.id).accept(order,category,customerKey,saleStatus,shop.market);
          if (category == Category.SALE)
            trend.computeIfPresent(order.path(query.shipped?"shipDate":"orderDate").asText().substring(0,10), (day,n) -> n+1);
        }
        case orders -> {
          if (query.filter==Category.UNMATCHED) {
            boolean missing = false;
            for (var item : order.path("items")) {
              if (!item.path("matched").asBoolean() && !item.path("sku").asText().isBlank()) missing = true;
            }
            if (!missing) return;
          } else if (query.filter!=Category.ALL && query.filter!=category) return;
          if (!matches(order, code)) return;
          if (matched++ >= query.offset() && rows.size()<query.size) {
            order.remove("ts");
            rows.add(order.put("category",category.name()).put("shopId",shop.id).put("market",shop.market.name())
                .put("shopName",shop.name).put("buyerCode",code).put("saleStatusMatched",saleStatus));
          }
        }
        case buyers, customers -> {
          if (category==Category.SALE && !key.isBlank())
            consumers.computeIfAbsent(customerKey, k -> new Consumer(shop,code)).accept(order);
        }
        case products -> {
          if (category!=Category.SALE) return;
          var seen = new HashSet<String>();
          for (var item : order.path("items")) {
            if (!soldItem(item)) continue;
            String sku = item.path("sku").asText();
            var p = products.computeIfAbsent(sku, k -> new Product(sku,skus.contains(sku)));
            if (seen.add(sku)) p.orders++;
            String name = item.path("name").asText();
            if (p.name.isBlank() || name.compareTo(p.name)<0 && !name.isBlank()) p.name = name;
            p.qty = p.qty.add(item.path("qty").decimalValue());
          }
        }
      }
    }

    boolean soldItem(JsonNode item) {
      return !Set.of("Cancelled","Replaced","Delete","SentCancelled").contains(item.path("status").asText());
    }

    boolean matches(JsonNode order, String code) {
      if (!query.sku.isEmpty()) {
        boolean found = false;
        for (var item : order.path("items"))
          if (soldItem(item) && query.sku.equals(item.path("sku").asText())) found = true;
        if (!found) return false;
      }
      if (query.search.isEmpty()) return true;
      if (contains(order.path("oId").asText()) || contains(order.path("soId").asText()) || contains(code)
          || contains(order.path("buyerAccount").asText(""))) return true;
      for (var item : order.path("items")) if (contains(item.path("sku").asText())) return true;
      return false;
    }

    boolean contains(String value) { return value.toLowerCase(Locale.ROOT).contains(query.search); }

    ObjectNode result() {
      var totals = summary.render(db.object());
      totals.set("buyersByMarket",db.tree(summary.buyersByMarket));
      result.set("summary",totals);
      var days = result.putArray("trend");
      trend.forEach((day,n) -> days.addObject().put("date",day).put("sales",n));
      var breakdown = result.putArray("byShop");
      byShop.forEach((id,stats) -> {
        var shop = shops.get(id);
        stats.render(breakdown.addObject().put("shopId",id).put("shopName",shop.name).put("owner",shop.owner)
            .put("market",shop.market.name()));
      });
      if (query.view==View.products) {
        matched=products.size();
        products.values().stream().sorted(Comparator.comparing((Product p) -> p.qty).reversed().thenComparing(p -> p.sku))
            .skip(query.offset()).limit(query.size).forEach(p -> rows.addObject().put("sku",p.sku)
                .put("name",p.name).put("matched",p.matched).put("qty",p.qty).put("orders",p.orders));
      } else if (query.view==View.buyers || query.view==View.customers) {
        var profiles = consumers.values().stream()
            .filter(c -> query.view != View.customers || contains(c.code) || contains(c.buyerAccount)).toList();
        matched=profiles.size();
        profiles.stream().sorted(Comparator.comparingInt((Consumer c) -> c.orders).reversed()
            .thenComparing(c -> c.latest,Comparator.reverseOrder()).thenComparing(c -> c.shop.id).thenComparing(c -> c.code))
            .skip(query.offset()).limit(query.size).forEach(c -> c.money(rows.addObject().put("shopId",c.shop.id)
                .put("shopName",c.shop.name).put("market",c.shop.market.name())
                .put("buyerCode",c.code).put("buyerAccount",c.buyerAccount).put("orders",c.orders)
                .put("firstOrderDate",c.first).put("lastOrderDate",c.latest)));
      }
      return result.put("total",matched).put("page",query.page).put("pageSize",query.size);
    }
  }
}
