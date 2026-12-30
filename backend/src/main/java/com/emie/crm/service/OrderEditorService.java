package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Compact transport only. BusinessService remains the financial and workflow validation boundary. */
@Service
public class OrderEditorService {
  private static final Set<String> ENVELOPE = Set.of("requestId", "order", "baseOrderEtag", "references", "approval");
  private static final Set<String> WRITABLE = Set.of("accessShopId", "type", "owner", "customerId", "items", "total", "freight", "freightMode", "note",
      "attachments", "approvalDraft", "paymentDetails", "method", "taxDeclaration", "status");
  private static final Set<String> ORDER_FIELDS = Set.of("accessShopId", "id", "orderNumber", "previousOrderNumbers", "aliases", "type", "owner",
      "customerId", "customer", "items", "total", "paid", "note", "attachments", "approvalDraft", "paymentDetails", "method",
      "taxDeclaration", "status", "created", "updated", "source", "settlement", "legacySource", "deletedAt", "approvalRequestId",
      "freight", "freightMode", "freeAmount", "customerAssociationUnresolved");
  private static final List<String> CUSTOMER = List.of("id", "name", "entity", "owner", "contact", "phone");
  private static final List<String> PRODUCT = List.of("id", "name", "code", "jstSku", "source", "jstEnvironment", "enabled",
      "historicalOnly", "model", "category", "unit", "price");
  private static final Set<String> WORKFLOW_VOLATILE = Set.of("updatedAt", "checkedAt", "startedAt", "nextAttemptAt", "leaseUntil",
      "events", "messages", "attempts", "message", "lastError", "updated");
  private static final Set<String> MONEY_KEYS = Set.of("total", "paid", "qty", "price", "freight", "freeAmount", "amount", "balance");
  private static final Set<String> WHOLE_DOCUMENT = Set.of("data", "state", "orders", "customers", "products");
  private static final Set<String> DRAFT_FIELDS = Set.of("recipientName", "recipientPhone", "recipientAddress", "recipientProvince",
      "recipientCity", "recipientDistrict", "warehouseId", "warehouseName", "shopId", "shopName", "creditFulfillment",
      "logisticsMode", "logisticsCode", "logisticsCompany", "receiptDate", "discounts");
  private static final Set<String> APPROVAL_FIELDS = new HashSet<>(DRAFT_FIELDS);
  static { APPROVAL_FIELDS.addAll(Set.of("paymentDetails", "retryVersion", "originalVersion", "retryOriginal")); }
  private static final String CONFLICT = "订单或所选资料已更新，请保留填写内容，刷新后核对";
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  @Value("${CRM_JST_ENV:sandbox}") private String environment = "sandbox";
  private final CrmRepository db;
  private final BusinessService business;
  private final FeishuSalesApprovalService approvals;
  private final JushuitanService jst;
  private final TransactionTemplate tx;
  private final AtomicReference<EditorReferences> referenceCache = new AtomicReference<>();

  private record EditorReferences(JsonNode customerSource, JsonNode productSource, ObjectNode data, String etag) {}

  public OrderEditorService(CrmRepository db, BusinessService business, FeishuSalesApprovalService approvals,
      JushuitanService jst, PlatformTransactionManager manager) {
    this.db = db; this.business = business; this.approvals = approvals; this.jst = jst;
    this.tx = new TransactionTemplate(manager);
  }

  @Transactional(readOnly = true)
  public ObjectNode context(String orderId, Actor actor) {
    return context(orderId, null, actor);
  }

  @Transactional(readOnly = true)
  public ObjectNode context(String orderId, String knownReferences, Actor actor) {
    actor.require("business.read");
    var state = current(false);
    var order = orderId == null || orderId.isBlank() ? null : requiredOrder(state, orderId, actor);
    var flow = order == null ? Workflow.empty() : workflow(orderId, false);
    var result = db.object().put("editorContext", true).put("displayOnly", true).put("revision", state.path("revision").asLong());
    result.set("order", order == null ? NullNode.instance : business.editorOrderView(state, order));
    result.set("orderEtag", order == null ? NullNode.instance : TextNode.valueOf(orderEtag(order, flow)));
    var references = editorReferences(state);
    result.put("referencesEtag", references.etag());
    if (references.etag().equals(knownReferences)) result.put("referencesUnchanged", true);
    else result.setAll(references.data().deepCopy());
    var owners = new TreeSet<String>();
    for (var customer : references.data().path("customers")) addOwner(owners, customer);
    for (var visible : state.path("orders")) if (TaxOrderAccess.visible(visible, actor)) addOwner(owners, visible);
    var ownerRows = result.putArray("owners"); owners.forEach(ownerRows::add);
    if (order != null) {
      OrderSubmitter.annotate(result, OrderSubmitter.load(db, List.of(orderId)).get(orderId));
      workflowView(result, state, order, flow, actor);
    }
    return result;
  }

  @Transactional(readOnly = true)
  public ObjectNode recentRecipient(String customerId, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    require(!customerId.isBlank() && customerId.length() <= 191, "请选择有效客户");
    var result = db.object();
    result.putNull("recipient");
    Instant latest = null;
    for (var row : db.rows("""
        SELECT j.order_data, JSON_EXTRACT(sj.payload,'$.effectiveOrder.approvalDraft') AS effective_recipient
        FROM state s JOIN JSON_TABLE(s.payload, '$.orders[*]' COLUMNS(
          ord FOR ORDINALITY, id VARCHAR(191) PATH '$.id', customer_id VARCHAR(191) PATH '$.customerId',
          order_type VARCHAR(32) PATH '$.type', order_status VARCHAR(32) PATH '$.status', order_data JSON PATH '$'
        )) j ON TRUE
        LEFT JOIN jst_shipments sj ON BINARY sj.order_id=BINARY j.id AND sj.payload->>'$.environment'=?
        WHERE s.id=1 AND BINARY j.customer_id=BINARY ? AND j.order_type='销售订单' AND j.order_status='已批准'
        ORDER BY j.ord
        """, environment, customerId)) {
      var order = db.parse(row.get("order_data").toString());
      if (order.hasNonNull("deletedAt") || BusinessService.isTaxDeclaration(order)
          || "jushuitan-settlement".equals(order.path("source").asText())
          || !TaxOrderAccess.visible(order, actor)) continue;
      var created = OrderListService.creationTime(order.path("created").asText());
      if (created == null || latest != null && !created.isAfter(latest)) continue;
      var effective = db.parse(Objects.toString(row.get("effective_recipient"), null));
      var draft = effective.isObject() ? effective : order.path("approvalDraft");
      if (List.of("recipientName", "recipientPhone", "recipientAddress").stream()
          .anyMatch(key -> !draft.path(key).isTextual() || draft.path(key).asText().isBlank())) continue;
      var recipient = db.object();
      for (String key : List.of("recipientName", "recipientPhone", "recipientProvince",
          "recipientCity", "recipientDistrict", "recipientAddress")) {
        if (draft.path(key).isTextual()) recipient.put(key, draft.path(key).asText());
      }
      result.set("recipient", recipient);
      latest = created;
    }
    return result;
  }

  // Catalog contents are shared by authorized business editors. The selected
  // order, workflow, and per-actor owner choices are always read separately.
  String referenceVersion(JsonNode state) { return editorReferences(state).etag(); }

  private EditorReferences editorReferences(JsonNode state) {
    var rawCustomers = state.path("customers"); var rawProducts = state.path("products");
    var previous = referenceCache.get();
    if (previous != null && previous.customerSource().equals(rawCustomers) && previous.productSource().equals(rawProducts))
      return previous;
    var data = db.object();
    var customers = data.putArray("customers"); var products = data.putArray("products");
    var tokens = data.putObject("referenceEtags");
    var customerTokens = tokens.putObject("customers"); var productTokens = tokens.putObject("products");
    for (var customer : rawCustomers) {
      var projected = project(customer, CUSTOMER); customers.add(projected);
      customerTokens.put(customer.path("id").asText(), token(projected));
    }
    for (var product : rawProducts) {
      var projected = project(product, PRODUCT); products.add(projected);
      productTokens.put(product.path("id").asText(), token(projected));
    }
    // The ordered token maps already bind each projected row and its ID.
    // Hash them directly instead of serializing and hashing the entire catalog again.
    var current = new EditorReferences(rawCustomers, rawProducts, data, "ref1-" + hash(tokens));
    referenceCache.compareAndSet(previous, current);
    return current;
  }

  public ObjectNode draft(String orderId, JsonNode input, Actor actor) { return command("draft", orderId, input, actor); }
  public ObjectNode submit(String orderId, JsonNode input, Actor actor) { return command("submit", orderId, input, actor); }

  @Transactional(readOnly = true)
  public ObjectNode request(String orderId, String requestId, Actor actor) {
    actor.require("business.read"); identity(orderId, requestId);
    var record = ledger(actor, requestId, false);
    var state = current(false);
    var existing = find(state.path("orders"), orderId);
    if (existing != null) TaxOrderAccess.requireVisible(existing, actor);
    if (record == null) {
      if (existing == null && db.rows("SELECT order_number FROM order_number_reservations WHERE order_number=? AND actor_name=?",
          orderId, actor.name()).isEmpty()) throw new ApiException(404, "订单不存在");
      return db.object().put("compact", true).put("found", false).put("requestId", requestId);
    }
    if (!orderId.equals(record.path("orderId").asText())) throw new ApiException(404, "未找到本次订单请求");
    TaxOrderAccess.requireVisible(record.path("result").path("order"), actor);
    var order = requiredOrder(state, orderId, actor);
    return compact(state, order, workflow(orderId, false), actor, requestId).put("found", true);
  }

  private ObjectNode command(String operation, String orderId, JsonNode input, Actor actor) {
    actor.require("business.read"); actor.require("business.write");
    validate(input); String requestId = input.path("requestId").asText(); identity(orderId, requestId);
    require(orderId.equals(input.path("order").path("id").asText()), "订单编号与请求不一致");
    String hash = commandHash(operation, orderId, input);
    // Fast durable reuse is before reference checks and any external preparation. Never lock ledger before state.
    var recorded = ledger(actor, requestId, false);
    if (recorded != null) {
      match(recorded, operation, orderId, hash);
      var state = current(false); var order = requiredOrder(state, orderId, actor);
      TaxOrderAccess.requireVisible(recorded.path("result").path("order"), actor);
      return compact(state, order, workflow(orderId, false), actor, requestId);
    }
    FeishuSalesApprovalService.EditorPreparation prepared = null;
    if ("submit".equals(operation)) {
      var state = current(false); var previous = find(state.path("orders"), orderId);
      if (previous != null) TaxOrderAccess.requireVisible(previous, actor);
      var flow = workflow(orderId, false);
      if (!approvals.reusableEditor(state, orderId, input.path("order"), input.path("approval"), requestId, actor)) {
        preconditions(state, previous, flow, input);
        var proposed = mergeOrder(previous, input.path("order"), operation, requestId, actor);
        selectedReferences(state, proposed, input.path("references"));
        prepared = approvals.prepareEditor(proposed, input.path("approval"), actor);
      }
    }
    final var preparation = prepared;
    return tx.execute(transaction -> {
      var state = current(true);
      var record = ledger(actor, requestId, true);
      var previous = find(state.path("orders"), orderId);
      if (previous != null) TaxOrderAccess.requireVisible(previous, actor);
      if (record != null) {
        match(record, operation, orderId, hash);
        TaxOrderAccess.requireVisible(record.path("result").path("order"), actor);
        return compact(state, requiredOrder(state, orderId, actor), workflow(orderId, false), actor, requestId);
      }
      var flow = workflow(orderId, true);
      if ("submit".equals(operation) && approvals.reusableEditor(state, orderId, input.path("order"), input.path("approval"), requestId, actor)) {
        var result = compact(state, requiredOrder(state, orderId, actor), flow, actor, requestId);
        db.jdbc().update("INSERT INTO order_editor_requests(actor_name,request_id,order_id,operation,payload_hash,result) VALUES(?,?,?,?,?,?)",
            actor.name(), requestId, orderId, operation, hash, db.encode(result));
        return result;
      }
      if ("submit".equals(operation) && preparation == null) throw conflict();
      preconditions(state, previous, flow, input);
      var proposed = mergeOrder(previous, input.path("order"), operation, requestId, actor);
      if (notesOnly(operation, input)) {
        require(previous != null && input.path("references").path("customer").isNull()
            && input.path("references").path("products").isArray() && input.path("references").path("products").isEmpty(),
            "备注和附件请求格式无效");
      } else selectedReferences(state, proposed, input.path("references"));
      if (preparation != null) OrderWarehouse.apply(proposed, preparation.warehouse());
      // The save core copies its input before mutation. Only replace the outer array here.
      var visible = (ObjectNode) TaxOrderAccess.visibleState(state, actor);
      var data = db.object();
      data.setAll(visible);
      var orders = data.putArray("orders");
      if (previous == null) orders.add(proposed);
      for (var order : visible.path("orders"))
        orders.add(orderId.equals(order.path("id").asText()) ? proposed : order);
      var body = db.object().put("revision", state.path("revision").asLong()); body.set("data", data);
      var saved = business.saveEditorLocked(body, actor, "submit".equals(operation) ? orderId : "", state);
      if (preparation != null) approvals.queueEditorLocked(state, saved, orderId, input.path("approval"), actor, preparation);
      var result = compact(saved, requiredOrder(saved, orderId, actor), workflow(orderId, false), actor, requestId);
      db.jdbc().update("INSERT INTO order_editor_requests(actor_name,request_id,order_id,operation,payload_hash,result) VALUES(?,?,?,?,?,?)",
          actor.name(), requestId, orderId, operation, hash, db.encode(result));
      if (preparation != null) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override public void afterCommit() { approvals.dispatchQueued(orderId); }
      });
      return result;
    });
  }

  private void preconditions(JsonNode state, JsonNode order, Workflow flow, JsonNode input) {
    if (order != null && order.hasNonNull("deletedAt")) throw new ApiException(404, "订单不存在");
    var supplied = input.path("baseOrderEtag");
    if (order == null) {
      require(OrderNumberService.isShortNumber(input.path("order").path("id").asText()), "新订单须使用已预留的订单编号");
      if (!supplied.isNull()) throw conflict();
    } else if (!supplied.isTextual() || !supplied.asText().equals(orderEtag(order, flow))) throw conflict();
  }

  private ObjectNode mergeOrder(JsonNode old, JsonNode incoming, String operation, String requestId, Actor actor) {
    if (old == null) require(!incoming.hasNonNull("source") && !incoming.hasNonNull("legacySource")
        && !incoming.hasNonNull("settlement") && !incoming.hasNonNull("deletedAt"), "历史或结算记录须使用专用入口");
    ObjectNode next = old == null ? db.object().put("id", incoming.path("id").asText()) : old.deepCopy();
    for (String key : WRITABLE) if (!key.equals("status") && incoming.has(key)) next.set(key, incoming.path(key).deepCopy());
    if (old != null && incoming.has("type") && !old.path("type").equals(next.path("type"))) {
      if (!"预收款订单".equals(next.path("type").asText()) && !incoming.has("paymentDetails")) next.remove("paymentDetails");
      if (!"销售订单".equals(next.path("type").asText()) && !incoming.has("taxDeclaration")) next.remove("taxDeclaration");
    }
    if (!incoming.has("freight") && JushuitanCreditPushPolicy.ordinary(old) && !JushuitanCreditPushPolicy.ordinary(next))
      next.remove(List.of("freight", "freightMode"));
    if (BusinessService.isTaxDeclaration(next)) TaxOrderAccess.requireDeclaration(actor);
    if (incoming.has("paid") && (!incoming.path("paid").isNumber()
        || incoming.path("paid").decimalValue().compareTo(old == null ? BigDecimal.ZERO : old.path("paid").decimalValue()) != 0))
      throw new ApiException("请通过登记收款更新实际收款金额");
    String prior = old == null ? "草稿" : old.path("status").asText();
    String requested = incoming.path("status").asText(prior);
    require(!"已批准".equals(requested) || "已批准".equals(prior), "订单须通过原审批流程批准");
    next.put("status", "submit".equals(operation) ? "审批中" : old == null || "草稿".equals(requested) ? "草稿" : prior);
    String now = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).format(STAMP);
    if (old == null) next.put("created", now).put("paid", 0);
    next.put("updated", now);
    if ("submit".equals(operation)) next.put("approvalRequestId", requestId);
    return next;
  }

  private void selectedReferences(JsonNode state, ObjectNode order, JsonNode refs) {
    require(refs.isObject() && refs.path("products").isArray(), "订单引用版本缺失，请重新打开编辑器");
    String customerId = order.path("customerId").asText();
    if (!customerId.isBlank()) {
      var ref = refs.path("customer"); var customer = find(state.path("customers"), customerId);
      if (customer == null || !customerId.equals(ref.path("id").asText())
          || !token(project(customer, CUSTOMER)).equals(ref.path("etag").asText())) throw conflict();
      order.put("customer", customer.path("name").asText());
    } else require(refs.path("customer").isMissingNode() || refs.path("customer").isNull(), "客户引用版本无效");
    var tokens = new HashMap<String, String>();
    for (var ref : refs.path("products")) require(ref.isObject() && ref.path("id").isTextual() && ref.path("etag").isTextual()
        && tokens.put(ref.path("id").asText(), ref.path("etag").asText()) == null, "商品引用版本无效或重复");
    var selected = new HashSet<String>(); order.path("items").forEach(item -> selected.add(item.path("product").asText()));
    if (!tokens.keySet().equals(selected)) throw conflict();
    for (String id : selected) {
      var product = find(state.path("products"), id);
      if (product == null || !token(project(product, PRODUCT)).equals(tokens.get(id))) throw conflict();
    }
  }

  private JsonNode current(boolean lock) {
    var state = db.state(lock); require(state != null && state.isObject(), "CRM业务数据未初始化"); return state;
  }

  private ObjectNode ledger(Actor actor, String requestId, boolean lock) {
    var rows = db.rows("SELECT order_id,operation,payload_hash,result FROM order_editor_requests WHERE actor_name=? AND request_id=?"
        + (lock ? " FOR UPDATE" : ""), actor.name(), requestId);
    if (rows.isEmpty()) return null;
    var row = rows.getFirst();
    var result = db.object().put("orderId", row.get("order_id").toString()).put("operation", row.get("operation").toString())
        .put("hash", row.get("payload_hash").toString()); result.set("result", db.parse(row.get("result").toString())); return result;
  }

  private void match(JsonNode record, String operation, String orderId, String hash) {
    if (!orderId.equals(record.path("orderId").asText()) || !operation.equals(record.path("operation").asText())
        || !hash.equals(record.path("hash").asText())) throw new ApiException(409, "本次请求编号已用于其他订单操作，请核对原请求");
  }

  private ObjectNode compact(JsonNode state, JsonNode order, Workflow flow, Actor actor, String requestId) {
    var result = db.object().put("compact", true).put("requestId", requestId).put("revision", state.path("revision").asLong())
        .put("orderEtag", orderEtag(order, flow)); result.set("order", business.editorOrderView(state, order));
    var approval = approvals.editorRecord(flow.approval(), order, actor); if (approval != null) result.set("approval", approval);
    return result;
  }

  private void workflowView(ObjectNode result, JsonNode state, JsonNode order, Workflow flow, Actor actor) {
    var approval = approvals.editorRecord(flow.approval(), order, actor); if (approval != null) result.set("approval", approval);
    var shipment = jst.editorRecord(flow.shipment(), state, actor); if (shipment != null) result.set("shipment", shipment);
    if (flow.tax() != null) result.set("taxTransfer", flow.tax());
  }

  private record Workflow(JsonNode approval, JsonNode shipment, JsonNode credit, JsonNode revision, JsonNode tax, List<JsonNode> receipts) {
    static Workflow empty() { return new Workflow(null, null, null, null, null, List.of()); }
  }

  private Workflow workflow(String id, boolean lock) {
    String suffix = lock ? " FOR UPDATE" : "";
    var approval = payload("SELECT payload FROM feishu_order_approvals WHERE order_id=?" + suffix, id);
    var shipment = payload("SELECT payload FROM jst_shipments WHERE order_id=?" + suffix, id);
    var credit = payload("SELECT payload FROM jst_credit_pushes WHERE order_id=?" + suffix, id);
    var revision = payload("SELECT payload FROM order_revisions WHERE order_id=? ORDER BY revision_no DESC LIMIT 1" + suffix, id);
    var tax = payload("SELECT JSON_OBJECT('orderId',order_id,'requestId',JSON_EXTRACT(payload,'$.requestId'),"
        + "'status',JSON_EXTRACT(payload,'$.status'),'message',JSON_EXTRACT(payload,'$.message'),"
        + "'targetOrderId',JSON_EXTRACT(payload,'$.targetOrderId'),'approvalStatus',JSON_EXTRACT(payload,'$.approvalStatus'),"
        + "'domesticApprovalStatus',JSON_EXTRACT(payload,'$.domesticApprovalStatus')) AS payload FROM overseas_tax_transfers WHERE order_id=?" + suffix, id);
    var receipts = new ArrayList<JsonNode>();
    for (var row : db.rows("SELECT payload FROM feishu_receipt_approvals WHERE status IN ('QUEUED','SUBMITTING','UNKNOWN','PENDING')"
        + " OR (status='APPROVED' AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.booked')),'false')<>'true') ORDER BY id" + suffix)) {
      var batch = db.parse(row.get("payload").toString());
      for (var allocation : batch.path("allocations")) if (id.equals(allocation.path("orderId").asText())) { receipts.add(batch); break; }
    }
    return new Workflow(approval, shipment, credit, revision, tax, receipts);
  }

  private JsonNode payload(String sql, String id) {
    var rows = db.rows(sql, id); return rows.isEmpty() ? null : db.parse(rows.getFirst().get("payload").toString());
  }

  record NotesContext(JsonNode original, String etag) {}

  NotesContext notesContext(JsonNode order, boolean lock) {
    return changeContext(order, lock, false);
  }

  NotesContext changeContext(JsonNode order, boolean lock, boolean edit) {
    require("已批准".equals(order.path("status").asText()) && !order.hasNonNull("deletedAt"), "仅已批准订单可提交变更审批");
    require(!BusinessService.isTaxDeclaration(order), "国内已批准的海外退税订单已冻结");
    require(!LegacyHistoryPolicy.completed(order), "已结清的历史订单只读");
    var flow = workflow(order.path("id").asText(), lock);
    if (edit) {
      require(JushuitanCreditPushPolicy.ordinary(order) && !LegacyHistoryPolicy.imported(order),
          "仅普通国内销售订单可申请修改商品和金额");
      require(flow.shipment() == null, "已有聚水潭发货记录，请重新打开修改订单并核对执行版本");
      require(flow.tax() == null && flow.revision() == null, "订单已有转交或修订记录，请核对原执行任务");
    }
    var original = flow.approval();
    require(original != null && "APPROVED".equals(original.path("status").asText())
        && order.path("id").equals(original.path("orderId")) && !original.path("instanceCode").asText().isBlank(),
        edit ? "未找到原订单已通过的飞书审批，无法发起修改" : "未找到原订单已通过的飞书审批，不能直接修改备注或附件");
    if (edit) UnsentOrderEdit.requireEditable(db, order, original, flow.credit(), lock);
    require(!original.hasNonNull("nativeModificationPending") && !original.hasNonNull("cancelRequestedBy")
        && flow.receipts().isEmpty(), "请先处理原订单的变更、撤回或收款审批");
    var shipment = flow.shipment();
    if (shipment != null) {
      var external = shipment.path("externalApproval");
      boolean authorizedShipmentChange = "SHIPMENT_ACTION".equals(external.path("approvalMode").asText())
          && "AUTHORIZED".equals(external.path("applicationStatus").asText())
          && external.path("baselineEditVersion").equals(shipment.path("editVersion"));
      require(!shipment.path("busy").asBoolean() && !shipment.hasNonNull("externalDifference")
          && !FeishuOrderNotesApprovalService.pending(external) && !authorizedShipmentChange
          && (!shipment.path("change").isObject() || Set.of("CONFIRMED", "REJECTED").contains(shipment.at("/change/status").asText()))
          && (!shipment.path("amendment").isObject() || Set.of("COMPLETE", "ABANDONED").contains(shipment.at("/amendment/status").asText())),
          "请先处理聚水潭订单变更或待核对差异");
    }
    return new NotesContext(original, orderEtag(order, flow));
  }

  private String orderEtag(JsonNode order, Workflow flow) {
    var value = db.object(); var content = (ObjectNode) order.deepCopy(); content.remove("updated"); value.set("order", content);
    value.set("approval", semantic(flow.approval(), List.of("status", "uuid", "instanceCode", "cancelRequestedBy", "orderSnapshot")));
    value.set("shipment", semantic(flow.shipment(), List.of("soId", "oId", "status", "creditFulfillment", "accountingMode",
        "upstreamAttempted", "confirmedRejected", "request", "effectiveOrder", "change", "amendment", "externalDifference", "executionApproval")));
    value.set("credit", semantic(flow.credit(), List.of("status", "soId", "oId", "environment", "approvalUuid", "instanceCode",
        "submissionId", "policyVersion", "attempted", "orderSnapshot", "authorizationId", "shippingAddressAuthorization")));
    value.set("revision", semantic(flow.revision(), List.of("id", "status", "revisionNo", "newSoId", "originType")));
    value.set("tax", semantic(flow.tax(), List.of("status", "requestId", "targetOrderId", "approvalStatus", "domesticApprovalStatus")));
    var receipts = value.putArray("receipts");
    for (var receipt : flow.receipts()) receipts.add(semantic(receipt, List.of("id", "status", "uuid", "allocations", "amount", "customerId")));
    return token(value);
  }

  private static JsonNode semantic(JsonNode value, List<String> fields) {
    return value == null ? NullNode.instance : withoutWorkflowMetadata(project(value, fields));
  }

  private static JsonNode withoutWorkflowMetadata(JsonNode value) {
    if (value.isObject()) {
      var result = JsonNodeFactory.instance.objectNode();
      value.properties().forEach(entry -> { if (!WORKFLOW_VOLATILE.contains(entry.getKey())) result.set(entry.getKey(), withoutWorkflowMetadata(entry.getValue())); });
      return result;
    }
    if (value.isArray()) { var result = JsonNodeFactory.instance.arrayNode(); value.forEach(child -> result.add(withoutWorkflowMetadata(child))); return result; }
    return value;
  }

  static ObjectNode project(JsonNode value, List<String> fields) {
    var result = JsonNodeFactory.instance.objectNode();
    for (String key : fields) if (value.has(key)) result.set(key, value.path(key).deepCopy()); return result;
  }

  static String commandHash(String operation, String orderId, JsonNode input) {
    var value = JsonNodeFactory.instance.objectNode().put("version", 1).put("operation", operation).put("orderId", orderId);
    value.set("order", input.path("order")); value.set("approval", input.path("approval"));
    return hash(canonical(value, ""));
  }

  static String token(JsonNode value) { return "oe1-" + hash(canonical(value, "")); }

  private static String hash(JsonNode value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8))); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  private static JsonNode canonical(JsonNode value, String key) {
    if (value.isObject()) {
      var sorted = new TreeMap<String, JsonNode>(); value.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
      var result = JsonNodeFactory.instance.objectNode(); sorted.forEach((name, child) -> result.set(name, canonical(child, name))); return result;
    }
    if (value.isArray()) { var result = JsonNodeFactory.instance.arrayNode(); value.forEach(child -> result.add(canonical(child, key))); return result; }
    if (value.isNumber()) return DecimalNode.valueOf(value.decimalValue().stripTrailingZeros());
    if (MONEY_KEYS.contains(key) && value.isTextual() && value.asText().length() <= 40 && value.asText().matches("-?[0-9]+(?:\\.[0-9]+)?"))
      return DecimalNode.valueOf(new BigDecimal(value.asText()).stripTrailingZeros());
    return value;
  }

  private static void validate(JsonNode input) {
    require(input.isObject(), "订单请求格式无效");
    input.fieldNames().forEachRemaining(key -> require(ENVELOPE.contains(key), "订单接口仅接受当前订单，不能提交完整业务数据"));
    require(input.path("order").isObject() && input.has("baseOrderEtag"), "订单请求或编辑版本缺失");
    input.path("order").fieldNames().forEachRemaining(key -> require(ORDER_FIELDS.contains(key), "订单字段无效：" + key));
    require(input.path("approval").isMissingNode() || input.path("approval").isObject(), "审批信息格式无效");
    rejectWholeDocument(input.path("order")); rejectWholeDocument(input.path("approval"));
    fields(input.path("order").path("approvalDraft"), DRAFT_FIELDS);
    fields(input.path("approval"), APPROVAL_FIELDS);
    rows(input.path("order").path("items"), Set.of("product", "qty", "price", "approvalDiscount"));
    rows(input.path("order").path("paymentDetails"), Set.of("lineNo", "method", "amount", "receiptDate"));
    rows(input.path("approval").path("paymentDetails"), Set.of("lineNo", "method", "amount", "receiptDate"));
    var refs = input.path("references");
    require(refs.isObject(), "订单引用版本缺失，请重新打开编辑器");
    refs.fieldNames().forEachRemaining(key -> require(Set.of("customer", "products").contains(key), "订单引用字段无效"));
    fields(refs.path("customer"), Set.of("id", "etag")); rows(refs.path("products"), Set.of("id", "etag"));
  }

  private static boolean notesOnly(String operation, JsonNode input) {
    if (!"draft".equals(operation) || (!input.path("order").has("note") && !input.path("order").has("attachments"))) return false;
    var names = new HashSet<String>(); input.path("order").fieldNames().forEachRemaining(names::add);
    return Set.of("id", "note", "attachments").containsAll(names);
  }

  private static void rejectWholeDocument(JsonNode value) {
    if (value.isObject()) value.properties().forEach(entry -> {
      require(!WHOLE_DOCUMENT.contains(entry.getKey()), "订单接口不能包含嵌套的完整业务数据"); rejectWholeDocument(entry.getValue());
    });
    else if (value.isArray()) value.forEach(OrderEditorService::rejectWholeDocument);
  }

  private static void fields(JsonNode value, Set<String> allowed) {
    if (value.isMissingNode() || value.isNull()) return;
    require(value.isObject(), "订单子字段格式无效");
    value.properties().forEach(entry -> {
      require(allowed.contains(entry.getKey()), "订单子字段无效：" + entry.getKey());
      if (!Set.of("discounts", "paymentDetails").contains(entry.getKey())) require(entry.getValue().isValueNode(), "订单子字段须为单值");
      else require(entry.getValue().isArray(), "订单明细格式无效");
    });
    if (value.has("discounts")) for (var discount : value.path("discounts")) require(discount.isValueNode(), "折扣格式无效");
  }

  private static void rows(JsonNode value, Set<String> allowed) {
    if (value.isMissingNode() || value.isNull()) return;
    require(value.isArray(), "订单明细格式无效"); for (var row : value) fields(row, allowed);
  }

  static void identity(String orderId, String requestId) {
    require(orderId != null && !orderId.isBlank() && orderId.length() <= 191 && orderId.chars().noneMatch(Character::isISOControl), "订单编号无效");
    require(requestId != null && requestId.matches("[A-Za-z0-9_-]{16,128}"), "订单请求编号须为16至128位字母、数字、下划线或短横线");
  }

  private static JsonNode find(JsonNode rows, String id) {
    for (var row : rows) if (id.equals(row.path("id").asText())) return row; return null;
  }

  JsonNode requiredOrder(JsonNode state, String id, Actor actor) {
    var order = find(state.path("orders"), id);
    if (order == null || order.hasNonNull("deletedAt")) throw new ApiException(404, "订单不存在");
    TaxOrderAccess.requireVisible(order, actor); return order;
  }

  private static void addOwner(Set<String> owners, JsonNode row) { if (!row.path("owner").asText().isBlank()) owners.add(row.path("owner").asText()); }
  private static ApiException conflict() { return new ApiException(409, CONFLICT); }
}
