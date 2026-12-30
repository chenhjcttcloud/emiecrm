package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Read-only list projections never enter the complete business-state save contract. */
@Service
public class OrderListService {
  private static final Set<String> TYPES = Set.of("销售订单", "海外提货单", "预收款订单", "all");
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final Pattern AMOUNT = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?");
  private static final Pattern OFFSET = Pattern.compile("(?:[zZ]|[+-][0-9]{2}:?[0-9]{2})$");
  private static final Pattern INDEX_KEY = Pattern.compile("0|[1-9][0-9]{0,9}");
  private static final List<String> ROW_FIELDS = List.of("id", "orderNumber", "type", "source", "status", "customer",
      "customerId", "owner", "total", "paid", "method", "created", "updated", "note", "attachments", "deletedAt", "taxDeclaration");
  private static final List<String> SHIPMENT_FIELDS = List.of("orderId", "creditFulfillment", "status", "nativeStatus",
      "message", "soId", "oId", "accountingMode", "updatedAt", "editVersion");
  @Value("${CRM_JST_ENV:sandbox}") private String environment = "sandbox";
  private final CrmRepository db;
  private final BusinessService business;
  private final JushuitanService jushuitan;
  private final AtomicReference<ListState> listState = new AtomicReference<>();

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

  private static final String FINANCE_REVIEW = "超收待财务核对";

  private record ListState(JsonNode state, long revision, Map<String, String> searchText,
                           Map<Boolean, List<JsonNode>> sortedOrders) {
    List<JsonNode> sorted(boolean descending) {
      return sortedOrders.computeIfAbsent(descending, direction -> {
        var dated = new ArrayList<DatedOrder>();
        for (var order : state.path("orders")) if (!deleted(order)) dated.add(DatedOrder.of(order));
        dated.sort(DatedOrder.byCreation(direction));
        return dated.stream().map(DatedOrder::order).toList();
      });
    }
  }
  private record Snapshot(JsonNode state, List<JsonNode> orders, Map<String, JsonNode> shipments,
                          Map<String, String> searchText) {}

  public ObjectNode list(int page, int pageSize, Filters input, Actor actor) {
    actor.requireOrderRead();
    require(page >= 1 && pageSize >= 1 && pageSize <= 100, "订单分页或筛选参数无效");
    Filters filters = input.validated();
    Snapshot snapshot = snapshot(actor, filters.descending());
    List<JsonNode> matching = matching(snapshot, filters);
    int current = (int)Math.min(page, Math.max(1L, (matching.size() + (long)pageSize - 1) / pageSize));
    int start = (current - 1) * pageSize;
    var result = db.object().put("displayOnly", true).put("total", matching.size()).put("page", current).put("pageSize", pageSize);
    if (snapshot.state().has("revision")) result.set("revision", snapshot.state().path("revision").deepCopy());
    ArrayNode rows = result.putArray("rows");
    ObjectNode shipments = result.putObject("shipments");
    var visible = matching.subList(start, Math.min(start + pageSize, matching.size()));
    var submitters = OrderSubmitter.load(db, visible.stream().map(order -> order.path("id").asText()).toList());
    FeishuChangeVerification.Identities identities = null;
    for (JsonNode order : visible) {
      String id = order.path("id").asText();
      var row = projectOrder(order);
      OrderSubmitter.annotate(row, submitters.get(id));
      rows.add(row);
      JsonNode shipment = snapshot.shipments().get(id);
      if (shipment != null) {
        var summary = projectShipment(shipment, order);
        if ("CANCELLED".equals(shipment.path("status").asText()) && shipment.path("creditFulfillment").asBoolean()
            && "已批准".equals(order.path("status").asText()) && actor.permissions().containsAll(Set.of("business.read", "business.write"))) {
          if (identities == null) identities = jushuitan.submitterIdentities();
          var creator = submitters.get(id);
          var identity = identities.byAccount().get(actor.name());
          summary.put("canSubmitForOrder", creator != null && creator.account().equals(actor.name())
              && identity != null && identity.matches(actor.name()));
        }
        shipments.set(id, summary);
      }
    }
    if (!rows.isEmpty()) {
      var ids = new LinkedHashMap<String, ObjectNode>();
      for (var row : rows) ids.put(row.path("id").asText(), (ObjectNode) row);
      for (var draft : db.rows("SELECT order_id,actor_name FROM order_edit_confirmations WHERE status='DRAFT' AND order_id IN ("
          + String.join(",",Collections.nCopies(ids.size(),"?")) + ")", ids.keySet().toArray())) {
        var row = ids.get(draft.get("order_id"));
        if (row != null && "已批准".equals(row.path("status").asText())) row.put("editDraftBy",draft.get("actor_name").toString());
      }
    }
    annotateNotes(rows);
    result.set("summary", summary(snapshot, filters.type()));
    result.set("options", options(snapshot.state(), actor));
    return result;
  }

  // Never send the editor snapshot, unrelated customers, catalog, or approval history to an order reader.
  public ObjectNode detail(String id, Actor actor) {
    actor.requireOrderRead();
    var state = business.state();
    var order = currentOrder(state, id, actor);
    var result = db.object().put("displayOnly", true);
    var view = projectOrder(order);
    OrderSubmitter.annotate(view, OrderSubmitter.load(db, List.of(id)).get(id));
    result.set("order", view);
    for (String key : List.of("freight", "freightMode", "previousOrderNumbers"))
      if (order.has(key)) view.set(key, order.path(key));
    if (order.path("paymentDetails").isArray()) {
      var payments = view.putArray("paymentDetails");
      for (var payment : order.path("paymentDetails")) payments.add(project(payment, List.of("method", "amount", "receiptDate")));
    }
    if (order.has("settlement")) view.set("settlement", project(order.path("settlement"),
        List.of("cycle", "periodStart", "periodEnd", "erpAmount", "adjustmentReason")));
    if (JushuitanDocumentService.isSettlement(order))
      view.set("settlementItems", SettlementItems.load(db, environment, actor, List.of(order)).getOrDefault(id, db.array()));
    for (var customer : state.path("customers"))
      if (order.hasNonNull("customerId") && order.path("customerId").equals(customer.path("id"))) {
        result.set("customer", project(customer, List.of("name", "entity")));
        break;
      }
    var productIds = new HashSet<String>();
    detailItems(order, view, productIds);
    var shipment = jushuitan.orderShipment(id, actor);
    if (shipment != null) {
      var shipping = project(shipment, SHIPMENT_FIELDS);
      var effective = shipment.path("effectiveOrder");
      if (effective.isObject()) {
        var execution = project(effective, List.of("total", "paid", "freight", "freightMode", "freeAmount", "note"));
        detailItems(effective, execution, productIds);
        shipping.set("effectiveOrder", execution);
      }
      var parcels = shipping.putArray("shipments");
      for (var parcel : shipment.path("shipments")) parcels.add(project(parcel, List.of("id", "company", "trackingNumber")));
      result.set("shipment", shipping);
    }
    var products = result.putArray("products");
    for (var product : state.path("products"))
      if (productIds.contains(product.path("id").asText()))
        products.add(project(product, List.of("id", "name", "jstSku", "code", "model")));
    return result;
  }

  private static JsonNode currentOrder(JsonNode state, String id, Actor actor) {
    for (var order : state.path("orders"))
      if (id.equals(order.path("id").asText()) && !deleted(order)
          && (TaxOrderAccess.visible(order, actor) || TaxOrderAccess.readOnlyTaxOrder(order, actor))) return order;
    throw new ApiException(404, "订单不存在");
  }

  private void detailItems(JsonNode source, ObjectNode target, Set<String> productIds) {
    if (!source.path("items").isArray()) return;
    var items = target.putArray("items");
    for (var item : source.path("items")) {
      items.add(project(item, List.of("product", "name", "sku", "model", "qty", "price", "discount")));
      if (item.hasNonNull("product")) productIds.add(item.path("product").asText());
    }
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public byte[] workbook(Filters input, boolean details, Actor actor) {
    actor.requireOrderRead();
    if (details && !actor.permissions().contains("business.read")) actor.require("order.items.read");
    var filters = input.validated();
    var snapshot = snapshot(actor, filters.descending());
    var orders = matching(snapshot, filters);
    var products = new HashMap<String, JsonNode>();
    if (details) for (var product : snapshot.state().path("products"))
      products.put(product.path("id").asText(), product);
    return OrderWorkbook.orders(orders, snapshot.shipments(), products,
        details ? SettlementItems.load(db, environment, actor, orders) : Map.of(), details);
  }

  /** CSV includes every matching order, independently of the currently displayed page. */
  public String export(Filters input, Actor actor) {
    actor.requireOrderRead();
    Filters filters = input.validated();
    Snapshot snapshot = snapshot(actor, filters.descending());
    StringBuilder csv = new StringBuilder("\uFEFF\"id\",\"owner\",\"type\",\"status\",\"customer\",\"total\",\"paid\",\"note\"");
    for (JsonNode order : matching(snapshot, filters)) {
      JsonNode shipment = snapshot.shipments().getOrDefault(order.path("id").asText(), db.object());
      JsonNode effective = shipment.path("effectiveOrder");
      List<JsonNode> values = List.of(db.tree(displayNumber(order)), order.path("owner"), order.path("type"), order.path("status"),
          order.path("customer"), (effective.hasNonNull("total") ? effective : order).path("total"),
          (!shipment.path("creditFulfillment").asBoolean() && effective.hasNonNull("paid") ? effective : order).path("paid"), order.path("note"));
      csv.append("\r\n").append(String.join(",", values.stream().map(OrderListService::csvCell).toList()));
    }
    return csv.toString();
  }

  // One query per visible page. Never send the reason, images or private Feishu IDs on the list.
  private void annotateNotes(ArrayNode rows) {
    var visible = new HashMap<String, ObjectNode>();
    for (var row : rows) if ("已批准".equals(row.path("status").asText()))
      visible.put(row.path("id").asText(), (ObjectNode) row);
    if (visible.isEmpty()) return;
    var sql = """
        SELECT order_id,status,JSON_UNQUOTE(JSON_EXTRACT(payload,'$.applicationStatus')) AS outcome,
          JSON_UNQUOTE(JSON_EXTRACT(payload,'$.kind')) AS kind
        FROM feishu_order_notes_approvals WHERE seq IN (
          SELECT MAX(seq) FROM feishu_order_notes_approvals WHERE order_id IN (
        """ + String.join(",", Collections.nCopies(visible.size(), "?")) + ") GROUP BY order_id,JSON_UNQUOTE(JSON_EXTRACT(payload,'$.kind')))";
    for (var match : db.rows(sql, visible.keySet().toArray())) {
      var row = visible.get(match.get("order_id"));
      if (row == null) continue;
      String result = switch (String.valueOf(match.get("outcome"))) {
        case "APPLIED" -> "备注变更已生效";
        case "STALE" -> "备注变更已失效";
        case "APPLY_BLOCKED" -> "备注变更待核对";
        default -> switch (String.valueOf(match.get("status"))) {
          case "REJECTED" -> "备注变更已驳回";
          case "CANCELED", "DELETED" -> "备注变更已撤回";
          case "FAILED", "UNKNOWN", "STALE" -> "备注变更待核对";
          default -> "备注变更审批中";
        };
      };
      if ("ORDER_EDIT".equals(match.get("kind"))) row.put("editApproval", result.replace("备注变更", "订单修改"));
      else row.put("notesApproval", result);
    }
  }

  private Snapshot snapshot(Actor actor, boolean descending) {
    var source = currentListState();
    JsonNode state = TaxOrderAccess.visibleState(source.state(), actor);
    var orders = source.sorted(descending);
    if (state != source.state()) {
      // visibleState keeps the original order nodes, including read-only tax orders.
      Set<JsonNode> visible = Collections.newSetFromMap(new IdentityHashMap<>());
      state.path("orders").forEach(visible::add);
      orders = orders.stream().filter(visible::contains).toList();
    }
    var shipments = new HashMap<String, JsonNode>();
    for (JsonNode shipment : jushuitan.orderListRecords())
      if (actor.permissions().contains("business.read") || JushuitanOrderAccess.shipmentAllowed(shipment, actor)) shipments.put(shipment.path("orderId").asText(), shipment);
    return new Snapshot(state, orders, shipments, source.searchText());
  }

  // Reuse the normalized read-only snapshot while the same persisted business
  // revision is current. Visibility and live shipment data are evaluated afresh.
  private ListState currentListState() {
    var previous = listState.get();
    var state = previous == null ? business.state() : business.state(previous.revision());
    if (previous != null && state.path("unchanged").asBoolean()) return previous;
    var current = new ListState(state, state.path("revision").asLong(-1), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    if (current.revision() >= 0) listState.compareAndSet(previous, current);
    return current;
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

  private List<JsonNode> matching(Snapshot snapshot, Filters filters) {
    var result = new ArrayList<JsonNode>();
    var encodedKeys = new HashMap<String, String>();
    for (JsonNode order : snapshot.orders()) {
      if (!typeMatches(order, filters.type()) || !exact(order, "customer", filters.customer())
          || !exact(order, "owner", filters.owner())) continue;
      if (FINANCE_REVIEW.equals(filters.status())) {
        var shipment = snapshot.shipments().get(order.path("id").asText());
        if (shipment == null || JushuitanConfirmation.excess(shipment, order).signum() <= 0) continue;
      } else if (!exact(order, "status", filters.status())) continue;
      if (!filters.updatedFrom().isEmpty() || !filters.updatedTo().isEmpty()) {
        String date = orderDate(order.path("updated").asText());
        if (date.isEmpty() || (!filters.updatedFrom().isEmpty() && date.compareTo(filters.updatedFrom()) < 0)
            || (!filters.updatedTo().isEmpty() && date.compareTo(filters.updatedTo()) > 0)) continue;
      }
      if (!filters.q().isEmpty() && !snapshot.searchText()
          .computeIfAbsent(order.path("id").asText(), id -> searchJson(order, encodedKeys))
          .contains(filters.q())) continue;
      result.add(order);
    }
    return result;
  }

  private ObjectNode projectOrder(JsonNode order) {
    ObjectNode result = project(order, ROW_FIELDS);
    if (order.path("attachments").isArray()) {
      var attachments = result.putArray("attachments");
      for (JsonNode attachment : order.path("attachments")) attachments.add(project(attachment, List.of("url", "name")));
    }
    if (order.path("settlement").isObject()) result.set("settlement", project(order.path("settlement"), List.of("cycle")));
    if (order.path("legacySource").isObject()) {
      var legacy = project(order.path("legacySource"), List.of("system", "reportingExcluded", "paidBaseline",
          "cutoffDate", "workflowCompleted", "originalAppApprovalStatus", "originalCollectionStatus"));
      if (order.path("legacySource").path("issues").isArray()) {
        var issues = legacy.putArray("issues"); order.path("legacySource").path("issues").forEach(issue -> issues.addNull());
      }
      result.set("legacySource", legacy);
    }
    if (order.path("approvalDraft").isObject()) result.set("approvalDraft", project(order.path("approvalDraft"),
        List.of("creditFulfillment", "shopId", "shopName", "warehouseId", "warehouseName", "logisticsMode", "logisticsCode", "logisticsCompany")));
    return result;
  }

  private ObjectNode projectShipment(JsonNode shipment, JsonNode order) {
    ObjectNode result = project(shipment, SHIPMENT_FIELDS);
    if (shipment.at("/amendment/submitterConfirmed").booleanValue())
      result.set("amendment",project(shipment.path("amendment"),List.of("status","submitterConfirmed")));
    var difference = shipment.path("externalDifference");
    if (shipment.hasNonNull("externalDifference")) {
      var flag = result.putObject("externalDifference").put("present", true);
      if (JushuitanConfirmation.excess(shipment, order).signum() > 0) flag.put("financeReview", true);
    }
    var approval = shipment.path("externalApproval");
    // A later ERP edit can replace the difference while the previous approval is still pending.
    if (approval.isObject() && !knownMismatch(difference.path("id"), approval.path("changeId"))
        && !knownMismatch(difference.path("fingerprint"), approval.path("fingerprint"))) {
      var status = db.object();
      for (String field : List.of("status", "applicationStatus", "approvalMode"))
        if (approval.path(field).isTextual()) status.put(field, approval.path(field).textValue());
      if (!status.isEmpty()) result.set("externalApproval", status);
    }
    if (shipment.path("effectiveOrder").isObject()) result.set("effectiveOrder", project(shipment.path("effectiveOrder"), List.of("total", "paid")));
    return result;
  }

  private static boolean knownMismatch(JsonNode left, JsonNode right) {
    String a = left.asText(""), b = right.asText("");
    return !a.isBlank() && !b.isBlank() && !a.equals(b);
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
        require(AMOUNT.matcher(amount.asText()).matches(), "invalid summary amount");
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
    var statuses = new LinkedHashSet<>(List.of("草稿", "审批中", "已批准", FINANCE_REVIEW));
    if (!actor.shopRestricted() && actor.permissions().contains("system.manage")) {
      for (var row : db.rows("SELECT COALESCE(p.display_name,u.name) AS displayName FROM users u"
          + " LEFT JOIN user_profiles p ON p.name=u.name WHERE COALESCE(p.status,'启用')='启用' ORDER BY u.name")) {
        Object name = row.get("displayName"); if (name != null && !name.toString().isEmpty()) owners.add(name.toString());
      }
    }
    if (!actor.shopRestricted() && actor.permissions().contains("business.read"))
      for (JsonNode customer : state.path("customers")) add(customers, customer.path("name"));
    for (JsonNode order : state.path("orders")) {
      if (!actor.permissions().contains("business.read") && deleted(order)) continue;
      add(customers, order.path("customer")); add(owners, order.path("owner")); add(statuses, order.path("status"));
    }
    if (!actor.shopRestricted() && actor.permissions().contains("business.read"))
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
  private String searchJson(JsonNode value, Map<String, String> encodedKeys) {
    var result = new StringBuilder();
    appendSearchJson(result, value, encodedKeys);
    return result.toString().toLowerCase(Locale.ROOT);
  }

  private void appendSearchJson(StringBuilder result, JsonNode value, Map<String, String> encodedKeys) {
    if (value.isNumber()) {
      result.append(javascriptNumber(value));
      return;
    }
    if (value.isArray()) {
      result.append('[');
      boolean first = true;
      for (var child : value) {
        if (!first) result.append(',');
        appendSearchJson(result, child, encodedKeys);
        first = false;
      }
      result.append(']');
      return;
    }
    if (value.isObject()) {
      var indexed = new TreeMap<Long, Map.Entry<String, JsonNode>>();
      var named = new ArrayList<Map.Entry<String, JsonNode>>();
      for (var field : value.properties()) {
        String key = field.getKey();
        if (INDEX_KEY.matcher(key).matches() && Long.parseLong(key) < 4294967295L) indexed.put(Long.parseLong(key), field);
        else named.add(field);
      }
      result.append('{');
      boolean first = true;
      var fields = new ArrayList<>(indexed.values());
      fields.addAll(named);
      for (var field : fields) {
        if (!first) result.append(',');
        result.append(encodedKeys.computeIfAbsent(field.getKey(), db::encode)).append(':');
        appendSearchJson(result, field.getValue(), encodedKeys);
        first = false;
      }
      result.append('}');
      return;
    }
    result.append(db.encode(value));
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
  static Instant creationTime(String value) {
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

  private static final java.time.format.DateTimeFormatter EXPORT_TIME =
      java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(SHANGHAI);

  static String exportTime(String value) {
    if (value.length() <= 10) return value;
    var instant = creationTime(value);
    return instant == null ? value : EXPORT_TIME.format(instant);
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
