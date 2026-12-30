package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SalesService {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final BigDecimal ZERO = new BigDecimal("0.00");
  private static final String TARGETS = "SELECT month_key,owner,amount,revision,updated_at,updated_by FROM sales_targets WHERE month_key=?";
  private static final String OWNERS = "SELECT COALESCE(p.display_name,u.name) AS owner FROM users u LEFT JOIN user_profiles p ON p.name=u.name ORDER BY owner";
  private final CrmRepository db;
  private final DashboardService dashboard;
  private final SalesTargetScopeService scopes;
  private final RetailReportService retailReports;
  @Value("${CRM_JST_ENV:sandbox}") private String environment = "sandbox";

  public SalesService(CrmRepository db, DashboardService dashboard, SalesTargetScopeService scopes, RetailReportService retailReports) {
    this.db = db;
    this.dashboard = dashboard;
    this.scopes = scopes;
    this.retailReports = retailReports;
  }

  private static YearMonth month(String value) {
    try {
      require(value != null && value.matches("[0-9]{4}-[0-9]{2}"), "请选择有效月份");
      var result = YearMonth.parse(value);
      require(result.getYear() >= 2000 && result.getYear() <= 9999, "请选择2000年至9999年的月份");
      return result;
    } catch (DateTimeParseException error) { throw new ApiException("请选择有效月份"); }
  }

  private static LocalDate date(String value) {
    if (value == null || value.isBlank()) return null;
    try { return OffsetDateTime.parse(value).atZoneSameInstant(SHANGHAI).toLocalDate(); }
    catch (DateTimeParseException ignored) { }
    try { return LocalDateTime.parse(value.replace(' ', 'T')).toLocalDate(); }
    catch (DateTimeParseException ignored) { }
    try { return LocalDate.parse(value); }
    catch (DateTimeParseException ignored) { return null; }
  }

  private static BigDecimal decimal(JsonNode node, int scale, boolean signed) {
    String raw = node.asText();
    if (raw.length() > 40 || !raw.matches((signed ? "-?" : "") + "[0-9]+(?:\\.[0-9]{1," + scale + "})?"))
      throw new IllegalArgumentException("无效数字");
    return new BigDecimal(raw);
  }

  private static String money(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String text(JsonNode node, String key) {
    String value = node.path(key).asText();
    return value.isBlank() ? null : value;
  }

  private record Snapshot(Set<String> hiddenIds, Map<String, JsonNode> orders, Map<String, JsonNode> customers,
                          Map<String, String> names, Map<String, JsonNode> products, Map<String, JsonNode> effective,
                          Map<String, JsonNode> shipments, Map<String, JsonNode> approvals) {}

  private static Map<String, JsonNode> index(JsonNode nodes) {
    var result = new LinkedHashMap<String, JsonNode>();
    for (var node : nodes) result.put(node.path("id").asText(), node);
    return result;
  }

  private Snapshot snapshot(Actor actor) {
    var state = db.reportState();
    var hiddenIds = TaxOrderAccess.hiddenIds(state, actor);
    if (actor.canViewOverseasTax() && !actor.canDeclareOverseasTax())
      for (var order : state.path("orders"))
        if (TaxOrderAccess.readOnlyTaxOrder(order, actor)) hiddenIds.remove(order.path("id").asText());
    var customers = index(state.path("customers"));
    var names = new HashMap<String, String>();
    var ambiguous = new HashSet<String>();
    for (var customer : customers.values()) {
      String name = customer.path("name").asText();
      if (names.put(name, customer.path("id").asText()) != null) ambiguous.add(name);
    }
    ambiguous.forEach(names::remove);
    var orders = index(state.path("orders"));
    orders.keySet().removeAll(hiddenIds);
    SalesReportAccess.limitCustomers(actor, orders.values(), customers, names);
    var effective = new HashMap<String, JsonNode>();
    var shipments = new HashMap<String, JsonNode>();
    for (var row : db.rows("SELECT order_id,payload FROM jst_shipments")) {
      var shipment = db.parse(row.get("payload").toString());
      if (environment.equals(shipment.path("environment").asText())) shipments.put(row.get("order_id").toString(), shipment);
      if (environment.equals(shipment.path("environment").asText()) && shipment.path("effectiveOrder").isObject()) {
        String id = row.get("order_id").toString();
        var view = (com.fasterxml.jackson.databind.node.ObjectNode) shipment.path("effectiveOrder").deepCopy();
        // An ERP credit tender releases fulfillment; only CRM receipts establish actual payment.
        if (shipment.path("creditFulfillment").asBoolean()) {
          var current = orders.get(id);
          if (current == null || !current.has("paid")) view.remove("paid");
          else view.set("paid", current.path("paid"));
        }
        effective.put(id, view);
      }
    }
    var approvals = new HashMap<String, JsonNode>();
    for (var row : db.rows("SELECT payload FROM feishu_order_approvals ORDER BY order_id")) {
      var approval = db.parse(row.get("payload").toString()); approvals.put(approval.path("orderId").asText(), approval);
    }
    return new Snapshot(hiddenIds, orders, customers, names, index(state.path("products")), effective, shipments, approvals);
  }

  private static String customerId(JsonNode record, Snapshot snapshot) {
    return SalesReportAccess.customerId(record, snapshot.names());
  }

  private static String customerName(JsonNode record, String id, Snapshot snapshot) {
    var customer = snapshot.customers().get(id);
    return customer == null ? record.path("customer").asText() : customer.path("name").asText();
  }

  private static Map<String, Object> options(Snapshot snapshot) {
    var owners = new TreeSet<String>();
    for (var order : snapshot.orders().values())
      if ((activeOrder(order) || CreditFulfillmentView.exception(order, snapshot.shipments().get(order.path("id").asText())))
          && !order.path("owner").asText().isBlank()) owners.add(order.path("owner").asText());
    return new LinkedHashMap<>(Map.of("owners", owners, "customers", snapshot.customers().values().stream()
        .map(c -> Map.of("id", c.path("id").asText(), "name", c.path("name").asText())).toList()));
  }

  private static boolean activeOrder(JsonNode order) {
    return !order.hasNonNull("deletedAt") && !"已取消".equals(order.path("status").asText());
  }

  private static void validate(int page, int pageSize, String q, String owner, String customerId) {
    require(page >= 1 && pageSize >= 1 && pageSize <= 100 && q.length() <= 200 && owner.length() <= 191 && customerId.length() <= 191,
        "分页或筛选参数无效");
  }

  private static boolean matches(String q, Object... fields) {
    if (q.isEmpty()) return true;
    for (var field : fields) if (field != null && field.toString().toLowerCase(Locale.ROOT).contains(q)) return true;
    return false;
  }

  private static Map<String, Object> page(List<Map<String, Object>> rows, int requested, int size) {
    int current = (int) Math.min(requested, Math.max(1L, (rows.size() + (long)size - 1) / size));
    int start = (current - 1) * size;
    var result = new LinkedHashMap<String, Object>();
    result.put("rows", new ArrayList<>(rows.subList(start, Math.min(start + size, rows.size()))));
    result.put("total", rows.size()); result.put("page", current); result.put("pageSize", size);
    return result;
  }

  private static BigDecimal unitCost(JsonNode line) {
    // Generic cost/scalar snapshots have no defined historical unit-cost semantics.
    // Only explicitly named unitCost fields may establish historical cost and profit.
    JsonNode value = line.path("costSnapshot").path("unitCost");
    if (value.isMissingNode() || value.isNull()) value = line.path("unitCost");
    if (value.isMissingNode() || value.isNull()) return null;
    try { return decimal(value, 2, false); }
    catch (IllegalArgumentException ignored) { return null; }
  }

  static LocalDate orderDate(JsonNode order, Set<String> warnings) {
    if (!"jushuitan-settlement".equals(order.path("source").asText())) return date(order.path("created").asText());
    var start = date(order.path("settlement").path("periodStart").asText());
    var end = date(order.path("settlement").path("periodEnd").asText());
    if (start == null || end == null || end.isBefore(start) || !YearMonth.from(start).equals(YearMonth.from(end))) {
      warnings.add("结算订单 " + OrderNumbers.display(order) + " 的期间无效或跨月，未推算所属日期。");
      return null;
    }
    return end;
  }

  @Transactional(readOnly = true)
  public Map<String, Object> items(int page, int pageSize, String q, String selectedMonth, String owner, String selectedCustomer, Actor actor) {
    validate(page, pageSize, q, owner, selectedCustomer);
    var report = itemReport(q, selectedMonth, owner, selectedCustomer, actor);
    var matched = report.rows();
    var warnings = report.warnings();
    var snapshot = report.snapshot();
    boolean showCosts = actor.permissions().contains("business.read");
    BigDecimal quantity = BigDecimal.ZERO, amount = ZERO, cost = ZERO, profit = ZERO;
    boolean completeCosts = true;
    int unpriced = 0;
    for (var row : matched) {
      quantity = quantity.add(new BigDecimal(row.get("qty").toString()));
      if (row.get("amount") == null) unpriced++;
      else amount = amount.add(new BigDecimal(row.get("amount").toString()));
      if (row.get("cost") == null) completeCosts = false;
      else { cost = cost.add(new BigDecimal(row.get("cost").toString())); profit = profit.add(new BigDecimal(row.get("profit").toString())); }
    }
    if (showCosts && !completeCosts && unpriced == 0) warnings.add("部分成交明细未记录成交时单位成本，成本与利润汇总暂不展示；不使用当前商品成本倒推历史利润。");
    var summary = new LinkedHashMap<String, Object>();
    summary.put("quantity", quantity.stripTrailingZeros().toPlainString());
    summary.put("amount", unpriced > 0 && unpriced == matched.size() ? null : money(amount));
    if (unpriced > 0) summary.put("unpricedCount", unpriced);
    if (showCosts) {
      summary.put("cost", completeCosts ? money(cost) : null);
      summary.put("profit", completeCosts ? money(profit) : null);
    }
    var result = page(matched, page, pageSize); result.put("summary", summary); result.put("options", options(snapshot)); result.put("warnings", new ArrayList<>(warnings));
    return result;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public byte[] exportItems(String q, String month, String owner, String customer, boolean costs, Actor actor) {
    validate(1, 100, q, owner, customer);
    var report = itemReport(q, month, owner, customer, actor);
    var snapshot = report.snapshot();
    return OrderWorkbook.items(report.rows(), snapshot.orders(), snapshot.shipments(),
        actor.canReadOrders(), costs && actor.permissions().contains("business.read"));
  }

  private record ItemReport(List<Map<String, Object>> rows, Snapshot snapshot, Set<String> warnings) {}

  private ItemReport itemReport(String q, String selectedMonth, String owner, String selectedCustomer, Actor actor) {
    boolean showCosts = actor.permissions().contains("business.read");
    if (!showCosts) actor.require("order.items.read");
    var period = selectedMonth.isEmpty() ? null : month(selectedMonth);
    String query = q.trim().toLowerCase(Locale.ROOT);
    var snapshot = snapshot(actor);
    var settlementItems = SettlementItems.load(db, environment, actor, snapshot.orders().values());
    var warnings = new LinkedHashSet<String>();
    var matched = new ArrayList<Map<String, Object>>();
    for (var order : snapshot.orders().values()) {
      var shipment = snapshot.shipments().get(order.path("id").asText());
      if ((!activeOrder(order) && !CreditFulfillmentView.exception(order, shipment)) || !"销售订单".equals(order.path("type").asText())) continue;
      String id = order.path("id").asText(), signer = order.path("owner").asText(), cid = customerId(order, snapshot);
      String orderNumber = OrderNumbers.display(order);
      if (!owner.isEmpty() && !owner.equals(signer) || !selectedCustomer.isEmpty() && !selectedCustomer.equals(cid)) continue;
      var day = orderDate(order, warnings);
      if (day == null) warnings.add("订单 " + orderNumber + " 缺少有效所属日期，未推算月份。");
      if (period != null && (day == null || !YearMonth.from(day).equals(period))) continue;
      var approval = snapshot.approvals().get(id);
      String fulfillmentWarning = CreditFulfillmentView.message(order, shipment, approval);
      if (!fulfillmentWarning.isEmpty()) warnings.add("订单 " + orderNumber + "：" + fulfillmentWarning);
      var effective = snapshot.effective().getOrDefault(id, order);
      var rows = productRows(order, shipment, effective, settlementItems.get(id), snapshot.products(), showCosts, warnings);
      int position = 0;
      for (var row : rows) {
        row.put("id", id + ":" + position++); row.put("orderId", id); row.put("customerId", cid);
        row.put("orderNumber", orderNumber);
        row.put("customer", customerName(order, cid, snapshot)); row.put("owner", signer);
        row.put("status", order.path("status").asText()); row.put("date", day == null ? null : day.toString());
        row.putAll(CreditFulfillmentView.fields(order, shipment, approval));
        if (matches(query, OrderNumbers.searchText(order), row.get("orderId"), row.get("orderNumber"), row.get("customer"), row.get("owner"), row.get("product"), row.get("productId"), row.get("code"), row.get("sku"), row.get("model"), row.get("barcode"), row.get("soId"), row.get("status"))) matched.add(row);
      }
    }
    matched.sort(Comparator.<Map<String, Object>, String>comparing(row -> Objects.toString(row.get("date"), "")).reversed()
        .thenComparing(row -> row.get("id").toString()));
    return new ItemReport(matched, snapshot, warnings);
  }

  // The paged report and both Excel views share ERP lines, freight exclusion and discount allocation.
  static List<Map<String, Object>> productRows(JsonNode order, JsonNode shipment, JsonNode effective, JsonNode linked,
                                               Map<String, JsonNode> products, boolean showCosts, Set<String> warnings) {
    String orderNumber = OrderNumbers.display(order);
    var lines = effective.has("items") ? effective.path("items") : order.path("items");
    boolean settlement = (!lines.isArray() || lines.isEmpty()) && linked != null;
    if (settlement) lines = linked;
    if (!lines.isArray() || lines.isEmpty()) {
      warnings.add("订单 " + orderNumber + " 未记录逐商品成交明细，未虚构商品数量及单价。");
      return List.of();
    }
    var rows = new ArrayList<Map<String, Object>>();
    BigDecimal sum = ZERO, total;
    try {
      total = settlement ? ZERO : decimal(effective.hasNonNull("total") ? effective.path("total") : order.path("total"), 2, false).setScale(2);
      for (var line : lines) {
        var qty = decimal(line.path("qty"), 6, false);
        if (qty.signum() <= 0) throw new IllegalArgumentException();
        var row = new LinkedHashMap<String, Object>();
        row.put("qty", qty.stripTrailingZeros().toPlainString());
        if (settlement) {
          row.put("source", "jushuitan-settlement");
          row.put("product", text(line, "name")); row.put("code", text(line, "sku"));
          row.put("soId", text(line, "soId")); row.put("shippedOn", text(line, "shippedOn"));
          row.put("price", null); row.put("amount", null);
          rows.add(row);
          continue;
        }
        var price = decimal(line.path("price"), LegacyHistoryViews.historical(order) ? 30 : 6, false);
        if (!LegacyHistoryViews.historical(order) && price.compareTo(new BigDecimal("999999999999.99")) > 0)
          throw new IllegalArgumentException();
        var lineAmount = qty.multiply(price).setScale(2, RoundingMode.HALF_UP);
        String productId = line.path("product").asText();
        if (productId.isBlank() && text(line, "name") == null && text(line, "sku") == null) throw new IllegalArgumentException();
        var product = products.get(productId);
        row.put("productId", productId);
        row.put("product", product == null ? Optional.ofNullable(text(line, "name")).orElse(productId.isBlank() ? text(line, "sku") : productId) : product.path("name").asText(productId));
        row.put("code", product == null ? null : text(product, "code"));
        row.put("model", product == null ? null : text(product, "model"));
        String sku = LegacyHistoryViews.historical(order) ? text(line, "sku") : null;
        if (sku == null && product != null) sku = text(product, "jstSku");
        if (sku == null) sku = text(line, "sku");
        if (sku != null) row.put("sku", sku);
        if (LegacyHistoryViews.historical(order)) {
          if (text(line, "name") != null) row.put("product", text(line, "name"));
          if (text(line, "model") != null) row.put("model", text(line, "model"));
          if (text(line, "sku") != null) row.put("code", text(line, "sku"));
          if (LegacyHistoryViews.reportingExcluded(order)) warnings.add("部分历史单据与现有订单可能重复，明细保留供核对，业绩看板暂不重复计入。");
        }
        row.put("barcode", text(line, "barcode") != null ? text(line, "barcode") : product == null ? null : text(product, "barcode"));
        row.put("listedOn", product == null ? null : text(product, "listedOn"));
        row.put("price", LegacyHistoryViews.historical(order) ? price.toPlainString()
            : price.setScale(Math.max(2, price.scale())).toPlainString());
        row.put("amount", lineAmount);
        if (showCosts) {
          var cost = unitCost(line);
          row.put("unitCost", money(cost)); row.put("cost", cost == null ? null : money(qty.multiply(cost)));
        }
        sum = sum.add(lineAmount); rows.add(row);
      }
      if (!settlement && "销售订单".equals(order.path("type").asText())) {
        // Exclude freight before allocating line rounding and order discounts.
        total = total.subtract(DashboardService.salesFreight(order, shipment));
        var difference = total.subtract(sum);
        if (difference.abs().compareTo(new BigDecimal(rows.size()).movePointLeft(2)) > 0)
          warnings.add("订单 " + orderNumber + " 的商品计算合计与执行总额存在差额，已从末行起分配，请核对折扣或费用。");
        // Apply rounding/discount residuals from the last line without ever creating negative line amounts.
        for (int index = rows.size() - 1; index >= 0 && difference.signum() != 0; index--) {
          var row = rows.get(index); var current = (BigDecimal) row.get("amount");
          var applied = difference.signum() > 0 ? difference : difference.max(current.negate());
          row.put("amount", current.add(applied)); difference = difference.subtract(applied);
        }
        if (difference.signum() != 0) throw new IllegalArgumentException();
      }
    } catch (IllegalArgumentException error) { warnings.add("订单 " + orderNumber + " 商品数量、单价或执行金额异常，暂未展开。"); return List.of(); }
    for (var row : rows) {
      var lineAmount = (BigDecimal) row.get("amount");
      row.put("amount", money(lineAmount));
      if (showCosts) row.put("profit", row.get("cost") == null ? null : money(lineAmount.subtract(new BigDecimal(row.get("cost").toString()))));
    }
    return rows;
  }

  @Transactional(readOnly = true)
  public Map<String, Object> receipts(int page, int pageSize, String q, String selectedMonth, String owner,
                                      String selectedCustomer, String method, Actor actor) {
    if (!actor.permissions().contains("business.read")) actor.require("payment.read");
    validate(page, pageSize, q, owner, selectedCustomer);
    return receiptReport(page, pageSize, q, selectedMonth, owner, selectedCustomer, method, true, actor);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> exportReceipts(String q, String selectedMonth, String owner,
                                           String selectedCustomer, String method, Actor actor) {
    if (!actor.permissions().contains("business.read")) actor.require("payment.read");
    validate(1, 100, q, owner, selectedCustomer);
    return receiptReport(1, 100, q, selectedMonth, owner, selectedCustomer, method, false, actor);
  }

  private Map<String, Object> receiptReport(int page, int pageSize, String q, String selectedMonth, String owner,
                                           String selectedCustomer, String method, boolean paginated, Actor actor) {
    require(method.length() <= 50, "收款方式筛选无效");
    var period = selectedMonth.isEmpty() ? null : month(selectedMonth);
    String query = q.trim().toLowerCase(Locale.ROOT);
    var snapshot = snapshot(actor);
    var settlementItems = SettlementItems.load(db, environment, actor, snapshot.orders().values());
    var warnings = new LinkedHashSet<String>();
    var matched = new ArrayList<Map<String, Object>>();
    var customerOptions = new LinkedHashMap<String, String>();
    if (actor.permissions().contains("business.read")) snapshot.customers().forEach((id, customer) -> customerOptions.put(id, customer.path("name").asText()));
    var receipts = LegacyHistoryViews.receipts(db);
    var access = new ReceiptVisibility(db, actor, snapshot.orders().keySet());
    receipts.removeIf(receipt -> !SalesReportAccess.receiptVisible(actor, receipt, snapshot.hiddenIds(), snapshot.orders()));
    for (var receipt : receipts) {
      String id = receipt.path("customerId").asText();
      if (!id.isBlank()) customerOptions.putIfAbsent(id, customerName(receipt, id, snapshot));
    }
    var legacyKeys = new HashMap<String, String>();
    var methods = new TreeSet<String>();
    var owners = new TreeSet<String>();
    BigDecimal totalAmount = ZERO, totalTax = ZERO;
    boolean allTaxKnown = true;
    var paidCustomers = new HashSet<String>();
    for (var receipt : receipts) {
      boolean historical = "legacy-feishu-crm".equals(receipt.path("legacySource").path("system").asText());
      boolean unresolvedAssociation = historical && receipt.path("customerAssociationUnresolved").asBoolean();
      String orderId = receipt.path("order").asText(), paymentMethod = receipt.path("method").asText();
      if (!paymentMethod.isBlank()) methods.add(paymentMethod);
      var origin = snapshot.orders().get(orderId);
      String orderNumber = origin == null ? receipt.path("orderNumber").asText(orderId) : OrderNumbers.display(origin);
      String signer = historical && !receipt.path("owner").asText().isBlank() ? receipt.path("owner").asText()
          : origin == null ? "" : origin.path("owner").asText();
      // Historical cash and write-offs remain visible even when their source order is inactive.
      if (!signer.isBlank()) owners.add(signer);
      String cid = unresolvedAssociation ? "" : receipt.path("customerId").asText();
      if (!unresolvedAssociation && cid.isBlank() && origin != null) cid = customerId(origin, snapshot);
      if (!unresolvedAssociation && cid.isBlank()) cid = snapshot.names().getOrDefault(receipt.path("customer").asText(), "");
      String customer = customerName(receipt, cid, snapshot);
      // The legacy-name key is a filter value only; it is never written as a real customer ID.
      String customerKey = cid;
      if (cid.isBlank()) {
        customerKey = legacyKeys.get(customer);
        if (customerKey == null) {
          int collision = 0;
          do {
            customerKey = "legacy-name:" + UUID.nameUUIDFromBytes((collision++ + ":" + customer).getBytes(StandardCharsets.UTF_8));
          } while (customerOptions.containsKey(customerKey));
          legacyKeys.put(customer, customerKey);
        }
      }
      if (!customer.isBlank() || !cid.isBlank()) customerOptions.putIfAbsent(customerKey, customer);
      if (!owner.isEmpty() && !owner.equals(signer) || !selectedCustomer.isEmpty() && !selectedCustomer.equals(customerKey)
          || !method.isEmpty() && !method.equals(paymentMethod)) continue;
      String receivedOn = text(receipt, "receivedOn");
      String time = receipt.path("time").asText();
      var groupedDate = date(receivedOn == null ? time : receivedOn);
      if (groupedDate == null) warnings.add("收款流水 " + receipt.path("id").asText() + " 的日期无效，未推算到账日期。");
      if (period != null && (groupedDate == null || !period.equals(YearMonth.from(groupedDate)))) continue;
      if (!matches(query, receipt.path("id").asText(), orderId, orderNumber, OrderNumbers.searchText(origin),
          receipt.path("orderNumber").asText(), customer, signer, receipt.path("operator").asText(), paymentMethod)) continue;
      BigDecimal amount;
      try { amount = decimal(receipt.path("amount"), historical ? 12 : 2, true); }
      catch (IllegalArgumentException error) { warnings.add("收款流水 " + receipt.path("id").asText() + " 金额异常，暂未计入。"); continue; }
      String status = "未关联订单";
      if (origin != null) {
        var effective = snapshot.effective().getOrDefault(orderId, origin);
        try {
          var orderTotal = decimal(effective.hasNonNull("total") ? effective.path("total") : origin.path("total"), 2, false);
          var paidNode = effective.hasNonNull("paid") ? effective.path("paid") : origin.path("paid");
          var paid = paidNode.isMissingNode() || paidNode.isNull() ? ZERO : decimal(paidNode, 2, false);
          status = orderTotal.signum() > 0 && paid.compareTo(orderTotal) >= 0 ? "已回款" : paid.signum() > 0 ? "部分回款" : "待回款";
        } catch (IllegalArgumentException error) {
          status = "待核对"; warnings.add("订单 " + orderNumber + " 的当前执行金额异常，回款状态待核对。");
        }
      }
      if (unresolvedAssociation) {
        status = "待核对";
        warnings.add("部分历史流水的客户名称与源订单不一致，保留原客户名称，未自动确定客户归属。");
      }
      BigDecimal tax = null;
      String taxRate = null;
      if (receipt.hasNonNull("tax")) try { tax = decimal(receipt.path("tax"), 2, true); }
      catch (IllegalArgumentException ignored) { warnings.add("部分流水已登记税额格式异常，请核对。"); }
      if (receipt.hasNonNull("taxRate")) {
        var rate = receipt.path("taxRate");
        if ((rate.isTextual() || rate.isNumber()) && rate.asText().length() <= 50) taxRate = rate.asText();
        else warnings.add("部分流水已登记税率格式异常，请核对。");
      }
      var row = new LinkedHashMap<String, Object>();
      row.put("id", receipt.path("id").asText()); row.put("orderId", orderId); row.put("customerId", cid);
      row.put("orderNumber", orderNumber);
      if (origin != null) {
        var shipment = snapshot.shipments().get(orderId); var approval = snapshot.approvals().get(orderId);
        row.putAll(CreditFulfillmentView.fields(origin, shipment, approval));
        String warning = CreditFulfillmentView.message(origin, shipment, approval);
        if (!warning.isEmpty()) warnings.add("订单 " + orderNumber + "：" + warning);
      }
      row.put("customer", customer); row.put("owner", signer); row.put("type", receipt.path("type").asText());
      row.put("amount", historical ? amount.toPlainString() : money(amount)); row.put("method", paymentMethod); row.put("receivedOn", receivedOn); row.put("time", time);
      if (historical) {
        row.put("legacySource", receipt.path("legacySource"));
        warnings.add("历史流水已包含在截至2026-12-09的期初余额中，仅展示原收款记录，不再次增加或扣减当前余额。");
      }
      row.put("operator", receipt.path("operator").asText());
      if (access.batchVisible(receipt)) {
        row.put("approvalId", text(receipt, "approvalId"));
        row.put("paymentLineNo", receipt.path("paymentLineNo").isIntegralNumber() ? receipt.path("paymentLineNo").asInt() : null);
        row.put("note", receipt.path("note").asText());
      }
      var products = BusinessService.receiptItems(receipt, origin, snapshot.products());
      if (products.path("items").isEmpty() && settlementItems.containsKey(orderId)) {
        products.set("items", settlementItems.get(orderId));
        products.put("itemsSource", "settlement");
      }
      row.put("recordedOrderNumber", text(products, "recordedOrderNumber"));
      row.put("items", products.path("items")); row.put("itemsSource", products.path("itemsSource").asText());
      var orderDay = origin == null ? null : orderDate(origin, warnings);
      row.put("orderDate", orderDay == null ? null : orderDay.toString()); row.put("status", status);
      row.put("taxRate", taxRate); row.put("tax", money(tax));
      row.put("dateBasis", receivedOn == null ? "time" : "receivedOn");
      matched.add(row); totalAmount = totalAmount.add(amount);
      if (tax == null) allTaxKnown = false; else totalTax = totalTax.add(tax);
      if (!customer.isBlank() || !cid.isBlank()) paidCustomers.add(customerKey);
      if (receivedOn == null) warnings.add("未登记实际到账日期的流水按登记日期（北京时间）归月。");
      if ("预收款核销".equals(paymentMethod)) warnings.add("预收款核销属于订单结算，不代表新增现金流入。");
    }
    matched.sort(Comparator.<Map<String, Object>, String>comparing(row -> Objects.toString(row.get("time"), "")).reversed()
        .thenComparing(row -> row.get("id").toString()));
    if (!allTaxKnown || matched.isEmpty()) warnings.add("税率与税额仅展示流水中实际登记的数据，缺失时不按固定税率推算。");
    var summary = new LinkedHashMap<String, Object>();
    summary.put("amount", money(totalAmount)); summary.put("tax", allTaxKnown && !matched.isEmpty() ? money(totalTax) : null);
    summary.put("customers", paidCustomers.size());
    var options = new LinkedHashMap<String, Object>(); options.put("owners", owners); options.put("methods", methods);
    options.put("customers", customerOptions.entrySet().stream().map(e -> Map.of("id", e.getKey(), "name", e.getValue())).toList());
    var result = paginated ? page(matched, page, pageSize) : new LinkedHashMap<String, Object>();
    if (!paginated) { result.put("rows", matched); result.put("total", matched.size()); }
    result.put("summary", summary); result.put("options", options); result.put("warnings", new ArrayList<>(warnings));
    return result;
  }

  private TreeSet<String> managedOwners(Actor actor, List<Map<String, Object>> targets, JsonNode state) {
    var owners = new TreeSet<String>();
    for (var order : state.path("orders"))
      if (TaxOrderAccess.visible(order, actor) && activeOrder(order) && !order.path("owner").asText().isBlank())
        owners.add(order.path("owner").asText());
    // Target administrators still need to maintain goals for people with no orders yet.
    for (var row : db.rows(OWNERS)) if (row.get("owner") != null && !row.get("owner").toString().isBlank()) owners.add(row.get("owner").toString());
    for (var row : db.rows("SELECT DISTINCT owner FROM sales_targets ORDER BY owner"))
      if (row.get("owner") != null && !row.get("owner").toString().isBlank()) owners.add(row.get("owner").toString());
    for (var target : targets)
      if (target.get("owner") != null && !target.get("owner").toString().isBlank()) owners.add(target.get("owner").toString());
    return owners;
  }

  private static Map<String, Object> target(String month, String owner, Map<String, Object> stored, boolean includeAudit) {
    var row = new LinkedHashMap<String, Object>();
    row.put("month", month); row.put("owner", owner);
    row.put("amount", stored == null || stored.get("amount") == null ? null : money(new BigDecimal(stored.get("amount").toString())));
    if (!includeAudit) return row;
    row.put("revision", stored == null ? 0L : ((Number) stored.get("revision")).longValue());
    row.put("updatedAt", stored == null ? null : stored.get("updated_at")); row.put("updatedBy", stored == null ? null : stored.get("updated_by"));
    return row;
  }

  private record RankedTarget(Map<String, Object> row, BigDecimal achieved, BigDecimal goal) {
    int compareCompletion(RankedTarget other) {
      if (goal == null || other.goal == null) return Boolean.compare(goal == null, other.goal == null);
      if (goal.signum() == 0 || other.goal.signum() == 0) return Integer.compare(other.goal.signum(), goal.signum());
      // Compare the exact ratios before rounding for display. Stable ties retain the roster's name order.
      return other.achieved.multiply(goal).compareTo(achieved.multiply(other.goal));
    }
  }

  @Transactional(readOnly = true)
  public Map<String, Object> targets(String selectedMonth, Actor actor) {
    actor.require("business.read");
    String key = month(selectedMonth).toString();
    var scope = scopes.snapshot();
    boolean departmentOnly = !actor.permissions().contains("dashboard.targets.manage");
    var roster = departmentOnly ? scope.rosterFor(actor) : Optional.<SalesTargetScopeService.DepartmentRoster>empty();
    var departments = departmentOnly
        ? roster.stream().map(team -> Map.of("id", team.id(), "name", team.name())).toList()
        : scope.selectableDepartments();
    var owners = new TreeSet<String>();
    var rows = new ArrayList<Map<String, Object>>();
    var result = new LinkedHashMap<String, Object>();
    result.put("month", key); result.put("rows", rows);
    result.put("options", Map.of("owners", owners, "departments", departments));
    var warnings = new LinkedHashSet<String>();
    result.put("warnings", warnings);
    if (departmentOnly) {
      result.put("departmentOnly", true);
      result.put("scope", Map.of("mode", "department", "departmentIds", departments.stream().map(d -> d.get("id")).toList()));
      if (roster.isEmpty()) {
        result.put("departmentStatus", actor.departmentId() == null || actor.departmentId().isBlank() ? "unassigned" : "excluded");
        return result;
      }
      owners.addAll(roster.get().owners());
      if (owners.isEmpty()) return result;
    } else {
      result.put("scope", scope.metadata());
    }
    var stored = db.rows(TARGETS, key);
    var state = db.reportState();
    if (!departmentOnly) owners.addAll(managedOwners(actor, stored, state));
    var configured = new HashMap<String, Map<String, Object>>();
    stored.forEach(row -> configured.put(row.get("owner").toString(), row));
    owners.removeIf(owner -> !scope.includes(owner));
    var actuals = dashboard.personnelPerformance(key, state, owners, warnings);
    var flagshipSales = owners.contains(RetailReportService.FLAGSHIP_SALES_OWNER)
        ? retailReports.flagshipSales(YearMonth.parse(key)) : ZERO;
    var ranked = new ArrayList<RankedTarget>(owners.size());
    for (String owner : owners) {
      var row = target(key, owner, configured.get(owner), !departmentOnly);
      row.putAll(scope.department(owner));
      var actual = actuals.getOrDefault(owner, new DashboardService.PersonnelActuals(ZERO, ZERO));
      var orderAmount = actual.goods(); var settledAmount = actual.paid();
      if (RetailReportService.FLAGSHIP_SALES_OWNER.equals(owner) && flagshipSales.signum() != 0) {
        orderAmount = orderAmount.add(flagshipSales);
        row.put("flagshipSales", money(flagshipSales));
      }
      var goal = row.get("amount") == null ? null : new BigDecimal(row.get("amount").toString());
      row.put("orderAmount", money(orderAmount)); row.put("settledAmount", money(settledAmount));
      row.put("remaining", goal == null ? null : money(goal.subtract(orderAmount).max(ZERO)));
      row.put("progress", goal == null || goal.signum() == 0 ? null : orderAmount.multiply(new BigDecimal("100")).divide(goal, 2, RoundingMode.HALF_UP));
      ranked.add(new RankedTarget(row, orderAmount, goal));
    }
    ranked.sort(RankedTarget::compareCompletion);
    ranked.forEach(target -> rows.add(target.row()));
    return result;
  }

  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> saveTarget(JsonNode body, Actor actor) {
    actor.require("dashboard.targets.manage");
    String key = month(body.path("month").asText()).toString(), owner = body.path("owner").asText();
    require(!owner.isBlank() && owner.length() <= 191, "请选择有效签单人");
    require(managedOwners(actor, db.rows(TARGETS, key), db.state(false)).contains(owner), "签单人不存在，请刷新后从已有签单人中选择");
    String raw = body.path("amount").asText();
    require(raw.matches("[0-9]{1,12}(?:\\.[0-9]{1,2})?"), "目标金额须为非负数，最多12位整数和两位小数");
    var amount = new BigDecimal(raw).setScale(2);
    var version = body.path("revision");
    require(version.isIntegralNumber() && version.canConvertToLong() && version.asLong() >= 0 && version.asLong() < Long.MAX_VALUE,
        "请提供有效目标版本，刷新后重试");
    long revision = version.asLong();
    var scope = scopes.snapshotForWrite();
    if (!scope.includes(owner)) throw new ApiException(409, "该人员不在当前目标统计范围，请联系管理员调整部门范围");
    db.jdbc().update("INSERT IGNORE INTO sales_targets(month_key,owner,amount,revision,updated_at,updated_by) VALUES(?,?,NULL,0,NULL,NULL)", key, owner);
    var locked = db.rows(TARGETS + " AND owner=? FOR UPDATE", key, owner);
    var before = target(key, owner, locked.isEmpty() ? null : locked.getFirst(), true);
    if (((Number) before.get("revision")).longValue() != revision) throw new ApiException(409, "销售业绩目标已被其他人更新，请刷新后重试");
    int changed = db.jdbc().update("UPDATE sales_targets SET amount=?,revision=revision+1,updated_at=?,updated_by=? WHERE month_key=? AND owner=? AND revision=?",
        amount, CrmRepository.now(), actor.name(), key, owner, revision);
    if (changed != 1) throw new ApiException(409, "销售业绩目标已被其他人更新，请刷新后重试");
    var saved = db.rows(TARGETS + " AND owner=?", key, owner);
    var after = target(key, owner, saved.getFirst(), true);
    var detail = db.object().put("type", "SALES_TARGET_CHANGED").put("month", key).put("owner", owner);
    detail.set("before", db.tree(before)); detail.set("after", db.tree(after));
    db.audit(actor.name(), "设置销售业绩目标 " + key + " / " + owner, detail);
    return after;
  }
}
