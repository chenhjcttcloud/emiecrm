package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** Read-only list projections never enter the complete business-state save contract. */
@Service
public class OrderListService {
  private static final Set<String> TYPES = Set.of("销售订单", "海外提货单", "预收款订单", "all");
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final Pattern OFFSET = Pattern.compile("(?:[zZ]|[+-][0-9]{2}:?[0-9]{2})$");
  private static final List<String> ROW_FIELDS = List.of("id", "orderNumber", "type", "source", "status", "customer",
      "customerId", "owner", "total", "paid", "method", "created", "updated", "note", "attachments", "deletedAt", "taxDeclaration");
  private static final List<String> SHIPMENT_FIELDS = List.of("orderId", "creditFulfillment", "status", "nativeStatus",
      "message", "soId", "oId", "accountingMode", "updatedAt", "editVersion");
  private final CrmRepository db;
  private final BusinessService business;
  private final JushuitanService jushuitan;

  public OrderListService(CrmRepository db, BusinessService business, JushuitanService jushuitan) {
    this.db = db; this.business = business; this.jushuitan = jushuitan;
  }

  public record Filters(String q, String type, String customer, String status, String owner,
                        String updatedFrom, String updatedTo, String sort) {
    Filters validated() {
      require(q != null && q.length() <= 500 && type != null && TYPES.contains(type)
          && customer != null && customer.length() <= 1000 && status != null && status.length() <= 1000
          && owner != null && owner.length() <= 1000 && sort != null && Set.of("", "asc", "desc", "false", "true").contains(sort),
          "订单分页或筛选参数无效");
      require(validDate(updatedFrom) && validDate(updatedTo), "请选择有效的订单更新日期");
      return new Filters(q.trim().toLowerCase(Locale.ROOT), type, customer, status, owner, updatedFrom, updatedTo, sort);
    }
    boolean descending() { return !"asc".equals(sort) && !"false".equals(sort); }
  }

  private record Snapshot(JsonNode state, List<JsonNode> orders, Map<String, JsonNode> shipments) {}

  public ObjectNode list(int page, int pageSize, Filters input, Actor actor) {
    actor.require("business.read");
    require(page >= 1 && pageSize >= 1 && pageSize <= 100, "订单分页或筛选参数无效");
    Filters filters = input.validated();
    Snapshot snapshot = snapshot(actor);
    List<JsonNode> matching = matching(snapshot.orders(), filters);
    int current = (int)Math.min(page, Math.max(1L, (matching.size() + (long)pageSize - 1) / pageSize));
    int start = (current - 1) * pageSize;
    var result = db.object().put("displayOnly", true).put("total", matching.size()).put("page", current).put("pageSize", pageSize);
    if (snapshot.state().has("revision")) result.set("revision", snapshot.state().path("revision").deepCopy());
    ArrayNode rows = result.putArray("rows");
    ObjectNode shipments = result.putObject("shipments");
    for (JsonNode order : matching.subList(start, Math.min(start + pageSize, matching.size()))) {
      rows.add(projectOrder(order));
      String id = order.path("id").asText();
      JsonNode shipment = snapshot.shipments().get(id);
      if (shipment != null) shipments.set(id, projectShipment(shipment));
    }
    result.set("summary", summary(snapshot, filters.type()));
    result.set("options", options(snapshot.state(), actor));
    return result;
  }

  /** CSV includes every matching order, independently of the currently displayed page. */
  public String export(Filters input, Actor actor) {
    actor.require("business.read");
    Filters filters = input.validated();
    Snapshot snapshot = snapshot(actor);
    StringBuilder csv = new StringBuilder("\uFEFF\"id\",\"owner\",\"type\",\"status\",\"customer\",\"total\",\"paid\",\"note\"");
    for (JsonNode order : matching(snapshot.orders(), filters)) {
      JsonNode effective = snapshot.shipments().getOrDefault(order.path("id").asText(), db.object()).path("effectiveOrder");
      List<JsonNode> values = List.of(db.tree(displayNumber(order)), order.path("owner"), order.path("type"), order.path("status"),
          order.path("customer"), (effective.hasNonNull("total") ? effective : order).path("total"),
          (effective.hasNonNull("paid") ? effective : order).path("paid"), order.path("note"));
      csv.append("\r\n").append(String.join(",", values.stream().map(OrderListService::csvCell).toList()));
    }
    return csv.toString();
  }

  private Snapshot snapshot(Actor actor) {
    JsonNode state = TaxOrderAccess.visibleState(business.state(), actor);
    var orders = new ArrayList<JsonNode>();
    for (JsonNode order : state.path("orders")) if (!deleted(order)) orders.add(order);
    var shipments = new HashMap<String, JsonNode>();
    for (JsonNode shipment : jushuitan.list()) shipments.put(shipment.path("orderId").asText(), shipment);
    return new Snapshot(state, orders, shipments);
  }

  // Imported orders can have only a business date. Compute each key once, before paging or CSV export.
  private record DatedOrder(JsonNode order, Instant created, String number, long sequence) {
    static DatedOrder of(JsonNode order) {
      String number = OrderNumbers.display(order);
      Instant time = creationTime(order.path("created").asText(""));
      // NyyMMdd sequences expand beyond four digits, so 10000 must follow 9999.
      if (OrderNumberService.isShortNumber(number))
        return new DatedOrder(order, time, number.substring(0, 7), Long.parseLong(number.substring(7)));
      return new DatedOrder(order, time, number, 0);
    }

    static Comparator<DatedOrder> byCreation(boolean descending) {
      Comparator<Instant> time = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
      var numbers = Comparator.comparing(DatedOrder::number).thenComparingLong(DatedOrder::sequence)
          .thenComparing(row -> row.order().path("id").asText());
      return Comparator.comparing(DatedOrder::created, Comparator.nullsLast(time))
          .thenComparing(descending ? numbers.reversed() : numbers);
    }
  }

  private List<JsonNode> matching(List<JsonNode> orders, Filters filters) {
    var result = new ArrayList<DatedOrder>();
    for (JsonNode order : orders) {
      if (!typeMatches(order, filters.type()) || !exact(order, "customer", filters.customer())
          || !exact(order, "status", filters.status()) || !exact(order, "owner", filters.owner())) continue;
      if (!filters.updatedFrom().isEmpty() || !filters.updatedTo().isEmpty()) {
        String date = orderDate(order.path("updated").asText());
        if (date.isEmpty() || (!filters.updatedFrom().isEmpty() && date.compareTo(filters.updatedFrom()) < 0)
            || (!filters.updatedTo().isEmpty() && date.compareTo(filters.updatedTo()) > 0)) continue;
      }
      if (!filters.q().isEmpty() && !searchJson(order).toLowerCase(Locale.ROOT).contains(filters.q())) continue;
      result.add(DatedOrder.of(order));
    }
    result.sort(DatedOrder.byCreation(filters.descending()));
    return result.stream().map(DatedOrder::order).toList();
  }

  private ObjectNode projectOrder(JsonNode order) {
    ObjectNode result = project(order, ROW_FIELDS);
    if (order.path("attachments").isArray()) {
      var attachments = result.putArray("attachments");
      for (JsonNode attachment : order.path("attachments")) attachments.add(project(attachment, List.of("url", "name")));
    }
    if (order.path("settlement").isObject()) result.set("settlement", project(order.path("settlement"), List.of("cycle")));
    if (order.path("legacySource").isObject()) {
      var legacy = project(order.path("legacySource"), List.of("system", "reportingExcluded", "paidBaseline", "cutoffDate", "workflowCompleted"));
      if (order.path("legacySource").path("issues").isArray()) {
        var issues = legacy.putArray("issues"); order.path("legacySource").path("issues").forEach(issue -> issues.addNull());
      }
      result.set("legacySource", legacy);
    }
    if (order.path("approvalDraft").isObject()) result.set("approvalDraft", project(order.path("approvalDraft"),
        List.of("creditFulfillment", "shopId", "shopName", "warehouseId", "warehouseName", "logisticsMode", "logisticsCode", "logisticsCompany")));
    return result;
  }

  private ObjectNode projectShipment(JsonNode shipment) {
    ObjectNode result = project(shipment, SHIPMENT_FIELDS);
    if (shipment.hasNonNull("externalDifference")) result.set("externalDifference", db.object().put("present", true));
    if (shipment.path("effectiveOrder").isObject()) result.set("effectiveOrder", project(shipment.path("effectiveOrder"), List.of("total", "paid")));
    return result;
  }

  private ObjectNode project(JsonNode node, List<String> fields) {
    ObjectNode result = db.object();
    for (String field : fields) if (node.has(field)) result.set(field, node.path(field).deepCopy());
    return result;
  }

  private ObjectNode summary(Snapshot snapshot, String type) {
    int count = 0, pending = 0;
    BigDecimal total = BigDecimal.ZERO;
    boolean validTotal = true;
    for (JsonNode order : snapshot.orders()) {
      if (!typeMatches(order, type)) continue;
      count++;
      if ("审批中".equals(order.path("status").asText())) pending++;
      if ("已取消".equals(order.path("status").asText()) || BusinessService.isTaxDeclaration(order)
          || (LegacyHistoryViews.historical(order) && order.path("legacySource").path("reportingExcluded").asBoolean())) continue;
      JsonNode shipment = snapshot.shipments().get(order.path("id").asText());
      JsonNode amount = shipment != null && shipment.path("effectiveOrder").hasNonNull("total")
          ? shipment.path("effectiveOrder").path("total") : order.path("total");
      try {
        require(amount.asText().matches("-?[0-9]+(?:\\.[0-9]+)?"), "invalid summary amount");
        total = total.add(new BigDecimal(amount.asText()).setScale(2, RoundingMode.HALF_UP));
      } catch (RuntimeException invalid) { validTotal = false; }
    }
    var result = db.object().put("orderCount", count).put("pendingCount", pending);
    if (validTotal) result.put("total", total.setScale(2, RoundingMode.UNNECESSARY).toPlainString());
    else result.putNull("total");
    return result;
  }

  private ObjectNode options(JsonNode state, Actor actor) {
    var customers = new LinkedHashSet<String>();
    var owners = new LinkedHashSet<String>();
    var statuses = new LinkedHashSet<>(List.of("草稿", "审批中", "已批准"));
    if (actor.permissions().contains("system.manage")) {
      for (var row : db.rows("SELECT COALESCE(p.display_name,u.name) AS displayName FROM users u"
          + " LEFT JOIN user_profiles p ON p.name=u.name WHERE COALESCE(p.status,'启用')='启用' ORDER BY u.name")) {
        Object name = row.get("displayName"); if (name != null && !name.toString().isEmpty()) owners.add(name.toString());
      }
    }
    for (JsonNode customer : state.path("customers")) add(customers, customer.path("name"));
    for (JsonNode order : state.path("orders")) {
      add(customers, order.path("customer")); add(owners, order.path("owner")); add(statuses, order.path("status"));
    }
    for (JsonNode customer : state.path("customers")) add(owners, customer.path("owner"));
    var profile = db.rows("SELECT display_name FROM user_profiles WHERE name=?", actor.name());
    Object name = profile.isEmpty() ? null : profile.getFirst().get("display_name");
    String displayName = name == null || name.toString().isEmpty() ? actor.name() : name.toString();
    if (!displayName.isEmpty()) owners.add(displayName);
    var result = db.object();
    result.set("customers", db.tree(customers)); result.set("owners", db.tree(owners)); result.set("statuses", db.tree(statuses));
    return result;
  }

  private static void add(Set<String> values, JsonNode value) { if (!value.asText().isEmpty()) values.add(value.asText()); }
  private static boolean deleted(JsonNode order) {
    JsonNode value = order.path("deletedAt");
    return !value.isMissingNode() && !value.isNull() && !(value.isTextual() && value.asText().isEmpty())
        && !(value.isBoolean() && !value.asBoolean()) && !(value.isNumber() && value.asDouble() == 0);
  }
  private static boolean typeMatches(JsonNode order, String type) { return "all".equals(type) || type.equals(order.path("type").asText()); }
  private static boolean exact(JsonNode order, String field, String value) { return value.isEmpty() || value.equals(order.path(field).asText()); }
  private static String displayNumber(JsonNode order) { return order.path("orderNumber").asText().isEmpty() ? order.path("id").asText() : order.path("orderNumber").asText(); }
  private static String csvCell(JsonNode value) {
    String text = value.isMissingNode() || value.isNull() ? "" : value.isNumber() ? javascriptNumber(value) : value.asText();
    if (!value.isNumber() && text.matches("(?s)^[\\s\\p{Z}\\uFEFF]*[=+\\-@].*")) text = "'" + text;
    return "\"" + text.replace("\"", "\"\"") + "\"";
  }

  // Match the existing JSON.stringify search, including numeric values parsed by a browser.
  private String searchJson(JsonNode value) {
    if (value.isNumber()) return javascriptNumber(value);
    if (value.isArray()) {
      var parts = new ArrayList<String>(); value.forEach(child -> parts.add(searchJson(child)));
      return "[" + String.join(",", parts) + "]";
    }
    if (value.isObject()) {
      var indexed = new TreeMap<Long, Map.Entry<String, JsonNode>>();
      var named = new ArrayList<Map.Entry<String, JsonNode>>();
      for (var field : value.properties()) {
        String key = field.getKey();
        if (key.matches("0|[1-9][0-9]{0,9}") && Long.parseLong(key) < 4294967295L) indexed.put(Long.parseLong(key), field);
        else named.add(field);
      }
      var parts = new ArrayList<String>();
      var fields = new ArrayList<>(indexed.values()); fields.addAll(named);
      for (var field : fields) parts.add(db.encode(field.getKey()) + ":" + searchJson(field.getValue()));
      return "{" + String.join(",", parts) + "}";
    }
    return db.encode(value);
  }

  private static String javascriptNumber(JsonNode value) {
    double number = value.asDouble();
    if (!Double.isFinite(number)) return "null";
    if (number == 0) return "0";
    BigDecimal decimal = BigDecimal.valueOf(number).stripTrailingZeros();
    if (Math.abs(number) >= 0.000001 && Math.abs(number) < 1e21) return decimal.toPlainString();
    String[] scientific = decimal.toString().toLowerCase(Locale.ROOT).split("e");
    if (scientific.length == 1) return scientific[0];
    int exponent = Integer.parseInt(scientific[1]);
    return scientific[0] + "e" + (exponent >= 0 ? "+" : "") + exponent;
  }
  private static boolean validDate(String value) {
    if (value == null) return false;
    if (value.isEmpty()) return true;
    try { return value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && LocalDate.parse(value).toString().equals(value); }
    catch (DateTimeParseException invalid) { return false; }
  }
  private static Instant creationTime(String value) {
    if (value.isBlank()) return null;
    try {
      if (value.length() == 10) return LocalDate.parse(value).atStartOfDay(SHANGHAI).toInstant();
      if (OFFSET.matcher(value).find()) return offsetTime(value).toInstant();
      return LocalDateTime.parse(value.replace(' ', 'T')).atZone(SHANGHAI).toInstant();
    } catch (DateTimeParseException invalid) { return null; }
  }

  private static OffsetDateTime offsetTime(String value) {
    return OffsetDateTime.parse(value.replace(' ', 'T').replaceAll("([+-][0-9]{2})([0-9]{2})$", "$1:$2"));
  }

  private static String orderDate(String value) {
    if (OFFSET.matcher(value).find()) {
      try {
        return offsetTime(value).atZoneSameInstant(SHANGHAI).toLocalDate().toString();
      } catch (DateTimeParseException invalid) { return ""; }
    }
    return value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}.*") ? value.substring(0, 10) : "";
  }
}
