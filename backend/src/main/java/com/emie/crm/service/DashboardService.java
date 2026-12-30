package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import static com.emie.crm.service.SalesReportAccess.customerId;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Predicate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Read-only business aggregation; the dashboard never rewrites orders or cash ledgers. */
@Service
public class DashboardService {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final BigDecimal ZERO = new BigDecimal("0.00");
  private static final String TARGET_SELECT =
      "SELECT month_key,amount,revision,updated_at,updated_by FROM dashboard_targets WHERE month_key=?";
  private static final String PERSONNEL_TARGET_SELECT =
      "SELECT month_key,owner,amount FROM sales_targets WHERE month_key=?";
  private final CrmRepository db;
  private final SalesTargetScopeService scopes;
  private final RetailReportService retailReports;
  @Value("${CRM_JST_ENV:sandbox}") private String environment = "sandbox";

  public DashboardService(CrmRepository db, SalesTargetScopeService scopes, RetailReportService retailReports) {
    this.db = db;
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

  private static BigDecimal amount(JsonNode node) {
    if (node.isMissingNode() || node.isNull()) return ZERO;
    String value = node.asText();
    if (value.length() > 40 || !value.matches("-?[0-9]+(?:\\.[0-9]{1,2})?"))
      throw new IllegalArgumentException("Invalid stored amount");
    return new BigDecimal(value).setScale(2, RoundingMode.UNNECESSARY);
  }

  // The order carries the initial charge. A verified change replaces it, including a waiver.
  static BigDecimal salesFreight(JsonNode order, JsonNode shipment) {
    if (BusinessService.isTaxDeclaration(order) || JushuitanDocumentService.isSettlement(order)) return ZERO;
    try { return BusinessService.freight(ApprovedCreditExecution.effective(shipment, order)); }
    catch (ApiException invalid) { throw new IllegalArgumentException(invalid); }
  }

  // JSON decimal strings preserve cents even when a report sum exceeds JavaScript's safe integer range.
  private static String decimalText(Object value) {
    if (value == null) return null;
    var decimal = value instanceof BigDecimal number ? number : new BigDecimal(value.toString());
    return decimal.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
  }

  private static String customerName(JsonNode record, String id, Map<String, JsonNode> customers) {
    var customer = customers.get(id);
    return customer == null ? record.path("customer").asText() : customer.path("name").asText();
  }

  private static void identity(Set<String> keys, String env, String shop, String oid, String soid) {
    if (!oid.isBlank() && !oid.equals("0")) keys.add(env + ":o:" + oid);
    if (!shop.isBlank() && !soid.isBlank()) keys.add(env + ":s:" + shop + ":" + soid);
  }

  // Only the dashboard may omit a verified cancellation. The ERP link and audit history stay intact.
  private static String cancellationReminder(JsonNode order, JsonNode shipment, Set<String> receiptOrders) {
    var deliveries = shipment.path("shipments");
    var outbounds = shipment.path("lastExternalObservation").path("outbounds");
    if (!deliveries.isEmpty() || !outbounds.isEmpty()) return "已取消，仍有出库记录";
    for (var event : shipment.path("externalTimeline"))
      if (!event.path("observation").path("outbounds").isEmpty()) return "已取消，仍有出库记录";
    if (!"Cancelled".equals(shipment.path("nativeStatus").asText()) || !shipment.path("externalReadVerified").asBoolean()
        || shipment.hasNonNull("syncError") || !deliveries.isArray() || !outbounds.isArray())
      return "取消状态待核实";
    if (receiptOrders.contains(order.path("id").asText())) return "已取消，收款需核对";
    try {
      if (order.hasNonNull("paid") && amount(order.path("paid")).signum() == 0) return "";
    } catch (IllegalArgumentException ignored) {
      // An unreadable paid amount is not evidence of zero receipts.
    }
    return "已取消，收款需核对";
  }

  private record OrderSources(Map<String, JsonNode> shipments, Map<String, Set<String>> identities) {}

  private OrderSources orderSources() {
    var shipments = new HashMap<String, JsonNode>();
    var identities = new HashMap<String, Set<String>>();
    for (var row : db.rows("SELECT order_id,payload FROM jst_shipments")) {
      String id = row.get("order_id").toString();
      var shipment = db.parse(row.get("payload").toString());
      String env = shipment.path("environment").asText();
      if (env.equals(environment)) shipments.put(id, shipment);
      var keys = identities.computeIfAbsent(id, ignored -> new HashSet<>());
      String shop = shipment.path("request").path("shop_id").asText();
      identity(keys, env, shop, shipment.path("oId").asText(), shipment.path("soId").asText());
      for (var amendment : shipment.path("amendments"))
        identity(keys, env, shop, amendment.path("oldOId").asText(), amendment.path("oldSoId").asText());
      var amendment = shipment.path("amendment");
      identity(keys, env, shop, amendment.path("oldOId").asText(), amendment.path("oldSoId").asText());
    }
    for (var row : db.rows("SELECT environment,order_id,shop_id,o_id,so_id FROM jst_document_sales")) {
      var keys = identities.computeIfAbsent(row.get("order_id").toString(), ignored -> new HashSet<>());
      identity(keys, Objects.toString(row.get("environment"), ""), Objects.toString(row.get("shop_id"), ""),
          Objects.toString(row.get("o_id"), ""), Objects.toString(row.get("so_id"), ""));
    }
    return new OrderSources(shipments, identities);
  }

  static boolean reportableSale(JsonNode order) {
    return "销售订单".equals(order.path("type").asText()) && !order.hasNonNull("deletedAt")
        && !BusinessService.isTaxDeclaration(order) && LegacyHistoryViews.reportable(order);
  }

  private static List<JsonNode> candidates(Iterable<JsonNode> orders, OrderSources sources,
                                            Set<String> filteredOrderIds, Set<String> warnings) {
    // Ordinary orders win defensive duplicate checks before settlement totals are considered.
    var candidates = java.util.stream.StreamSupport.stream(orders.spliterator(), false)
        .filter(DashboardService::reportableSale)
        .sorted(Comparator.<JsonNode, Boolean>comparing(o -> "jushuitan-settlement".equals(o.path("source").asText()))
            .thenComparing(o -> o.path("id").asText())).toList();
    var usedIdentities = new HashSet<String>();
    var included = new ArrayList<JsonNode>();
    for (var order : candidates) {
      String id = order.path("id").asText();
      var keys = sources.identities().getOrDefault(id, Set.of());
      if (keys.stream().anyMatch(usedIdentities::contains)) {
        if (warnings != null && !filteredOrderIds.contains(id)) warnings.add("存在重复关联的聚水潭销售单，已排除订单 " + OrderNumbers.display(order) + "，请核对关联；未按比例分摊补录总额。");
      } else {
        usedIdentities.addAll(keys);
        included.add(order);
      }
    }
    return included;
  }

  private record Sale(LocalDate date, boolean settlement, BigDecimal total, BigDecimal paid, BigDecimal freight) {}

  private static Sale sale(JsonNode order, JsonNode shipment, YearMonth period, Set<String> warnings) {
    String orderNumber = OrderNumbers.display(order);
    boolean settlement = "jushuitan-settlement".equals(order.path("source").asText());
    LocalDate businessDate;
    if (settlement) {
      var start = date(order.path("settlement").path("periodStart").asText());
      var end = date(order.path("settlement").path("periodEnd").asText());
      if (start == null || end == null || end.isBefore(start)) {
        if (warnings != null) warnings.add("结算订单 " + orderNumber + " 的所属期间无效，暂未计入。");
        return null;
      }
      if (!YearMonth.from(start).equals(YearMonth.from(end))) {
        if (warnings != null && !start.isAfter(period.atEndOfMonth()) && !end.isBefore(period.atDay(1)))
          warnings.add("跨月结算订单 " + orderNumber + " 暂未计入，请拆分或核对所属月份；系统不平均分摊金额。");
        return null;
      }
      businessDate = end;
    } else businessDate = date(order.path("created").asText());
    if (businessDate == null) {
      if (warnings != null) warnings.add("订单 " + orderNumber + " 缺少有效创建日期，暂未计入。");
      return null;
    }
    if (!YearMonth.from(businessDate).equals(period)) return null;
    var effective = shipment == null ? order : shipment.path("effectiveOrder");
    BigDecimal total, paid, freight;
    try {
      var totalNode = effective.hasNonNull("total") ? effective.path("total") : order.path("total");
      if (totalNode.isMissingNode() || totalNode.isNull()) throw new IllegalArgumentException();
      total = amount(totalNode);
      freight = salesFreight(order, shipment);
      paid = amount(shipment != null && shipment.path("creditFulfillment").asBoolean() ? order.path("paid")
          : effective.hasNonNull("paid") ? effective.path("paid") : order.path("paid"));
      if (total.signum() < 0 || paid.signum() < 0) throw new IllegalArgumentException();
    } catch (IllegalArgumentException error) {
      if (warnings != null) warnings.add("订单 " + orderNumber + " 的金额异常，暂未计入。");
      return null;
    }
    return new Sale(businessDate, settlement, total, paid, freight);
  }

  // A restricted or filtered report cannot supply company-wide amounts. Reuse
  // the same order rules, but never carry details or warnings across scopes.
  private static Map<String, BigDecimal> companyGoods(JsonNode state, OrderSources sources, YearMonth period) {
    var amounts = new HashMap<String, BigDecimal>();
    for (var order : candidates(state.path("orders"), sources, Set.of(), null)) {
      var sale = sale(order, sources.shipments().get(order.path("id").asText()), period, null);
      if (sale != null) amounts.merge(order.path("owner").asText(), sale.total().subtract(sale.freight()), BigDecimal::add);
    }
    return amounts;
  }

  private static final List<String> DIVISIONS = List.of("国内事业部", "海外事业部");

  private Map<String, SalesTargetScopeService.DepartmentRoster> divisionTeams(SalesTargetScopeService.Snapshot scope) {
    var teams = new HashMap<String, SalesTargetScopeService.DepartmentRoster>();
    var active = db.rows("SELECT id,name FROM departments WHERE status='启用' AND name IN (?,?)",
        DIVISIONS.get(0), DIVISIONS.get(1));
    for (var name : DIVISIONS) {
      var matches = active.stream().filter(row -> name.equals(row.get("name"))).toList();
      if (matches.size() == 1) scope.rosterFor(matches.getFirst().get("id").toString())
          .ifPresent(team -> teams.put(name, team));
    }
    return teams;
  }

  private List<Map<String, Object>> divisionTotals(
      Map<String, SalesTargetScopeService.DepartmentRoster> teams, List<Map<String, Object>> targets,
      Map<String, BigDecimal> goods, LegacyTargetPerformance.Month archive, YearMonth period) {
    var result = new ArrayList<Map<String, Object>>();
    for (var name : DIVISIONS) {
      var row = new LinkedHashMap<String, Object>();
      result.add(row);
      row.put("department", name);
      var team = teams.get(name);
      if (team == null) {
        row.put("performanceBasis", "unavailable");
        continue;
      }
      var members = Set.copyOf(team.owners());
      var goal = new PersonnelTotal();
      for (var target : targets) {
        var signer = Objects.toString(target.get("owner"), "");
        if (members.contains(signer) && target.get("amount") != null)
          goal.add(signer, new BigDecimal(target.get("amount").toString()));
      }
      // Without a monthly target the team can still see its actual sales.
      var eligible = goal.count() == 0 ? members : goal.owners;
      var amount = eligible.stream().map(owner -> goods.getOrDefault(owner, ZERO)).reduce(ZERO, BigDecimal::add);
      if (archive.cutoff() == null && eligible.contains(RetailReportService.FLAGSHIP_SALES_OWNER))
        amount = amount.add(retailReports.flagshipSales(period));
      var performance = archive.resolve(eligible::contains, amount);
      row.put("amount", goal.count() == 0 ? null : decimalText(goal.amount));
      row.put("achievedAmount", decimalText(performance.achievedAmount()));
      row.put("performanceBasis", performance.performanceBasis());
      row.put("historicalAsOf", performance.historicalAsOf());
    }
    return result;
  }

  @Transactional(readOnly = true)
  public Map<String, Object> divisions(String selectedMonth, Actor actor) {
    if ("待授权".equals(actor.role())) throw new ApiException(403, "请先联系管理员授权");
    var period = month(selectedMonth);
    var teams = divisionTeams(scopes.snapshot());
    var state = db.reportState();
    var targets = db.rows(PERSONNEL_TARGET_SELECT, selectedMonth);
    var archive = LegacyTargetPerformance.load(db, state, period);
    Map<String, BigDecimal> goods = !teams.isEmpty() && archive.cutoff() == null ? companyGoods(state, orderSources(), period) : Map.of();
    return Map.of("month", selectedMonth, "generatedAt", CrmRepository.now(),
        "divisions", divisionTotals(teams, targets, goods, archive, period));
  }

  @Transactional(readOnly = true)
  public Map<String, Object> sales(String selectedMonth, String selectedOwner, String selectedCustomer, Actor actor) {
    return sales(selectedMonth, selectedOwner, selectedCustomer, false, List.of(), actor);
  }

  @Transactional(readOnly = true)
  public Map<String, Object> sales(String selectedMonth, String selectedOwner, String selectedCustomer,
                                   boolean excludeSam, List<String> excludeCustomerName, Actor actor) {
    actor.require("dashboard.read");
    var filter = new DashboardCustomerFilter(excludeSam, excludeCustomerName);
    return salesReport(selectedMonth, selectedOwner, selectedCustomer, actor, filter);
  }

  // Personnel targets use company-wide actuals. Only per-person totals leave the service layer.
  Map<String, PersonnelActuals> personnelPerformance(String selectedMonth, JsonNode state, Set<String> owners, Set<String> warnings) {
    var period = month(selectedMonth);
    var sources = orderSources();
    var totals = new HashMap<String, PersonnelActuals>();
    var orderWarnings = new HashSet<String>();
    var orders = candidates(state.path("orders"), sources, Set.of(), orderWarnings);
    if (!orderWarnings.isEmpty()) warnings.add("重复关联的聚水潭销售单已去重。");
    orderWarnings.clear();
    for (var order : orders) {
      var owner = order.path("owner").asText();
      if (!owner.isBlank() && !owners.contains(owner)) continue;
      var sale = sale(order, sources.shipments().get(order.path("id").asText()), period, orderWarnings);
      if (sale == null) continue;
      if (owner.isBlank()) {
        warnings.add("部分已批准订单缺少签单人，未计入人员目标业绩。");
        continue;
      }
      totals.merge(owner, new PersonnelActuals(sale.total().subtract(sale.freight()), sale.paid()), PersonnelActuals::add);
    }
    if (!orderWarnings.isEmpty()) warnings.add("部分订单的统计日期或金额需核对，暂未计入。");
    return totals;
  }

  record PersonnelActuals(BigDecimal goods, BigDecimal paid) {
    private PersonnelActuals add(PersonnelActuals other) {
      return new PersonnelActuals(goods.add(other.goods), paid.add(other.paid));
    }
  }

  private Map<String, Object> salesReport(String selectedMonth, String selectedOwner, String selectedCustomer,
                                         Actor actor, DashboardCustomerFilter filter) {
    var period = month(selectedMonth);
    String owner = selectedOwner == null ? "" : selectedOwner;
    String requestedCustomer = selectedCustomer == null ? "" : selectedCustomer;
    require(owner.length() <= 191 && requestedCustomer.length() <= 191, "筛选条件过长");
    var warnings = new LinkedHashSet<String>();
    JsonNode state = db.reportState();
    var hiddenIds = TaxOrderAccess.hiddenIds(state, actor);
    var customers = new LinkedHashMap<String, JsonNode>();
    var filteredCustomerIds = new HashSet<String>();
    var uniqueNames = new HashMap<String, String>();
    var ambiguous = new HashSet<String>();
    for (var customer : state.path("customers")) {
      String id = customer.path("id").asText(), name = customer.path("name").asText();
      customers.put(id, customer);
      if (filter.excludes(name)) filteredCustomerIds.add(id);
      if (uniqueNames.put(name, id) != null) ambiguous.add(name);
    }
    ambiguous.forEach(uniqueNames::remove);
    boolean showItems = actor.permissions().contains("business.read") || actor.permissions().contains("order.items.read");
    var products = new HashMap<String, JsonNode>();
    if (showItems) for (var product : state.path("products")) products.put(product.path("id").asText(), product);
    var ordersById = new LinkedHashMap<String, JsonNode>();
    var filteredOrderIds = new HashSet<String>();
    var ownerOptions = new TreeSet<String>();
    for (var order : state.path("orders")) {
      if (hiddenIds.contains(order.path("id").asText())) continue;
      ordersById.put(order.path("id").asText(), order);
      // Retain these orders for ERP deduplication even when the customer is excluded.
      if (filter.active() && (filteredCustomerIds.contains(customerId(order, uniqueNames))
          || filter.excludes(order.path("customer").asText()))) filteredOrderIds.add(order.path("id").asText());
      if (!order.hasNonNull("deletedAt") && !"已取消".equals(order.path("status").asText())
          && !order.path("owner").asText().isBlank()) ownerOptions.add(order.path("owner").asText());
    }

    SalesReportAccess.limitCustomers(actor, ordersById.values(), customers, uniqueNames);
    var sources = orderSources();
    var shipments = sources.shipments();
    var approvals = new HashMap<String, JsonNode>();
    for (var row : db.rows("SELECT payload FROM feishu_order_approvals ORDER BY order_id")) {
      var approval = db.parse(row.get("payload").toString()); approvals.put(approval.path("orderId").asText(), approval);
    }
    var receipts = db.documents("receipts", false, 0);
    Set<String> receiptOrders = null;
    var fulfillmentExceptions = new ArrayList<Map<String, Object>>();
    for (var order : ordersById.values()) {
      String id = order.path("id").asText(); var shipment = shipments.get(id);
      if (filteredOrderIds.contains(id)) continue;
      if (!"销售订单".equals(order.path("type").asText()) || !CreditFulfillmentView.exception(order, shipment, approvals.get(id))) continue;
      String cid = customerId(order, uniqueNames), signer = order.path("owner").asText();
      if (!owner.isEmpty() && !owner.equals(signer) || !requestedCustomer.isEmpty() && !requestedCustomer.equals(cid)) continue;
      var created = date(order.path("created").asText());
      if (created != null && !YearMonth.from(created).equals(period)) continue;
      var row = new LinkedHashMap<String, Object>();
      if ("CANCELLED".equals(shipment.path("status").asText())) {
        if (receiptOrders == null) {
          receiptOrders = BusinessService.activeReceiptOrderIds(db);
          for (var receipt : receipts) {
            receiptOrders.add(receipt.path("order").asText());
            receiptOrders.add(receipt.path("orderId").asText());
          }
        }
        String reason = cancellationReminder(order, shipment, receiptOrders);
        if (reason.isEmpty()) continue;
        row.put("reviewReason", reason);
      }
      row.put("orderId", id); row.put("orderNumber", OrderNumbers.display(order)); row.put("owner", signer);
      row.put("customerId", cid); row.put("customer", customerName(order, cid, customers));
      row.put("date", created == null ? null : created.toString());
      row.put("soId", shipment.path("soId").asText()); row.put("oId", shipment.path("oId").asText());
      row.putAll(CreditFulfillmentView.fields(order, shipment, approvals.get(id)));
      try {
        var total = amount(order.path("total")); var paid = amount(order.path("paid"));
        row.put("total", decimalText(total)); row.put("paid", decimalText(paid)); row.put("outstanding", decimalText(total.subtract(paid).max(ZERO)));
      } catch (IllegalArgumentException failure) { row.put("total", null); row.put("paid", null); row.put("outstanding", null); }
      fulfillmentExceptions.add(row);
    }
    fulfillmentExceptions.sort(Comparator.comparing(row -> row.get("orderId").toString()));

    long pendingHistory = ordersById.values().stream().filter(LegacyHistoryViews::reportingExcluded)
        .filter(o -> !filteredOrderIds.contains(o.path("id").asText()))
        .filter(o -> { var day = date(o.path("created").asText()); return day != null && YearMonth.from(day).equals(period); })
        .filter(o -> owner.isEmpty() || owner.equals(o.path("owner").asText()))
        .filter(o -> requestedCustomer.isEmpty() || requestedCustomer.equals(customerId(o, uniqueNames))).count();
    if (pendingHistory > 0) warnings.add("本月有 " + pendingHistory + " 笔历史订单与现有单据可能重复，原始数据已保留，核实前暂不重复计入业绩。");
    var candidates = candidates(ordersById.values(), sources, filteredOrderIds, warnings);

    BigDecimal orderAmount = ZERO, freightAmount = ZERO, settledAmount = ZERO, outstandingAmount = ZERO;
    BigDecimal filteredAmount = ZERO;
    int filteredCount = 0;
    int settledCount = 0, pendingCount = 0;
    var orderRows = new ArrayList<Map<String, Object>>();
    var goodsByOwner = new HashMap<String, BigDecimal>();
    var dailyAmounts = new LinkedHashMap<String, BigDecimal>();
    var dailyCounts = new HashMap<String, Integer>();
    for (int day = 1; day <= period.lengthOfMonth(); day++) dailyAmounts.put(period.atDay(day).toString(), ZERO);
    for (var order : candidates) {
      String id = order.path("id").asText();
      boolean filtered = filteredOrderIds.contains(id);
      String orderNumber = OrderNumbers.display(order);
      String cid = customerId(order, uniqueNames), signer = order.path("owner").asText();
      if (!owner.isEmpty() && !owner.equals(signer) || !requestedCustomer.isEmpty() && !requestedCustomer.equals(cid)) continue;
      var shipment = shipments.get(id);
      var sale = sale(order, shipment, period, filtered ? null : warnings);
      if (sale == null) continue;
      var total = sale.total();
      var paid = sale.paid();
      var freight = sale.freight();
      if (filtered) {
        filteredCount++;
        filteredAmount = filteredAmount.add(total);
        continue;
      }
      if (sale.settlement()) warnings.add("结算补录按所属期间归月，每日图表集中展示在结算期末日。");
      if (LegacyHistoryViews.historical(order)) warnings.add("历史订单按原业务日期和金额统计；历史已收不代表新收现金，审批状态独立记录。");
      if (shipment != null && "CANCELLED".equals(shipment.path("status").asText()))
        warnings.add("订单 " + orderNumber + " 的发货已取消，取消发货不等于退款；业绩仍按 CRM 已生效金额统计，请核对。");
      var outstanding = total.subtract(paid).max(ZERO);
      boolean settled = total.signum() > 0 && paid.compareTo(total) >= 0;
      if (settled) settledCount++;
      if (outstanding.signum() > 0) pendingCount++;
      if (paid.compareTo(total) > 0) warnings.add("订单 " + orderNumber + " 的累计结算额超过有效订单金额，请核对。");
      orderAmount = orderAmount.add(total); settledAmount = settledAmount.add(paid); outstandingAmount = outstandingAmount.add(outstanding);
      freightAmount = freightAmount.add(freight);
      String day = sale.date().toString();
      dailyAmounts.put(day, dailyAmounts.get(day).add(total)); dailyCounts.merge(day, 1, Integer::sum);
      var row = new LinkedHashMap<String, Object>();
      row.put("id", id); row.put("date", day); row.put("owner", signer); row.put("customerId", cid);
      row.put("orderNumber", orderNumber);
      row.put("customer", customerName(order, cid, customers)); row.put("total", decimalText(total)); row.put("paid", decimalText(paid));
      var goods = total.subtract(freight);
      goodsByOwner.merge(signer, goods, BigDecimal::add);
      if (freight.signum() > 0) row.put("freight", decimalText(freight));
      row.put("outstanding", decimalText(outstanding)); row.put("settled", settled); row.put("source", order.path("source").asText());
      row.putAll(CreditFulfillmentView.fields(order, shipment, approvals.get(id)));
      if (actor.canReadOrders()) row.put("note", order.path("note").asText(""));
      if (showItems) {
        var effective = shipment == null ? order : shipment.path("effectiveOrder");
        var lines = SalesService.productRows(order, shipment, effective, null, products, false, new LinkedHashSet<>());
        if (lines.isEmpty()) warnings.add("部分订单无有效商品金额明细，未计入产品销售额排行。");
        row.put("items", lines);
      }
      orderRows.add(row);
    }
    orderRows.sort(Comparator.<Map<String, Object>, String>comparing(r -> r.get("date").toString()).reversed()
        .thenComparing(r -> r.get("id").toString()));

    BigDecimal advanceReceived = ZERO, advanceBalance = ZERO;
    var advanceRows = new ArrayList<Map<String, Object>>();
    for (var receipt : receipts) {
      if (!"预收款订单".equals(receipt.path("type").asText()) || "预收款核销".equals(receipt.path("method").asText())) continue;
      if (!SalesReportAccess.receiptVisible(actor, receipt, hiddenIds, ordersById)) continue;
      var origin = ordersById.get(receipt.path("order").asText());
      String signer = origin == null ? "" : origin.path("owner").asText();
      if (!signer.isBlank()) ownerOptions.add(signer);
      String cid = receipt.path("customerId").asText();
      if (cid.isBlank() && origin != null) cid = customerId(origin, uniqueNames);
      if (cid.isBlank()) cid = uniqueNames.getOrDefault(receipt.path("customer").asText(), "");
      if (filteredCustomerIds.contains(cid) || filteredOrderIds.contains(receipt.path("order").asText())
          || filter.excludes(receipt.path("customer").asText())) continue;
      if (!owner.isEmpty() && !owner.equals(signer) || !requestedCustomer.isEmpty() && !requestedCustomer.equals(cid)) continue;
      var registered = date(receipt.path("time").asText());
      if (registered == null) { warnings.add("预收款流水 " + receipt.path("id").asText() + " 的登记日期无效，暂未计入。"); continue; }
      if (!YearMonth.from(registered).equals(period)) continue;
      BigDecimal received;
      try { received = amount(receipt.path("amount")); }
      catch (IllegalArgumentException error) { warnings.add("预收款流水金额异常，暂未计入。"); continue; }
      advanceReceived = advanceReceived.add(received);
      var row = new LinkedHashMap<String, Object>();
      row.put("id", receipt.path("id").asText()); row.put("date", registered.toString());
      row.put("order", receipt.path("order").asText()); row.put("customer", customerName(receipt, cid, customers));
      row.put("orderNumber", origin == null ? receipt.path("order").asText() : OrderNumbers.display(origin));
      row.put("owner", signer); row.put("amount", decimalText(received)); row.put("method", receipt.path("method").asText());
      advanceRows.add(row);
    }
    // Customer balances include transactions from every shop and cannot be apportioned here.
    boolean showBalance = !actor.shopRestricted() && owner.isEmpty();
    if (showBalance) for (var customer : customers.values()) {
      if (filteredCustomerIds.contains(customer.path("id").asText())) continue;
      if (!requestedCustomer.isEmpty() && !requestedCustomer.equals(customer.path("id").asText())) continue;
      try { advanceBalance = advanceBalance.add(amount(customer.path("balance"))); }
      catch (IllegalArgumentException error) { warnings.add("客户预收款余额异常，请核对客户资料。"); }
    }
    else if (!actor.shopRestricted()) warnings.add("客户当前预收款余额不按签单人分摊；选择签单人时不展示余额。");
    advanceRows.sort(Comparator.<Map<String, Object>, String>comparing(r -> r.get("date").toString()).reversed());

    var summary = new LinkedHashMap<String, Object>();
    summary.put("orderCount", orderRows.size()); summary.put("settledCount", settledCount); summary.put("pendingCount", pendingCount);
    summary.put("orderAmount", decimalText(orderAmount)); summary.put("settledAmount", decimalText(settledAmount)); summary.put("outstandingAmount", decimalText(outstandingAmount));
    if (freightAmount.signum() > 0) summary.put("freightAmount", decimalText(freightAmount));
    summary.put("advanceReceived", decimalText(advanceReceived)); summary.put("advanceBalance", showBalance ? decimalText(advanceBalance) : null);
    summary.put("fulfillmentExceptionCount", fulfillmentExceptions.size());
    var result = new LinkedHashMap<String, Object>();
    result.put("month", period.toString()); result.put("generatedAt", CrmRepository.now()); result.put("summary", summary);
    var scope = scopes.snapshot();
    var roster = scope.rosterFor(actor);
    var targets = db.rows(PERSONNEL_TARGET_SELECT, period.toString());
    var teams = divisionTeams(scope);
    boolean useCompanyArchive = !actor.shopRestricted() && !filter.active();
    var archive = useCompanyArchive || !teams.isEmpty()
        ? LegacyTargetPerformance.load(db, state, period) : LegacyTargetPerformance.Month.CURRENT;
    Map<String, BigDecimal> divisionGoods = goodsByOwner;
    if (!teams.isEmpty() && archive.cutoff() == null && (!useCompanyArchive || !owner.isEmpty() || !requestedCustomer.isEmpty()))
      divisionGoods = companyGoods(state, sources, period);
    result.put("divisions", divisionTotals(teams, targets, divisionGoods, archive, period));
    roster.ifPresent(team -> result.put("departmentTarget", departmentTarget(team, targets)));
    // Neither company targets nor archived monthly achievements have a reliable shop split.
    Map<String, Object> goal;
    var goodsAmount = orderAmount.subtract(freightAmount);
    Predicate<String> includesOwner = scope::includes;
    if (actor.shopRestricted()) {
      result.put("shopRestricted", true);
      goal = new LinkedHashMap<>();
      goal.put("month", period.toString());
      goal.put("source", "restricted");
      goal.put("amount", null);
    } else {
      var personnel = personnelTotals(targets, scope).getOrDefault(period.toString(), new PersonnelTotal());
      goal = effectiveTarget(period.toString(), manualTarget(period.toString(), false), personnel, scope);
      // The same monthly roster drives the goal and both sources of achievement.
      // An independent company goal has no personnel roster.
      if (!"manual".equals(goal.get("source"))) {
        includesOwner = personnel.owners::contains;
        goodsAmount = personnel.owners.stream().map(name -> goodsByOwner.getOrDefault(name, ZERO))
            .reduce(ZERO, BigDecimal::add);
      }
    }
    var performance = useCompanyArchive ? archive.resolve(includesOwner, goodsAmount)
        : new LegacyTargetPerformance.Result(goodsAmount, "filtered-orders", null);
    if (filter.active()) result.put("excludedOrders", Map.of("count", filteredCount, "amount", decimalText(filteredAmount)));
    goal.put("achievedAmount", decimalText(performance.achievedAmount()));
    goal.put("performanceBasis", performance.performanceBasis());
    goal.put("historicalAsOf", performance.historicalAsOf());
    if ("legacy-monthly".equals(performance.performanceBasis()))
      warnings.add("目标卡采用截至 " + performance.historicalAsOf() + " 的原表月度绩效汇总；与当前订单、收款业务统计口径不同。");
    else if ("legacy-unavailable".equals(performance.performanceBasis()))
      warnings.add("原表月度绩效归档不完整或存在无效值，目标完成业绩待核对，未按零值计算。");
    result.put("target", goal); result.put("targetApplicable", !actor.shopRestricted() && owner.isEmpty() && requestedCustomer.isEmpty());
    result.put("options", Map.of("owners", ownerOptions, "customers", customers.values().stream()
        .map(c -> Map.of("id", c.path("id").asText(), "name", c.path("name").asText())).toList()));
    result.put("daily", dailyAmounts.entrySet().stream().map(e -> Map.of("date", e.getKey(), "amount", decimalText(e.getValue()), "count", dailyCounts.getOrDefault(e.getKey(), 0))).toList());
    result.put("canRankProducts", showItems);
    if (!actor.shopRestricted() && actor.permissions().contains("dashboard.targets.manage")) {
      var amounts = new TreeMap<String, String>();
      for (var target : targets) {
        var name = Objects.toString(target.get("owner"), "");
        if (target.get("amount") != null && scope.includes(name))
          amounts.put(name, decimalText(new BigDecimal(target.get("amount").toString())));
      }
      result.put("rankingTargets", amounts);
    }
    result.put("orders", orderRows); result.put("advanceReceipts", advanceRows); result.put("warnings", new ArrayList<>(warnings));
    result.put("fulfillmentExceptions", Map.of("count", fulfillmentExceptions.size(), "rows", fulfillmentExceptions));
    return result;
  }

  private Map<String, Object> manualTarget(String selectedMonth, boolean lock) {
    var rows = db.rows(TARGET_SELECT + (lock ? " FOR UPDATE" : ""), selectedMonth);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private static final class PersonnelTotal {
    private final Set<String> owners = new HashSet<>();
    private BigDecimal amount = ZERO;

    void add(String owner, BigDecimal value) {
      if (owners.add(owner)) amount = amount.add(value);
    }
    int count() { return owners.size(); }
  }

  private static Map<String, PersonnelTotal> personnelTotals(List<Map<String, Object>> rows, SalesTargetScopeService.Snapshot scope) {
    var totals = new HashMap<String, PersonnelTotal>();
    for (var row : rows) {
      String owner = Objects.toString(row.get("owner"), "");
      if (row.get("amount") == null || owner.isBlank() || !scope.includes(owner)) continue;
      String month = row.get("month_key").toString();
      var value = new BigDecimal(row.get("amount").toString());
      totals.computeIfAbsent(month, ignored -> new PersonnelTotal()).add(owner, value);
    }
    return totals;
  }

  private static Map<String, Object> effectiveTarget(String selectedMonth, Map<String, Object> manual,
                                                    PersonnelTotal personnel, SalesTargetScopeService.Snapshot scope) {
    var result = new LinkedHashMap<String, Object>();
    result.put("month", selectedMonth);
    String manualAmount = manual == null ? null : decimalText(manual.get("amount"));
    result.put("amount", scope.selected() || personnel.count() > 0 ? decimalText(personnel.amount) : manualAmount);
    result.put("source", scope.selected() || personnel.count() > 0 ? "personnel" : manualAmount == null ? "unset" : "manual");
    result.put("personCount", personnel.count());
    result.put("manualAmount", manualAmount);
    result.put("scope", scope.metadata());
    // Preserve the manual row's metadata for the existing compare-and-set endpoint.
    result.put("revision", manual == null ? 0L : ((Number) manual.get("revision")).longValue());
    result.put("updatedAt", manual == null ? null : manual.get("updated_at"));
    result.put("updatedBy", manual == null ? null : manual.get("updated_by"));
    return result;
  }

  private static Map<String, Object> departmentTarget(SalesTargetScopeService.DepartmentRoster team,
                                                       List<Map<String, Object>> targets) {
    var amounts = new HashMap<String, BigDecimal>();
    for (var row : targets) {
      if (row.get("amount") != null)
        amounts.put(row.get("owner").toString(), new BigDecimal(row.get("amount").toString()));
    }
    var total = new PersonnelTotal();
    var rows = new ArrayList<Map<String, Object>>();
    for (String owner : team.owners()) {
      var value = amounts.get(owner);
      if (value != null) total.add(owner, value);
      var row = new LinkedHashMap<String, Object>();
      row.put("owner", owner); row.put("amount", decimalText(value));
      rows.add(row);
    }
    var result = new LinkedHashMap<String, Object>();
    result.put("departmentId", team.id()); result.put("department", team.name());
    result.put("amount", total.count() == 0 ? null : decimalText(total.amount));
    result.put("personCount", total.count()); result.put("rows", rows);
    return result;
  }

  @Transactional(readOnly = true)
  public Map<String, Object> targets(int year, Actor actor) {
    actor.require("dashboard.targets.manage");
    require(year >= 2000 && year <= 9999, "请选择2000年至9999年的年份");
    var scope = scopes.snapshot();
    String start = YearMonth.of(year, 1).toString(), end = YearMonth.of(year, 12).toString();
    var manualRows = db.rows("SELECT month_key,amount,revision,updated_at,updated_by FROM dashboard_targets WHERE month_key>=? AND month_key<=?", start, end);
    var manualByMonth = new HashMap<String, Map<String, Object>>();
    manualRows.forEach(row -> manualByMonth.put(row.get("month_key").toString(), row));
    var personnelByMonth = personnelTotals(db.rows(
        "SELECT month_key,owner,amount FROM sales_targets WHERE month_key>=? AND month_key<=?", start, end), scope);
    var targets = new ArrayList<Map<String, Object>>();
    for (int index = 1; index <= 12; index++) {
      String key = YearMonth.of(year, index).toString();
      targets.add(effectiveTarget(key, manualByMonth.get(key), personnelByMonth.getOrDefault(key, new PersonnelTotal()), scope));
    }
    return Map.of("year", year, "targets", targets);
  }

  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> saveTarget(JsonNode body, Actor actor) {
    actor.require("dashboard.targets.manage");
    String selectedMonth = month(body.path("month").asText()).toString();
    String value = body.path("amount").asText();
    require(value.matches("[0-9]{1,12}(?:\\.[0-9]{1,2})?"), "目标金额须为非负数，最多12位整数和两位小数");
    BigDecimal targetAmount = new BigDecimal(value).setScale(2, RoundingMode.UNNECESSARY);
    var version = body.path("revision");
    require(version.isIntegralNumber() && version.canConvertToLong() && version.asLong() >= 0 && version.asLong() < Long.MAX_VALUE, "请提供有效目标版本，刷新后重试");
    long revision = version.asLong();
    var scope = scopes.snapshotForWrite();
    if (scope.selected())
      throw new ApiException(409, "公司目标已按部门范围汇总，请到销售业绩目标或部门范围设置调整");
    // A current, locking prefix read also protects an empty month's insertion gap under REPEATABLE READ.
    // Personnel saves either commit before this read (and are rejected here), or wait until this save commits.
    var personnel = personnelTotals(db.rows(PERSONNEL_TARGET_SELECT + " FOR UPDATE", selectedMonth), scope)
        .getOrDefault(selectedMonth, new PersonnelTotal());
    if (personnel.count() > 0)
      throw new ApiException(409, "本月公司目标由人员目标自动汇总，请到销售业绩目标调整");
    // A placeholder row closes the first-write race. Any stale writer rolls this transaction back.
    db.jdbc().update("INSERT IGNORE INTO dashboard_targets(month_key,amount,revision,updated_at,updated_by) VALUES(?,NULL,0,NULL,NULL)", selectedMonth);
    var before = effectiveTarget(selectedMonth, manualTarget(selectedMonth, true), personnel, scope);
    if (((Number) before.get("revision")).longValue() != revision) throw new ApiException(409, "业绩目标已被其他人更新，请刷新后重试");
    int changed = db.jdbc().update("UPDATE dashboard_targets SET amount=?,revision=revision+1,updated_at=?,updated_by=? WHERE month_key=? AND revision=?",
        targetAmount, CrmRepository.now(), actor.name(), selectedMonth, revision);
    if (changed != 1) throw new ApiException(409, "业绩目标已被其他人更新，请刷新后重试");
    var after = effectiveTarget(selectedMonth, manualTarget(selectedMonth, false), personnel, scope);
    var detail = db.object().put("type", "DASHBOARD_TARGET_CHANGED").put("month", selectedMonth);
    detail.set("before", db.tree(before)); detail.set("after", db.tree(after));
    db.audit(actor.name(), "设置月度业绩目标 " + selectedMonth, detail);
    return after;
  }
}
